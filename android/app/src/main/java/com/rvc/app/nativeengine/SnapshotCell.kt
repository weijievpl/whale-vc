/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 不可变快照单元（纯 JVM）：读者只做一次 volatile 读、不拿锁；两个写者（UI 滑块、热切换落地）
 * 用一把极短的锁串行化，使「仅当请求之后没人改过才替换」这一判断与写入原子完成。
 *
 * 用途：热切换时新角色的实时参数与新生成器在同一个切换点生效；若用户在后台加载期间又拖了滑块，
 * 以用户的值为准，不被加载完成时的旧请求覆盖。
 */
internal class SnapshotCell<T : Any>(initial: T) {
    @Volatile
    var value: T = initial
        private set

    private val writeLock = Any()

    fun set(next: T) {
        synchronized(writeLock) { value = next }
    }

    /** 只有当前快照仍是 [expected] 这同一个对象时才换成 [next]；返回是否替换。 */
    fun replaceIfSame(expected: T, next: T): Boolean = synchronized(writeLock) {
        if (value !== expected) false else {
            value = next
            true
        }
    }
}
