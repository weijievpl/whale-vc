/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.PostRack
import com.rvc.app.rack.PostRackUnfit
import com.rvc.app.rack.RackPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32

/**
 * T-219：一份能分享的调音，只有这七样，全是整数。没有音色名、模型、路径、声纹、录音，也没有麦克风那一头的设置。
 */
internal data class Recipe(
    /** 半音。 */
    val pitch: Int,
    /** 共振峰最终的量，一格 0.01 半音。 */
    val formant: Int,
    /** 音色度、辅音保护、响度跟随，一格 0.01。 */
    val index: Int,
    val protect: Int,
    val rms: Int,
    /** 语调活力 0–100。 */
    val vitality: Int,
    val rack: PostRack,
) {
    fun fits(): Boolean = pitch in -PITCH..PITCH && formant in -FORMANT..FORMANT && index in 0..100 && protect in 0..50 &&
        rms in 0..100 && vitality in 0..VitalityCurve.FULL && rack.fits()

    companion object {
        val PITCH = VoiceParamDefaults.PITCH_LIMIT.toInt()
        const val FORMANT = 200

        /**
         * 照现在这一套写一份。[heardFormant] 是真正听到的共振峰（算上自动补偿）。
         * 有一项写不下就抛 [PostRackUnfit]，绝不悄悄收回来。
         */
        fun of(now: Tuning, heardFormant: Float): Recipe {
            fun hundredths(v: Float, name: String) = PostRack.steps(v, 100f) ?: throw PostRackUnfit("${name}不是一个数，先调一下再分享")
            if (now.pro != VoicePro.NONE) throw PostRackUnfit("AI 给这个音色加了${now.pro.say()}，配方里写不下，先在「免夹嗓」下面去掉")
            val made = Recipe(
                now.pitch ?: 0, hundredths(heardFormant, "共振峰"), hundredths(now.index, "音色度"), hundredths(now.protect, "辅音保护"),
                hundredths(now.rms, "响度跟随"), now.vitality ?: 0, PostRack.of(now.rack),
            )
            if (made.formant !in -FORMANT..FORMANT) throw PostRackUnfit("共振峰加上自动补偿超过了 ±2 半音，配方里写不下")
            if (!made.fits()) throw PostRackUnfit("有一项超出了配方能写的范围")
            return made
        }
    }
}

/**
 * T-219：配方码 `WV1.`（Astra T-208 §5.2）。`WV1.` 加无填充的 Base64url，里面是定长字节和 CRC32。
 *
 * 出厂的六套机架（加三档空气感）只写编号，一共 24 个字符；自己调的写全部参数，75 个字符。
 * CRC 只查得出抄错、漏字，证明不了是谁写的，所以解出来的每个数照样要在范围里；同一套设置只有一种写法，别的写法不认。
 */
internal object RecipeCode {
    const val PREFIX = "WV1."

    /** 粘贴进来的字最多看这么长。 */
    const val MOST_CHARS = 128

    enum class Bad(val say: String) {
        EMPTY("还没有内容，先复制一段配方码"),
        OTHER("这不是鲸变的配方码：应该以 WV1. 开头，中间没有空格"),
        NEWER("这份配方是更新的版本写的，升级鲸变以后再试"),
        BROKEN("配方码不完整，或者被改过，请重新复制一遍"),
        UNSAFE("配方里有超出范围的设置，没有使用"),
    }

    sealed interface Read {
        data class Good(val recipe: Recipe) : Read
        data class No(val why: Bad) : Read
    }

    fun write(recipe: Recipe): String {
        require(recipe.fits()) { "配方超出范围" }
        val dish = codeOf[recipe.rack]
        val body = ByteBuffer.allocate(if (dish != null) SHORT else LONG).order(ByteOrder.LITTLE_ENDIAN)
        body.put((if (dish != null) 0 else 1).toByte())
        body.put(recipe.pitch.toByte()).putShort(recipe.formant.toShort())
        body.put(recipe.index.toByte()).put(recipe.protect.toByte()).put(recipe.rms.toByte()).put(recipe.vitality.toByte())
        body.put(DICTIONARY)
        if (dish != null) body.put(dish.rack.toByte()).put(dish.air.toByte())
        else {
            body.put(OWN.toByte()).put(0.toByte())
            spell(body, recipe.rack)
        }
        val sealed = ByteBuffer.allocate(body.capacity() + 4).order(ByteOrder.LITTLE_ENDIAN).put(body.array()).putInt(check(body.array()))
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(sealed.array())
    }

    /** 不认识的、抄错的、超范围的，都只返回原因，什么也不改。 */
    fun read(text: String): Read {
        if (text.length > MOST_CHARS) return Read.No(Bad.OTHER)
        val code = text.trim { it in ASCII_BLANKS }
        if (code.isEmpty()) return Read.No(Bad.EMPTY)
        if (!code.startsWith(PREFIX)) return Read.No(if (LATER.containsMatchIn(code)) Bad.NEWER else Bad.OTHER)
        val packed = code.substring(PREFIX.length)
        if (!packed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return Read.No(Bad.BROKEN)
        val bytes = runCatching { Base64.getUrlDecoder().decode(packed) }.getOrNull() ?: return Read.No(Bad.BROKEN)
        if (bytes.size != SHORT + 4 && bytes.size != LONG + 4) return Read.No(Bad.BROKEN)
        val body = bytes.copyOf(bytes.size - 4)
        if (ByteBuffer.wrap(bytes, body.size, 4).order(ByteOrder.LITTLE_ENDIAN).int != check(body)) return Read.No(Bad.BROKEN)
        if (body[0].toInt() !in 0..1 || body[8] != DICTIONARY) return Read.No(Bad.NEWER)
        val recipe = parse(body)?.takeIf { it.fits() } ?: return Read.No(Bad.UNSAFE)
        // 尾巴上多出来的比特、关着的项里藏的数、绕开编号写全参数：写回去都对不上。
        return if (write(recipe) == code) Read.Good(recipe) else Read.No(Bad.UNSAFE)
    }

    private fun parse(body: ByteArray): Recipe? {
        val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val own = b.get().toInt() == 1
        if (own != (body.size == LONG)) return null
        val pitch = b.get().toInt()
        val formant = b.short.toInt()
        val index = b.u8()
        val protect = b.u8()
        val rms = b.u8()
        val vitality = b.u8()
        b.get()
        val rack = b.u8()
        val air = b.u8()
        val post = if (own) (if (rack == OWN && air == 0) unspell(b) else null) else rackOf[Dish(rack, air)]
        return post?.let { Recipe(pitch, formant, index, protect, rms, vitality, it) }
    }

    /** 自己调的那一台：38 个字节，关着的段全是 0。 */
    private fun spell(b: ByteBuffer, r: PostRack) {
        val flags = listOf(r.highpass > 0, r.eq != null, r.soften != null, r.squeeze != null, r.room > 0)
        b.put(flags.foldIndexed(0) { i, sum, on -> if (on) sum or (1 shl i) else sum }.toByte())
        b.put(r.highpass.toByte())
        repeat(EchidnaRack.EQ_HZ.size) { i ->
            val band = r.eq?.get(i)
            b.putShort((band?.hz ?: 0).toShort()).put((band?.gain ?: 0).toByte()).putShort((band?.q ?: 0).toShort())
        }
        b.putShort((r.soften?.hz ?: 0).toShort()).put((r.soften?.at ?: 0).toByte()).put((r.soften?.most ?: 0).toByte())
        val s = r.squeeze
        b.put((s?.at ?: 0).toByte()).put((s?.ratio ?: 0).toByte()).put((s?.attack ?: 0).toByte())
        b.putShort((s?.release ?: 0).toShort()).put((s?.lift ?: 0).toByte())
        b.put(r.room.toByte())
    }

    private fun unspell(b: ByteBuffer): PostRack {
        val flags = b.u8()
        fun on(bit: Int) = flags shr bit and 1 == 1
        val highpass = b.u8()
        val bands = List(EchidnaRack.EQ_HZ.size) { PostRack.EqBand(b.u16(), b.get().toInt(), b.u16()) }
        val soften = PostRack.Soften(b.u16(), b.get().toInt(), b.u8())
        val squeeze = PostRack.Squeeze(b.get().toInt(), b.u8(), b.u8(), b.u16(), b.u8())
        val room = b.u8()
        return PostRack(if (on(0)) highpass else 0, bands.takeIf { on(1) }, soften.takeIf { on(2) }, squeeze.takeIf { on(3) }, if (on(4)) room else 0)
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF

    private fun check(body: ByteArray): Int = CRC32().apply {
        update(PREFIX.toByteArray(Charsets.US_ASCII))
        update(body)
    }.value.toInt()

    /** 机架编号加空气感编号。 */
    private data class Dish(val rack: Int, val air: Int)

    private const val SHORT = 11
    private const val LONG = 49
    private const val OWN = 255

    /** 第 1 版字典：六套预设、三档空气感各是哪些数。以后调预设，要把旧的数留在这里给第 1 版用（单测钉着）。 */
    private const val DICTIONARY: Byte = 1
    private val RACKS = listOf(RackPreset.CLEAR, RackPreset.NEAR, RackPreset.RADIO, RackPreset.GAME, RackPreset.LIVE, RackPreset.HALL)
    private val AIRS = listOf(AirTouch.DRY, AirTouch.SOFT, AirTouch.OPEN)

    private val rackOf: Map<Dish, PostRack> = buildMap {
        put(Dish(0, 0), PostRack.BYPASS)
        for ((i, preset) in RACKS.withIndex()) {
            val plain = preset.on(EchidnaRack.Params())
            put(Dish(i + 1, 0), PostRack.of(plain))
            for ((k, air) in AIRS.withIndex()) put(Dish(i + 1, k + 1), PostRack.of(air.on(plain)))
        }
    }

    /** 听起来一样的几个编号只用最小的那个。 */
    private val codeOf: Map<PostRack, Dish> = HashMap<PostRack, Dish>().apply { for ((dish, rack) in rackOf) putIfAbsent(rack, dish) }

    private val LATER = Regex("^WV\\d+\\.")
    private const val ASCII_BLANKS = " \t\n\r\u000B\u000C"
}
