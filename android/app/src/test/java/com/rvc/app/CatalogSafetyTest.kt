package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogSafetyTest {
    private val sha = "a".repeat(64)

    @Test
    fun `empty catalog parses`() {
        assertNotNull(Catalog.parse("""{"devices":{},"shared":[],"roles":[]}"""))
    }

    @Test
    fun `shared entry requires size and sha`() {
        val noSha = JSONObject()
            .put("shared", JSONArray().put(JSONObject().put("id", "s1").put("size", 100)))
            .put("roles", JSONArray())
        assertNull(Catalog.parse(noSha.toString()))
        val zeroSize = JSONObject()
            .put("shared", JSONArray().put(JSONObject().put("id", "s1").put("size", 0).put("sha256", sha)))
            .put("roles", JSONArray())
        assertNull(Catalog.parse(zeroSize.toString()))
    }

    @Test
    fun `role entry requires size and sha`() {
        val bad = JSONObject()
            .put("shared", JSONArray())
            .put("roles", JSONArray().put(JSONObject().put("id", "r1")
                .put("files", JSONObject().put("w.onnx", JSONObject().put("size", 10)))))
        assertNull(Catalog.parse(bad.toString()))
        val good = JSONObject()
            .put("shared", JSONArray())
            .put("roles", JSONArray().put(JSONObject().put("id", "r1")
                .put("files", JSONObject().put("w.onnx", JSONObject().put("size", 10).put("sha256", sha)))))
        assertNotNull(Catalog.parse(good.toString()))
    }

    @Test
    fun `cleartext mirrors are dropped not fatal`() {
        val o = JSONObject()
            .put("shared", JSONArray().put(JSONObject().put("id", "s1").put("size", 10).put("sha256", sha)
                .put("mirrors", JSONObject().put("m1", "http://evil.example/x"))))
            .put("roles", JSONArray())
        val data = Catalog.parse(o.toString())
        assertNotNull(data)
        assertEquals(0, data!!.shared.first().mirrors.size)
    }

    @Test
    fun `too many mirrors rejected`() {
        val mirrors = JSONObject()
        for (i in 0..16) mirrors.put("m$i", "https://ok$i.example/x")
        val o = JSONObject()
            .put("shared", JSONArray().put(JSONObject().put("id", "s1").put("size", 10).put("sha256", sha).put("mirrors", mirrors)))
            .put("roles", JSONArray())
        assertNull(Catalog.parse(o.toString()))
    }
}
