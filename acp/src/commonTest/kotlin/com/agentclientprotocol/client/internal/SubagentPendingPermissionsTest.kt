package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.IdleStopReason
import com.agentclientprotocol.model.StateUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rules by which a subagent's permission requests are answered `cancelled`: a live `idle` with `cancelled`, a
 * cancel by the client, and a close.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class SubagentPendingPermissionsTest {

    @Test
    fun `without a cancel or a close the app's answer is the response`() = runTest {
        val permissions = SubagentPendingPermissions()
        val request = request(permissions)

        request.assertWaitingInApp()
        request.assertAnsweredByUser()
    }

    @Test
    fun `a live idle with cancelled answers the pending requests and later requests reach the app`() = runTest {
        val permissions = SubagentPendingPermissions()
        permissions.onState(StateUpdate.Running(), live = true)
        val first = request(permissions)
        val second = request(permissions)

        permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = true)

        first.assertCancelledInApp()
        second.assertCancelledInApp()
        val later = request(permissions)
        later.assertWaitingInApp()
        later.assertAnsweredByUser()
    }

    @Test
    fun `a live idle with cancelled answers the pending requests without any cancel by the client`() = runTest {
        for (previous in listOf(null, StateUpdate.Running(), StateUpdate.RequiresAction(), StateUpdate.Unknown())) {
            val permissions = SubagentPendingPermissions()
            if (previous != null) permissions.onState(previous, live = true)
            val request = request(permissions)

            permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = true)

            request.assertCancelledInApp("after $previous")
        }
    }

    @Test
    fun `any other live state leaves the pending requests alone`() = runTest {
        val states = listOf(
            StateUpdate.Idle(),
            StateUpdate.Idle(stopReason = IdleStopReason.EndTurn),
            StateUpdate.Idle(stopReason = IdleStopReason.Error(null)),
            StateUpdate.Idle(stopReason = IdleStopReason.Refusal),
            StateUpdate.Running(),
            StateUpdate.RequiresAction(),
            StateUpdate.Unknown(),
            StateUpdate.Other("paused"),
            null,
        )
        for (state in states) {
            val permissions = SubagentPendingPermissions()
            permissions.onState(StateUpdate.Running(), live = true)
            val request = request(permissions)

            permissions.onState(state, live = true)

            request.assertWaitingInApp("$state")
            request.assertAnsweredByUser("$state")
        }
    }

    @Test
    fun `cancel by the client answers the pending requests whatever the state`() = runTest {
        val states = listOf(
            "never reported" to emptyList(),
            "running" to listOf(StateUpdate.Running()),
            "requires_action" to listOf(StateUpdate.RequiresAction()),
            "idle" to listOf(StateUpdate.Idle(stopReason = IdleStopReason.EndTurn)),
            "unknown" to listOf(StateUpdate.Unknown()),
            "unconfirmed" to listOf(null),
        )
        for ((name, reported) in states) {
            val permissions = SubagentPendingPermissions()
            reported.forEach { permissions.onState(it, live = true) }
            val first = request(permissions)
            val second = request(permissions)

            permissions.onClientCancel()

            first.assertCancelledInApp(name)
            second.assertCancelledInApp(name)
        }
    }

    @Test
    fun `after cancel by the client later requests reach the app whatever the state`() = runTest {
        val states = listOf(
            "never reported" to emptyList(),
            "running" to listOf(StateUpdate.Running()),
            "requires_action" to listOf(StateUpdate.RequiresAction()),
            "idle" to listOf(StateUpdate.Idle(stopReason = IdleStopReason.EndTurn)),
            "idle with cancelled" to listOf(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled)),
            "unknown" to listOf(StateUpdate.Unknown()),
            "unconfirmed" to listOf(null),
            "unrecognized" to listOf(StateUpdate.Other("paused")),
        )
        for ((name, reported) in states) {
            val permissions = SubagentPendingPermissions()
            reported.forEach { permissions.onState(it, live = true) }
            val pending = request(permissions)

            permissions.onClientCancel()

            pending.assertCancelledInApp(name)
            val later = request(permissions)
            later.assertWaitingInApp(name)
            later.assertAnsweredByUser(name)
        }
    }

    @Test
    fun `a request pending when requires_action arrives is answered by a later cancel by the client`() = runTest {
        val permissions = SubagentPendingPermissions()
        permissions.onState(StateUpdate.Running(), live = true)
        val request = request(permissions)

        permissions.onState(StateUpdate.RequiresAction(), live = true)
        request.assertWaitingInApp()
        permissions.onClientCancel()

        request.assertCancelledInApp()
    }

    @Test
    fun `a request that arrives after a cancel by the client is answered by the next one`() = runTest {
        val permissions = SubagentPendingPermissions()
        permissions.onState(StateUpdate.Running(), live = true)
        permissions.onClientCancel()
        val request = request(permissions)
        request.assertWaitingInApp()

        permissions.onClientCancel()

        request.assertCancelledInApp()
    }

    @Test
    fun `a state that is not live does not answer the pending requests`() = runTest {
        val permissions = SubagentPendingPermissions()
        permissions.onState(StateUpdate.Running(), live = true)
        val pending = request(permissions)

        permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)
        pending.assertWaitingInApp("a held back idle with cancelled is not applied")

        permissions.onClientCancel()
        pending.assertCancelledInApp()
    }

    @Test
    fun `a held back idle with cancelled answers the requests pending at its arrival when the parent's answer follows a resume`() =
        runTest {
            val permissions = SubagentPendingPermissions()
            permissions.onState(StateUpdate.Running(), live = false)
            val first = request(permissions)
            permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)
            val second = request(permissions)
            permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)
            val later = request(permissions)
            first.assertWaitingInApp("before the answer")
            second.assertWaitingInApp("before the answer")

            permissions.onOpened(applyHeld = true)

            first.assertCancelledInApp("set aside by the first idle")
            second.assertCancelledInApp("set aside by the second idle")
            later.assertWaitingInApp("arrived after the last idle")
            later.assertAnsweredByUser()
        }

    @Test
    fun `a held back idle with cancelled still answers its requests after a later held back state`() = runTest {
        val permissions = SubagentPendingPermissions()
        val pending = request(permissions)
        permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)
        permissions.onState(StateUpdate.Running(), live = false)
        val later = request(permissions)

        permissions.onOpened(applyHeld = true)

        pending.assertCancelledInApp()
        later.assertWaitingInApp("the work that runs again")
        later.assertAnsweredByUser()
    }

    @Test
    fun `a held back idle with cancelled is dropped after a load and its requests stay answerable`() = runTest {
        for (end in listOf("cancel by the client", "close", "live idle with cancelled")) {
            val permissions = SubagentPendingPermissions()
            val pending = request(permissions)
            permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)
            val later = request(permissions)

            permissions.onOpened(applyHeld = false)
            pending.assertWaitingInApp("$end: the history's idle answers nothing")
            later.assertWaitingInApp(end)

            when (end) {
                "cancel by the client" -> permissions.onClientCancel()
                "close" -> permissions.close()
                else -> permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = true)
            }
            pending.assertCancelledInApp(end)
            later.assertCancelledInApp(end)
        }
    }

    @Test
    fun `requests set aside by a held back idle are still answered by an earlier cancel or close`() = runTest {
        for (end in listOf("cancel by the client", "close")) {
            val permissions = SubagentPendingPermissions()
            val pending = request(permissions)
            permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = false)

            if (end == "close") permissions.close() else permissions.onClientCancel()

            pending.assertCancelledInApp(end)
            permissions.onOpened(applyHeld = true)
            request(permissions).let { if (end == "close") it.assertCancelledWithoutApp(end) else it.assertWaitingInApp(end) }
        }
    }

    @Test
    fun `close answers the pending and every later request even after a live state`() = runTest {
        val permissions = SubagentPendingPermissions()
        permissions.onState(StateUpdate.Running(), live = true)
        val first = request(permissions)
        val second = request(permissions)

        permissions.close()

        first.assertCancelledInApp()
        second.assertCancelledInApp()
        request(permissions).assertCancelledWithoutApp("after close")

        permissions.onState(StateUpdate.Running(), live = true)
        request(permissions).assertCancelledWithoutApp("after a live running")
        permissions.onState(StateUpdate.Idle(stopReason = IdleStopReason.Cancelled), live = true)
        request(permissions).assertCancelledWithoutApp("after a live idle with cancelled")
        permissions.onOpened(applyHeld = false)
        permissions.onClientCancel()
        request(permissions).assertCancelledWithoutApp("after a cancel by the client")
    }

    private fun TestScope.request(permissions: SubagentPendingPermissions): Request {
        val request = Request(this)
        request.result = backgroundScope.async {
            permissions.answerUnlessCancelled(cancelledAnswer = { CANCELLED }) { request.answerInApp() }
        }
        runCurrent()
        return request
    }

    /**
     * One permission request: the app's handler waits for the user until [userAnswer] completes.
     */
    private class Request(private val scope: TestScope) {
        lateinit var result: Deferred<String>
        val userAnswer = CompletableDeferred<String>()
        var appCalls = 0
        var appHandlerEnded = false

        suspend fun answerInApp(): String {
            appCalls++
            try {
                return userAnswer.await()
            } finally {
                appHandlerEnded = true
            }
        }

        fun assertWaitingInApp(case: String = "") {
            scope.runCurrent()
            assertEquals(1, appCalls, "the request reached the app once $case")
            assertFalse(result.isCompleted, "the request is still waiting for the user $case")
        }

        suspend fun assertAnsweredByUser(case: String = "") {
            userAnswer.complete(ALLOWED)
            scope.runCurrent()
            assertEquals(ALLOWED, result.await(), "the user's answer is the response $case")
            assertEquals(1, appCalls, case)
        }

        suspend fun assertCancelledInApp(case: String = "") {
            scope.runCurrent()
            assertTrue(result.isCompleted, "the request was answered $case")
            assertEquals(CANCELLED, result.await(), case)
            assertTrue(appHandlerEnded, "the app's handler was cancelled $case")
            assertUserCannotAnswer(case)
        }

        suspend fun assertCancelledWithoutApp(case: String = "") {
            scope.runCurrent()
            assertTrue(result.isCompleted, "the request was answered $case")
            assertEquals(CANCELLED, result.await(), case)
            assertEquals(0, appCalls, "the request never reached the app $case")
            assertUserCannotAnswer(case)
        }

        private suspend fun assertUserCannotAnswer(case: String) {
            userAnswer.complete(ALLOWED)
            scope.runCurrent()
            assertEquals(CANCELLED, result.await(), "a late user answer is not a second response $case")
        }
    }

    private companion object {
        const val CANCELLED = "cancelled"
        const val ALLOWED = "allowed"
    }
}
