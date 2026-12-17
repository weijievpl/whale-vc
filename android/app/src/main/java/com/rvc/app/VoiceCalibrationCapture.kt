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
import android.media.MediaRecorder
import androidx.core.content.ContextCompat

/**
 * User-triggered mono capture for voice calibration; never runs automatically.
 * 【声学 C1】录音只返回内存里的 PCM，从不写文件；调用方分析完即丢。
 */
object VoiceCalibrationCapture {
    const val SAMPLE_RATE=16_000
    const val DURATION_SECONDS=3
    fun record3Seconds(context:Context):FloatArray = recordSeconds(context,DURATION_SECONDS)
    fun recordSeconds(context:Context,seconds:Int):FloatArray = recordSeconds(context,seconds,onLevel={},isCancelled={false})

    /**
     * 录音机式标定：每 40ms（640 样本）回调一次这一小段的 RMS（0..1），供波形逐帧滚动；
     * [isCancelled] 为真时立即停止并抛取消异常，不返回半段录音。录音只在内存里分析，不落盘。
     */
    fun recordSeconds(context:Context,seconds:Int,onLevel:(Float)->Unit,isCancelled:()->Boolean):FloatArray {
        check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){"请先授权麦克风"}
        val min=AudioRecord.getMinBufferSize(SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        require(min>0){"设备不支持 16kHz 校准录音"}
        val shorts=ShortArray(SAMPLE_RATE*seconds.coerceIn(1,30))
        val recorder=AudioRecord(MediaRecorder.AudioSource.MIC,SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min,shorts.size*2))
        require(recorder.state==AudioRecord.STATE_INITIALIZED){recorder.release();"无法启动麦克风校准录音"}
        try {
            recorder.startRecording();var offset=0
            while(offset<shorts.size){
                if(isCancelled()) throw java.util.concurrent.CancellationException("校准录音已停止")
                val want=minOf(com.rvc.app.audio.VoiceCalibrationLevel.CHUNK_SAMPLES,shorts.size-offset)
                val n=recorder.read(shorts,offset,want,AudioRecord.READ_BLOCKING);if(n<0)error("校准录音读取失败: $n");if(n==0)continue
                var sum=0.0;for(i in offset until offset+n){val v=shorts[i]/32768.0;sum+=v*v}
                onLevel(kotlin.math.sqrt(sum/n).toFloat())
                offset+=n
            }
            return FloatArray(shorts.size){shorts[it]/32768f}
        } finally {runCatching{recorder.stop()};recorder.release()}
    }
}
