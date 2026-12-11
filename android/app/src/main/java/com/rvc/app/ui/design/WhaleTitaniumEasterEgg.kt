package com.rvc.app.ui.design

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/** Optional, unmounted titanium easter egg primitive for the Sunday assembly pass. */
object WhaleTitaniumEasterEggPolicy {
    const val MAX_TILT_DEGREES = 12f
    const val LONG_PRESS_MS = 1500L

    fun clampTilt(angle: Float): Float = angle.coerceIn(-MAX_TILT_DEGREES, MAX_TILT_DEGREES)
    fun supportsRuntimeShader(androidApi: Int): Boolean = androidApi >= 33
}

/**
 * Rendering-only part of the easter egg. Long-press hit testing and shader wiring stay
 * deliberately unmounted and can be composed later without touching business screens.
 */
fun Modifier.whaleTitaniumTilt(xDegrees: Float, yDegrees: Float): Modifier = graphicsLayer {
    rotationX = WhaleTitaniumEasterEggPolicy.clampTilt(xDegrees)
    rotationY = WhaleTitaniumEasterEggPolicy.clampTilt(yDegrees)
    cameraDistance = 24f * density
}
