package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal interface DpdfFrameInference {
    /** Arrays are borrowed scratch buffers; implementations must overwrite every output element. */
    fun run(spectrumInput: FloatArray, stateInput: FloatArray, spectrumOutput: FloatArray, stateOutput: FloatArray)
}

/** Stateful, mono, 48 kHz DPDFNet stream adapter for the fixed-size capture pipeline. */
class DpdfDenoiser private constructor(
    model: File?,
    private val injectedInference: DpdfFrameInference?,
    injectedInitialState: FloatArray?,
) : AutoCloseable {
    constructor(model: File) : this(model, null, null)
    internal constructor(inference: DpdfFrameInference, initialState: FloatArray) : this(null, inference, initialState)

    @Volatile private var closed = false
    private val env: OrtEnvironment? = model?.let { OrtEnvironment.getEnvironment() }
    private val session: OrtSession? = model?.let { source ->
        val ortEnvironment = requireNotNull(env)
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            ortEnvironment.createSession(source.absolutePath, options)
        }
    }

    private lateinit var specInputName: String
    private lateinit var stateInputName: String
    private lateinit var specOutputName: String
    private lateinit var stateOutputName: String
    private lateinit var initialState: FloatArray
    private lateinit var state: FloatArray
    private lateinit var nextState: FloatArray
    private lateinit var stateShape: LongArray
    private lateinit var stateTensorBuffer: FloatBuffer
    private val specTensorBuffer = directFloatBuffer(DpdfFft960.FREQUENCY_BINS * 2)
    private val specInput = FloatArray(DpdfFft960.FREQUENCY_BINS * 2)
    private val specOutput = FloatArray(DpdfFft960.FREQUENCY_BINS * 2)
    private val framer = DpdfStreamingFramer()
    private val frame = framer.window
    private val real = FloatArray(DpdfFft960.SIZE)
    private val imag = FloatArray(DpdfFft960.SIZE)
    private val ola = FloatArray(DpdfFft960.SIZE)
    private val hop = FloatArray(DpdfFft960.HOP)
    private val outputStage = FloatArray(MAX_BLOCK_SAMPLES)
    // The production capture API must return one sample per input sample. A full
    // model window of pre-roll covers the first causal inference for arbitrary chunking.
    private val delay = DpdfDelayLine(LATENCY_SAMPLES, DELAY_CAPACITY)
    private val tailDrain = DpdfTailDrain(delay)
    private var hopFill = 0
    private var totalInput = 0L
    private var failed = false

    init {
        if (injectedInference != null) {
            val seed = requireNotNull(injectedInitialState) { "Injected DPDF inference requires an initial state" }
            require(seed.isNotEmpty() && seed.all(Float::isFinite)) { "Injected DPDF state must be finite and non-empty" }
            initialState = seed.copyOf()
            state = initialState.copyOf()
            nextState = FloatArray(initialState.size)
            stateShape = longArrayOf(initialState.size.toLong())
            stateTensorBuffer = directFloatBuffer(initialState.size)
        } else try {
            val session = requireNotNull(session) { "DPDF ONNX session was not created" }
            val metadata = session.metadata.customMetadata
            require(metadata["model_type"] == "dpdfnet") { "Expected DPDFNet ONNX model_type=dpdfnet" }
            require(metadata["profile"] == "dpdfnet2_48khz_hr") { "Expected dpdfnet2_48khz_hr profile" }
            require(metadata.int("sample_rate") == SAMPLE_RATE) { "DPDFNet sample_rate must be 48000" }
            require(metadata.int("n_fft") == DpdfFft960.SIZE) { "DPDFNet n_fft must be 960" }
            require(metadata.int("hop_length") == DpdfFft960.HOP) { "DPDFNet hop_length must be 480" }
            require(metadata.int("window_length") == DpdfFft960.SIZE) { "DPDFNet window_length must be 960" }
            require(metadata["window_type"] == "vorbis") { "DPDFNet window_type must be vorbis" }

            val inputs = session.inputInfo
            val outputs = session.outputInfo
            require(inputs.size == 2 && outputs.size == 2) { "DPDFNet expects exactly two inputs and outputs" }
            val specInputEntry = inputs.entries.firstOrNull { it.value.info.tensorShapeOrNull()?.isSpecShape() == true }
                ?: error("DPDFNet spec input [1,1,481,2] not found")
            val stateInputEntry = inputs.entries.firstOrNull { it.key != specInputEntry.key }
                ?: error("DPDFNet state input not found")
            val specOutputEntry = outputs.entries.firstOrNull { it.value.info.tensorShapeOrNull()?.isSpecShape() == true }
                ?: error("DPDFNet spec output [1,1,481,2] not found")
            val stateOutputEntry = outputs.entries.firstOrNull { it.key != specOutputEntry.key }
                ?: error("DPDFNet state output not found")

            specInputName = specInputEntry.key
            stateInputName = stateInputEntry.key
            specOutputName = specOutputEntry.key
            stateOutputName = stateOutputEntry.key

            val stateInfo = stateInputEntry.value.info as? TensorInfo
                ?: error("DPDFNet state input must be a tensor")
            val outputStateInfo = stateOutputEntry.value.info as? TensorInfo
                ?: error("DPDFNet state output must be a tensor")
            stateShape = stateInfo.shape.copyOf()
            val outputStateShape = outputStateInfo.shape
            require(stateShape.size == 1 && stateShape[0] > 0 && stateShape[0] <= Int.MAX_VALUE) {
                "DPDFNet state tensor must have one static positive dimension"
            }
            require(isCompatibleStateOutputShape(stateShape, outputStateShape)) {
                "DPDFNet state output shape is incompatible with the state input"
            }
            val stateSize = stateShape[0].toInt()
            require(stateInfo.type == ai.onnxruntime.OnnxJavaType.FLOAT && outputStateInfo.type == ai.onnxruntime.OnnxJavaType.FLOAT) {
                "DPDFNet state tensors must be float32"
            }
            require(metadata.int("state_size") == stateSize) { "DPDFNet metadata state_size does not match graph" }
            val erbStateSize = metadata.int("erb_norm_state_size")
            val specStateSize = metadata.int("spec_norm_state_size")
            val erbInit = metadata.floatVector("erb_norm_init")
            val specInit = metadata.floatVector("spec_norm_init")
            require(erbStateSize == erbInit.size && specStateSize == specInit.size) {
                "DPDFNet normalization metadata size mismatch"
            }
            require(erbStateSize > 0 && specStateSize > 0 && erbStateSize + specStateSize <= stateSize) {
                "DPDFNet normalization metadata exceeds state tensor"
            }
            initialState = FloatArray(stateSize)
            erbInit.copyInto(initialState, 0)
            specInit.copyInto(initialState, erbStateSize)
            state = initialState.copyOf()
            nextState = FloatArray(stateSize)
            stateTensorBuffer = directFloatBuffer(stateSize)
        } catch (t: Throwable) {
            runCatching { session?.close() }
            throw t
        }
    }

    /** Processes arbitrary capture chunk sizes; on failure leaves input unchanged and returns false. */
    @Synchronized fun process48k(input: FloatArray, output: FloatArray, count: Int = input.size): Boolean {
        require(count in 0..input.size && count <= output.size && count <= MAX_BLOCK_SAMPLES)
        if (count == 0) return !closed && !failed
        if (!isProcessAllowed(closed, failed)) return false
        return try {
            var offset = 0
            while (offset < count) {
                val start = offset
                val take = minOf(DpdfFft960.HOP - hopFill, count - offset)
                input.copyInto(hop, hopFill, offset, offset + take)
                hopFill += take
                offset += take
                totalInput += take
                if (hopFill == DpdfFft960.HOP) {
                    processHop(hop)
                    hopFill = 0
                }
                // Drain along with input, not after the whole block: the ring stays bounded even
                // when callers submit many hops in one buffer. Earlier partial-hop samples were
                // already returned, so only drain the newly supplied `take` samples here.
                repeat(take) { i -> outputStage[start + i] = delay.dequeue() }
            }
            outputStage.copyInto(output, 0, 0, count)
            true
        } catch (_: Throwable) {
            failed = true
            resetState()
            false
        }
    }

    /** Drain exactly the fixed latency tail, padding only at the stream boundary. */
    @Synchronized fun flush(output: FloatArray): Int {
        require(output.size >= LATENCY_SAMPLES) { "DPDF flush output must hold $LATENCY_SAMPLES samples" }
        if (closed || failed || totalInput == 0L) {
            if (!closed) resetState()
            return 0
        }
        return try {
            val tail = FloatArray(LATENCY_SAMPLES)
            val drained = tailDrain.drain(
                output = tail,
                prepareTail = {
                    if (hopFill > 0) {
                        java.util.Arrays.fill(hop, hopFill, hop.size, 0f)
                        processHop(hop)
                        hopFill = 0
                    }
                    // Pre-roll can fill the delay ring before the real signal tail is framed;
                    // always process the final pending frame, including partial 480-sample hops.
                    if (framer.padToNextFrame()) processCurrentFrame()
                    check(delay.queuedSamples() >= LATENCY_SAMPLES) {
                        "DPDF flush could not produce the configured latency tail"
                    }
                },
                resetAfterDrain = { resetState() },
            )
            check(drained == LATENCY_SAMPLES) { "DPDF flush returned $drained samples; expected $LATENCY_SAMPLES" }
            tail.copyInto(output, endIndex = drained)
            // Discard inference output attributable only to zero padding beyond the real stream.
            resetState()
            drained
        } catch (_: Throwable) {
            failed = true
            resetState()
            0
        }
    }

    private fun processHop(inputHop: FloatArray): Boolean {
        if (!framer.push(inputHop)) return false
        processCurrentFrame()
        return true
    }

    private fun processCurrentFrame() {
        for (i in 0 until DpdfFft960.SIZE) {
            real[i] = frame[i] * DpdfFft960.vorbisWindow[i]
            imag[i] = 0f
        }
        DpdfFft960.transform(real, imag)
        for (i in 0 until DpdfFft960.FREQUENCY_BINS) {
            specInput[2 * i] = real[i]
            specInput[2 * i + 1] = imag[i]
        }
        inferFrame()
        for (i in 0 until DpdfFft960.FREQUENCY_BINS) {
            real[i] = specOutput[2 * i]
            imag[i] = specOutput[2 * i + 1]
        }
        for (i in DpdfFft960.FREQUENCY_BINS until DpdfFft960.SIZE) {
            val mirror = DpdfFft960.SIZE - i
            real[i] = real[mirror]
            imag[i] = -imag[mirror]
        }
        DpdfFft960.transform(real, imag, inverse = true)

        for (i in 0 until DpdfFft960.SIZE) ola[i] += real[i] * DpdfFft960.vorbisWindow[i]
        for (i in 0 until DpdfFft960.HOP) delay.enqueue(ola[i])
        System.arraycopy(ola, DpdfFft960.HOP, ola, 0, DpdfFft960.HOP)
        java.util.Arrays.fill(ola, DpdfFft960.HOP, DpdfFft960.SIZE, 0f)
    }

    private fun inferFrame() {
        val injected = injectedInference
        if (injected != null) {
            injected.run(specInput, state, specOutput, nextState)
            nextState.copyInto(state)
            return
        }
        val ortEnvironment = requireNotNull(env)
        val ortSession = requireNotNull(session)
        specTensorBuffer.clear()
        specTensorBuffer.put(specInput)
        specTensorBuffer.flip()
        stateTensorBuffer.clear()
        stateTensorBuffer.put(state)
        stateTensorBuffer.flip()
        val specTensor = OnnxTensor.createTensor(
            ortEnvironment, specTensorBuffer, longArrayOf(1, 1, DpdfFft960.FREQUENCY_BINS.toLong(), 2),
        )
        val stateTensor = OnnxTensor.createTensor(ortEnvironment, stateTensorBuffer, stateShape)
        specTensor.use { x -> stateTensor.use { s ->
            ortSession.run(mapOf(specInputName to x, stateInputName to s)).use { result ->
                copyOutput(result.get(specOutputName).orElseThrow { IllegalStateException("DPDFNet spectrum output missing") }, specOutput)
                copyOutput(result.get(stateOutputName).orElseThrow { IllegalStateException("DPDFNet state output missing") }, nextState)
                nextState.copyInto(state)
            }
        } }
    }

    private fun copyOutput(value: OnnxValue, destination: FloatArray) {
        val tensor = value as? OnnxTensor ?: error("DPDFNet output is not a tensor")
        val info = tensor.info
        require(info.type.name == "FLOAT") { "DPDFNet output must be float32" }
        val buffer = tensor.floatBuffer
        require(buffer.remaining() == destination.size) { "DPDFNet output shape/length mismatch" }
        buffer.get(destination)
    }

    @Synchronized fun reset() {
        if (!closed) resetState()
    }

    private fun resetState() {
        java.util.Arrays.fill(ola, 0f)
        java.util.Arrays.fill(hop, 0f)
        framer.reset()
        initialState.copyInto(state)
        java.util.Arrays.fill(nextState, 0f)
        delay.reset()
        tailDrain.reset()
        hopFill = 0
        totalInput = 0L
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        runCatching { session?.close() }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val LATENCY_HOPS = 2
        const val LATENCY_SAMPLES = LATENCY_HOPS * DpdfFft960.HOP
        private const val DELAY_CAPACITY = 16_384
        private const val MAX_BLOCK_SAMPLES = 16_384

        internal fun isProcessAllowed(closed: Boolean, failed: Boolean): Boolean = !closed && !failed
    }

    private fun directFloatBuffer(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
}

/** Ring-backed float queue with explicit zero pre-roll, suitable for the DPDF streaming delay line. */
internal class DpdfDelayLine(private val delaySamples: Int, capacity: Int) {
    private val ring = FloatArray(capacity)
    private var readIndex = 0
    private var writeIndex = 0
    private var size = 0

    init {
        require(delaySamples >= 0 && capacity > delaySamples)
        repeat(delaySamples) { enqueue(0f) }
    }

    fun enqueue(value: Float) {
        check(size < ring.size) { "DPDF delay line overflow" }
        ring[writeIndex] = value
        writeIndex = (writeIndex + 1) % ring.size
        size++
    }

    fun queuedSamples(): Int = size

    fun drainTo(output: FloatArray): Int {
        val count = minOf(size, output.size)
        repeat(count) { output[it] = dequeue() }
        return count
    }

    fun dequeue(): Float {
        check(size > 0) { "DPDF delay line underflow" }
        val value = ring[readIndex]
        readIndex = (readIndex + 1) % ring.size
        size--
        return value
    }

    fun process(input: FloatArray, output: FloatArray, count: Int = input.size) {
        require(count in 0..input.size && count <= output.size)
        for (i in 0 until count) {
            enqueue(input[i])
            output[i] = dequeue()
        }
    }

    fun flush(output: FloatArray, count: Int = output.size) {
        require(count in 0..output.size)
        for (i in 0 until count) {
            enqueue(0f)
            output[i] = dequeue()
        }
    }

    fun reset() {
        java.util.Arrays.fill(ring, 0f)
        readIndex = 0
        writeIndex = 0
        size = 0
        repeat(delaySamples) { enqueue(0f) }
    }
}

/** Prepares the model tail once, then drains it over as many caller buffers as needed. */
internal class DpdfTailDrain(private val delay: DpdfDelayLine) {
    private var tailPrepared = false

    fun drain(output: FloatArray, prepareTail: () -> Unit, resetAfterDrain: () -> Unit): Int {
        if (!tailPrepared) {
            prepareTail()
            tailPrepared = true
        }
        val drained = delay.drainTo(output)
        if (delay.queuedSamples() == 0) {
            tailPrepared = false
            resetAfterDrain()
        }
        return drained
    }

    fun reset() {
        tailPrepared = false
    }
}

private fun Map<String, String>.int(key: String): Int =
    this[key]?.toIntOrNull() ?: error("DPDFNet metadata '$key' missing or invalid")

private fun Map<String, String>.floatVector(key: String): FloatArray =
    this[key]?.split(',')?.map { it.trim().toFloatOrNull() ?: error("DPDFNet metadata '$key' contains invalid float") }
        ?.toFloatArray() ?: error("DPDFNet metadata '$key' missing")

private fun ai.onnxruntime.ValueInfo.tensorShapeOrNull(): LongArray? = (this as? TensorInfo)?.shape

private fun LongArray.isSpecShape(): Boolean =
    size == 4 && this[0] == 1L && this[1] == 1L && this[2] == DpdfFft960.FREQUENCY_BINS.toLong() && this[3] == 2L

internal fun isCompatibleStateOutputShape(inputShape: LongArray, outputShape: LongArray): Boolean =
    inputShape.size == 1 && inputShape[0] > 0L && outputShape.size == 1 &&
        (outputShape[0] == -1L || outputShape[0] == inputShape[0])

private fun FloatArray.copyFrom(other: FloatArray) {
    require(size == other.size)
    other.copyInto(this)
}
