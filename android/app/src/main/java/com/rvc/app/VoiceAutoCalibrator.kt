/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 3-second voice calibration from caller-supplied F0 front-end estimates (Hz, 0=unvoiced). */
object VoiceAutoCalibrator {
    data class Plan(val id:String,val title:String,val pitchShift:Int,val indexRate:Float,val protect:Float)
    data class Result(val medianF0:Float,val voicedFrames:Int,val plans:List<Plan>)
    fun calibrateRmvpe(hidden:Array<FloatArray>,targetCenterHz:Float=180f):Result = calibrate(com.rvc.app.nativeengine.Rmvpe.decode(hidden),targetCenterHz)
    fun calibrateFcpe(salience:FloatArray,frames:Int,targetCenterHz:Float=180f):Result = calibrate(com.rvc.app.nativeengine.Fcpe.decode(salience,frames),targetCenterHz)
    fun calibratePcm16k(pcm16k:FloatArray,targetCenterHz:Float=180f):Result = calibrate(estimateF0Frames(pcm16k),targetCenterHz)
    /** 25ms autocorrelation fallback at 10ms frame rate; RMVPE/FCPE frontends may replace this estimate. */
    fun estimateF0Frames(pcm:FloatArray,sampleRate:Int=16_000):FloatArray {
        val frame=sampleRate/40;val hop=sampleRate/100
        if(pcm.size<frame)return FloatArray(0)
        val count=1+(pcm.size-frame)/hop
        return FloatArray(count){frameIndex->
            val start=frameIndex*hop
            var energy=0.0;for(i in 0 until frame){val x=pcm[start+i].toDouble();energy+=x*x}
            if(energy<1e-8) return@FloatArray 0f
            val minLag=(sampleRate/900).coerceAtLeast(2);val maxLag=minOf(sampleRate/50,frame-1)
            var bestLag=0;var best=-1.0
            for(lag in minLag..maxLag){var corr=0.0;var e2=0.0;for(i in 0 until frame-lag){val a=pcm[start+i].toDouble();val b=pcm[start+i+lag].toDouble();corr+=a*b;e2+=b*b};val norm=corr/kotlin.math.sqrt((energy*e2).coerceAtLeast(1e-12));if(norm>best){best=norm;bestLag=lag}}
            if(best<.35||bestLag==0)0f else sampleRate.toFloat()/bestLag
        }
    }
    /**
     * 【声学 A5】修正三处问题：
     * 1. 不再把每个值都折进 70–420Hz（童声 / 高音女声的 450Hz 会被折成 225Hz，移调算错一个八度）：
     *    先取原始中位数，只把相对它明显是倍频误判（≥1.8 倍或 ≤1/1.8）的帧折回；
     * 2. 半音数四舍五入，不再 toInt 截断（11.7 → 12，而不是 11）；
     * 3. protect 方向：引擎里数值越小保护越强、0.5 = 关闭。嗓音越不稳越需要保护 → 数值越小；
     *    全部方案钳在 ≤ [MAX_PROTECT]，不会被引擎钳成 0.5 而静默关掉保护。
     */
    fun calibrate(f0Hz:FloatArray,targetCenterHz:Float=180f):Result {
        val voiced=f0Hz.take(300).filter{it.isFinite()&&it in 50f..1000f}
        if(voiced.isEmpty())return Result(0f,0,defaultPlans())
        val first=robustMedian(voiced)
        val clean=voiced.map{foldTowards(it,first)}
        val median=robustMedian(clean)
        val semitones=(12.0*ln(targetCenterHz.coerceIn(70f,500f)/median)/ln(2.0)).roundToInt().coerceIn(-12,12)
        val low=clean.count{it<median*.65f || it>median*1.55f}
        val stability=1f-(low.toFloat()/clean.size).coerceIn(0f,1f)
        val idx=(.12f+.18f*stability).coerceIn(0f,.4f)
        val prot=(.40f-.25f*(1f-stability)).coerceIn(MIN_PROTECT,MAX_PROTECT)
        return Result(median,clean.size,listOf(
            Plan("natural","自然贴合",semitones,idx,prot),
            // 甜美 / 磁性：少贴模型特征、多保护原声。
            Plan("warm","甜美 / 磁性",(semitones+if(median<170f)2 else -1).coerceIn(-12,12),(idx*.8f).coerceIn(0f,1f),(prot-.05f).coerceIn(MIN_PROTECT,MAX_PROTECT)),
            // 强特征匹配：多贴模型特征、少保护。
            Plan("match","强特征匹配",(semitones*1.25f).roundToInt().coerceIn(-12,12),(idx+.12f).coerceAtMost(1f),(prot+.05f).coerceIn(MIN_PROTECT,MAX_PROTECT)),
        ))
    }
    const val MIN_PROTECT=.10f
    const val MAX_PROTECT=.45f
    /** 把明显的倍频误判折回参考音高附近（只折 ≥1.8 倍 / ≤1/1.8 的值）。 */
    fun foldTowards(hz:Float,referenceHz:Float):Float {
        if(referenceHz<=0f)return hz
        var v=hz;while(v>referenceHz*1.8f)v/=2f;while(v<referenceHz/1.8f)v*=2f;return v
    }
    fun foldOctave(hz:Float):Float {var v=hz;while(v>420f)v/=2f;while(v<70f)v*=2f;return v}
    fun robustMedian(values:List<Float>):Float {
        if(values.isEmpty())return 0f
        val first=values.sorted();val med=first[first.size/2]
        val deviations=values.map{abs(it-med)}.sorted();val mad=deviations[deviations.size/2]
        val limit=(3f*1.4826f*mad).coerceAtLeast(8f)
        val kept=values.filter{abs(it-med)<=limit}.sorted()
        return kept[kept.size/2]
    }
    private fun defaultPlans()=listOf(Plan("natural","自然贴合",0,.2f,.33f),Plan("warm","甜美 / 磁性",1,.16f,.28f),Plan("match","强特征匹配",0,.32f,.38f))
}
