/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.mcp.McpSchema.flag
import com.rvc.app.mcp.McpSchema.given
import com.rvc.app.mcp.McpSchema.list
import com.rvc.app.mcp.McpSchema.orNull
import com.rvc.app.mcp.McpSchema.plain
import com.rvc.app.mcp.McpSchema.table
import com.rvc.app.mcp.McpSchema.text
import com.rvc.app.pthimport.BlendMade
import com.rvc.app.pthimport.BlendPart
import com.rvc.app.pthimport.BlendRecipe
import com.rvc.app.pthimport.BlendRefused
import com.rvc.app.pthimport.VoiceBlender

/** 调出来的音色说给 AI 听的样子。单独放着：[McpModels] 和 [McpBlend] 都要用。 */
internal object BlendFace {
    /** 调好以后 wv_op_get 里多出来的那一组。 */
    val face: Map<String, Any?> = orNull(
        given(
            "roleId" to plain("string", "新音色的编号"), "name" to plain("string", "新音色的名字，重名时后面会加个数"),
            "sources" to list(plain("object", "roleId、name、weight"), "用了哪几个，weight 加起来是 1"), "sampleRate" to plain("integer", "原模型的采样率"),
            "hasIndex" to flag("有没有索引"), "hasFastDecoder" to flag("有没有快速声码器"), "tookMs" to plain("integer", "用了多少毫秒"),
            need = listOf("roleId", "name", "sources", "sampleRate", "hasIndex", "hasFastDecoder", "tookMs"),
        ),
    )

    fun told(made: BlendMade): Map<String, Any?> = linkedMapOf(
        "roleId" to made.id, "name" to made.name, "sources" to sources(made.recipe), "sampleRate" to made.sampleRate,
        "hasIndex" to made.hasIndex, "hasFastDecoder" to made.hasFastDecoder, "tookMs" to made.tookMs,
    )

    fun sources(recipe: BlendRecipe): List<Map<String, Any?>> = recipe.parts.map { linkedMapOf("roleId" to it.roleId, "name" to it.name, "weight" to it.share) }
}

/** T-239：拿手机上装好的几个音色按比例调出一个新的。进度和取消跟导入一样，走 wv_op_get。 */
internal object McpBlend {
    private const val ROLE_CHARS = 200

    val tool = McpTool(
        "wv_voice_blend", "调出新音色",
        "拿手机上装好的 ${BlendRecipe.LEAST} 到 ${BlendRecipe.MOST} 个音色按比例融合成一个新音色，原来的不动。weight 是随便多大的正数，按比例算。" +
            "只有采样率、RVC 版本、带不带音高都一样的才调得到一起，先用 wv_catalog 看 sampleRate 和 pitched。马上返回 opId，用 wv_op_get 看进度或者取消；" +
            "调好了 blend 里有 roleId 和归一以后的比例。一次做一件，变声、试变声、导入的时候不能调；调好不会自动换过去，想听先用 wv_offline_convert 试",
        setOf(McpScope.MODELS), reads = false, again = false,
        output = given(*McpModels.stateFace, need = McpModels.stateNeeds),
        input = {
            table(
                "sources" to list(
                    table("roleId" to text(ROLE_CHARS, "wv_catalog 里的编号"), "weight" to linkedMapOf("type" to "number", "exclusiveMinimum" to 0, "description" to "占多少"), need = listOf("roleId", "weight")),
                    "用哪几个，各占多少", BlendRecipe.MOST, BlendRecipe.LEAST,
                ),
                "name" to text(VoiceBlender.MOST_NAME, "新音色的名字，1 到 ${VoiceBlender.MOST_NAME} 个字"), "includeIndex" to flag("要不要把索引也合起来，不写就是要"),
                need = listOf("sources", "name"),
            )
        },
    ) { call ->
        call.need(McpScope.MODELS)
        val args = call.args.only("sources", "name", "includeIndex")
        val asked = args.tables("sources", BlendRecipe.MOST)?.map { each ->
            each.only("roleId", "weight")
            (each.text("roleId", ROLE_CHARS) ?: throw each.bad("每个来源都要写 roleId")) to (each.amount("weight") ?: throw each.bad("每个来源都要写 weight"))
        } ?: throw args.bad("要写 sources")
        val name = McpRoles.name(args.text("name", ROLE_CHARS) ?: throw args.bad("要写 name"))
        if (name.codePointCount(0, name.length) > VoiceBlender.MOST_NAME) throw args.bad("name 最多 ${VoiceBlender.MOST_NAME} 个字")
        val includeIndex = args.flag("includeIndex") != false
        try {
            BlendRecipe.of(asked.map { (id, weight) -> BlendPart(id, id, weight) })
        } catch (no: BlendRefused) {
            throw args.bad(no.say)
        }
        for ((id, _) in asked) McpRoles.role(call, id).trouble?.let { throw McpNo(McpNo.CANNOT, it) }
        val room = call.desk.room
        room.ops.busy()?.let { throw it }
        call.desk.aside { it.busy() }?.let { throw it.refuse() }
        call.still()
        val op = room.ops.start(name, OpKind.BLEND) { op ->
            // 排队的工夫里用户可能已经用上声音、按了停、收回了权限：都不调。
            if (op.cancel.get()) throw McpStudio.stopped()
            call.still()
            call.desk.aside { phone ->
                phone.busy()?.let { throw it.refuse() }
                phone.blend(PhoneBlend(asked, name, includeIndex), op.cancel, op::step)
            }
        }
        McpDone(McpModels.told(op.await(minOf(McpModels.QUICK_MS, room.patienceMs))), "开始调「$name」")
    }
}
