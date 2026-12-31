/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import androidx.core.content.ContextCompat

/**
 * User-triggered mono capture for voice calibration; never runs automatically.
 * 【声学 C1】录音只返回内存里的 PCM，从不写文件；调用方分析完即丢。
 * T-135：和实时变声用同一路麦克风、同一个采样率录，量出来的电平才能直接当噪声门的门限用。
 */
object VoiceCalibrationCapture {
    const val SAMPLE_RATE=48_000
    /** 每段开录之前听房间的时长，正好占满准备时间。 */
    private const val ROOM_SAMPLES=(SAMPLE_RATE*com.rvc.app.audio.CalibrationPrompter.PREPARE_MS/1000).toInt()

    /** 每 0.4 秒看一次是不是还在用同一个麦克风。 */
    private const val MIC_CHECK_READS=10

    /** 声纹和音高都按 16 kHz 分析，用引擎里同一个降采样滤波器。 */
    fun to16k(pcm:FloatArray):FloatArray = com.rvc.app.nativeengine.LiveDecimator().process(pcm)

    /** 没人说话的那一小会儿：房间有多吵。 */
    internal fun recordRoom(context:Context,source:Int,mic:SameMic?=null,isCancelled:()->Boolean):FloatArray =
        record(context,ROOM_SAMPLES,source,{},isCancelled,mic=mic)

    /**
     * 录音机式标定：每 40ms 回调一次这一小段的 RMS（0..1），供波形逐帧滚动；
     * [isCancelled] 为真时立即停止并抛取消异常，不返回半段录音。录音只在内存里分析，不落盘。
     * [mic]：几段录音用同一个，中途或两段之间换了麦克风（插拔耳机之类）就作废，抛错。
     */
    internal fun recordSeconds(context:Context,seconds:Int,source:Int,onLevel:(Float)->Unit,mic:SameMic?=null,isCancelled:()->Boolean):FloatArray =
        record(context,SAMPLE_RATE*seconds.coerceIn(1,30),source,onLevel,isCancelled,mic=mic)

    /** 录到 [done] 为真、或者录满 [maxSeconds] 秒为止，返回录到的部分。 */
    fun recordUntil(context:Context,maxSeconds:Int,source:Int,onLevel:(Float)->Unit,done:()->Boolean):FloatArray =
        record(context,SAMPLE_RATE*maxSeconds,source,onLevel,{false},done)

    private fun record(context:Context,samples:Int,source:Int,onLevel:(Float)->Unit,isCancelled:()->Boolean,done:()->Boolean={false},mic:SameMic?=null):FloatArray {
        // 还没开始就叫停了：连麦克风都不打开。
        if(isCancelled()) throw java.util.concurrent.CancellationException("校准录音已停止")
        check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){"请先授权麦克风"}
        val min=AudioRecord.getMinBufferSize(SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        require(min>0){"这台手机录不了 48 kHz 单声道"}
        val shorts=ShortArray(samples)
        // 每 40 ms 就读走一次，留一秒的余量足够；不按整段长度去要系统的共享内存。
        val recorder=AudioRecord(source,SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min,SAMPLE_RATE*2))
        require(recorder.state==AudioRecord.STATE_INITIALIZED){recorder.release();"无法启动麦克风校准录音"}
        try {
            recorder.startRecording();var offset=0;var reads=0
            while(offset<shorts.size&&!done()){
                if(isCancelled()) throw java.util.concurrent.CancellationException("校准录音已停止")
                if(reads++%MIC_CHECK_READS==0) mic?.check(recorder)
                val want=minOf(com.rvc.app.audio.VoiceCalibrationLevel.CHUNK_SAMPLES,shorts.size-offset)
                val n=recorder.read(shorts,offset,want,AudioRecord.READ_BLOCKING);if(n<0)error("校准录音读取失败: $n");if(n==0)continue
                var sum=0.0;for(i in offset until offset+n){val v=shorts[i]/32768.0;sum+=v*v}
                onLevel(kotlin.math.sqrt(sum/n).toFloat())
                offset+=n
            }
            // 最后那几下之后再看一眼，不然收尾时换的就漏过去了。
            mic?.check(recorder)
            return FloatArray(offset){shorts[it]/32768f}
        } finally {
            runCatching{recorder.stop()};recorder.release()
            // 半途停下、出错也一样擦掉：原始录音不留在内存里。
            shorts.fill(0)
        }
    }
}

private fun SameMic.check(recorder:AudioRecord) {
    if(!still(runCatching{recorder.routedDevice?.id}.getOrNull())) error("录音中途换了麦克风，请重新录一次")
}

/** 一连几段录音是不是一直用着同一个麦克风（纯 JVM）。系统说不出是哪个时不算换过。 */
internal class SameMic {
    private var first:Int?=null

    fun still(now:Int?):Boolean {
        if(now==null) return true
        val before=first ?: now.also{first=it}
        return before==now
    }
}
