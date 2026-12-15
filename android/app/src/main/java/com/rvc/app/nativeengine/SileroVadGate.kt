/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.sqrt

/** Per-session Silero VAD protocol with a private energy fallback. */
class SileroVadGate(private var predictor: Predictor? = null) {
    fun interface Predictor { fun probability(input576: FloatArray, state256: FloatArray, sampleRate: Int): Float }
    private val decimator=LiveDecimator()
    private val context=FloatArray(CONTEXT)
    private val chunk=FloatArray(CHUNK)
    private val input=FloatArray(CONTEXT+CHUNK)
    private val state=FloatArray(STATE_SIZE)
    private var chunkCount=0
    private val fallback=EnergyFallbackGate()
    private var speech=false
    private var speechSamples=0
    private var silenceSamples=0
    private var envelopeGain=0f
    private var envelopeStartGain=0f
    private var envelopeTarget=0f
    private var envelopePosition=FADE_SAMPLES
    @Volatile var enabled=false
    /** PR-D3C：跨线程重置请求（会话切换 / 换模型），由采集线程在块边界应用，避免 IO 线程并发改写状态。 */
    private val resetRequested=java.util.concurrent.atomic.AtomicInteger(0)
    private var resetApplied=0
    /** 仅限构造期 / 采集线程调用（会立即重置状态）；其他线程请用 [requestReset]。 */
    fun installPredictor(value:Predictor?){predictor=value;reset()}
    fun requestReset(){resetRequested.incrementAndGet()}
    fun process48kInPlace(pcm48k:FloatArray,length:Int=pcm48k.size):Boolean {
        val pending=resetRequested.get()
        if(pending!=resetApplied){resetApplied=pending;reset()}
        val n=length.coerceIn(0,pcm48k.size)
        if(!enabled){envelopeGain=1f;envelopeStartGain=1f;envelopeTarget=1f;envelopePosition=FADE_SAMPLES;return true}
        if(n==0)return speech
        val pcm16=decimator.process(pcm48k.copyOf(n))
        val voiced=process16k(pcm16)
        applyEnvelope(pcm48k,n,voiced)
        return voiced
    }
    private fun applyEnvelope(pcm:FloatArray,length:Int,voiced:Boolean){
        val target=if(voiced)1f else 0f
        if(target!=envelopeTarget){envelopeStartGain=envelopeGain;envelopeTarget=target;envelopePosition=0}
        for(i in 0 until length){
            val gain=if(envelopePosition<FADE_SAMPLES){
                val t=(envelopePosition+1.0)/FADE_SAMPLES
                val shaped=(.5-.5*kotlin.math.cos(kotlin.math.PI*t)).toFloat()
                envelopePosition++
                (envelopeStartGain+(envelopeTarget-envelopeStartGain)*shaped).also{envelopeGain=it}
            }else{envelopeGain=target;target}
            pcm[i]*=gain
        }
    }
    fun process16k(pcm:FloatArray):Boolean {
        var offset=0
        while(offset<pcm.size){
            val take=minOf(CHUNK-chunkCount,pcm.size-offset)
            pcm.copyInto(chunk,chunkCount,offset,offset+take);chunkCount+=take;offset+=take
            if(chunkCount==CHUNK){
                System.arraycopy(context,0,input,0,CONTEXT);System.arraycopy(chunk,0,input,CONTEXT,CHUNK)
                val probability=predictor?.probability(input,state,SAMPLE_RATE)
                // NaN = 模型句柄暂不可用（RCU 槽为空 / 正在换模型）：本块走能量兜底。
                if(probability==null||probability.isNaN()) speech=fallback.isSpeech(chunk,CHUNK) else updateHysteresis(probability)
                System.arraycopy(input,CHUNK,context,0,CONTEXT);chunkCount=0
            }
        }
        return speech
    }
    private fun updateHysteresis(probability:Float){
        if(probability>=POSITIVE_THRESHOLD){speechSamples+=CHUNK;silenceSamples=0;if(speechSamples>=MIN_SPEECH)speech=true}
        else if(probability<=NEGATIVE_THRESHOLD){silenceSamples+=CHUNK;speechSamples=0;if(silenceSamples>=MIN_SILENCE)speech=false}
    }
    fun reset(){context.fill(0f);chunk.fill(0f);input.fill(0f);state.fill(0f);chunkCount=0;speech=false;speechSamples=0;silenceSamples=0;envelopeGain=0f;envelopeStartGain=0f;envelopeTarget=0f;envelopePosition=FADE_SAMPLES;fallback.reset();decimator.reset()}
    class EnergyFallbackGate(private val openRms:Float=.012f,private val closeRms:Float=.008f){
        private var active=false;private var voicedRun=0;private var silenceRun=0
        fun isSpeech(samples:FloatArray,length:Int=samples.size):Boolean {val n=length.coerceIn(0,samples.size);if(n==0)return active;var e=0.0;for(i in 0 until n)e+=samples[i].toDouble()*samples[i];val rms=sqrt(e/n).toFloat();if(!active){if(rms>=openRms){voicedRun+=n;if(voicedRun>=MIN_SPEECH){active=true;silenceRun=0}}else voicedRun=0}else if(rms<=closeRms){silenceRun+=n;if(silenceRun>=MIN_SILENCE){active=false;voicedRun=0}}else silenceRun=0;return active}
        fun reset(){active=false;voicedRun=0;silenceRun=0}
    }
    companion object{const val FADE_SAMPLES=240;const val SAMPLE_RATE=16_000;const val CONTEXT=64;const val CHUNK=512;const val STATE_SIZE=256;const val POSITIVE_THRESHOLD=.50f;const val NEGATIVE_THRESHOLD=.35f;const val MIN_SPEECH=4_000;const val MIN_SILENCE=1_600}
}
