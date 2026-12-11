package com.rvc.app.nativeengine

import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DpdfStreamingParityTest {
    @Test fun mixed48KhzSignalHasExactSegmentAndFlushAccountingAndFiniteBoundedOutput() {
        val input = mixedSignal(8_173)
        val seed = floatArrayOf(0.25f, -0.5f)
        val firstInference = DeterministicStatefulInference()
        val secondInference = DeterministicStatefulInference()
        val first = DpdfDenoiser(firstInference, seed).use { denoiser ->
            runStream(denoiser, input, intArrayOf(1, 479, 17, 963, 480, 2_048, 137))
        }
        val second = DpdfDenoiser(secondInference, seed).use { denoiser ->
            runStream(denoiser, input, intArrayOf(480, 960, 1_337, 2_111, 3_285))
        }

        assertEquals(input.size, first.processed.size)
        assertEquals(listOf(DpdfDenoiser.LATENCY_SAMPLES, 0, 0), first.flushCounts)
        assertEquals(input.size + DpdfDenoiser.LATENCY_SAMPLES, first.samples.size)
        assertArrayEquals("input chunk boundaries must not change the stream", first.samples, second.samples, 0f)
        assertEquals(firstInference.statesSeen.size, secondInference.statesSeen.size)
        assertTrue("must exercise multiple stateful model frames", firstInference.statesSeen.size >= 8)
        assertStateSequence(firstInference.statesSeen, seed[0], 0.125f)
        assertFiniteAndBounded(first.samples)
    }

    @Test fun flushProcessesSubWindowPulsePastThePreRollZeros() {
        val input = FloatArray(479)
        val pulseSample = 300
        input[pulseSample] = 0.5f
        val result = DpdfDenoiser(
            DeterministicStatefulInference(fixedGain = 1f),
            floatArrayOf(0f, 0f),
        ).use { denoiser -> runStream(denoiser, input, intArrayOf(479)) }
        val expected = input[pulseSample] * DpdfFft960.vorbisWindow[pulseSample] * DpdfFft960.vorbisWindow[pulseSample]

        assertEquals(input.size + DpdfDenoiser.LATENCY_SAMPLES, result.samples.size)
        assertTrue("short stream pulse was lost behind pre-roll zeros", result.samples[pulseSample + DpdfDenoiser.LATENCY_SAMPLES] > 0f)
        assertEquals(expected, result.samples[pulseSample + DpdfDenoiser.LATENCY_SAMPLES], 2e-4f)
        assertFiniteAndBounded(result.samples)
    }

    @Test fun flushAlwaysDrainsExactlyTwentyMillisecondsAcrossHopAndWindowBoundaries() {
        val lengths = intArrayOf(1, 479, 480, 481, 959, 960, 961, 8_173)
        for (length in lengths) {
            val input = FloatArray(length) { index ->
                val pulse = if (index == 0 || index == length - 1) 0.4f else 0f
                pulse + (0.1 * sin(2.0 * PI * 431.0 * index / DpdfDenoiser.SAMPLE_RATE)).toFloat()
            }
            DpdfDenoiser(DeterministicStatefulInference(), floatArrayOf(0.125f, -0.25f)).use { denoiser ->
                val processed = processOnly(denoiser, input, intArrayOf(1, 479, 480, 13))
                val tail = FloatArray(DpdfDenoiser.LATENCY_SAMPLES)
                assertEquals("flush length for input=$length", DpdfDenoiser.LATENCY_SAMPLES, denoiser.flush(tail))
                assertEquals("second flush must be empty for input=$length", 0, denoiser.flush(FloatArray(DpdfDenoiser.LATENCY_SAMPLES)))
                assertEquals("stream length for input=$length", length + DpdfDenoiser.LATENCY_SAMPLES, processed.size + tail.size)
                assertFiniteAndBounded(processed + tail)
            }
        }
    }

    @Test fun deterministicGainOracleMatchesSteadyStateSpectrumRoundTrip() {
        val input = mixedSignal(8_173)
        val gain = 0.625f
        DpdfDenoiser(DeterministicStatefulInference(fixedGain = gain), floatArrayOf(0f, 0f)).use { denoiser ->
            val processed = processOnly(denoiser, input, intArrayOf(13, 480, 1, 960, 377))
            val tail = FloatArray(DpdfDenoiser.LATENCY_SAMPLES)
            assertEquals(DpdfDenoiser.LATENCY_SAMPLES, denoiser.flush(tail))
            val output = processed + tail
            for (sample in DpdfFft960.HOP until input.size - DpdfDenoiser.LATENCY_SAMPLES) {
                assertEquals("delayed gain parity at sample $sample", input[sample] * gain, output[sample + DpdfDenoiser.LATENCY_SAMPLES], 2e-4f)
            }
            assertFiniteAndBounded(output)
        }
    }

    @Test fun resetRestoresModelAndFramingStateForStrictlyRepeatableOutput() {
        val input = mixedSignal(7_391)
        val seed = floatArrayOf(0.125f, -0.375f)
        val inference = DeterministicStatefulInference()
        DpdfDenoiser(inference, seed).use { denoiser ->
            val beforeReset = processOnly(denoiser, input, intArrayOf(71, 503, 1_777, 960))
            val firstStates = inference.statesSeen.toList()
            assertTrue("must cover state propagation over several frames", firstStates.size >= 8)
            assertStateSequence(firstStates, seed[0], 0.125f)

            denoiser.reset()
            inference.statesSeen.clear()
            val afterReset = processOnly(denoiser, input, intArrayOf(480, 1_024, 33, 2_001))

            assertArrayEquals("reset must clear model, overlap-add, delay and partial-hop state", beforeReset, afterReset, 0f)
            assertEquals(firstStates.size, inference.statesSeen.size)
            assertStateSequence(inference.statesSeen, seed[0], 0.125f)
            assertFiniteAndBounded(afterReset)
        }
    }

    private fun runStream(denoiser: DpdfDenoiser, input: FloatArray, chunkPattern: IntArray): StreamResult {
        val processed = processOnly(denoiser, input, chunkPattern)
        val flushCounts = mutableListOf<Int>()
        val tail = mutableListOf<FloatArray>()
        repeat(3) {
            val buffer = FloatArray(DpdfDenoiser.LATENCY_SAMPLES)
            val count = denoiser.flush(buffer)
            flushCounts += count
            if (count > 0) tail += buffer.copyOf(count)
        }
        val tailCount = tail.sumOf { it.size }
        val joined = FloatArray(processed.size + tailCount)
        processed.copyInto(joined)
        var offset = processed.size
        tail.forEach { part ->
            part.copyInto(joined, offset)
            offset += part.size
        }
        return StreamResult(processed, flushCounts, joined)
    }

    private fun processOnly(denoiser: DpdfDenoiser, input: FloatArray, chunkPattern: IntArray): FloatArray {
        require(chunkPattern.isNotEmpty() && chunkPattern.all { it > 0 })
        val output = FloatArray(input.size)
        var inputOffset = 0
        var patternOffset = 0
        while (inputOffset < input.size) {
            val count = minOf(chunkPattern[patternOffset % chunkPattern.size], input.size - inputOffset)
            val chunk = input.copyOfRange(inputOffset, inputOffset + count)
            val chunkOutput = FloatArray(count)
            assertTrue("process48k rejected chunk at input offset $inputOffset", denoiser.process48k(chunk, chunkOutput, count))
            chunkOutput.copyInto(output, inputOffset)
            inputOffset += count
            patternOffset++
        }
        return output
    }

    private fun mixedSignal(size: Int): FloatArray = FloatArray(size) { i ->
        val silent = i < 640 || i in 3_200..3_999 || i >= 7_000
        val tone = if (silent) 0f else (0.18 * sin(2.0 * PI * 997.0 * i / DpdfDenoiser.SAMPLE_RATE)).toFloat()
        val pulse = if (i == 1_301 || i == 1_302 || i == 5_111) 0.63f else 0f
        tone + pulse
    }

    private fun assertStateSequence(states: List<Float>, initial: Float, step: Float) {
        assertTrue(states.isNotEmpty())
        assertEquals(initial, states.first(), 0f)
        for (index in 1 until states.size) {
            assertEquals("state input at frame $index", states[index - 1] + step, states[index], 0f)
        }
    }

    private fun assertFiniteAndBounded(samples: FloatArray) {
        for (index in samples.indices) {
            val value = samples[index]
            assertTrue("sample $index is not finite: $value", value.isFinite())
            assertTrue("sample $index exceeded full scale: $value", abs(value) <= 1f)
        }
    }

    private data class StreamResult(
        val processed: FloatArray,
        val flushCounts: List<Int>,
        val samples: FloatArray,
    )

    private class DeterministicStatefulInference(private val fixedGain: Float? = null) : DpdfFrameInference {
        val statesSeen = mutableListOf<Float>()

        override fun run(
            spectrumInput: FloatArray,
            stateInput: FloatArray,
            spectrumOutput: FloatArray,
            stateOutput: FloatArray,
        ) {
            require(spectrumInput.size == spectrumOutput.size)
            require(stateInput.size == stateOutput.size)
            statesSeen += stateInput[0]
            val gain = fixedGain ?: (1f + stateInput[0] * 0.0005f)
            for (index in spectrumInput.indices) spectrumOutput[index] = spectrumInput[index] * gain
            for (index in stateInput.indices) stateOutput[index] = stateInput[index] + (index + 1) * 0.125f
        }
    }
}
