/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.vinyl

import org.junit.Assert.*
import org.junit.Test

class VinylMediaBridgePolicyTest {
 @Test fun equalArtworkBytesCompareByContent(){val a=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(1,2));val b=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(1,2));assertEquals(a,b);assertEquals(a.hashCode(),b.hashCode())}
 @Test fun differentArtworkBytesAreNotEqual(){val a=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(1));val b=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(2));assertNotEquals(a,b)}
 @Test fun missingArtworkComparesNullSafely(){assertEquals(VinylMediaBridge.SystemTrack("p","t","a","b",null),VinylMediaBridge.SystemTrack("p","t","a","b",null))}
 @Test fun systemMetadataEqualityIncludesPackage(){assertNotEquals(VinylMediaBridge.SystemTrack("one","t","a","b",null),VinylMediaBridge.SystemTrack("two","t","a","b",null))}
 /** T-120：封面只在换歌时重新取；暂停 / 继续不算换歌。 */
 @Test fun pausingIsNotANewTrackButANewSongIs(){val a=VinylMediaBridge.NowPlaying("p","歌","人",true);assertTrue(a.sameTrack(a.copy(playing=false)));assertFalse(a.sameTrack(a.copy(title="下一首")));assertFalse(a.sameTrack(a.copy(packageName="q")));assertFalse(a.sameTrack(null))}
 @Test fun artworkHashUsesArrayContent(){val a=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(4,5));val b=VinylMediaBridge.SystemTrack("p","t","a","b",byteArrayOf(4,5));assertEquals(a.hashCode(),b.hashCode())}
}
