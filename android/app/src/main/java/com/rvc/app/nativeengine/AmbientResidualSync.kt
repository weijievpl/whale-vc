/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.cos

/** Zero-allocations-on-playback residual ambience delay alignment. Capture owner calls capturePair. */
class AmbientResidualSync(private val sampleRate: Int = 48_000, ringSeconds: Int = 2) {
    private val ring=FloatArray(sampleRate*ringSeconds)
    /** 最近的原声。降噪输出晚到多少，就回头取多早的原声来减。 */
    private val voice=FloatArray(VOICE_SIZE)
    private var voiceAt=0L
    private var denoisedAt=0L
    private var latency=0
    @Volatile private var writePos=0L
    @Volatile var percent=0f
        set(value){field=value.coerceIn(0f,.30f)}
    private var activeDelay=0
    private var targetDelay=0
    private var oldDelay=0
    private var xfadeRemaining=0
    private val xfadeTotal=sampleRate/20

    /**
     * PR-D3C：跨会话重置请求。环形缓冲由采集线程写、播放线程读，任何第三方线程直接 reset() 都会与两者竞争。
     * 现在由采集线程在 [capturePair] 块边界清空写侧状态并推进 [epoch]，播放线程在 [mixInPlace] 看到新 epoch
     * 后清空自己的延迟交叉淡化状态 —— 各自只改自己拥有的字段。
     */
    private val resetRequested=java.util.concurrent.atomic.AtomicInteger(0)
    private var resetApplied=0
    @Volatile private var epoch=0
    private var playbackEpoch=0
    fun requestReset(){resetRequested.incrementAndGet()}

    /**
     * 采集线程每块调用一次：环境音 = 原声 − 降噪后的声音，两边必须是同一时刻。
     *
     * [latencySamples] 是降噪输出比原声晚的样本数。旧写法按到达顺序直接相减，三种降噪都晚 20–33 ms，
     * 减不掉的不是环境音，而是整段没变声的原声：开了环境音，对方会隐约听到你本来的嗓音。
     * 降噪还没攒满一帧时 [denoisedLength] 为 0，原声先存着，等结果到了再配对。
     */
    fun capturePair(raw:FloatArray, rawLength:Int, denoised:FloatArray, denoisedLength:Int, latencySamples:Int=0) {
        require(rawLength in 0..raw.size && denoisedLength in 0..denoised.size && latencySamples in 0..MAX_LATENCY)
        val pending=resetRequested.get()
        if(pending!=resetApplied){
            resetApplied=pending
            clearCapture();epoch++
        }
        // 中途换了一种降噪：之前没配上的尾巴作废，从这一块重新对齐。
        if(latencySamples!=latency){latency=latencySamples;denoisedAt=voiceAt}
        for(i in 0 until rawLength){voice[(voiceAt and VOICE_MASK).toInt()]=raw[i];voiceAt++}
        for(i in 0 until denoisedLength) {
            val source=denoisedAt-latency
            val r=if(source>=0L && source<voiceAt) voice[(source and VOICE_MASK).toInt()] else 0f
            ring[(writePos%ring.size).toInt()]=r-denoised[i];writePos++;denoisedAt++
        }
    }

    /** rvc-playback sole-writer hook; no allocation/IO/StateFlow. */
    fun mixInPlace(playBuf:FloatArray,length:Int=playBuf.size,lagP50Ms:Long) {
        val e=epoch
        if(e!=playbackEpoch){playbackEpoch=e;activeDelay=0;targetDelay=0;oldDelay=0;xfadeRemaining=0}
        val n=length.coerceIn(0,playBuf.size);val amount=percent
        if(amount<=0f||writePos<n)return
        val requested=(lagP50Ms.coerceAtLeast(0L)*sampleRate/1000).toInt().coerceAtMost(ring.size-1)
        if(requested!=targetDelay){oldDelay=activeDelay;targetDelay=requested;xfadeRemaining=xfadeTotal}
        val base=writePos-targetDelay.toLong()-n
        val oldBase=writePos-oldDelay.toLong()-n
        for(i in 0 until n) {
            val idxNew=((base+i)%ring.size).let{if(it<0)it+ring.size else it}.toInt()
            val fresh=ring[idxNew]
            var residual=fresh
            if(xfadeRemaining>0) {
                val f=xfadeRemaining.toFloat()/xfadeTotal
                val wOld=.5f-.5f*cos(PI*f).toFloat()
                val idxOld=((oldBase+i)%ring.size).let{if(it<0)it+ring.size else it}.toInt()
                residual=ring[idxOld]*wOld+fresh*(1f-wOld)
                xfadeRemaining--
                if(xfadeRemaining==0)activeDelay=targetDelay
            }
            playBuf[i]+=residual*amount
        }
    }
    /** T-196，播放线程调：现在没有变声可垫，环境音不加，忘掉正在换延迟的那一小段过渡；再出声时重新对齐。 */
    fun restPlayback(){activeDelay=0;targetDelay=0;oldDelay=0;xfadeRemaining=0}
    fun reset(){clearCapture();activeDelay=0;targetDelay=0;oldDelay=0;xfadeRemaining=0}
    private fun clearCapture(){voice.fill(0f);voiceAt=0;denoisedAt=0;ring.fill(0f);writePos=0}
    /** 还没等到降噪结果的原声样本数。 */
    internal fun pendingRaw():Int=(voiceAt-denoisedAt).toInt()
    companion object {
        private const val VOICE_SIZE=8192
        private const val VOICE_MASK=VOICE_SIZE-1L
        /** 余下的一半留给还没配对的样本和当前这一块。 */
        const val MAX_LATENCY=VOICE_SIZE/2
    }
}
