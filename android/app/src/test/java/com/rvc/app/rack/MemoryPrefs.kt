/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import android.content.SharedPreferences

/** 真的存得住数的偏好，给单测用。[failWrites] = 写盘失败：内存里也不变。 */
internal class MemoryPrefs(private val data: MutableMap<String, Any?> = HashMap()) : SharedPreferences {
    var failWrites = false

    override fun getAll(): MutableMap<String, *> = HashMap(data)
    override fun getString(key: String?, defValue: String?): String? = if (key in data) data[key] as String? else defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = if (key in data) data[key] as Int else defValue
    override fun getLong(key: String?, defValue: Long): Long = if (key in data) data[key] as Long else defValue
    override fun getFloat(key: String?, defValue: Float): Float = if (key in data) data[key] as Float else defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = if (key in data) data[key] as Boolean else defValue
    override fun contains(key: String?): Boolean = key in data
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val steps = ArrayList<() -> Unit>()
        private fun later(step: () -> Unit): SharedPreferences.Editor = apply { steps += step }
        private fun put(key: String?, value: Any?) = later { data[key!!] = value }
        override fun putString(key: String?, value: String?) = put(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
        override fun putInt(key: String?, value: Int) = put(key, value)
        override fun putLong(key: String?, value: Long) = put(key, value)
        override fun putFloat(key: String?, value: Float) = put(key, value)
        override fun putBoolean(key: String?, value: Boolean) = put(key, value)
        override fun remove(key: String?) = later { data.remove(key) }
        override fun clear() = later { data.clear() }
        override fun commit(): Boolean {
            if (failWrites) return false
            steps.forEach { it() }
            steps.clear()
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
