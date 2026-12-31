package com.rvc.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

class RoleReferenceProfilerTest {
    @Test fun twoSecondReferenceMeetsMinimumAnalysisDuration() {
        val pcm=FloatArray(2*16_000)
        assertEquals(2,RoleReferenceProfiler.MIN_REFERENCE_SECONDS)
        assertEquals(2*16_000,pcm.size)
        assertEquals(2*16_000,RoleReferenceProfiler.referenceSampleLimit(16_000).coerceAtMost(pcm.size))
    }
    @Test fun twoSecondReferenceIsAcceptedAndProfiled() {
        val samples=FloatArray(2*16_000){kotlin.math.sin(2*kotlin.math.PI*180*it/16_000).toFloat()}
        assertTrue(RoleReferenceProfiler.hasMinimumReferenceDuration(samples.size))
        val profile=RoleReferenceProfiler.analyzePcm16k(samples,FloatArray(200){180f},"2s clip",1L)
        assertEquals(180f,profile.refF0Hz,0f);assertEquals(5,profile.spectralBands5.size)
        assertFalse(RoleReferenceProfiler.hasMinimumReferenceDuration(samples.size-1))
    }
    @Test fun formatMetadataDefaultsSampleRateAndChannelsSafely() {
        assertEquals(48_000,RoleReferenceProfiler.sampleRateOrDefault(false,0))
        assertEquals(1,RoleReferenceProfiler.channelCountOrDefault(false,0))
        assertEquals(8,RoleReferenceProfiler.channelCountOrDefault(true,12))
        assertEquals(1,RoleReferenceProfiler.sampleRateOrDefault(true,0))
    }
    @Test fun emptyLoopsHaveFiniteDecodeCap() {
        assertEquals(500,RoleReferenceProfiler.MAX_EMPTY_LOOPS)
    }

    @Test fun codecPcm16DecoderHonorsBufferInfoOffsetAndLittleEndian() {
        val b=java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(111.toShort()).putShort((-16384).toShort()).putShort(8192.toShort()).putShort(222.toShort())
        val decoded=RoleReferenceProfiler.decodePcmSlice(b,2,4,2,false)
        assertEquals(1,decoded.size);assertEquals(((-16384/32768f)+(8192/32768f))/2f,decoded[0],1e-6f)
    }
    @Test fun codecFloatDecoderHonorsOffsetAndSize() {
        val b=java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(99f).putFloat(.25f).putFloat(-.5f)
        assertArrayEquals(floatArrayOf(.25f,-.5f),RoleReferenceProfiler.decodePcmSlice(b,4,8,1,true),0f)
    }
    @Test fun codecPcmDecoderRejectsOutOfBoundsSlice() {
        val b=java.nio.ByteBuffer.allocate(4)
        assertThrows(IllegalArgumentException::class.java){RoleReferenceProfiler.decodePcmSlice(b,2,4,1,false)}
    }

    @Test fun profileUsesRobustMedianF0ForReferenceTone() {
        val f0=FloatArray(600){220f + if(it==0) 500f else 0f}
        val pcm=FloatArray(16000){sin(2*PI*220*it/16000).toFloat()}
        val p=RoleReferenceProfiler.analyzePcm16k(pcm,f0,"角色原声",123L)
        assertEquals(220f,p.refF0Hz,0.1f);assertEquals(5,p.spectralBands5.size);assertEquals(123L,p.updatedAt)
    }
    @Test fun profileReturnsFiveFiniteRelativeBands() {
        val pcm=FloatArray(16000){sin(2*PI*1000*it/16000).toFloat()}
        val bands=RoleReferenceProfiler.spectralBands5(pcm)
        assertEquals(5,bands.size);assertTrue(bands.all{it.isFinite()});assertTrue(bands.all{it<=0f})
    }
    @Test fun brighterRoleProducesPositiveHighBandEq() {
        val role=floatArrayOf(-20f,-18f,-14f,-10f,-2f)
        val user=floatArrayOf(-20f,-18f,-14f,-12f,-18f)
        val eq=RoleReferenceProfiler.recommendEq(role,user)
        assertTrue(eq[4]>0f);assertEquals(6f,eq[4],0f);assertTrue(eq.all{it in -6f..6f})
    }
    @Test fun darkerRoleProducesNegativeHighBandEq() {
        val eq=RoleReferenceProfiler.recommendEq(floatArrayOf(-20f,-18f,-14f,-15f,-25f),floatArrayOf(-20f,-18f,-14f,-10f,-5f))
        assertTrue(eq[4]<0f)
    }
    @Test fun roleMetaRoundTripsAllFields() {
        val dir=Files.createTempDirectory("role-meta").toFile()
        try { val p=RoleReferenceProfiler.Profile(198f,listOf(-20f,-15f,-9f,-4f,-12f),"sample.mp4",42L);RoleReferenceProfiler.write(dir,p);assertEquals(p,RoleReferenceProfiler.read(dir)) }
        finally {dir.deleteRecursively()}
    }
    @Test fun oversizedRoleMetaIsRejectedOnRead() {
        val dir=Files.createTempDirectory("role-meta-large").toFile()
        try { File(dir,"role_meta.json").writeBytes(ByteArray(RoleReferenceProfiler.MAX_META_BYTES+1));assertNull(RoleReferenceProfiler.read(dir)) }
        finally {dir.deleteRecursively()}
    }
    @Test fun invalidFiveBandProfileRejectedOnWrite() {
        val dir=Files.createTempDirectory("role-meta-invalid").toFile()
        try { assertThrows(IllegalArgumentException::class.java){RoleReferenceProfiler.write(dir,RoleReferenceProfiler.Profile(200f,listOf(1f,2f),"x",0L))} }
        finally {dir.deleteRecursively()}
    }

    @Test fun catalogReferencePreservesExistingBandsAndExtraMetadata() {
        val dir=Files.createTempDirectory("role-meta-catalog").toFile()
        try {
            val initial = RoleReferenceProfiler.Profile(180f, listOf(-20f,-15f,-9f,-4f,-12f), "user reference", 42L)
            RoleReferenceProfiler.write(dir, initial)
            val file = File(dir, "role_meta.json")
            val json = org.json.JSONObject(file.readText()).put("extension", "preserve-me")
            file.writeText(json.toString())
            RoleReferenceProfiler.writeCatalogReference(dir, 210f)
            val saved = org.json.JSONObject(file.readText())
            assertEquals("自己导入的参考音，目录标的盖不过", 180.0, saved.getDouble("refF0Hz"), 0.0)
            assertEquals("preserve-me", saved.getString("extension"))
            assertEquals(initial.spectralBands5, RoleReferenceProfiler.read(dir)!!.spectralBands5)
        } finally { dir.deleteRecursively() }
    }

    @Test fun catalogReferenceRecoversFromMalformedPriorMetadata() {
        val dir=Files.createTempDirectory("role-meta-catalog-bad").toFile()
        try {
            File(dir, "role_meta.json").writeText("not json")
            RoleReferenceProfiler.writeCatalogReference(dir, 220f)
            val saved = RoleReferenceProfiler.read(dir)!!
            assertEquals(220f, saved.refF0Hz, 0f)
            assertEquals(listOf(0f,0f,0f,0f,0f), saved.spectralBands5)
        } finally { dir.deleteRecursively() }
    }

    @Test fun catalogReferenceBoundsOversizedPriorMetadata() {
        val dir=Files.createTempDirectory("role-meta-catalog-large").toFile()
        try {
            File(dir, "role_meta.json").writeBytes(ByteArray(RoleReferenceProfiler.MAX_META_BYTES + 1))
            RoleReferenceProfiler.writeCatalogReference(dir, 230f)
            assertTrue(File(dir, "role_meta.json").length() <= RoleReferenceProfiler.MAX_META_BYTES)
            assertEquals(230f, RoleReferenceProfiler.read(dir)!!.refF0Hz, 0f)
        } finally { dir.deleteRecursively() }
    }

    @Test fun catalogReferenceRejectsF0OutsideDisplayedCalibrationRange() {
        val dir=Files.createTempDirectory("role-meta-catalog-f0").toFile()
        try {
            dir.mkdirs()
            assertThrows(IllegalArgumentException::class.java) { RoleReferenceProfiler.writeCatalogReference(dir, 69f) }
            assertThrows(IllegalArgumentException::class.java) { RoleReferenceProfiler.writeCatalogReference(dir, 501f) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun metadataRequiresExactlyFiveBandsOnRead() {
        val dir=Files.createTempDirectory("role-meta-bad").toFile()
        try { File(dir,"role_meta.json").writeText("{\"refF0Hz\":200,\"spectralBands5\":[1,2],\"sourceLabel\":\"x\",\"updatedAt\":1}");assertNull(RoleReferenceProfiler.read(dir)) }
        finally {dir.deleteRecursively()}
    }
}
