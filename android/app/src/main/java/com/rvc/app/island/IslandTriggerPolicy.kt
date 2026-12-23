package com.rvc.app.island

/** Platform-independent trigger/permission policy for service integration and JVM tests. */
object IslandTriggerPolicy {
    fun accepts(mode: IslandTriggerMode, source: IslandTriggerSource): Boolean = when (source) {
        IslandTriggerSource.TOUCH -> acceptsTouch(mode)
        IslandTriggerSource.VOLUME_KEY -> acceptsVolumeKey(mode)
    }

    fun acceptsTouch(mode: IslandTriggerMode): Boolean = mode != IslandTriggerMode.VOLUME_KEY_ONLY
    fun acceptsVolumeKey(mode: IslandTriggerMode): Boolean = mode != IslandTriggerMode.TOUCH_ONLY

    /** 「仅音量键」时收起态只留一个小点；它仍能按住拖走，只是点了不展开。 */
    fun isMicroDot(mode: IslandTriggerMode): Boolean = mode == IslandTriggerMode.VOLUME_KEY_ONLY

    /** Volume-only keeps a visible 8dp dot (draggable, tap does nothing) until a hardware key expands it. */
    fun shouldShowVisibleOverlay(enabled: Boolean, canDrawOverlays: Boolean, mode: IslandTriggerMode, expanded: Boolean = false): Boolean =
        enabled && canDrawOverlays

    fun permissionGrantAllowsEnable(requested: Boolean, canDrawOverlays: Boolean): Boolean = requested && canDrawOverlays

    /** Physical volume-key blind trigger requires Root; non-root/Shizuku always stays touch-enabled. */
    fun effectiveModeForRoute(requested: IslandTriggerMode, rootAvailable: Boolean): IslandTriggerMode =
        if (rootAvailable) requested else IslandTriggerMode.TOUCH_ONLY

    /**
     * 真正生效的触发方式。音量键的两条通道（Root、Shizuku）都走不通时先按「仅手点」用着：
     * 否则选了「仅音量键」的岛只剩一个点不开的小点，按键又没接上，人就进不去了。
     */
    fun effectiveModeForChannel(requested: IslandTriggerMode, volumeKeyEnabled: Boolean): IslandTriggerMode =
        if (volumeKeyEnabled) requested else IslandTriggerMode.TOUCH_ONLY

    /**
     * T-129 升级：旧版另有一个音量键开关，现在只剩触发模式。那个开关没开过的一律落到「仅手点」——
     * 升级绝不替用户开始监听按键；开着的照旧用存下的模式（从没选过，就是旧版默认的「混合」）。
     */
    fun migrated(storedMode: String?, legacySwitchOn: Boolean): IslandTriggerMode =
        if (legacySwitchOn) IslandTriggerMode.fromStorage(storedMode) else IslandTriggerMode.TOUCH_ONLY
}
