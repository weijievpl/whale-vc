/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.vinyl

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils

/** Read-only metadata/control bridge for Android's official active MediaSessions. */
class VinylMediaBridge(private val context:Context) {
    data class SystemTrack(val packageName:String,val title:String,val artist:String,val album:String,val albumArtBytes:ByteArray?) {
        override fun equals(other:Any?):Boolean = other is SystemTrack && packageName==other.packageName && title==other.title && artist==other.artist && album==other.album && (albumArtBytes?.contentEquals(other.albumArtBytes?:ByteArray(0))?: (other.albumArtBytes==null))
        override fun hashCode():Int {var result=packageName.hashCode();result=31*result+title.hashCode();result=31*result+artist.hashCode();result=31*result+album.hashCode();result=31*result+(albumArtBytes?.contentHashCode()?:0);return result}
    }
    /** 正在播放的应用此刻的状态。不含封面：页面可见时会反复查，封面只在换歌时取一次（[currentTrack]）。 */
    data class NowPlaying(val packageName:String,val title:String,val artist:String,val playing:Boolean) {
        fun sameTrack(other:NowPlaying?):Boolean = other!=null && packageName==other.packageName && title==other.title && artist==other.artist
    }
    fun nowPlaying():NowPlaying? {
        val controller=active()?:return null
        val meta=controller.metadata?:return null
        return NowPlaying(
            controller.packageName,
            meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            controller.playbackState?.state==android.media.session.PlaybackState.STATE_PLAYING,
        )
    }
    fun notificationAccessGranted():Boolean {
        val enabled=Settings.Secure.getString(context.contentResolver,"enabled_notification_listeners").orEmpty()
        return enabled.split(':').any { ComponentName.unflattenFromString(it)?.packageName==context.packageName && it.contains(VinylNotificationListener::class.java.name) }
    }
    fun currentTrack():SystemTrack? {
        if(!notificationAccessGranted())return null
        return try {
            val manager=context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val controller=manager.getActiveSessions(ComponentName(context,VinylNotificationListener::class.java)).firstOrNull()?:return null
            val meta=controller.metadata?:return null
            val art=if(Build.VERSION.SDK_INT>=29)meta.getBitmap(MediaMetadata.METADATA_KEY_ART)?:meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) else meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            val bytes=art?.let { bmp->
                val max=256;val scale=minOf(1f,max.toFloat()/maxOf(bmp.width,bmp.height));val w=(bmp.width*scale).toInt().coerceAtLeast(1);val h=(bmp.height*scale).toInt().coerceAtLeast(1)
                val small=android.graphics.Bitmap.createScaledBitmap(bmp,w,h,true)
                java.io.ByteArrayOutputStream().use { out->small.compress(android.graphics.Bitmap.CompressFormat.JPEG,80,out);if(small!==bmp)small.recycle();out.toByteArray() }
            }
            SystemTrack(controller.packageName,meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),meta.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),bytes)
        } catch(_:SecurityException){null}catch(_:IllegalStateException){null}
    }
    fun playPause(){active()?.let{c->if(c.playbackState?.state==android.media.session.PlaybackState.STATE_PLAYING)c.transportControls.pause()else c.transportControls.play()}}
    fun next(){active()?.transportControls?.skipToNext()}
    fun previous(){active()?.transportControls?.skipToPrevious()}
    private fun active():MediaController? {
        if(!notificationAccessGranted())return null
        return runCatching { (context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).getActiveSessions(ComponentName(context,VinylNotificationListener::class.java)).firstOrNull() }.getOrNull()
    }
}
