package com.rvc.app

/**
 * 离线音频文件变声的入口可见性开关（纯 JVM，不 import android.*）。
 *
 * 旧 Python / Chaquopy 推理后端已移除，原生离线流式转换尚未迁移：[OfflineAudioConverter.convert]
 * 目前必然抛错、不生成任何文件。为守住「零假功能」，迁移完成前总线首页不展示入口卡、也不弹工坊弹窗。
 *
 * 原生离线转换真正能产出文件后，再把它改为 true（同 PR 内补真实转换的单测，并调整
 * `OfflineConvertHiddenGuardTest`）。工坊 UI 与 ViewModel 代码保留，便于届时一行恢复。
 */
object OfflineConvertFeature {
    const val ENTRY_VISIBLE: Boolean = false
}
