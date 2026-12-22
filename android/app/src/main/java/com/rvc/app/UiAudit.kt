package com.rvc.app

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
internal data class UiAuditStep(val skin: String, val theme: String, val tab: GlassTab, val bottom: Boolean = false) {
    /** 截图名只由皮肤、深浅与页面名组成，与底栏次序无关，前后两版可以直接逐张对比。 */
    val fileName: String get() = "${skin}_${theme}_${tab.auditKey}${if (bottom) "_bottom" else ""}.png"
}

/** 巡检路线：六套外观 × 底栏里真实存在的每一页，再把长页面滚到底各拍一张，核对最后一项有没有被底栏挡住。 */
internal fun uiAuditTour(tabs: List<GlassTab> = GlassTab.visible): List<UiAuditStep> =
    listOf("eng", "frost", "clay").flatMap { skin ->
        listOf("light", "dark").flatMap { theme ->
            tabs.map { UiAuditStep(skin, theme, it) } +
                tabs.filter { it != GlassTab.MODEL }.map { UiAuditStep(skin, theme, it, bottom = true) }
        }
    }

/** 整页滚动状态。只有调试版跑巡检时才听步骤：标了 bottom 的滚到底，其余回到顶；正式版就是普通的滚动状态。 */
@Composable
internal fun rememberPageScroll(tab: GlassTab): ScrollState {
    val scroll = rememberScrollState()
    if (BuildConfig.DEBUG) {
        LaunchedEffect(scroll, tab) {
            UiAuditController.steps.collect { step ->
                if (step.tab == tab) scroll.scrollTo(if (step.bottom) scroll.maxValue else 0)
            }
        }
    }
    return scroll
}

internal object UiAuditController {
    val steps = MutableSharedFlow<UiAuditStep>(extraBufferCapacity = 1)
    private val scope = CoroutineScope(Dispatchers.Main)
    private var job: Job? = null

    fun isActive(): Boolean = job?.isActive == true

    fun start(activity: Activity) {
        if (!BuildConfig.DEBUG) return
        job?.cancel()
        job = scope.launch {
            clearAuditFiles(activity)
            // Let the shell leave DebugScreen and register its collector before the first state.
            delay(300)
            for (step in uiAuditTour()) {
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
                val name = step.fileName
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
