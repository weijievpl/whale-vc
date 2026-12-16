/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

class VoiceAutoCalibratorTest {
 @Test fun foldsHighOctaveDown(){assertEquals(220f,VoiceAutoCalibrator.foldOctave(440f),0f)}
 @Test fun foldsLowOctaveUp(){assertEquals(110f,VoiceAutoCalibrator.foldOctave(55f),0f)}
 @Test fun robustMedianRejectsOutlier(){assertEquals(180f,VoiceAutoCalibrator.robustMedian(listOf(178f,180f,182f,900f)),2f)}
 @Test fun silentInputReturnsThreeSafePlans(){val r=VoiceAutoCalibrator.calibrate(FloatArray(300));assertEquals(0f,r.medianF0,0f);assertEquals(3,r.plans.size)}
 @Test fun voicedInputReturnsThreeChoices(){val r=VoiceAutoCalibrator.calibrate(FloatArray(300){180f+(it%4)});assertEquals(3,r.plans.size)}
 @Test fun pitchShiftIsLimitedToTwelveSemitones(){val r=VoiceAutoCalibrator.calibrate(FloatArray(300){60f},500f);assertTrue(r.plans.all{it.pitchShift in -12..12})}
 @Test fun outputMixParametersStayNormalized(){val r=VoiceAutoCalibrator.calibrate(FloatArray(300){160f});assertTrue(r.plans.all{it.indexRate in 0f..1f&&it.protect in 0f..1f})}
 @Test fun targetRangeProfilesProduceExpectedPitchShifts(){
  val f0=FloatArray(300){180f}
  assertEquals(5,VoiceAutoCalibrator.calibrate(f0,245f).plans.first().pitchShift)
  // 【声学 A5】四舍五入：210Hz = +2.67 半音 → +3（旧 toInt 截断为 +2）
  assertEquals(3,VoiceAutoCalibrator.calibrate(f0,210f).plans.first().pitchShift)
  assertEquals(-2,VoiceAutoCalibrator.calibrate(f0,160f).plans.first().pitchShift)
  // 115Hz = −7.76 半音 → −8（旧截断为 −7）
  assertEquals(-8,VoiceAutoCalibrator.calibrate(f0,115f).plans.first().pitchShift)
 }
 @Test fun selectingDifferentTargetRangesChangesPitchShift(){
  val f0=FloatArray(300){180f}
  val shifts=listOf(245f,210f,160f,115f).map{VoiceAutoCalibrator.calibrate(f0,it).plans.first().pitchShift}
  assertEquals(listOf(5,3,-2,-8),shifts)
  assertEquals(4,shifts.toSet().size)
 }
 @Test fun autocorrelationF0FrontEndFindsSynthetic220HzTone(){val sr=16000;val pcm=FloatArray(sr/5){kotlin.math.sin(2*kotlin.math.PI*220*it/sr).toFloat()};val f=VoiceAutoCalibrator.estimateF0Frames(pcm,sr).filter{it>0};assertTrue(f.isNotEmpty());assertEquals(220f,f[f.size/2],8f)}
}
