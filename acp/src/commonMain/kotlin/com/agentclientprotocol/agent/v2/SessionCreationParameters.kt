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
 * @property configOptions initial values in request order. The implementation must apply supported values before
 * the setup response and before replaying history on resume. The response must report resulting values. Ignore
 * unknown ids and invalid or disallowed values, reject unsupported value types with `-32602`, and do not send
 * `config_option_update` for these initial values.
 */
@UnstableApi
public class SessionCreationParameters(
    public val cwd: String,
    public val mcpServers: List<McpServer> = emptyList(),
    public val additionalDirectories: List<String> = emptyList(),
    public val _meta: JsonElement? = null,
    public val configOptions: List<InitialSessionConfigOption> = emptyList(),
)
