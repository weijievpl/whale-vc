/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rvc.app.SharedDownloader
import com.rvc.app.pthimport.ModelCheck
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.security.MessageDigest

/** Silero VAD 6.3 op15 weights are optional, downloaded/imported only on user action. */
object SileroVadAssets {
    const val FILE_NAME="silero_vad_16k_op15.onnx"
    const val SIZE=1_250_932L
    const val SHA256="59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b"
    const val URL="https://github.com/snakers4/silero-vad/raw/refs/heads/master/src/silero_vad/data/silero_vad_16k_op15.onnx"
    fun target(filesDir:File)=File(filesDir,"native_models/$FILE_NAME")
    fun download(filesDir:File,onProgress:(Long,Long?)->Unit={_,_->Unit}):File? {
        val dir=target(filesDir).parentFile?:return null
        if(!dir.exists()&&!dir.mkdirs())return null
        val f=target(filesDir)
        val src=SharedDownloader.validateHttpsSource("Silero VAD 6.3 (MIT)",URL)?:return null
        if(!SharedDownloader.download(src,f,SIZE,SHA256,onProgress))return null
        if(ModelCheck.onnxProblem(f)!=null){f.delete();return null}
        return f
    }
    fun import(filesDir:File,input:java.io.InputStream):File {
        val target=target(filesDir);val dir=target.parentFile?:error("VAD 目录无效")
        require(dir.isDirectory||dir.mkdirs())
        val part=File(dir,"$FILE_NAME.part");val digest=MessageDigest.getInstance("SHA-256");var total=0L
        try {
            input.use { src->FileOutputStream(part).use { out->val b=ByteArray(32768);while(true){val n=src.read(b);if(n<0)break;if(n==0)continue;total+=n;require(total<=SIZE){"VAD 模型超过声明大小"};digest.update(b,0,n);out.write(b,0,n)} } }
            require(total==SIZE && digest.digest().joinToString(""){"%02x".format(it)}==SHA256){"Silero VAD SHA-256/文件长度校验失败"}
            require(ModelCheck.onnxProblem(part)==null){"Silero VAD ONNX 校验失败"}
            if(target.exists())target.delete();check(part.renameTo(target)){"无法安装 VAD 模型"};return target
        } catch(t:Throwable){part.delete();throw t}
    }
}

/** ONNX Runtime adapter for Silero's [1,576] input, [2,1,128] recurrent state and sr=16000. */
class SileroVadOrtAdapter(model:File):SileroVadGate.Predictor,AutoCloseable {
    private val env=OrtEnvironment.getEnvironment()
    // 跑在采集线程上，图又很小：默认选项会按核数建一池工作线程，每次推理都要等它们（有小核的手机上还会等小核）。
    private val session=OrtSession.SessionOptions().use { options->
        options.setIntraOpNumThreads(1)
        env.createSession(model.absolutePath,options)
    }
    override fun probability(input576:FloatArray,state256:FloatArray,sampleRate:Int):Float {
        val audio=OnnxTensor.createTensor(env,java.nio.FloatBuffer.wrap(input576),longArrayOf(1,576))
        val state=OnnxTensor.createTensor(env,java.nio.FloatBuffer.wrap(state256),longArrayOf(2,1,128))
        val sr=OnnxTensor.createTensor(env,java.nio.LongBuffer.wrap(longArrayOf(sampleRate.toLong())),longArrayOf())
        return audio.use { a->state.use { s->sr.use { rate->session.run(mapOf("input" to a,"state" to s,"sr" to rate)).use { result ->
            val probability=((result[0] as OnnxTensor).floatBuffer.get(0)).coerceIn(0f,1f)
            val outputState=(result[1] as OnnxTensor).floatBuffer
            for(i in state256.indices) state256[i]=outputState.get(i)
            probability
        } } } }
    }
    override fun close(){session.close()}
}
