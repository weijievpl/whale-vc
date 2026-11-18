package com.rvc.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.UUID

/**
 * Debug-only normal-Activity launcher for benchmark diagnostics.
 *
 * This intentionally does not touch Python, models, microphone, playback or
 * injection. The first on-device contract is only proof that Android's normal
 * Activity route reaches application code and that lifecycle evidence survives
 * process termination. A later, separately gated task may use this launcher to
 * call the existing [RvcCore]/[PreviewSession] path.
 */
class BenchmarkDiagnosticActivity : Activity() {
    companion object {
        const val ACTION_MINIMAL = "com.rvc.app.debug.BENCHMARK_MINIMAL"
        private const val TAG = "RVC_BENCHMARK"
        private const val TRACE_NAME = "benchmark_activity_trace.jsonl"
        private const val RESULT_NAME = "benchmark_minimal_result.json"
    }

    private val taskId = UUID.randomUUID().toString()
    private val startedElapsed = SystemClock.elapsedRealtime()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mark("START", null)
        Thread({
            try {
                mark("RUNNING", null)
                // Deliberately no model call: this is the prerequisite route test.
                mark("FINISHED", null)
                writeResult("FINISHED", null)
            } catch (t: Throwable) {
                Log.e(TAG, "minimal task failed id=$taskId", t)
                mark("FAILED", Log.getStackTraceString(t))
                writeResult("FAILED", Log.getStackTraceString(t))
            } finally {
                finish()
            }
        }, "rvc-benchmark-minimal").start()
    }

    override fun onDestroy() {
        mark("ACTIVITY_DESTROY", null)
        super.onDestroy()
    }

    private fun mark(state: String, error: String?) {
        val line = "{\"task_id\":\"$taskId\",\"state\":\"$state\",\"elapsed_ms\":${SystemClock.elapsedRealtime() - startedElapsed},\"wall_ms\":${System.currentTimeMillis()},\"error\":${json(error)}}\n"
        Log.i(TAG, line.trim())
        runCatching { File(filesDir, TRACE_NAME).appendText(line) }
    }

    private fun writeResult(state: String, error: String?) {
        val body = "{\"task_id\":\"$taskId\",\"action\":\"${intent?.action ?: Intent.ACTION_MAIN}\",\"state\":\"$state\",\"elapsed_ms\":${SystemClock.elapsedRealtime() - startedElapsed},\"error\":${json(error)}}\n"
        runCatching { File(filesDir, RESULT_NAME).writeText(body) }
        runCatching {
            val out = File("/sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/$RESULT_NAME")
            out.parentFile?.mkdirs()
            out.writeText(body)
        }
    }

    private fun json(value: String?): String = if (value == null) "null" else '"' +
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + '"'
}
