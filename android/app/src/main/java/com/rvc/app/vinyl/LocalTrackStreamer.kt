/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.vinyl

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.cos

/** Fixed-power-of-two single-writer/single-reader float ring. */
internal class SpscFloatRing(val capacity: Int = 1 shl 18) {
    private val mask: Int
    private val samples: FloatArray
    @Volatile private var writeSeq = 0L
    @Volatile private var readSeq = 0L
    init { require(capacity > 1 && capacity and (capacity - 1) == 0); mask=capacity-1; samples=FloatArray(capacity) }
    fun write(src: FloatArray, offset: Int=0, length: Int=src.size): Int {
        require(offset>=0 && length>=0 && offset+length<=src.size)
        val w=writeSeq; val r=readSeq; val count=minOf(length,(capacity-(w-r)).coerceAtLeast(0).toInt())
        for(i in 0 until count) samples[((w+i).toInt()) and mask]=src[offset+i]
        if(count>0) writeSeq=w+count
        return count
    }
    fun read(dst: FloatArray, offset: Int=0, length: Int=dst.size): Int {
        require(offset>=0 && length>=0 && offset+length<=dst.size)
        val r=readSeq; val count=minOf(length,(writeSeq-r).coerceAtLeast(0).toInt())
        for(i in 0 until count) dst[offset+i]=samples[((r+i).toInt()) and mask]
        if(count>0) readSeq=r+count
        return count
    }
    fun readOne(dst: FloatArray): Boolean {
        require(dst.isNotEmpty())
        val r=readSeq
        if (r >= writeSeq) { dst[0]=0f; return false }
        dst[0]=samples[r.toInt() and mask]
        readSeq=r+1
        return true
    }
    fun reset() { readSeq=0L; writeSeq=0L }
    fun bufferedSamples(): Int=(writeSeq-readSeq).coerceIn(0,capacity.toLong()).toInt()
}

/** Streaming local music decoder feeding a 1 MiB SPSC ring; playback remains sole consumer. */
class LocalTrackStreamer(private val context: Context) : AutoCloseable {
    companion object { const val RING_CAPACITY=1 shl 18; const val SAMPLE_RATE=48_000; const val LOOP_FADE_SAMPLES=960 }
    private val ring=SpscFloatRing(RING_CAPACITY)
    private val oneSample=FloatArray(1)
    @Volatile private var decoderThread:Thread?=null
    @Volatile private var currentUri:Uri?=null
    @Volatile private var loading=false
    @Volatile private var stopRequested=true
    @Volatile var fadeTarget=0f
    @Volatile var volume=0.5f
    @Volatile var loop=false
    @Volatile var consumedSamples=0L
        private set
    val durationMs:Long get() = if(durationOutputSamples>0L) durationOutputSamples*1000L/SAMPLE_RATE else 0L
    @Volatile private var durationOutputSamples=0L
    @Volatile private var resettingFade=false
    @Volatile private var readerActive=false
    @Volatile private var resetting=false
    private var fadeGain=0f
    private var fadeStep=1f/LOOP_FADE_SAMPLES

    /** 这首已经放到头：解码线程收工、缓冲也取空。再按播放要 [replay]，光把淡入目标改回 1 不会有声音。 */
    val ended:Boolean get() = !loading && currentUri!=null && decoderThread?.isAlive!=true && ring.bufferedSamples()==0

    /** T-215：播放线程问的，这一拍会不会混进伴奏；正在淡出也算。 */
    val sounding:Boolean get() = (fadeTarget>0f || fadeGain>0f) && currentUri!=null && !ended

    /** 从头再放一遍当前这首；与 [loadTrack] 一样只能在 IO / 控制协程里调用。 */
    fun replay() { currentUri?.let { loadTrack(it, loop) } }

    /** Must be called from an IO/control coroutine, never the main thread. */
    fun loadTrack(uri:Uri, repeat:Boolean=false) {
        loading=true
        try {
            stopAndJoin()
            currentUri=uri
            resetting=true
            while(readerActive) Thread.yield()
            ring.reset(); consumedSamples=0L; durationOutputSamples=0L
            loop=repeat; fadeTarget=1f; resettingFade=true; stopRequested=false; resetting=false
            decoderThread=Thread({ decodeLoop(uri) },"whale-vinyl-decoder").apply { isDaemon=true; start() }
        } finally { loading=false }
    }
    fun setLooping(value:Boolean){loop=value}
    fun changeVolume(value:Float){volume=value.coerceIn(0f,1f)}
    fun play(){fadeTarget=1f}
    fun pause(){fadeTarget=0f}
    fun seekTo(positionMs:Long,durationMs:Long) {
        val target=if(durationMs>0) positionMs.coerceIn(0L,durationMs) else positionMs.coerceAtLeast(0L)
        // Exact seeking requires replacing the extractor on its owning decoder thread.
        seekRequestMs=target
    }
    @Volatile private var seekRequestMs:Long?=null

    /** rvc-playback hook: no StateFlow, IO, allocations or locks. */
    fun mixInPlace(playBuf:FloatArray,length:Int=playBuf.size) {
        if(resetting)return
        readerActive=true
        if(resetting){readerActive=false;return}
        if(resettingFade){fadeGain=0f;resettingFade=false}
        val n=length.coerceIn(0,playBuf.size)
        for(i in 0 until n) {
            val target=fadeTarget
            if(fadeGain<target) fadeGain=(fadeGain+fadeStep).coerceAtMost(target)
            else if(fadeGain>target) fadeGain=(fadeGain-fadeStep).coerceAtLeast(target)
            val consumed=consumedSamples
            val audible = fadeGain > 0f || fadeTarget > 0f
            val hasSample = if(audible) ring.readOne(oneSample) else { oneSample[0]=0f; false }
            var loopGain=1f
            val duration=durationOutputSamples
            if(loop && duration>0L) {
                val pos=consumed%duration
                if(VinylPolicies.loopFadeGain(duration-pos,LOOP_FADE_SAMPLES)<1f) loopGain=VinylPolicies.loopFadeGain(duration-pos,LOOP_FADE_SAMPLES)
            }
            playBuf[i]+=oneSample[0]*volume*fadeGain*loopGain
            if(hasSample) consumedSamples=consumed+1
        }
        readerActive=false
    }

    override fun close(){stopAndJoin(); resetting=true; while(readerActive)Thread.yield(); ring.reset(); resetting=false}
    private fun stopAndJoin(){
        stopRequested=true
        val worker=decoderThread ?: return
        worker.interrupt()
        if(worker!==Thread.currentThread()) {
            while(worker.isAlive) runCatching { worker.join(100) }
        }
        decoderThread=null
    }

    private fun decodeLoop(uri:Uri) {
        try {
            do {
                val finished=decodePass(uri)
                // 读实时的 [loop]：播放途中打开「单曲循环」也算数，不只看载入那一刻。
                if(!finished||!loop||stopRequested)break
            } while(!stopRequested)
        } catch (_:InterruptedException) { Thread.currentThread().interrupt() }
          catch (_:Throwable) { fadeTarget=0f }
    }

    private fun decodePass(uri:Uri):Boolean {
        val extractor=MediaExtractor(); val afd=context.contentResolver.openAssetFileDescriptor(uri,"r")?:return false
        var codec:MediaCodec?=null
        try {
            extractor.setDataSource(afd.fileDescriptor,afd.startOffset,afd.length)
            val index=(0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }?:return false
            extractor.selectTrack(index); val format=extractor.getTrackFormat(index); val mime=format.getString(MediaFormat.KEY_MIME)?:return false
            val sourceRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            val sourceChannels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1,8)
            durationOutputSamples=if(format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)*SAMPLE_RATE/1_000_000L else 0L
            codec=MediaCodec.createDecoderByType(mime);codec.configure(format,null,null,0);codec.start()
            val info=MediaCodec.BufferInfo(); var sentEos=false;var done=false;var retries=0
            var outRate=sourceRate;var outChannels=sourceChannels;var encoding=AudioFormat.ENCODING_PCM_16BIT
            var sourceIndex=0L;var nextOutput=0.0;var previous=0f;var havePrevious=false
            val staging=FloatArray(4096);var stagingN=0
            fun flush(){var o=0;while(o<stagingN&&!stopRequested){val w=ring.write(staging,o,stagingN-o);o+=w;if(w==0)LockSupport.parkNanos(1_000_000)};stagingN=0}
            while(!done&&!stopRequested) {
                val pendingSeek=seekRequestMs
                if(pendingSeek!=null){
                    seekRequestMs=null
                    extractor.seekTo(pendingSeek*1000,MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush();sentEos=false;sourceIndex=0;nextOutput=0.0;havePrevious=false;stagingN=0
                    resetting=true;while(readerActive&&!stopRequested)Thread.yield();ring.reset();consumedSamples=pendingSeek*SAMPLE_RATE/1000;resetting=false
                }
                if(!sentEos){val ii=codec.dequeueInputBuffer(10_000);if(ii>=0){val ib=codec.getInputBuffer(ii)?:continue;ib.clear();val s=extractor.readSampleData(ib,0);if(s<0){codec.queueInputBuffer(ii,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);sentEos=true}else{codec.queueInputBuffer(ii,0,s,extractor.sampleTime,0);extractor.advance()}}}
                val oi=codec.dequeueOutputBuffer(info,5_000L)
                when {
                    oi==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED->{val f=codec.outputFormat;if(f.containsKey(MediaFormat.KEY_SAMPLE_RATE))outRate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE);if(f.containsKey(MediaFormat.KEY_CHANNEL_COUNT))outChannels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1,8);if(f.containsKey(MediaFormat.KEY_PCM_ENCODING))encoding=f.getInteger(MediaFormat.KEY_PCM_ENCODING)}
                    oi==MediaCodec.INFO_TRY_AGAIN_LATER->{if(sentEos&&++retries>20)done=true}
                    oi>=0->{retries=0;val output=codec.getOutputBuffer(oi);if(output!=null&&info.size>0){val b=output.duplicate().order(ByteOrder.LITTLE_ENDIAN);b.position(info.offset);b.limit(info.offset+info.size);val sampleBytes=if(encoding==AudioFormat.ENCODING_PCM_FLOAT)4 else 2;val frameBytes=sampleBytes*outChannels;val frames=info.size/frameBytes
                        for(frame in 0 until frames){var mono=0f;for(ch in 0 until outChannels)mono+=if(encoding==AudioFormat.ENCODING_PCM_FLOAT)b.getFloat() else b.getShort()/32768f;mono/=outChannels
                            if(!havePrevious){previous=mono;havePrevious=true;sourceIndex=0;nextOutput=0.0}
                            val currentIndex=sourceIndex+1
                            while(nextOutput<=currentIndex){if(nextOutput>=sourceIndex){val frac=(nextOutput-sourceIndex).toFloat();if(stagingN>=staging.size)flush();staging[stagingN++]=previous+(mono-previous)*frac;nextOutput+=outRate.toDouble()/SAMPLE_RATE}}
                            previous=mono;sourceIndex++
                        }
                    };if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)done=true;codec.releaseOutputBuffer(oi,false)}
                }
            }
            flush()
            return done
        } finally { runCatching{codec?.stop()};runCatching{codec?.release()};runCatching{extractor.release()};runCatching{afd.close()} }
    }
}
