/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.nativeengine

import org.junit.Assert.*
import org.junit.Test

class AmbientResidualSyncTest {
 @Test fun zeroLengthInputIsSafe(){val a=AmbientResidualSync();a.capturePair(FloatArray(0),0,FloatArray(0),0)}
 @Test fun mZeroTailIsBufferedAndPaired(){val a=AmbientResidualSync();a.capturePair(FloatArray(100){.2f},100,FloatArray(0),0);assertEquals(100,a.pendingRaw());a.capturePair(FloatArray(380){.2f},380,FloatArray(480),480);assertEquals(0,a.pendingRaw())}
 @Test fun residualEqualsRawMinusDenoised(){val a=AmbientResidualSync();a.percent=.25f;a.capturePair(FloatArray(480){.5f},480,FloatArray(480){.25f},480);val b=FloatArray(64);a.mixInPlace(b,64,0);assertTrue(b.all{kotlin.math.abs(it-.0625f)<1e-6f})}
 @Test fun mixingOffIsExactNoOp(){val a=AmbientResidualSync();a.capturePair(FloatArray(960){.5f},960,FloatArray(960),960);val b=FloatArray(200){.1f};a.mixInPlace(b,200,0);assertArrayEquals(FloatArray(200){.1f},b,0f)}
 @Test fun mixGainClampsToThirtyPercent(){val a=AmbientResidualSync();a.percent=2f;assertEquals(.3f,a.percent,0f)}
 @Test fun lagReadUsesBlockLengthOffset(){val a=AmbientResidualSync();a.percent=1f;val r=FloatArray(960){it/1000f};a.capturePair(r,960,FloatArray(960),960);val b=FloatArray(100);a.mixInPlace(b,100,2);assertEquals(r[860]*.3f,b[0],1e-4f)}
 @Test fun resetClearsPendingTail(){val a=AmbientResidualSync();a.capturePair(FloatArray(10){1f},10,FloatArray(0),0);a.reset();assertEquals(0,a.pendingRaw())}
 @Test fun resetClearsResidualSamples(){val a=AmbientResidualSync();a.percent=1f;a.capturePair(FloatArray(960){.4f},960,FloatArray(960),960);a.reset();val b=FloatArray(32);a.mixInPlace(b,32,0);assertArrayEquals(FloatArray(32),b,0f)}

 private fun late(x:FloatArray,by:Int)=FloatArray(x.size){if(it<by)0f else x[it-by]}
 /** 最近 [n] 个环境音样本（总量按满档 25% 混入，这里还原回去）。 */
 private fun kept(a:AmbientResidualSync,n:Int):FloatArray{a.percent=.25f;val b=FloatArray(n);a.mixInPlace(b,n,0);return FloatArray(n){b[it]/.25f}}
 private fun loudest(x:FloatArray)=x.maxOf{kotlin.math.abs(it)}

 /** T-130：降噪完整保留的人声，不能从环境音里漏出去；不对齐就会漏（最后一行是旧写法）。 */
 @Test fun aVoiceTheDenoiserKeepsNeverReachesTheAmbience(){
  // 170 Hz：三种延迟都不是周期的整数倍，不对齐时一定减不掉。
  val voice=HotPathSignals.voice(9_600,170.0,5L)
  for(latency in listOf(GtcrnDenoiser.LATENCY_SAMPLES,DpdfDenoiser.LATENCY_SAMPLES,com.rvc.app.RNNoiseDenoiser.LATENCY_SAMPLES)){
   val clean=late(voice,latency)
   val aligned=AmbientResidualSync();val naive=AmbientResidualSync()
   for(at in voice.indices step 960){
    val raw=voice.copyOfRange(at,at+960);val out=clean.copyOfRange(at,at+960)
    aligned.capturePair(raw,960,out,960,latency);naive.capturePair(raw,960,out,960)
   }
   assertEquals(0f,loudest(kept(aligned,4_000)),1e-6f)
   assertTrue(loudest(kept(naive,4_000))>.1f)
  }
 }
 @Test fun onlyTheRemovedNoiseIsKept(){
  val voice=HotPathSignals.voice(9_600,150.0,5L);val noise=HotPathSignals.noise(9_600,9L,.02f);val latency=GtcrnDenoiser.LATENCY_SAMPLES
  val clean=late(voice,latency);val removed=late(noise,latency);val a=AmbientResidualSync()
  for(at in voice.indices step 960) a.capturePair(FloatArray(960){voice[at+it]+noise[at+it]},960,clean.copyOfRange(at,at+960),960,latency)
  assertArrayEquals(removed.copyOfRange(9_600-4_000,9_600),kept(a,4_000),1e-6f)
 }
 /** 轻度降噪按 480 点一帧交货，采集块不是整帧时先攒着，配对仍要对得上。 */
 @Test fun framesThatArriveInLumpsStayAligned(){
  val latency=com.rvc.app.RNNoiseDenoiser.LATENCY_SAMPLES;val voice=HotPathSignals.voice(14_000,170.0,6L);val clean=late(voice,latency);val a=AmbientResidualSync()
  var given=0
  for(at in 0 until 14_000 step 700){
   val whole=(at+700)/480*480;val n=whole-given
   a.capturePair(voice.copyOfRange(at,at+700),700,clean.copyOfRange(given,whole),n,latency);given=whole
  }
  assertEquals(14_000-given,a.pendingRaw())
  assertEquals(0f,loudest(kept(a,6_000)),1e-6f)
 }
 /** 说话中途从轻度换到 AI：没攒满的那半帧作废，从换的那一块重新对齐。 */
 @Test fun switchingDenoisersRealigns(){
  val light=com.rvc.app.RNNoiseDenoiser.LATENCY_SAMPLES;val ai=GtcrnDenoiser.LATENCY_SAMPLES;val voice=HotPathSignals.voice(14_400,130.0,8L);val a=AmbientResidualSync()
  a.capturePair(voice.copyOfRange(0,700),700,late(voice,light).copyOfRange(0,480),480,light)
  assertEquals(220,a.pendingRaw())
  val rest=voice.copyOfRange(700,14_140);val clean=late(rest,ai)
  for(at in rest.indices step 960) a.capturePair(rest.copyOfRange(at,at+960),960,clean.copyOfRange(at,at+960),960,ai)
  assertEquals(0,a.pendingRaw())
  assertEquals(0f,loudest(kept(a,6_000)),1e-6f)
 }
 @Test fun pairingABlockAllocatesNothing(){
  val a=AmbientResidualSync();val x=FloatArray(960){.1f}
  repeat(30){HotPathSignals.allocatedBytes()}
  repeat(200){a.capturePair(x,960,x,960,GtcrnDenoiser.LATENCY_SAMPLES)}
  val before=HotPathSignals.allocatedBytes()
  repeat(200){a.capturePair(x,960,x,960,GtcrnDenoiser.LATENCY_SAMPLES)}
  assertTrue((HotPathSignals.allocatedBytes()-before)/200<16)
 }
 @Test fun emptyPlaybackBufferIsSafe(){val a=AmbientResidualSync();a.percent=.2f;a.mixInPlace(FloatArray(0),0,20)}
}
