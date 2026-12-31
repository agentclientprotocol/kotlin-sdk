package com.agentclientprotocol.common

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.InitialSessionConfigOption
import com.agentclientprotocol.model.McpServer
import kotlinx.serialization.json.JsonElement

@Deprecated("Use SessionCreationParameters instead")
public typealias SessionParameters = SessionCreationParameters

/**
 * Parameters passed when creating, loading, resuming, or forking a v1 session.
 *
 * [com.agentclientprotocol.agent.AgentSupport] implementations apply supported initial values before returning the
 * setup response and, for `session/load`, before replaying history. Return the resulting options. Ignore unknown ids
 * and invalid or disallowed values, reject unsupported value types with `-32602`, and do not send `config_option_update`
 * for these initial values. Omit boolean options unless the client advertised `session.configOptions.boolean` during
 * initialization.
 *
 * @property cwd the session's primary working directory
 * @property mcpServers MCP servers to connect for this session
 * @property additionalDirectories optional additional workspace roots for this session
 * @property configOptions initial option values in request order
 * @property _meta optional request metadata
 */
public class SessionCreationParameters @OptIn(UnstableApi::class) constructor(
    public val cwd: String,
    public val mcpServers: List<McpServer>,
    @property:UnstableApi
    public val additionalDirectories: List<String>? = null,
    @property:UnstableApi
    public val configOptions: List<InitialSessionConfigOption> = emptyList(),
    public val _meta: JsonElement? = null,
)