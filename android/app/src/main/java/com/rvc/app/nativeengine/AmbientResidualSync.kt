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
    private val pendingRaw=FloatArray(4096)
    private val pendingDenoised=FloatArray(4096)
    private var pendingRawLen=0
    private var pendingDenoisedLen=0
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

    /** Called on capture thread before RNNoise mutates raw. Pairs only matching sample spans. */
    fun capturePair(raw:FloatArray, rawLength:Int, denoised:FloatArray, denoisedLength:Int) {
        require(rawLength in 0..raw.size && denoisedLength in 0..denoised.size)
        val pending=resetRequested.get()
        if(pending!=resetApplied){
            resetApplied=pending
            pendingRawLen=0;pendingDenoisedLen=0;ring.fill(0f);writePos=0;epoch++
        }
        if(denoisedLength==0) {
            val take=minOf(rawLength,pendingRaw.size-pendingRawLen)
            raw.copyInto(pendingRaw,pendingRawLen,0,take);pendingRawLen+=take
            return
        }
        val rawTotal=pendingRawLen+rawLength
        val denTotal=pendingDenoisedLen+denoisedLength
        val paired=minOf(rawTotal,denTotal)
        for(i in 0 until paired) {
            val r=if(i<pendingRawLen) pendingRaw[i] else raw[i-pendingRawLen]
            val d=if(i<pendingDenoisedLen) pendingDenoised[i] else denoised[i-pendingDenoisedLen]
            ring[(writePos%ring.size).toInt()]=r-d;writePos++
        }
        val rawRemain=rawTotal-paired
        val denRemain=denTotal-paired
        for(i in 0 until rawRemain) pendingRaw[i]=if(paired+i<pendingRawLen) pendingRaw[paired+i] else raw[paired+i-pendingRawLen]
        for(i in 0 until denRemain) pendingDenoised[i]=if(paired+i<pendingDenoisedLen) pendingDenoised[paired+i] else denoised[paired+i-pendingDenoisedLen]
        pendingRawLen=rawRemain.coerceAtMost(pendingRaw.size);pendingDenoisedLen=denRemain.coerceAtMost(pendingDenoised.size)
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
    fun reset(){pendingRawLen=0;pendingDenoisedLen=0;writePos=0;activeDelay=0;targetDelay=0;oldDelay=0;xfadeRemaining=0;ring.fill(0f)}
    internal fun pendingLengths()=pendingRawLen to pendingDenoisedLen
}
