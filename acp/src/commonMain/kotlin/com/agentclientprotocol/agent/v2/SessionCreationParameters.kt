package com.agentclientprotocol.agent.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.v2.InitialSessionConfigOption
import com.agentclientprotocol.model.v2.McpServer
import kotlinx.serialization.json.JsonElement

/**
 * **UNSTABLE**
 *
 * What `session/new`, `session/resume`, or `session/fork` was asked for.
 *
 * Separate from the v1 [com.agentclientprotocol.common.SessionCreationParameters] because v2 has its own
 * `McpServer` and [InitialSessionConfigOption] model; its `value` is a union.
 *
 * [AgentSupport] implementations apply supported values before returning the setup response and, for
 * `session/resume`, before replaying history. Return the resulting options. Ignore unknown ids and invalid or
 * disallowed values, reject unsupported value types with `-32602`, and do not send `config_option_update` for these
 * initial values.
 *
 * @property cwd the session's primary working directory
 * @property mcpServers MCP servers to connect for this session
 * @property additionalDirectories optional additional workspace roots for this session
 * @property configOptions initial option values in request order
 * @property _meta optional request metadata
 */
@UnstableApi
public class SessionCreationParameters(
    public val cwd: String,
    public val mcpServers: List<McpServer> = emptyList(),
    public val additionalDirectories: List<String> = emptyList(),
    public val configOptions: List<InitialSessionConfigOption> = emptyList(),
    public val _meta: JsonElement? = null,
)
