package io.github.lkyauto.lynkco.ui

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LynkCarStageDragStateTest {
    private class TestClock : MonotonicFrameClock {
        private var frame = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            delay(16)
            frame += 16_000_000L
            return onFrame(frame)
        }
    }

    @Test
    fun dragClampsToBothLimitsAndIgnoresInvalidRanges() = runTest {
        val state = LynkCarStageDragState(-1f, this, true)
        val events = mutableListOf<Float>()
        state.onProgressChanged = { events.add(it) }
        state.beginDrag()
        assertTrue(state.isDragging)
        state.dragBy(20f, 0f)
        state.dragBy(10f, -5f)
        assertTrue(events.isEmpty())
        state.dragBy(200f, 100f)
        runCurrent()
        assertEquals(1f, state.progress, 0.0001f)
        state.dragBy(-300f, 100f)
        runCurrent()
        assertEquals(0f, state.progress, 0.0001f)
        assertEquals(listOf(1f, 0f), events)
        state.endDrag(0f, 450f)
        runCurrent()
        assertFalse(state.isDragging)
    }

    @Test
    fun slowReleaseAndCancelUseTheProgressThreshold() = runTest {
        for ((value, expected) in listOf(0.3f to 0f, 0.38f to 0f, 0.39f to 1f, 0.9f to 1f)) {
            for (cancel in listOf(false, true)) {
                val state = LynkCarStageDragState(value, this, true)
                state.beginDrag()
                if (cancel) state.cancelDrag() else state.endDrag(0f, 450f)
                runCurrent()
                assertEquals(expected, state.progress, 0.0001f)
                assertFalse(state.isDragging)
            }
        }
    }

    @Test
    fun velocityWinsOverDistanceForBothDirections() = runTest {
        val state = LynkCarStageDragState(0.02f, this, true)
        state.beginDrag()
        state.endDrag(500f, 450f)
        runCurrent()
        assertEquals(1f, state.progress, 0.0001f)
        state.beginDrag()
        state.endDrag(-500f, 450f)
        runCurrent()
        assertEquals(0f, state.progress, 0.0001f)
    }

    @Test
    fun newDragInterruptsTheAnimatedTransition() = runTest {
        val state = LynkCarStageDragState(0f, CoroutineScope(coroutineContext + TestClock()), false)
        state.snapTo(1f)
        advanceTimeBy(112)
        val mid = state.progress
        assertTrue(mid > 0f && mid < 1f)
        state.beginDrag()
        advanceUntilIdle()
        assertEquals(mid, state.progress, 0.0001f)
        state.endDrag(-500f, 450f)
        advanceUntilIdle()
        assertEquals(0f, state.progress, 0.0001f)
    }

    @Test
    fun separateDispatchesAccumulateDisplacement() = runTest {
        val state = LynkCarStageDragState(0f, this, true)
        state.beginDrag()
        repeat(2) {
            state.dragBy(25f, 100f)
            runCurrent()
        }
        assertEquals(0.5f, state.progress, 0.0001f)
        state.endDrag(0f, 450f)
        runCurrent()
        assertEquals(1f, state.progress, 0.0001f)
    }

    @Test
    fun consecutiveMovesBeforeTheNextDispatchAccumulateDisplacement() = runTest {
        val state = LynkCarStageDragState(0f, this, true)
        state.beginDrag()
        state.dragBy(25f, 100f)
        state.dragBy(25f, 100f)
        runCurrent()
        assertEquals(0.5f, state.progress, 0.0001f)
    }

    @Test
    fun immediateReleaseUsesTheLastReportedDragPosition() = runTest {
        val state = LynkCarStageDragState(0f, this, true)
        var reported = 0f
        state.onProgressChanged = { reported = it }
        state.beginDrag()
        state.dragBy(60f, 100f)
        assertEquals(0.6f, reported, 0.0001f)
        state.endDrag(0f, 450f)
        runCurrent()
        assertEquals(1f, state.progress, 0.0001f)
    }

    @Test
    fun immediateCancelUsesTheLastReportedPositionOnSwipeUp() = runTest {
        val state = LynkCarStageDragState(1f, this, true)
        state.beginDrag()
        state.dragBy(-80f, 100f)
        state.cancelDrag()
        runCurrent()
        assertEquals(0f, state.progress, 0.0001f)
    }

    @Test
    fun animatedReleaseStartsAtTheLatestPositionInEitherDirection() = runTest {
        val state = LynkCarStageDragState(0f, CoroutineScope(coroutineContext + TestClock()), false)
        val events = mutableListOf<Float>()
        state.onProgressChanged = { events.add(it) }
        state.beginDrag()
        state.dragBy(20f, 100f)
        state.dragBy(40f, 100f)
        state.endDrag(0f, 450f)
        advanceUntilIdle()
        assertEquals(1f, state.progress, 0.0001f)
        assertTrue(events.zipWithNext().all { (a, b) -> a <= b })

        events.clear()
        state.beginDrag()
        repeat(3) { state.dragBy(-25f, 100f) }
        state.endDrag(0f, 450f)
        advanceUntilIdle()
        assertEquals(0f, state.progress, 0.0001f)
        assertTrue(events.zipWithNext().all { (a, b) -> a >= b })
    }

    @Test
    fun newGestureBeforeFirstFrameCannotBeOverwrittenByTheOldGesture() = runTest {
        val state = LynkCarStageDragState(0f, CoroutineScope(coroutineContext + TestClock()), false)
        state.beginDrag()
        state.dragBy(55f, 100f)
        state.endDrag(0f, 450f)
        state.beginDrag()
        state.dragBy(-30f, 100f)
        advanceUntilIdle()
        assertTrue(state.isDragging)
        assertEquals(0.25f, state.progress, 0.0001f)
        state.endDrag(0f, 450f)
        advanceUntilIdle()
        assertEquals(0f, state.progress, 0.0001f)
    }
}
