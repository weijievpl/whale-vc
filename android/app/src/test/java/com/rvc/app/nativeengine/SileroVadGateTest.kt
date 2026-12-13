/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.nativeengine

import org.junit.Assert.*
import org.junit.Test

class SileroVadGateTest {
 @Test fun modelProtocolHas64And512Samples(){assertEquals(64,SileroVadGate.CONTEXT);assertEquals(512,SileroVadGate.CHUNK)}
 @Test fun predictorReceives576SamplesAt16k(){var size=0;var rate=0;val g=SileroVadGate(SileroVadGate.Predictor{x,_,sr->size=x.size;rate=sr;0f});g.process16k(FloatArray(512));assertEquals(576,size);assertEquals(16000,rate)}
 @Test fun predictorInputBeginsWithZeroContext(){var first=1f;val g=SileroVadGate(SileroVadGate.Predictor{x,_,_->first=x[0];0f});g.process16k(FloatArray(512){.4f});assertEquals(0f,first,0f)}
 @Test fun secondChunkUsesPrevious64ContextSamples(){var context=0f;val g=SileroVadGate(SileroVadGate.Predictor{x,_,_->context=x[0];0f});g.process16k(FloatArray(512){.2f});g.process16k(FloatArray(512){-.1f});assertEquals(.2f,context,1e-6f)}
 @Test fun positiveThresholdOpensAfter250ms(){val g=SileroVadGate(SileroVadGate.Predictor{_,_,_->.9f});repeat(8){g.process16k(FloatArray(512))};assertTrue(g.process16k(FloatArray(512)))}
 @Test fun fallbackIsInstanceScoped(){val a=SileroVadGate.EnergyFallbackGate();val b=SileroVadGate.EnergyFallbackGate();repeat(9){a.isSpeech(FloatArray(512){.1f})};assertTrue(a.isSpeech(FloatArray(512){.1f}));assertFalse(b.isSpeech(FloatArray(512)))}
 @Test fun fallbackResetClearsHistory(){val g=SileroVadGate.EnergyFallbackGate();repeat(9){g.isSpeech(FloatArray(512){.1f})};g.reset();assertFalse(g.isSpeech(FloatArray(512)))}
 @Test fun disabledVadLeavesAudioUntouched(){val g=SileroVadGate();val pcm=FloatArray(960){.2f};g.process48kInPlace(pcm);assertArrayEquals(FloatArray(960){.2f},pcm,0f)}
 @Test fun enabledFallbackProcesses48kWithoutCrash(){val g=SileroVadGate();g.enabled=true;val pcm=FloatArray(960){.1f};assertEquals(960,pcm.size);g.process48kInPlace(pcm)}
 @Test fun voicedTransitionFadesInOnceAndKeepsSteadyAudio(){var probability=.9f;val g=SileroVadGate(SileroVadGate.Predictor{_,_,_->probability});g.enabled=true;repeat(8){g.process16k(FloatArray(512))};assertTrue(g.process16k(FloatArray(512)));val first=FloatArray(960){.5f};assertTrue(g.process48kInPlace(first));assertEquals(0f,first[0],1e-4f);assertEquals(.5f,first[SileroVadGate.FADE_SAMPLES-1],1e-4f);val steady=FloatArray(960){.5f};g.process48kInPlace(steady);assertArrayEquals(FloatArray(960){.5f},steady,0f)}
 @Test fun unvoicedTransitionFadesOutThenZerosTheRest(){var probability=.9f;val g=SileroVadGate(SileroVadGate.Predictor{_,_,_->probability});g.enabled=true;repeat(8){g.process16k(FloatArray(512))};g.process16k(FloatArray(512));val voice=FloatArray(960){.5f};g.process48kInPlace(voice);probability=0f;repeat(4){g.process16k(FloatArray(512))};assertFalse(g.process16k(FloatArray(0)));val tail=FloatArray(960){.5f};assertFalse(g.process48kInPlace(tail));assertTrue(tail[0]>.49f);assertEquals(0f,tail[SileroVadGate.FADE_SAMPLES-1],1e-5f);for(i in SileroVadGate.FADE_SAMPLES until tail.size)assertEquals("i=$i",0f,tail[i],0f)}
}
