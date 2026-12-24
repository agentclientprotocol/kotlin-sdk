@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.samples.subagents.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.BaseClientSession
import com.agentclientprotocol.client.SubagentOperations
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.serialization.json.JsonElement

/**
 * The operations of any session in the client's tree, the root or a subagent. The subclasses differ in how they find
 * their session in the call's context and how they show its `Setup`: [RootClientSessionOperations] and
 * [SubagentClientSessionOperations].
 *
 * Scenarios in this file, numbered as its section comments:
 * - 2. operations that implement [SubagentOperations], so that their session can have subagents;
 * - 3. a parent's stream: announcements and patches of its subagents, and links to them;
 * - 8. the history that `session/load` replays, before [SessionEvent.Setup];
 * - 11. the replayed subagents of each session, shown at its `Setup`.
 *
 * @property view shows the operations' events
 * @property user answers permission requests
 */
internal abstract class TreeClientSessionOperations<S : BaseClientSession>(
    protected val view: ClientTranscript,
    private val user: ScriptedUser,
    private val fallbackSessionId: SessionId? = null,
) : ClientSessionOperations, SubagentOperations {
    /**
     * Whether this stream's `Setup` was delivered. Only `notify` reads and writes it, and the calls of one stream come
     * one at a time.
     */
    private var setupDelivered = false

    /**
     * The session of the current call, read from its coroutine context.
     */
    protected abstract suspend fun session(): S

    /**
     * The id of the session these operations serve. Before a `session/load` replay the root session does not exist
     * yet, so the root operations get it from the opening call instead.
     */
    private suspend fun sessionId(): SessionId = fallbackSessionId ?: session().sessionId

    /**
     * Shows the [SessionEvent.Setup] of [session].
     */
    protected abstract fun showSetup(session: S)

    /*
     * 11. The replayed tree, at each `Setup`
     *
     * At a parent's `Setup`, the client has set up every subagent announced in the parent's stream before the
     * opening call's answer, and after a load it has just dropped what their history said about their state and
     * grant. Later patches aren't applied yet. So `subagents` and their getters are exact here, for the parent's own
     * subagents. Deeper ones get their turn at their own parent's `Setup`, whose stream runs on its own.
     */
    private fun showSubagentsAtSetup(session: S) {
        for (subagent in session.subagents) {
            view.show(subagent.sessionId, "at setup: ${subagent.describe()}, under ${session.sessionId.value}")
        }
    }

    /*
     * 2. Operations that support subagents
     *
     * The client checks for `SubagentOperations` when the agent announces a subagent of a session. The subagent's
     * operations implement it too, for the subagents it announces in turn. Without it, the subagent's updates and
     * requests go nowhere useful: see the Failure section of `SubagentOperations`.
     *
     * The subagent's events wait until this returns, and so do the parent's later events: it must not wait for one of
     * them. Inside the returned operations, the context gives the subagent's session.
     */
    override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations =
        SubagentClientSessionOperations(sessionId, view, user)

    /*
     * 3. A parent's stream
     *
     * A `subagent_update` on this stream announces a subagent or patches it. Inside `notify`, the parent's `subagents`
     * and the getters of each subagent reflect every event delivered so far, including this one, so the client reads
     * the subagent from there.
     */
    override suspend fun notify(event: SessionEvent) {
        when (event) {
            is SessionEvent.Setup -> {
                setupDelivered = true
                val session = session()
                showSetup(session)
                showSubagentsAtSetup(session)
            }

            is SessionEvent.Update -> if (setupDelivered) showUpdate(session(), event.update) else showHistory(event.update)
        }
    }

    /*
     * 8. History, before `Setup`
     *
     * The updates before `Setup` came before the answer of the call that opened the root: here the history that
     * `session/load` replays. While the `loadSession` overload that takes the operations up front delivers it, the
     * root's `ClientSession` doesn't exist yet, so the context has no root session, and the `capabilities` and `state`
     * of a replayed subagent are held back and then dropped. So show the update itself.
     */
    private suspend fun showHistory(update: SessionUpdate) {
        view.show(sessionId(), "history: ${update.describe()}", update)
    }

    private fun showUpdate(parent: BaseClientSession, update: SessionUpdate) {
        if (update !is SessionUpdate.SubagentUpdate) {
            view.show(parent.sessionId, update.describe(), update)
            return
        }
        val child = parent.subagents.firstOrNull { it.sessionId == update.sessionId }
        val text = if (child != null) "subagent ${child.describe()}" else "update of unknown ${update.sessionId.value}"
        view.show(parent.sessionId, text, update)
    }

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse = user.askPermission(session(), toolCall, permissions)
}
