package com.rvc.app

/**
 * 离线音频文件变声的入口可见性开关（纯 JVM，不 import android.*）。
 *
 * v0.9.6 PR 2：[OfflineAudioConverter.convert] 已迁移到原生 ORT 引擎（独立引擎实例 + 独立机架句柄，
 * 流式解码、整段对齐、导出 48k WAV），能真实产出文件，入口重新开放。
 * 若将来转换器再次退化为抛错桩，`OfflineConvertHiddenGuardTest` 会要求把它改回 false（零假功能）。
 */
object OfflineConvertFeature {
    /** 转换功能真实可用。关掉时「设置 → 常用」里的入口与工坊页一起消失，不留打不开的入口。 */
    const val ENTRY_VISIBLE: Boolean = true
}
