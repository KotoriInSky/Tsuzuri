package io.github.kotoriinsky.tsuzuri.core.gesture

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FanHomeArbiterTest {

    @Test
    fun ordinaryHomeSwipeIsNeverBlocked() {
        assertFalse(FanHomeArbiter.blocksRecents(ownsGesture = false, takenAtMs = 0L, nowMs = 10_000L))
    }

    @Test
    fun recentsIsBlockedWhileTheFanOwnsTheTouch() {
        assertTrue(FanHomeArbiter.blocksRecents(ownsGesture = true, takenAtMs = 1_000L, nowMs = 9_000L))
    }

    @Test
    fun lateRequestFromAFastFlickIsStillBlocked() {
        assertTrue(FanHomeArbiter.blocksRecents(ownsGesture = false, takenAtMs = 1_000L, nowMs = 1_040L))
    }

    @Test
    fun blockExpiresSoLaterHomeSwipesWork() {
        val after = 1_000L + FanHomeArbiter.GRACE_MS
        assertFalse(FanHomeArbiter.blocksRecents(ownsGesture = false, takenAtMs = 1_000L, nowMs = after))
    }

    @Test
    fun systemWinsOnlyWithinTheSameTouch() {
        assertTrue(FanHomeArbiter.systemWon(homeStartedAtMs = 1_010L, downAtMs = 1_000L))
        assertFalse(FanHomeArbiter.systemWon(homeStartedAtMs = 900L, downAtMs = 1_000L))
        assertFalse(FanHomeArbiter.systemWon(homeStartedAtMs = 0L, downAtMs = 0L))
    }
}
