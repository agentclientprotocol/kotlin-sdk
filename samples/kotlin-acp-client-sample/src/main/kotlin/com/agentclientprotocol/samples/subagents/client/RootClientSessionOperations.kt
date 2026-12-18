@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.samples.subagents.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientSession
import com.agentclientprotocol.client.clientSession
import com.agentclientprotocol.model.SessionId
import kotlinx.coroutines.currentCoroutineContext

/**
 * The operations of the root session. They get the root's updates outside a prompt turn; during a turn those come
 * through the prompt's flow instead, see `runSubagentsClient`.
 */
internal class RootClientSessionOperations(
    view: ClientTranscript,
    user: ScriptedUser,
    sessionId: SessionId? = null,
) : TreeClientSessionOperations<ClientSession>(view, user, sessionId) {
    override suspend fun session(): ClientSession = currentCoroutineContext().clientSession

    override fun showSetup(session: ClientSession) {
        view.show(session.sessionId, "session set up")
    }
}
