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
 * @property cwd the session's primary working directory
 * @property mcpServers MCP servers to connect for this session
 * @property additionalDirectories optional additional workspace roots for this session
 * @property _meta optional request metadata
 * @property configOptions initial option values in request order. The implementation must apply supported values
 * before the setup response and before replaying history on resume. The response must report resulting values.
 * Ignore unknown ids and invalid or disallowed values, reject unsupported value types with `-32602`, and do not
 * send `config_option_update` for these initial values.
 */
public class SessionCreationParameters @OptIn(UnstableApi::class) constructor(
    public val cwd: String,
    public val mcpServers: List<McpServer>,
    @property:UnstableApi
    public val additionalDirectories: List<String>? = null,
    public val _meta: JsonElement? = null,
    @property:UnstableApi
    public val configOptions: List<InitialSessionConfigOption> = emptyList(),
)