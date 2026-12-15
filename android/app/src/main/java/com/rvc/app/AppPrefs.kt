package com.rvc.app

import android.content.Context
import android.content.SharedPreferences

/**
 * 全部 SharedPreferences 文件的**唯一登记处**（纯 JVM，可单测）。
 *
 * 文件名与各文件里的键名一律保持历史原值：老用户升级后直接读到原来的设置，**零迁移、零丢失**。
 * 新增配置文件必须先在这里登记；改名 = 丢失老用户设置，`AppPrefsTest` 会拦下。
 */
enum class PrefStore(val fileName: String, val purpose: String) {
    MAIN("rvc_prefs", "主配置：引擎档位、采集 / 注入、机架、主题、模型库、更新等"),
    CATALOG("whalevc", "目录 / 转换上限等杂项"),
    LIVE_INJECT("live", "Shizuku 注入记忆门（强制普通模式、shell 无路由 / 兼容性记忆）"),
    ISLAND("island", "灵动岛开关、触发模式与收起位置"),
    CUSTOM_THEME("custom_theme", "自定义照片背景与强调色"),
    ROOT_VOLUME_INPUT("root_volume_input", "Root 音量键盲操开关"),
    VOLUME_KEY_ARBITER("volume_key_arbiter", "Shizuku 音量键双引擎仲裁与展开键"),
}

/** 统一读写入口：所有调用点经此获取 [SharedPreferences]，不再在各处手写文件名字符串。 */
object AppPrefs {
    fun of(context: Context, store: PrefStore): SharedPreferences =
        context.getSharedPreferences(store.fileName, Context.MODE_PRIVATE)

    fun main(context: Context): SharedPreferences = of(context, PrefStore.MAIN)
}
