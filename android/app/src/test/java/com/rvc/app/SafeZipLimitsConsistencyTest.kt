package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeZipLimitsConsistencyTest {
    @Test
    fun `zip constants are internally consistent`() {
        assertTrue("entry cap must be positive", SafeZipInstaller.MAX_ENTRY_BYTES > 0)
        assertTrue("total cap must be >= entry cap", SafeZipInstaller.MAX_TOTAL_BYTES >= SafeZipInstaller.MAX_ENTRY_BYTES)
        assertTrue("archive cap must be >= total cap", SafeZipInstaller.MAX_ARCHIVE_BYTES >= SafeZipInstaller.MAX_TOTAL_BYTES)
        assertTrue("entry count cap must be positive", SafeZipInstaller.MAX_ARCHIVE_ENTRIES > 0)
    }

    @Test
    fun `default limits match the exported constants`() {
        val d = SafeZipInstaller.DEFAULT_LIMITS
        assertEquals(SafeZipInstaller.MAX_ENTRY_BYTES, d.maxEntryBytes)
        assertEquals(SafeZipInstaller.MAX_TOTAL_BYTES, d.maxTotalBytes)
    }
}
