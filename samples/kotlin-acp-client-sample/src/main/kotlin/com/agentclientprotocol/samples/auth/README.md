# auth

The `auth/status` query, asked without a session.

- Protocol: v1 and v2.
- Needs: nothing.
- Package: `com.agentclientprotocol.samples.auth`.

## What it shows

`AuthStatusApp.kt` extends the v1 and the v2 echo agents to advertise and answer `auth/status`, then queries both from
a client. Each flow initializes the connection and asks for the status without creating a session or sending a prompt.

The v1 `auth/status` API is stable; the v2 flow needs `@OptIn(UnstableApi::class)`. The SDK side, including
`auth/status_update` notifications, is described in the
[Authentication status](../../../../../../../../../README.md#authentication-status) section of the repository README.

## How to run

From the repository root:

```bash
./gradlew :samples:kotlin-acp-client-sample:runAuthStatus
```

Set `SAMPLE_AGENT_API_KEY` before the run to see the agents report `state=authenticated` with one configured account.
Without it, they report `state=unauthenticated` and no accounts.

## Files

- [`AuthStatusApp.kt`](AuthStatusApp.kt): the agents with their status handlers, and the v1 and v2 client queries.

It builds on the agents of the [simple](../simple/README.md) and [v2](../v2/README.md) packages.
