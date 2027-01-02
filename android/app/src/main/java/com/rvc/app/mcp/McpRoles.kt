/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.VoiceMakeover
import com.rvc.app.mcp.McpSchema.given
import com.rvc.app.mcp.McpSchema.plain
import com.rvc.app.mcp.McpSchema.table
import com.rvc.app.mcp.McpSchema.text
import com.rvc.app.mcp.McpSchema.word
import com.rvc.app.pthimport.PackedPicture
import java.util.Base64

/** T-237：改音色的名字和头像。故意没有删除：音色是用户一个个找来的。 */
internal object McpRoles {
    const val MOST_NAME = 40

    /** 走上传地址的图片最多这么大。 */
    const val MOST_PICTURE = 5 * 1024 * 1024
    private const val MOST_INLINE = 3 * 1024 * 1024
    private const val INLINE_CHARS = 4 * 1024 * 1024
    private const val ROLE_CHARS = 200
    private val actions = listOf("rename", "set_avatar", "clear_avatar")

    /** 收拾好的名字。空的、太长的、带斜杠或看不见的字的都不收，说清楚是哪一样。 */
    fun name(said: String): String {
        val name = said.trim()
        val why = when {
            name.isEmpty() -> "名字不能是空的"
            name.codePointCount(0, name.length) > MOST_NAME -> "名字最多 $MOST_NAME 个字"
            name.any { it == '/' || it == '\\' } -> "名字里不能有斜杠"
            name.codePoints().anyMatch(::unseen) -> "名字里有换行或者看不见的字"
            else -> return name
        }
        throw McpNo(McpNo.ARGUMENT, why)
    }

    /** 控制字符、换行、把字倒过来排的记号、落单的半个字。表情里连着用的那个连接符放过。 */
    private fun unseen(point: Int): Boolean = when (Character.getType(point).toByte()) {
        Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE, Character.PRIVATE_USE -> true
        Character.FORMAT -> point != JOINER
        else -> false
    }

    /** 换头像的两条路最后都走这里。返回换好以后的样子。 */
    fun dress(desk: McpDesk, role: PhoneRole, picture: ByteArray): Map<String, Any?> {
        if (!PackedPicture.genuine(picture)) throw McpNo(McpNo.ARGUMENT, "这不是图片，只收 PNG、JPEG、WebP")
        desk.aside { it.dress(role.voice.id, picture) }?.let { throw McpNo(McpNo.CANNOT, it) }
        return face(role.voice.id, role.voice.name) + ("customAvatar" to true)
    }

    fun role(call: McpCall, id: String): PhoneRole = call.look { it.role(id) } ?: throw missing()
    fun missing() = McpNo(McpNo.MISSING, "没有这个音色，先用 wv_catalog 看看装了哪些")
    private fun face(id: String, name: String): Map<String, Any?> = linkedMapOf("roleId" to id, "name" to name)

    val tool = McpTool(
        "wv_role_manage", "改音色的名字和头像",
        "rename 改显示的名字，调音、配方、快照都不受影响；set_avatar 换头像，手机上居中裁成方的，马上就看得到；clear_avatar 去掉头像。" +
            "图片只收 PNG、JPEG、WebP，imageBase64 最多 3 MB，更大的用 POST ${McpFiles.AVATARS}?roleId=编号，正文就是图片，最多 5 MB，带同一个配对码。不能删音色，要删请用户自己来",
        setOf(McpScope.ROLES), reads = false, destroys = true,
        output = given(
            "roleId" to plain("string", "哪个音色"), "name" to plain("string", "现在的名字"), "was" to plain("string", "改名之前叫什么，rename 才有"),
            "customAvatar" to plain("boolean", "现在有没有放上去的头像，动头像时才有"), need = listOf("roleId", "name"),
        ),
        input = {
            table(
                "action" to word(actions, "做什么"), "roleId" to text(ROLE_CHARS, "wv_catalog 里的编号"),
                "newName" to text(MOST_NAME, "新名字，1 到 $MOST_NAME 个字，rename 用"), "imageBase64" to text(INLINE_CHARS, "整张图片的 Base64，set_avatar 用"),
                need = listOf("action", "roleId"),
            )
        },
    ) { call ->
        val args = call.args.only("action", "roleId", "newName", "imageBase64")
        val action = args.word("action", actions) ?: throw args.bad("要写 action")
        val id = args.text("roleId", ROLE_CHARS) ?: throw args.bad("要写 roleId")
        val said = args.text("newName", ROLE_CHARS)
        val image = args.text("imageBase64", INLINE_CHARS)
        if (said != null && action != "rename") throw args.bad("newName 只和 rename 一起用")
        if (image != null && action != "set_avatar") throw args.bad("imageBase64 只和 set_avatar 一起用")
        call.need(McpScope.ROLES)
        when (action) {
            "rename" -> {
                val next = name(said ?: throw args.bad("要写 newName"))
                val role = role(call, id)
                call.still()
                call.desk.aside { it.rename(id, next) }?.let { throw McpNo(McpNo.CANNOT, it) }
                McpDone(face(id, role(call, id).voice.name) + ("was" to role.voice.name), "把「${role.voice.name}」改名为「$next」")
            }
            "set_avatar" -> {
                val picture = try {
                    Base64.getDecoder().decode(image ?: throw args.bad("要写 imageBase64"))
                } catch (_: IllegalArgumentException) {
                    throw args.bad("imageBase64 不是标准的 Base64")
                }
                if (picture.size > MOST_INLINE) throw args.bad("图片太大，最多 3 MB；更大的用 ${McpFiles.AVATARS} 传")
                val role = role(call, id)
                call.still()
                McpDone(dress(call.desk, role, picture), "给「${role.voice.name}」换了头像")
            }
            else -> {
                val role = role(call, id)
                call.still()
                val gone = call.desk.aside { it.undress(id) } ?: throw McpNo(McpNo.CANNOT, VoiceMakeover.ELSEWHERE)
                McpDone(face(id, role.voice.name) + ("customAvatar" to false), if (gone) "去掉了「${role.voice.name}」的头像" else "「${role.voice.name}」本来就没有放头像")
            }
        }
    }

    private const val JOINER = 0x200D
}
