package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.QuotaStatusUpdateNotification

/**
 * **UNSTABLE**
 *
 * Handler for `quota/status_update` notifications sent by the agent.
 */
@UnstableApi
public fun interface QuotaStatusUpdateHandler {
    /**
     * Handles a full quota pools snapshot reported by the agent. Notifications arrive in wire order, so each
     * snapshot replaces the previous one.
     */
    public suspend fun onQuotaStatusUpdate(notification: QuotaStatusUpdateNotification)
}
