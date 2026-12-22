package com.rvc.app

/**
 * 离线音频文件变声的入口可见性开关（纯 JVM，不 import android.*）。
 *
 * v0.9.6 PR 2：[OfflineAudioConverter.convert] 已迁移到原生 ORT 引擎（独立引擎实例 + 独立机架句柄，
 * 流式解码、整段对齐、导出 48k WAV），能真实产出文件，入口重新开放。
 * 若将来转换器再次退化为抛错桩，`OfflineConvertHiddenGuardTest` 会要求把它改回 false（零假功能）。
 */
object OfflineConvertFeature {
    /** 转换功能真实可用。关掉时底栏席位、总线入口卡与工坊页一起消失，不留打不开的入口。 */
    const val ENTRY_VISIBLE: Boolean = true

    /** 工坊在底栏占独立一席。改为 false 就退回四席，由总线页末尾的入口卡打开同一张工坊页。 */
    const val OWN_SEAT: Boolean = true

    /** 【T-120】总线末尾的入口卡：底栏已有工坊这一席时不重复放，只在退回四席时由它承接。 */
    fun busCardVisible(available: Boolean = ENTRY_VISIBLE, ownSeat: Boolean = OWN_SEAT): Boolean = available && !ownSeat
}
