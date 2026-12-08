# Spec vocabulary for the session-opening calls and the history/live boundary

**Sources checked:** `agent-client-protocol` @ `1041d6c7` (2026-12-08, `pull --ff-only` OK); `rust-sdk` @ `1e6f090` (2026-12-07, `pull --ff-only` OK). Paths are repo-relative to the spec checkout unless marked "rust".
**Confidence:** high. Verbatim greps across `docs/`, `schema/`, and the Rust `src/`. Subagents are stable v1 now (RFD Completed), so `docs/protocol/v1/subagents.mdx` is the normative page.

## Answer

1. **The spec has no collective name in v1.** The page is titled "Session Setup" (`description: "Creating and loading sessions"`) and the headings are "Creating a session", "Loading sessions", "Resuming sessions". Prose says a session is "created, loaded or resumed". v2 has the only collective noun for the responses: **"setup response"** (`session/new` and `session/resume` responses). It is not applied to load or fork. The Rust SDK calls the result of these calls **`SessionSetup`** and the response its `response` field.
2. **"Freshness boundary" is a verbatim spec phrase, but only in the RFD.** It appears in `docs/rfds/subagents.mdx` (stage Completed), never in `docs/protocol/**` or the schemas. The normative v1 page says **"The successful response is the boundary"**. Words used: "historical" / "history" (before) and "current" / "live" (after). v2 swaps the boundary to `replay_complete`.
3. **No "subagent setup" for a child becoming usable.** v1 says "announce" / "announcing `subagent_update`". The only "set up" is negative: "The Client did not set up the child". "Setup" always means the root session's setup.

## Terms

| Term | Exact quote | file:line | Stable/unstable |
|---|---|---|---|
| Session Setup (page, whole group) | `title: "Session Setup"`, `description: "Creating and loading sessions"` | `docs/protocol/v1/session-setup.mdx:2-3` | stable v1 |
| "session setup" as a phase | "Clients **MUST** first complete the [initialization](/protocol/v1/initialization) phase and [session setup](/protocol/v1/session-setup)." | `docs/protocol/v1/prompt-turn.mdx:8` | stable v1 |
| "created, loaded or resumed" | "A session is active once it is created, loaded or resumed on the connection, until it is closed." | `docs/protocol/v1/error.mdx:53` | stable v1 |
| "create a session" | "Before creating a session, Clients **MUST** first complete the initialization phase" | `docs/protocol/v1/session-setup.mdx:8` | stable v1 |
| Headings | `## Creating a session` / `## Loading sessions` / `## Resuming sessions` | `docs/protocol/v1/session-setup.mdx:47,85,205` | stable v1 |
| End of setup | "Ready for prompts" (diagram note after all three calls) | `docs/protocol/v1/session-setup.mdx:42` | stable v1 |
| "setup response" (collective, v2) | "since a setup response replaces the Client's command list" (for `session/new` and `session/resume` responses) | `docs/protocol/v2/slash-commands.mdx:12`; also `docs/protocol/v2/session-config-options.mdx:10`, `docs/protocol/v2/migration.mdx:912` | v2 (SDK: unstable) |
| "ordinary session setup" (parent vs child) | "The referenced session must already be known to the Client through ordinary session setup or a `subagent_update` announcement." | `docs/protocol/v1/schema.mdx:5990-5992`; `docs/protocol/v1/tool-calls.mdx:349-350` | stable v1 |
| "active" (v2 post-response state) | "a session is **active** from a successful `session/new` or `session/resume` until `session/close`"; "A session that was not active before the request becomes active with the successful response" | `docs/protocol/v2/session-setup.mdx:50,381` | v2 |
| Boundary, normative v1 | "**`session/load`.** The successful response is the boundary. The `capabilities` and `state` in a `subagent_update` that arrives before the response are historical. [...] The Agent sends the current `capabilities` and `state` after the response." | `docs/protocol/v1/subagents.mdx:508` | stable v1 (also `docs/protocol/v1/draft/subagents.mdx:521`) |
| "freshness boundary" (verbatim) | "**When replay is requested**, the successful response is the freshness boundary for child work-state and mutation-capability snapshots in v1. In v2 the boundary is the parent's `replay_complete`." | `docs/rfds/subagents.mdx:1023-1025`; also `:1256`, `:1351`, `:1398`, `:1730` | RFD **Completed** (`docs/docs.json:273`); not in docs or schema |
| "fresh" | "Delayed historical child state must not be sent after that boundary as if it were fresh activity." | `docs/rfds/subagents.mdx:989-990` | RFD Completed |
| "historical" / "current" | "Before the response, these snapshots are historical. [...] Current snapshots are sent after the response." | `docs/rfds/subagents.mdx:1027-1030` | RFD Completed |
| "current" for resume | "Nothing is replayed, so every `subagent_update` and every child update is current. They can arrive before or after the response." | `docs/protocol/v1/subagents.mdx:507` | stable v1 |
| "current" vs "history" rules | "Which `subagent_update` notifications are current depends on the request" | `docs/protocol/v1/subagents.mdx:505` | stable v1 |
| "live" | "A new request for a child is live. The Agent can send it once the child and its ancestors are announced." | `docs/protocol/v1/subagents.mdx:532` | stable v1 |
| "live" updates during replay | "Other live updates for a child can arrive during the replay" | `docs/protocol/v1/subagents.mdx:533` | stable v1 |
| "live" vs "history replay" in v1 prompt-turn | "During history replay, compaction updates and summary chunks follow the same semantics as live delivery." | `docs/protocol/v1/prompt-turn.mdx:496-497` | stable v1 |
| "replay" before response | "When **all** the conversation entries have been streamed to the Client, the Agent **MUST** respond to the original `session/load` request." | `docs/protocol/v1/session-setup.mdx:191` | stable v1 |
| "replay" (v2 boundary) | "The Agent **MUST** send `replay_complete` exactly once [...] after the last replayed update and before the response." Also "`replay_complete` does not make the session active." | `docs/protocol/v2/session-setup.mdx:368,381` | v2 |
| v2 "history" / "live" | "each `session/update` it sends for that session **MUST** be replayed history. The Agent holds every other update" | `docs/protocol/v2/session-setup.mdx:373` | v2 |
| v2 `session/new` ordering | "Updates may arrive before or after the `session/new` response." | `docs/protocol/v2/session-setup.mdx:100-101`; `schema/v2/schema.unstable.json:4552` (NewSessionResponse); `schema/v2/schema.json:3660` | v2 |
| Child "announce" | "The Agent **MUST** send the announcing `subagent_update` before any request or notification that carries the child's `sessionId`." | `docs/protocol/v1/subagents.mdx:88` | stable v1 |
| Child "set up" (negative) | "The Client did not set up the child, so the Agent reports the child's context" | `docs/protocol/v1/subagents.mdx:212` | stable v1 |
| Child is not "active" | "A child session is not active in this sense. The Client does not create, resume, or close it. The Agent announces it with `subagent_update`" | `docs/protocol/v2/session-setup.mdx:54` | v2 |
| Rust SDK: `SessionSetup` | "The response is the complete, operation-specific setup response"; `pub struct SessionSetup { pub session, pub response }` "The complete response of the request that set the session up." | rust `src/agent-client-protocol/src/session/v2.rs:799-820` (used by `start_session`, `fork`, `resume` at `:356,539,718`) | v2 helper |
| Rust SDK: replay | "replay notifications sent before the response are kept on the restored ..." (no history/live term) | rust `src/agent-client-protocol/src/session.rs:198,387,527` | v1 |

Schema descriptions: `NewSessionResponse`, `LoadSessionResponse`, `ResumeSessionResponse` say only "Response from creating a new session" / "loading an existing session" / "resuming an existing session" (v1 `schema/v1/schema.json`). `ForkSessionResponse` says "Response from forking an existing session" (unstable only). No schema description uses "setup", "open", "live" or "boundary" for the v1 pair. v2 `ResumeSessionResponse` adds "current `state_update`".

## Conclusion

- **`SetupResponse` fits best.** It matches the spec's own collective noun ("setup response", v2) and the page name "Session Setup". The Rust SDK uses `SessionSetup` + `response` for the same thing. Caveat: v1 never names the responses collectively, and v2's "setup response" covers only new and resume.
- **`SessionResponse` is not spec vocabulary.** The spec never uses "open/opened" or "establish" for session creation, and "created, loaded or resumed" is the nearest verb set.
- **`Live` and `Ready` are only half-matches.** "live" and "current" do appear as the post-boundary words, with "historical"/"history" before it. But "Live" would name the point after the response, while the marker also carries the response. "Ready" has weak support: only "Ready for prompts" in a diagram. If the name should denote the boundary itself, "boundary" (v1 `subagents.mdx:508`) and the RFD-only "freshness boundary" are the verbatim words. For a child, "subagent setup" doesn't exist: the spec says "announce" and "announced".

## Open questions

None.
