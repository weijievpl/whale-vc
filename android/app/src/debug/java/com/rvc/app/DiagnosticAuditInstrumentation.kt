package com.rvc.app

import android.app.Instrumentation
import android.os.Bundle
import com.chaquo.python.Python
import java.io.File

/** Shell-only Debug test entry. Does not start Activity, microphone, playback or injection. */
class DiagnosticAuditInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        try {
            check(!AppAudioPreview.isRunning()) { "Stop RVC before exclusive model diagnostic" }
            val core = RvcCore(targetContext)
            core.ensurePy()
            val lease = PreviewSession.acquireDiagLease() ?: error("Python session busy")
            try {
                result.putString("result", lease.py {
                    Python.getInstance().getModule("diagnostic_audit").callAttr(
                        "run", File(core.filesDir,"round12_input.wav").absolutePath,
                        "/sdcard/models/胡桃", core.nativeLibDir(), core.filesDir.absolutePath,
                        File(core.filesDir,"round12").absolutePath).toString()
                } ?: error("Diagnostic lease revoked"))
            } finally { lease.close() }
            finish(0, result)
        } catch (t: Throwable) {
            result.putString("error", t.stackTraceToString()); finish(1, result)
        }
    }
}
