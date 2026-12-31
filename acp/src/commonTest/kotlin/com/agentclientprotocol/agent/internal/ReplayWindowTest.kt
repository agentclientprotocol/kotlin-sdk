package com.agentclientprotocol.agent.internal

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReplayWindowTest {
    @Test
    fun `a send in an open window is history and the response waits for it`() = runTest {
        val window = ReplayWindow(open = true)

        lateinit var waiter: Job
        val isLive = window.send { isLive ->
            waiter = launch(start = CoroutineStart.UNDISPATCHED) { window.awaitHistorySends() }
            assertFalse(waiter.isCompleted, "the wait must not end while a history send runs")
            isLive
        }
        assertFalse(isLive)

        runCurrent()
        assertTrue(waiter.isCompleted)
        assertTrue(window.isOpen)
    }

    @Test
    fun `a send started while the window is closing waits for it to close and is live`() = runTest {
        val window = ReplayWindow(open = true)
        window.awaitHistorySends()

        val sent = async { window.send { isLive -> isLive } }
        runCurrent()
        assertFalse(sent.isCompleted)

        window.close()
        assertTrue(sent.await())
        assertFalse(window.isOpen)
    }

    @Test
    fun `close runs the deferred starts once and later ones run at once`() = runTest {
        val window = ReplayWindow(open = true)
        val started = mutableListOf<String>()

        window.runAfterClose { started += "first" }
        window.runAfterClose { started += "second" }
        assertEquals(emptyList(), started)

        window.close()
        window.close()
        assertEquals(listOf("first", "second"), started)

        window.runAfterClose { started += "third" }
        assertEquals(listOf("first", "second", "third"), started)
    }

    @Test
    fun `a window closed at construction sends live and runs starts at once`() = runTest {
        val window = ReplayWindow(open = false)
        assertFalse(window.isOpen)

        assertTrue(window.send { isLive -> isLive })
        window.awaitHistorySends()

        var started = false
        window.runAfterClose { started = true }
        assertTrue(started)
    }
}
