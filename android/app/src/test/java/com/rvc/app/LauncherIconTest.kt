/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** 桌面图标：把矢量真的走一遍，量它有没有越出安全圆、底有没有铺满、蓝白够不够分明。 */
class LauncherIconTest {
    private class Shape(val color: String, val outlines: List<List<Pair<Double, Double>>>)

    private fun xml(path: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$path")).documentElement

    private fun Element.all(tag: String): List<Element> = getElementsByTagName(tag).let { found -> (0 until found.length).map { found.item(it) as Element } }

    private fun shapes(name: String): List<Shape> {
        val root = xml("drawable/$name.xml")
        assertEquals("$name 是矢量", "vector", root.tagName)
        for (side in listOf("Width", "Height")) {
            assertEquals("108", root.getAttribute("android:viewport$side"))
            assertEquals("108dp", root.getAttribute("android:${side.lowercase()}"))
        }
        assertEquals("只有实心的形状，没有渐变、裁切和分组", root.all("*").size, root.all("path").size)
        return root.all("path").map { Shape(it.getAttribute("android:fillColor"), walk(it.getAttribute("android:pathData"))) }
    }

    /** 沿着路径走，曲线和圆弧切成小段。认得图标用到的 M L H V C Q A Z。 */
    private fun walk(data: String): List<List<Pair<Double, Double>>> {
        val parts = Regex("[A-Z]|-?[0-9.]+").findAll(data).map { it.value }.toList()
        val done = ArrayList<List<Pair<Double, Double>>>()
        var line = ArrayList<Pair<Double, Double>>()
        var at = 0
        var command = ' '
        fun next() = parts[at++].toDouble()
        fun spot() = next() to next()
        while (at < parts.size) {
            if (parts[at][0].isLetter()) command = parts[at++][0]
            when (command) {
                'M', 'L' -> line.add(spot())
                'H' -> line.add(next() to line.last().second)
                'V' -> line.add(line.last().first to next())
                'C', 'Q' -> {
                    val pins = listOf(line.last()) + List(if (command == 'C') 3 else 2) { spot() }
                    val rank = pins.size - 1
                    for (step in 1..60) {
                        val t = step / 60.0
                        val share = pins.indices.map { k -> (if (k == 0 || k == rank) 1 else rank) * (1 - t).pow(rank - k) * t.pow(k) }
                        line.add(pins.indices.sumOf { share[it] * pins[it].first } to pins.indices.sumOf { share[it] * pins[it].second })
                    }
                }
                'A' -> {
                    val radius = next()
                    assertEquals("只用正圆弧", radius, next(), 0.0)
                    next(); next()
                    val sweep = if (next() == 1.0) 1 else -1
                    val from = line.last()
                    val to = spot()
                    val mid = (from.first + to.first) / 2 to (from.second + to.second) / 2
                    assertEquals("只用半圆", radius * 2, hypot(to.first - from.first, to.second - from.second), 1e-6)
                    val start = atan2(from.second - mid.second, from.first - mid.first)
                    for (step in 1..60) line.add((mid.first + radius * cos(start + sweep * PI * step / 60)) to (mid.second + radius * sin(start + sweep * PI * step / 60)))
                }
                'Z' -> {
                    done.add(line)
                    line = ArrayList()
                }
                else -> error("不认得 $command")
            }
        }
        assertTrue("每一笔都收口", line.isEmpty())
        return done
    }

    private fun light(hex: String): Double = listOf(1, 3, 5).map { hex.substring(it, it + 2).toInt(16) / 255.0 }
        .map { if (it <= .03928) it / 12.92 else ((it + .055) / 1.055).pow(2.4) }.let { (r, g, b) -> .2126 * r + .7152 * g + .0722 * b }

    /** [from] 的每个点离 [to] 的每条边多远，取最近的；收口的那条边也算。直边只有两个端点，光比点会量远了。 */
    private fun gap(from: List<Pair<Double, Double>>, to: List<Pair<Double, Double>>): Double = from.minOf { (x, y) ->
        to.indices.minOf { i ->
            val (ax, ay) = to[i]
            val (bx, by) = to[(i + 1) % to.size]
            val length = (bx - ax).pow(2) + (by - ay).pow(2)
            val along = if (length == 0.0) 0.0 else (((x - ax) * (bx - ax) + (y - ay) * (by - ay)) / length).coerceIn(0.0, 1.0)
            hypot(ax + along * (bx - ax) - x, ay + along * (by - ay) - y)
        }
    }

    @Test fun theMarkStaysInsideTheSafeCircle() {
        for (name in listOf("ic_launcher_foreground", "ic_launcher_monochrome")) {
            val farthest = shapes(name).flatMap { it.outlines.flatten() }.maxOf { (x, y) -> hypot(x - 54, y - 54) }
            assertTrue("$name 最远的一点离中心 $farthest，圆形外框也裁不到", farthest <= 33.0)
            assertTrue("也没有缩成一小团：$farthest", farthest > 30.0)
        }
    }

    @Test fun theMarkIsBalancedAndItsPartsStayApart() {
        val parts = shapes("ic_launcher_foreground").flatMap { it.outlines }
        assertEquals("尾鳍一块，左右两条短声波", 3, parts.size)
        val points = parts.flatten()
        assertEquals("左右对称", 108.0, points.minOf { it.first } + points.maxOf { it.first }, .01)
        val (fluke, left, right) = parts
        assertEquals("两条短的一样高、离中间一样远", listOf(left.minOf { it.second }, left.maxOf { it.second }, 54 - left.maxOf { it.first }),
            listOf(right.minOf { it.second }, right.maxOf { it.second }, right.minOf { it.first } - 54))
        for (bar in listOf(left, right)) {
            val gap = minOf(gap(bar, fluke), gap(fluke, bar))
            assertTrue("48dp 下还分得开（离尾鳍 $gap）", gap >= 5.0)
        }
    }

    @Test fun theThemedIconIsTheSameWhaleTail() {
        assertEquals(shapes("ic_launcher_foreground").flatMap { it.outlines }, shapes("ic_launcher_monochrome").flatMap { it.outlines })
    }

    @Test fun theGroundIsOneSolidBlueUnderPlainWhite() {
        val ground = shapes("ic_launcher_background").single()
        assertEquals("铺满整个画布，桌面怎么晃都不露底", setOf(0.0 to 0.0, 108.0 to 0.0, 108.0 to 108.0, 0.0 to 108.0), ground.outlines.single().toSet())
        val inks = shapes("ic_launcher_foreground").map { it.color }.toSet()
        assertEquals(setOf("#FFFFFF"), inks)
        val contrast = (light("#FFFFFF") + .05) / (light(ground.color) + .05)
        assertTrue("蓝白对比 $contrast", contrast > 5.8)
    }

    @Test fun everyLayerPointsAtAVectorThatExists() {
        fun layers(folder: String) = xml("$folder/ic_launcher.xml").all("*").associate { it.tagName to it.getAttribute("android:drawable") }
        val plain = layers("mipmap-anydpi-v26")
        val themed = layers("mipmap-anydpi-v33")
        assertEquals(setOf("background", "foreground"), plain.keys)
        assertEquals("Android 13 起只多一层单色的", setOf("monochrome"), themed.keys - plain.keys)
        assertEquals(plain, themed - "monochrome")
        for (drawable in themed.values) assertTrue(drawable, File("src/main/res/drawable/${drawable.removePrefix("@drawable/")}.xml").isFile)
        val pictures = File("src/main/res").walkTopDown().filter { it.name.startsWith("ic_launcher") && it.extension != "xml" }.toList()
        assertEquals("旧的位图一张不留", emptyList<File>(), pictures)
    }
}
