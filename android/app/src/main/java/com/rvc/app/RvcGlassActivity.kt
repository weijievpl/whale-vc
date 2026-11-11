package com.rvc.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import org.json.JSONObject

/**
 * 【v0.4.19a / UI 移植】液态玻璃新 UI（HTML 原型）宿主。
 *
 * 设计决定（为什么用 WebView 而不是 Compose 重写）：
 *   · 原型里大量 CSS-only 特效（backdrop-filter 折射、conic-gradient 高光、
 *     SVG feTurbulence 液态滤镜、双缓冲 canvas 波形）在 Compose 里要么
 *     无法实现要么需要自定义 DrawScope 数百行，还原度低成本高。
 *   · WebView 渲染这些效果是零成本 —— 原型本来就是给这套运行时写的。
 *   · 真实数据接入走 rvc_status.json 同一份数据源（RvcViewModel 每秒刷新），
 *     不新造状态管道，不影响现有 Compose UI（两套 UI 并存，入口在设置页）。
 *
 * 约束（与 P1 线一致）：
 *   · 本 Activity 只读状态 + 调用 ViewModel 已有的启停方法，不触碰引擎内部。
 *   · 不抢前台（不由本类发起 startForeground）。
 */
class RvcGlassActivity : ComponentActivity() {

    private val vm: RvcViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[RvcViewModel::class.java]
    }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "RvcBridge")
        web.loadUrl("file:///android_asset/ui/index.html")
    }

    override fun onBackPressed() {
        // 页面内只有单层，直接交回系统
        super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    /** 暴露给 JS 的最小控制面 —— 只包装 RvcViewModel 已有入口。 */
    inner class Bridge {

        @JavascriptInterface
        fun getState(): String {
            val notice = runCatching { vm.notice.value }.getOrNull()
            val engine = runCatching { AppAudioPreview.isRunning() }.getOrDefault(false)
            val inject = runCatching { VirtualMicEngine.isRunning() }.getOrDefault(false)
            val stats = runCatching { vm.engineStats.value }.getOrNull()
            return JSONObject().apply {
                put("engineRunning", engine)
                put("injectRunning", inject)
                put("engineRate", stats ?: "")
                put("notice", notice ?: "")
            }.toString()
        }

        @JavascriptInterface
        fun start() {
            runCatching { vm.startBridge() }
        }

        @JavascriptInterface
        fun stop() {
            runCatching { vm.stopBridge() }
        }

        @JavascriptInterface
        fun setInject(on: Boolean) {
            runCatching { if (on) vm.startInjectBridge() else vm.stopInjectBridge() }
        }

        @JavascriptInterface
        fun toast(msg: String) {
            runCatching {
                android.widget.Toast.makeText(this@RvcGlassActivity, msg,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
