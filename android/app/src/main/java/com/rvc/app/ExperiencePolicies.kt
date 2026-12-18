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

internal object PermissionGate {
    fun snapshot(context: android.content.Context): PermissionSnapshot {
        val sdk = android.os.Build.VERSION.SDK_INT
        val microphone = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val allFiles = if (sdk >= 33) {
            android.os.Environment.isExternalStorageManager()
        } else {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val background = power?.isIgnoringBatteryOptimizations(context.packageName) == true
        val notifications = sdk < 33 || androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val overlay = android.provider.Settings.canDrawOverlays(context)
        return PermissionSnapshot.of(microphone, allFiles, background, notifications, sdk, overlay)
    }

    fun canInstallPackages(context: android.content.Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()
}

internal object PermissionSettingsPolicy {
    fun requiresResume(permission: RequiredPermission, sdkInt: Int): Boolean =
        permission == RequiredPermission.BACKGROUND_UNRESTRICTED ||
            (permission == RequiredPermission.ALL_FILES && sdkInt >= 33) ||
            permission == RequiredPermission.OVERLAY
}

internal object CustomThemeAccentPolicy {
    fun selectedAccent(photoColor: Int?, explicitAccent: Int?): Int? = explicitAccent ?: photoColor
}

internal enum class RequiredPermission { MICROPHONE, ALL_FILES, BACKGROUND_UNRESTRICTED, NOTIFICATIONS, OVERLAY }

internal data class PermissionSnapshot(
    val microphone: Boolean,
    val allFiles: Boolean,
    val backgroundUnrestricted: Boolean,
    val notifications: Boolean,
    /** 悬浮窗只服务灵动岛：可选，不参与进入主页的必选判断（审查 F01）。 */
    val overlay: Boolean = true,
) {
    fun missing(): List<RequiredPermission> = buildList {
        if (!microphone) add(RequiredPermission.MICROPHONE)
        if (!allFiles) add(RequiredPermission.ALL_FILES)
        if (!backgroundUnrestricted) add(RequiredPermission.BACKGROUND_UNRESTRICTED)
        if (!notifications) add(RequiredPermission.NOTIFICATIONS)
    }
    fun allRequiredGranted(): Boolean = missing().isEmpty()
    fun nextMissing(): RequiredPermission? = missing().firstOrNull()
    fun missingCount(): Int = missing().size

    companion object {
        fun of(microphone: Boolean, allFiles: Boolean, backgroundUnrestricted: Boolean, notifications: Boolean, sdkInt: Int, overlay: Boolean = true): PermissionSnapshot =
            PermissionSnapshot(microphone, allFiles, backgroundUnrestricted, notifications || sdkInt < 33, overlay)
    }
}

internal object NativeFailurePolicy {
    fun suppressFeatureFailure(running: Boolean, rejected: Boolean): Boolean = !running || rejected
    fun shouldReportStop(silent: Boolean): Boolean = !silent
}
