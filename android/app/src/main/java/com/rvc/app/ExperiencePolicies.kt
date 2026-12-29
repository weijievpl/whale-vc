package com.rvc.app

/** Pure policy helpers used by the UI and JVM tests. */
internal object PthImportProgress {
    fun tierPercent(tierIndex: Int, fraction: Float): Int {
        val p = fraction.coerceIn(0f, 1f)
        return when (tierIndex) {
            0 -> (12 + p * 40).toInt().coerceIn(12, 52)
            else -> (58 + p * 34).toInt().coerceIn(58, 92)
        }
    }

    fun stagePercent(stage: String): Int = when {
        stage == "正在读取 .pth…" -> 5
        stage == "正在准备转换模板…" -> 10
        stage.startsWith("正在校验标准档") -> 55
        stage.startsWith("正在校验省电档") -> 95
        stage.startsWith("正在转换标准档") -> 12
        stage.startsWith("正在转换省电档") -> 58
        stage.startsWith("索引") || stage.startsWith("正在注册") -> 97
        stage == "导入完成" -> 100
        else -> 10
    }
}

internal enum class SmartImportKind { PTH, ZIP }

internal object SmartImportRoute {
    fun classify(displayName: String?): SmartImportKind =
        if (displayName?.trim()?.endsWith(".pth", ignoreCase = true) == true) SmartImportKind.PTH else SmartImportKind.ZIP
}

/**
 * 权限什么时候要：打开应用时一项都不要。录音的一刻要麦克风，去别的应用里用时才建议通知和后台，
 * 灵动岛要悬浮窗，装更新由系统自己问。导入音色走系统的文件选择器，不需要任何存储权限；
 * 「全部文件访问」只剩把调试文件写到手机存储这一个用处，入口在开发者选项里。
 */
internal object AppPermissions {
    private fun granted(context: android.content.Context, permission: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun microphone(context: android.content.Context): Boolean = granted(context, android.Manifest.permission.RECORD_AUDIO)

    /** Android 12 及更早不用问。 */
    fun notifications(context: android.content.Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 33 || granted(context, android.Manifest.permission.POST_NOTIFICATIONS)

    fun background(context: android.content.Context): Boolean =
        context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    fun allFiles(context: android.content.Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager()
        else granted(context, android.Manifest.permission.READ_EXTERNAL_STORAGE)

    fun openBackground(context: android.content.Context) = open(context, android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)

    fun openAllFiles(context: android.content.Context) = open(
        context,
        if (android.os.Build.VERSION.SDK_INT >= 30) android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
        else android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    )

    fun openDetails(context: android.content.Context) = open(context, android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)

    /** 有些系统删掉了单独的设置页，打不开就退到应用信息。返回真的打开了没有。 */
    private fun open(context: android.content.Context, action: String): Boolean {
        for (each in listOf(action, android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)) {
            val intent = android.content.Intent(each, android.net.Uri.parse("package:${context.packageName}"))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        return false
    }
}

internal object CustomThemeAccentPolicy {
    fun selectedAccent(photoColor: Int?, explicitAccent: Int?): Int? = explicitAccent ?: photoColor
}

internal object NativeFailurePolicy {
    fun suppressFeatureFailure(running: Boolean, rejected: Boolean): Boolean = !running || rejected
    fun shouldReportStop(silent: Boolean): Boolean = !silent
}
