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

    /** Allows volume-key trigger modes whenever Root or Shizuku volume-key blind control is enabled. */
    fun effectiveModeForChannel(requested: IslandTriggerMode, volumeKeyEnabled: Boolean): IslandTriggerMode =
        if (volumeKeyEnabled) requested else IslandTriggerMode.TOUCH_ONLY
}
