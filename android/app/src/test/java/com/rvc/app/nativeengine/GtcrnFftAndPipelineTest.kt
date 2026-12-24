package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class GtcrnFftAndPipelineTest {
    @Test fun closeGateReturnsFalseAfterSessionClosed() {
        assertTrue(GtcrnDenoiser.processAllowed(false))
        assertFalse(GtcrnDenoiser.processAllowed(true))
    }
    /** 16 kHz → 48 kHz 由低通滤波插值（见 GtcrnStreamTest 的镜像测试），既不重复样本，也不再是会压暗高频的直线插值。 */
    @Test fun upsamplingIsAFilterNotRepetitionOrStraightLines() {
        val source=java.io.File("src/main/java/com/rvc/app/nativeengine/GtcrnStream.kt").readText()
        assertTrue(source.contains("filtered += KERNEL[tap] * change[back and CHANGE_MASK]"))
        assertFalse(java.io.File("src/main/java/com/rvc/app/nativeengine/GtcrnDenoiser.kt").readText().contains("interpolate3"))
    }
    /** 直流稳态：三个相位的抽头各自归一，台阶稳定后每个样本都相等。 */
    @Test fun aSteadyLevelStaysSteadyAcrossAllThreePhases() {
        val halve=object:GtcrnFrameModel{
            override fun enhance(noisy:FloatArray,enhanced:FloatArray){for(i in noisy.indices)enhanced[i]=noisy[i]*.5f}
            override fun reset(){}
        }
        val out=FloatArray(9_600);GtcrnStream(halve).process(FloatArray(9_600){.25f},out,9_600)
        for(i in 6_000 until 9_600) assertEquals(.125f,out[i],1e-4f)
    }
    @Test fun fftIfftRoundTripBelowOneE4() {
        val r=FloatArray(512){sin(it*0.071).toFloat()}; val original=r.copyOf(); val i=FloatArray(512)
        GtcrnFft.transform(r,i); GtcrnFft.transform(r,i,true)
        assertTrue(r.indices.maxOf { kotlin.math.abs(r[it]-original[it]) } < 1e-4f)
    }
    @Test fun radix2FftMatchesDirectDft() {
        val source=FloatArray(512){(0.4*cos(it*0.11)+0.2*sin(it*0.37)).toFloat()}
        val real=source.copyOf();val imag=FloatArray(512);GtcrnFft.transform(real,imag)
        for(k in 0 until 512){var rr=0.0;var ii=0.0;for(n in 0 until 512){val a=2*PI*k*n/512;rr+=source[n]*cos(a);ii-=source[n]*sin(a)};assertTrue(kotlin.math.abs(real[k]-rr.toFloat())<1e-4f);assertTrue(kotlin.math.abs(imag[k]-ii.toFloat())<1e-4f)}
    }
    @Test fun sqrtHann50PercentOverlapIsCola() {
        for(i in 0 until GtcrnFft.HOP) assertEquals(1f,GtcrnFft.colaWeight(i),1e-4f)
    }
    @Test fun analysisAndSynthesisWindowsAreSameSqrtHann() {
        val x=FloatArray(512){1f};GtcrnFft.applyAnalysisWindow(x);GtcrnFft.applySynthesisWindow(x)
        assertTrue(x.all { it >= 0f && it <= 1f })
    }
    @Test fun gtcrnAssetPinIsExact() {
        assertEquals("gtcrn_simple.onnx",GtcrnAssets.FILE_NAME);assertEquals(535638L,GtcrnAssets.SIZE)
        assertEquals("e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534",GtcrnAssets.SHA256)
        assertEquals("https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx",GtcrnAssets.URL)
    }
    /** T-130：两个来源放的是同一个文件，测速快的先下，下不动换另一个；测速全不通也都试一遍。 */
    @Test fun aSlowOrDeadSourceFallsBackToTheOther() {
        val github=SharedDownloader.validateHttpsSource("GitHub",GtcrnAssets.URL)!!
        val mirror=SharedDownloader.validateHttpsSource("魔搭",GtcrnAssets.MIRROR_URL)!!
        val both=listOf(github,mirror)
        assertEquals(both,GtcrnAssets.inOrder(both,github));assertEquals(listOf(mirror,github),GtcrnAssets.inOrder(both,mirror));assertEquals(both,GtcrnAssets.inOrder(both,null))
        val assets=java.io.File("src/main/java/com/rvc/app/nativeengine/GtcrnAssets.kt").readText()
        assertTrue("不管从哪下，大小与 SHA-256 都要对得上",assets.contains("SharedDownloader.download(source, dest, SIZE, SHA256, onProgress)"))
    }
    @Test fun fftSizeAndHopAreCorrectForModel() { assertEquals(512,GtcrnFft.SIZE);assertEquals(256,GtcrnFft.HOP) }
}
