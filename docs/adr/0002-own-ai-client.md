# ADR 0002: The app's own AI client

Status: accepted. Where the code is: the `core.ai` row of [ARCHITECTURE.md](../../ARCHITECTURE.md).

## Context

Up to 0.2.1 the AI layer ran on Koog (1.4.0, four of its provider clients 1.4.0-beta). The app used
its provider clients, its agent loop and its chat memory, and worked around each of them. Before
replacing it, `AiWireTest` recorded what every provider was sent and what came of the answers. The
recordings showed failures the app could not fix from outside:

- Claude with thinking on failed at its first tool call, since the signature of its thinking was
  lost, and a redacted thinking block could not be read at all.
- Chats with Ollama never offered the model the library tools.
- An answer that broke off was stored as a finished one (chat completions and Ollama).
- Errors inside a stream surfaced as decoding errors instead of the server's words.
- Saved chats were a list of Koog's own message class.

It also brought an agent framework, Jackson, kotlin-reflect, a Ktor server and a second set of Ktor
modules into every package.

## Decisions

1. **One client per wire format, over the Ktor client the app already has.** No general framework:
   the app needs streamed text, tool calls, an image and token counts. Each client reads the JSON
   tolerantly by field, since "compatible" servers differ in what they send.
2. **Five formats, not three.** Google and Ollama also offer OpenAI-compatible endpoints, but
   Google's is in beta and maps a reasoning effort to other thinking budgets, and what Ollama's does
   with an effort on a model that cannot think is not documented. Both keep their own format.
3. **Reasoning is opaque.** `AiPart.Reasoning` holds what a client must send back unchanged within
   a turn. Nothing else reads it, and it is not stored.
4. **A stream ends with its whole reply or it throws.** Half an answer is shown, but never stored as
   a finished one.
5. **The formats are pinned by recordings** (`core/src/desktopTest/resources/ai-wire`), against
   hand-written answers after each provider's documentation. A change to what a provider is sent
   shows as a change to those files.

## Consequences

- A provider's new feature or breaking change is ours to follow. The recordings prove what is sent,
  not that a provider accepts it: that takes `LiveEndpointProbeTest`, which costs money.
- OpenAI, OpenCode Go and custom servers are sent the reasoning level the user chose. No model id
  says whether the model takes one, so a request refused with it is sent once more without
  (`ReasoningFallbackClient`): such a model answers at its own level, and the user is not told.
