package com.rvc.app

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.io.File

/** Debug-only visual tour. It only drives existing skin/theme setters and the shell tab state. */
data class UiAuditStep(val skin: String, val theme: String, val tab: Int, val bottom: Boolean = false)

object UiAuditController {
    val steps = MutableSharedFlow<UiAuditStep>(extraBufferCapacity = 1)
    private val scope = CoroutineScope(Dispatchers.Main)
    private var job: Job? = null

    fun start(activity: Activity) {
        if (!BuildConfig.DEBUG) return
        job?.cancel()
        job = scope.launch {
            val tour = buildList {
                listOf("eng", "frost", "clay").forEach { skin ->
                    listOf("light", "dark").forEach { theme ->
                        (0..4).forEach { tab -> add(UiAuditStep(skin, theme, tab)) }
                        add(UiAuditStep(skin, theme, 3, bottom = true))
                        add(UiAuditStep(skin, theme, 4, bottom = true))
                    }
                }
            }
            clearAuditFiles(activity)
            // Let the shell leave DebugScreen and register its collector before the first state.
            delay(300)
            for (step in tour) {
                steps.emit(step)
                delay(650)
                captureAwait(activity, step)
            }
            exportBounds(activity)
        }
    }

    private fun clearAuditFiles(activity: Activity) {
        File(activity.filesDir, "ui_audit/tour").deleteRecursively()
        File(activity.filesDir, "ui_bounds.txt").delete()
    }

    private suspend fun captureAwait(activity: Activity, step: UiAuditStep) = suspendCancellableCoroutine<Unit> { cont ->
        val root = activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        PixelCopy.request(activity.window, bitmap, { result ->
            if (result == PixelCopy.SUCCESS) {
                val page = listOf("bus", "model", "rack", "vmic", "settings")[step.tab]
                val suffix = if (step.bottom) "_bottom" else ""
                val name = "${step.skin}_${step.theme}_${page}${suffix}.png"
                val privateOut = File(activity.filesDir, "ui_audit/tour/$name")
                privateOut.parentFile?.mkdirs()
                privateOut.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                runCatching {
                    val publicOut = File("/sdcard/RVC_UI_Audit/tour/$name")
                    publicOut.parentFile?.mkdirs(); privateOut.copyTo(publicOut, overwrite = true)
                }
            }
            if (cont.isActive) cont.resume(Unit)
        }, Handler(Looper.getMainLooper()))
    }

    private fun exportBounds(activity: Activity) {
        val src = File(activity.filesDir, "ui_bounds.txt")
        if (!src.isFile) return
        val pattern = Regex("""(\S+) l=([\d.]+) t=([\d.]+) r=([\d.]+) b=([\d.]+).*""")
        val json = src.readLines().mapNotNull { line ->
            val m = pattern.matchEntire(line) ?: return@mapNotNull null
            "  {\"tag\":\"${m.groupValues[1]}\",\"left\":${m.groupValues[2]},\"top\":${m.groupValues[3]},\"right\":${m.groupValues[4]},\"bottom\":${m.groupValues[5]}}"
        }.joinToString(prefix = "[\n", postfix = "\n]")
        val privateOut = File(activity.filesDir, "ui_audit/bounds.json")
        privateOut.parentFile?.mkdirs(); privateOut.writeText(json)
        runCatching {
            val publicOut = File("/sdcard/RVC_UI_Audit/bounds.json")
            publicOut.parentFile?.mkdirs(); privateOut.copyTo(publicOut, overwrite = true)
        }
    }
}
