/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

class EchidnaRackPresetsTest {
 // 【声学 B3】场景预设 v2：直通 + 6 个场景 + 游戏抗噪 + 深夜轻声（「清甜女声 / 人声增亮」并入男变女与播音磁性）。
 @Test fun tenPresetsAvailable(){assertEquals(10,EchidnaRackPresets.all.size)}
 @Test fun everyBuiltinPresetPassesValidation(){assertTrue(EchidnaRackPresets.all.all{EchidnaRackPresets.validate(it)})}
 @Test fun bypassPresetIsUnity(){val p=EchidnaRackPresets.all.first{it.id==EchidnaRackPresets.Id.BYPASS};assertEquals(1f,p.maxLinearGain,0f)}
 @Test fun noPresetExceedsDeclaredTwoX(){assertTrue(EchidnaRackPresets.all.all{it.maxLinearGain<=2f})}
 @Test fun negativeEqProtectedWithNonnegativeMaximum(){val p=EchidnaRackPresets.Preset(EchidnaRackPresets.Id.GAME_NOISE,"neg",EchidnaRack.Params(eqGains=listOf(-8f,-7f,-6f,-5f,-4f)),2f);assertTrue(EchidnaRackPresets.validate(p))}
 @Test fun positiveEqAndMakeupOverTwoXRejected(){val p=EchidnaRackPresets.Preset(EchidnaRackPresets.Id.ANCHOR,"bad",EchidnaRack.Params(eqOn=true,compOn=true,eqGains=listOf(12f,12f,12f,12f,12f),compMakeupDb=12f),2f);assertFalse(EchidnaRackPresets.validate(p))}
 @Test fun zeroEqDoesNotCountWhenModuleDisabled(){val p=EchidnaRackPresets.Preset(EchidnaRackPresets.Id.ANCHOR,"off",EchidnaRack.Params(eqOn=false,compOn=false,eqGains=listOf(12f,12f,12f,12f,12f),compMakeupDb=12f),2f);assertTrue(EchidnaRackPresets.validate(p))}
 @Test fun invalidPresetFallsBackToDefaultParams(){val p=EchidnaRackPresets.Preset(EchidnaRackPresets.Id.ANCHOR,"bad",EchidnaRack.Params(eqGains=listOf(12f),compMakeupDb=12f),3f);assertEquals(EchidnaRack.Params(),EchidnaRackPresets.safeParams(p))}
 @Test fun presetJsonHasFiveBands(){val json=EchidnaRackPresets.all.first{it.id==EchidnaRackPresets.Id.ANCHOR}.params.toJson();assertTrue(json.contains("\"bands\":["));assertEquals(5,Regex("freq_hz").findAll(json).count())}
}
