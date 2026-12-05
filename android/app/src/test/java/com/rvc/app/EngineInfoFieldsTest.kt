package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineInfoFieldsTest {
    @Test
    fun `mode stops before f0_backend`() {
        val info = "onnx_role: mode=HTP(hub+gen)+ORT(f0) f0_backend=CPU（HTP rmvpe 对拍未通过） feat=contentvec_10240(ORT) ctx_src=0.64s(10240) init=1.20s"
        assertEquals("HTP(hub+gen)+ORT(f0)", EngineInfoFields.modeField(info))
    }

    @Test
    fun `mode stops before feat when no f0_backend`() {
        val info = "onnx_role: mode=ORT(CPU) 全部 feat=hubert(ORT) init=0.50s"
        assertEquals("ORT(CPU) 全部", EngineInfoFields.modeField(info))
    }

    @Test
    fun `mode stops before init`() {
        val info = "mode=HTP(hub+f0+gen) + ORT(sgen) init=2.00s"
        assertEquals("HTP(hub+f0+gen) + ORT(sgen)", EngineInfoFields.modeField(info))
    }

    @Test
    fun `missing mode returns question mark`() {
        assertEquals("?", EngineInfoFields.modeField("onnx_role: feat=x"))
    }

    @Test
    fun `f0_backend with spaces and parentheses does not leak`() {
        val info = "mode=unknown f0_backend=CPU（guard 异常 X: y 失败 → CPU） feat=cv init=1s"
        assertEquals("unknown", EngineInfoFields.modeField(info))
    }

    @Test
    fun `mode stops before init even without feat`() {
        assertEquals("X", EngineInfoFields.modeField("mode=X init=1.0s"))
    }

    @Test
    fun `mode at end of string is returned`() {
        assertEquals("Y", EngineInfoFields.modeField("onnx_role: mode=Y"))
    }
}
