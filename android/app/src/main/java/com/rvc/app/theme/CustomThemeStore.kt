/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.theme


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max

/** Photo theme storage: bounded decode, JPEG-85 private file and persisted visual controls. */
class CustomThemeStore(private val context: Context) {
    companion object {
        private val _changes = MutableStateFlow(0L)
        val changes = _changes.asStateFlow()
        private val _blur = MutableStateFlow(8f)
        val blurDp = _blur.asStateFlow()
        private val _overlay = MutableStateFlow(ThemeColorPolicies.DEFAULT_OVERLAY)
        val overlayAlpha = _overlay.asStateFlow()
        private fun changed() { _changes.value++ }
        private val _photos = MutableStateFlow(0L)
        /** 照片换过几次。只换强调色时不变，不用把照片重新读一遍、磨一遍。 */
        val photoChanges = _photos.asStateFlow()
        private val _touched = MutableStateFlow<Int?>(null)
        /** 手指底下的强调色，选定以后就是选定的那个；恢复默认后为 null。只在内存里，全站的颜色跟着它变（见 AccentTide）。 */
        internal val touched = _touched.asStateFlow()
    }
    private val prefs=AppPrefs.of(context, PrefStore.CUSTOM_THEME)
    init { _blur.value=ThemeColorPolicies.clampBlur(prefs.getFloat("blur",8f)); _overlay.value=ThemeColorPolicies.clampOverlay(prefs.getFloat("overlay",ThemeColorPolicies.DEFAULT_OVERLAY)) }
    private val imageFile=File(context.filesDir,"backgrounds/bg_image")
    fun image():File?=imageFile.takeIf { it.isFile }
    fun blur():Float=ThemeColorPolicies.clampBlur(prefs.getFloat("blur",8f))
    fun overlay():Float=ThemeColorPolicies.clampOverlay(prefs.getFloat("overlay",ThemeColorPolicies.DEFAULT_OVERLAY))
    fun setBlur(value:Float){ val v=ThemeColorPolicies.clampBlur(value); prefs.edit().putFloat("blur",v).apply(); _blur.value=v }
    fun setOverlay(value:Float){ val v=ThemeColorPolicies.clampOverlay(value); prefs.edit().putFloat("overlay",v).apply(); _overlay.value=v }
    /** 只移除照片和从照片里取的颜色；用户自己选的强调色不动，要还原有单独的「默认珊瑚 / 默认陶土」。 */
    fun removePhoto(){ imageFile.delete(); prefs.edit().remove("photo_color").apply(); _photos.value++; changed() }
    /** 导入结果：成功（可能没提取到主色）或失败原因。 */
    sealed interface ImportResult {
        data class Ok(val extractedColor:Int?) : ImportResult
        data class Failed(val reason:String) : ImportResult
    }

    fun import(uri:Uri):ImportResult {
        // 审查 C01：只探测尺寸时 decodeStream 按约定返回 null，结果在 outWidth / outHeight 里；不能拿返回值判失败。
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        val probe=context.contentResolver.openInputStream(uri) ?: return ImportResult.Failed("无法读取所选文件")
        probe.use { BitmapFactory.decodeStream(it,null,opts) }
        if (opts.outWidth<=0 || opts.outHeight<=0) return ImportResult.Failed("不是可识别的图片格式")
        var sample=1; while(max(opts.outWidth,opts.outHeight)/sample>1080) sample*=2
        val bitmap=context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,BitmapFactory.Options().apply { inSampleSize=sample; inPreferredConfig=Bitmap.Config.RGB_565 }) }
            ?: return ImportResult.Failed("图片解码失败")
        return try {
            imageFile.parentFile?.mkdirs()
            FileOutputStream(imageFile).use { bitmap.compress(Bitmap.CompressFormat.JPEG,85,it) }
            val pixels=IntArray(256*256); val w=bitmap.width; val h=bitmap.height
            for(i in pixels.indices){ val x=(i%256)*w/256; val y=(i/256)*h/256; pixels[i]=bitmap.getPixel(x.coerceAtMost(w-1),y.coerceAtMost(h-1)) }
            val extracted=ThemeColorPolicies.medianCut(pixels,5).firstOrNull()
            if (extracted != null) prefs.edit().putInt("photo_color",extracted).apply()
            _photos.value++
            changed()
            ImportResult.Ok(extracted)
        } catch (e: java.io.IOException) {
            ImportResult.Failed(com.rvc.app.PlainWords.why(e))
        } finally { bitmap.recycle() }
    }
    fun accentColor():Int?=if(prefs.contains("accent")) prefs.getInt("accent",0).takeIf { (it ushr 24) != 0 } else null
    /** 还在拖：全站先变过去看看，不写盘。松手时由 [setAccent] 存下来。 */
    fun previewAccent(color:Int){ _touched.value=color }
    fun setAccent(color:Int){
        _touched.value=color.takeIf { (it ushr 24) != 0 }
        if ((color ushr 24) == 0) { prefs.edit().remove("accent").apply(); changed(); return }
        prefs.edit().remove("photo_color").putInt("accent",color).apply(); changed()
    }
    fun photoColor():Int?=if(prefs.contains("photo_color")) prefs.getInt("photo_color",0).takeIf { (it ushr 24) != 0 } else null
}
