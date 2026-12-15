/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.ui.liquid

import org.junit.Assert.*
import org.junit.Test

class LiquidGlassPoliciesTest {
 @Test fun clampsAndMapsTabs(){ assertEquals(0,LiquidGlassPolicies.clampIndex(-4)); assertEquals(4,LiquidGlassPolicies.clampIndex(9)); assertEquals(2,LiquidGlassPolicies.indexAt(50f,100f)); assertEquals(4,LiquidGlassPolicies.indexAt(99f,100f)) }
 @Test fun boundariesMapEverySlot(){ for(i in 0..4) assertEquals(i,LiquidGlassPolicies.indexAt((i+.5f)*100f,500f)) }
 @Test fun invalidWidthMapsToFirst(){ assertEquals(0,LiquidGlassPolicies.indexAt(4f,0f)) }
 @Test fun rubberBandIsBoundedAndSigned(){ assertTrue(LiquidGlassPolicies.rubberBand(10000f,2f)<=8f); assertTrue(LiquidGlassPolicies.rubberBand(-10f,1f)<0f) }
 @Test fun springParametersAreFive(){ assertEquals(5,LiquidGlassPolicies.springTargets().size); assertEquals(1000f,LiquidGlassPolicies.springTargets()[0].stiffness) }
 @Test fun pressedScaleIsKnown(){ assertEquals(78f/56f,LiquidGlassPolicies.PRESSED_SCALE,0f) }
 @Test fun downRecordsTapTargetImmediatelyWithoutCommitting(){ val drag=ReleaseCommitDrag(); assertEquals(3,drag.onDown(75f,100f,4)); assertEquals(3,drag.lastSlot); assertTrue(drag.isActive()) }
 @Test fun moveTracksFingerOneToOne(){ val drag=ReleaseCommitDrag(); drag.onDown(10f,100f,5); assertEquals(3,drag.onMove(70f)); assertEquals(3.5f,drag.dragPosition,.0001f) }
 @Test fun selectionOnlyChangesAtRelease(){ val drag=ReleaseCommitDrag(); drag.onDown(10f,100f,5); drag.onMove(90f); assertTrue(drag.isActive()); assertEquals(4,drag.onRelease()); assertFalse(drag.isActive()) }
 @Test fun tapReleaseCommitsRecordedDownSlot(){ val drag=ReleaseCommitDrag(); drag.onDown(62f,100f,4); assertEquals(2,drag.onRelease()) }
 @Test fun pointerCoordinatesClampToEdgeSlots(){ val drag=ReleaseCommitDrag(); assertEquals(0,drag.onDown(-30f,100f,5)); assertEquals(4,drag.onMove(150f)); assertEquals(4,drag.onRelease()) }
 @Test fun zeroWidthStillHasStableFirstSlot(){ val drag=ReleaseCommitDrag(); assertEquals(0,drag.onDown(50f,0f,5)); assertEquals(0,drag.onMove(50f)); assertEquals(0,drag.onRelease()) }
 @Test fun visualHighlightFollowsRoundedDragSlotWithoutChangingCommittedPage(){ val drag=ReleaseCommitDrag();drag.onDown(10f,100f,5);drag.onMove(55f);assertEquals(3,LiquidGlassPolicies.visualSelectedIndex(true,drag.dragPosition,0,5));assertEquals(2,drag.onRelease()) }
 @Test fun visualHighlightReturnsToCommittedTabWhenNotDragging(){ assertEquals(1,LiquidGlassPolicies.visualSelectedIndex(false,Float.NaN,1,5)) }
 @Test fun visualHighlightClampsRubberBandOvershoot(){ assertEquals(0,LiquidGlassPolicies.visualSelectedIndex(true,-20f,2,5));assertEquals(4,LiquidGlassPolicies.visualSelectedIndex(true,99f,2,5)) }
 @Test fun dragVisualHighlightCanChangeWhileCommittedPageRemainsStable(){ val committedPage=1;val visual=LiquidGlassPolicies.visualSelectedIndex(true,3.2f,committedPage,5);assertEquals(3,visual);assertEquals(1,committedPage) }
 @Test fun visualHighlightUsesNearestRoundedSlot(){ assertEquals(2,LiquidGlassPolicies.visualSelectedIndex(true,1.6f,0,5));assertEquals(3,LiquidGlassPolicies.visualSelectedIndex(true,2.6f,0,5)) }
  @Test fun releaseCommitStillReturnsPointerSlotAfterTransientHighlight(){ val drag=ReleaseCommitDrag();drag.onDown(5f,100f,5);drag.onMove(77f);assertEquals(4,LiquidGlassPolicies.visualSelectedIndex(true,drag.dragPosition,0,5));assertEquals(3,drag.onRelease()) }
  @Test fun touchSlopKeepsTapPressedUntilRelease(){ val drag=ReleaseCommitDrag();drag.onDown(75f,100f,4,0f,8f);assertFalse(drag.isDragging());assertEquals(3,drag.onMove(78f,1f));assertFalse(drag.isDragging());assertEquals(3,drag.onRelease()) }
  @Test fun horizontalMovePastSlopEntersDragging(){ val drag=ReleaseCommitDrag();drag.onDown(10f,100f,5,20f,8f);drag.onMove(25f,21f);assertTrue(drag.isDragging());assertEquals(1,drag.lastSlot) }
  @Test fun highlightIsFullOnlyWhenPillSitsOnSlot(){ assertEquals(1f,LiquidGlassPolicies.highlightFraction(200f,100f,2),0f); assertEquals(0f,LiquidGlassPolicies.highlightFraction(200f,100f,3),0f); assertEquals(0f,LiquidGlassPolicies.highlightFraction(200f,100f,0),0f) }
  @Test fun targetTabDoesNotLightUpBeforePillArrives(){ /* 胶囊刚离开 0 号格 10%：目标 3 号格必须仍是 0 */ assertEquals(0f,LiquidGlassPolicies.highlightFraction(10f,100f,3),0f); assertEquals(.9f,LiquidGlassPolicies.highlightFraction(10f,100f,0),.0001f); assertEquals(.1f,LiquidGlassPolicies.highlightFraction(10f,100f,1),.0001f) }
  @Test fun neighbourHighlightsCrossfadeAndSumToOne(){ for(x in listOf(0f,25f,50f,75f,100f)){ val a=LiquidGlassPolicies.highlightFraction(100f+x,100f,1); val b=LiquidGlassPolicies.highlightFraction(100f+x,100f,2); assertEquals(1f,a+b,.0001f) } }
  @Test fun highlightIsUnknownBeforeMeasureAndClampedOnOvershoot(){ assertTrue(LiquidGlassPolicies.highlightFraction(50f,0f,1).isNaN()); assertTrue(LiquidGlassPolicies.highlightFraction(Float.NaN,100f,1).isNaN()); assertEquals(1f,LiquidGlassPolicies.highlightFraction(-1f,100f,0),.02f); assertEquals(0f,LiquidGlassPolicies.highlightFraction(450f,100f,2),0f) }
  @Test fun verticalMoveDoesNotStealTap(){ val drag=ReleaseCommitDrag();drag.onDown(10f,100f,5,20f,8f);drag.onMove(12f,40f);assertFalse(drag.isDragging());assertEquals(0,drag.onRelease()) }
}
