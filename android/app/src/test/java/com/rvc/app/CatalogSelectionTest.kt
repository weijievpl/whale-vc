package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSelectionTest {
    private val sha = "a".repeat(64)
    private fun rf() = Catalog.RoleFile("f.onnx", sha, 10, emptyMap())
    private fun shared(soc: String) = Catalog.SharedEntry("s-$soc", "n", soc, 1, "f", sha, 10, emptyMap())

    private val catalog = Catalog.CatalogData(
        schema = 1,
        appMinVersion = "0.5.0",
        devices = mapOf("sm8750" to Catalog.Device("sm8750", 79, "v79")),
        shared = listOf(shared("sm8750"), shared("sm8650")),
        roles = listOf(
            Catalog.RoleEntry("ok", "ok", null, "authorized", null, mapOf("v79/79" to rf())),
            Catalog.RoleEntry("local", "local", null, "local-only", null, mapOf("v79/79" to rf())),
            Catalog.RoleEntry("wrongGroup", "w", null, "authorized", null, mapOf("v75/75" to rf())),
        ),
    )

    @Test
    fun `shared matches soc case-insensitively`() {
        assertEquals("s-sm8750", Catalog.compatibleShared(catalog, "SM8750")?.id)
        assertNull(Catalog.compatibleShared(catalog, "sm9999"))
    }

    @Test
    fun `roles require authorized and matching v+socId group`() {
        val got = Catalog.compatibleRoles(catalog, "sm8750")
        assertEquals(1, got.size)
        assertEquals("ok", got.first().first.id)
    }

    @Test
    fun `unknown soc yields no roles`() {
        assertTrue(Catalog.compatibleRoles(catalog, "sm9999").isEmpty())
    }
}
