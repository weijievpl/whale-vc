/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

/** 参数表的写法（JSON Schema 2020-12）。范围写在表上，AI 不用猜；真正收不收由 [McpArgs] 再查一遍。 */
internal object McpSchema {
    fun table(vararg fields: Pair<String, Map<String, Any?>>, need: List<String> = emptyList(), about: String? = null): Map<String, Any?> = linkedMapOf<String, Any?>("type" to "object").apply {
        about?.let { put("description", it) }
        put("properties", linkedMapOf(*fields))
        if (need.isNotEmpty()) put("required", need)
        put("additionalProperties", false)
    }

    /** 回答里的一组东西：列出有什么，以后多给几样也不算错。 */
    fun given(vararg fields: Pair<String, Map<String, Any?>>, need: List<String> = emptyList()): Map<String, Any?> =
        linkedMapOf<String, Any?>("type" to "object", "properties" to linkedMapOf(*fields)).apply { if (need.isNotEmpty()) put("required", need) }

    fun number(range: ClosedFloatingPointRange<Float>, about: String): Map<String, Any?> =
        linkedMapOf("type" to "number", "minimum" to range.start, "maximum" to range.endInclusive, "description" to about)

    fun whole(range: IntRange, about: String): Map<String, Any?> =
        linkedMapOf("type" to "integer", "minimum" to range.first, "maximum" to range.last, "description" to about)

    fun flag(about: String): Map<String, Any?> = linkedMapOf("type" to "boolean", "description" to about)
    fun word(allowed: Collection<String>, about: String): Map<String, Any?> = linkedMapOf("type" to "string", "enum" to allowed.toList(), "description" to about)
    fun text(most: Int, about: String): Map<String, Any?> = linkedMapOf("type" to "string", "maxLength" to most, "description" to about)
    fun list(of: Map<String, Any?>, about: String, most: Int? = null, least: Int? = null): Map<String, Any?> =
        linkedMapOf<String, Any?>("type" to "array", "items" to of, "description" to about).apply {
            least?.let { put("minItems", it) }
            most?.let { put("maxItems", it) }
        }

    /** 有时候没有的东西。 */
    fun maybe(type: String, about: String): Map<String, Any?> = linkedMapOf("type" to listOf(type, "null"), "description" to about)

    /** 同一样东西，也可以是空的。 */
    fun orNull(of: Map<String, Any?>): Map<String, Any?> = LinkedHashMap(of).apply { this["type"] = listOf(of["type"], "null") }
    fun plain(type: String, about: String): Map<String, Any?> = linkedMapOf("type" to type, "description" to about)
}
