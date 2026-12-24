# InfraMesh Worker Example

> Reference implementations for building AI inference Worker nodes for the InfraMesh distributed AI inference network.

`infra-worker` provides reference implementations showing how to build **Worker nodes** using the `infra-node` SDK.

A Worker is responsible for executing AI inference using a configured AI runtime or provider.

This repository demonstrates blocking, streaming, and tool-capable Worker implementations and can be used as a starting point for building custom InfraMesh Workers.

---

# Overview

InfraMesh separates platform management, routing decisions, and inference execution into independent responsibilities.

```text
                       Client
                          │
                          ▼
                 +------------------+
                 |  Infra Console   |
                 |  Control Plane   |
                 |  + Orchestration |
                 +---------+--------+
                           |
                    Routing Strategy
                           |
              +------------+------------+
              |                         |
              | Router-based            | Built-in
              | Routing                 | Routing
              ▼                         |
      +---------------+                 |
      | Infra Router  |                 |
      | Worker Select |                 |
      +-------+-------+                 |
              |                         |
              | workerId                |
              +------------+------------+
                           |
                           ▼
                  +----------------+
                  |  Infra Worker  |
                  |   Inference    |
                  +-------+--------+
                          |
                          ▼
                     AI Runtime
```

Each component has a clear responsibility:

- **Console** manages the platform, determines eligible Workers, applies routing strategies, and orchestrates inference requests.
- **Router** optionally selects a Worker when routing is delegated to a Router node.
- **Worker** performs the actual AI inference.
- **infra-node** defines the common SDK, DTOs, health contracts, authentication support, node integration specifications, and the Outbound Connection SDK used by both Workers and Routers.

A Router is not required for every Worker invocation.

With built-in routing strategies, Console can select and invoke a Worker directly.

The Worker does **not perform routing decisions**.

It receives an inference request from an authorized caller and executes it using its configured AI runtime.

---

# infra-node Dependency

Worker implementations should depend on the **InfraMesh Node SDK (`infra-node`)**.

The SDK provides common components and contracts required to participate in the InfraMesh network, including:

- `WorkerRequest`
- Worker response contracts
- Chat messages and options
- Tool-related request and response contracts
- Node health contracts
- CPU and memory monitoring
- NVIDIA GPU monitoring
- API key authentication
- Servlet and reactive integrations
- Common node configuration
- Outbound Connection SDK — the persistent Console connection (WebSocket client, authentication, heartbeat, reconnect, lifecycle) used in OUTBOUND mode

The SDK is published to Maven Central as `io.github.inframeshai:inframesh-node`.

```gradle
dependencies {
    implementation 'io.github.inframeshai:inframesh-node:0.1.14'
}
```

Custom Worker implementations should use the contracts provided by `infra-node` rather than defining incompatible request, response, health, or authentication specifications.

```text
                    infra-node
                        │
                Worker Protocol
                        │
              ┌─────────┴─────────┐
              │                   │
              ▼                   ▼
           Console             Worker
```

The installed `infra-node` version is the source of truth for the Worker protocol.

---

# Worker Responsibilities

An InfraMesh Worker is responsible for:

- Receiving inference requests
- Executing AI inference
- Connecting to AI runtimes or providers
- Translating InfraMesh requests into runtime-specific requests
- Translating runtime responses into InfraMesh responses
- Returning completed inference responses
- Streaming responses when supported
- Forwarding tool-related information when supported
- Reporting node health
- Reporting runtime resource information
- Exposing runtime and model capabilities

Workers do **not**:

- Select other Workers
- Perform routing
- Decide routing strategies
- Discover other Workers
- Invoke Router nodes
- Manage Teams or Organizations
- Access Console infrastructure state
- Manage InfraMesh infrastructure

Those responsibilities remain outside the Worker.

---

# Worker Interface

A Worker implementation can expose the following capabilities:

```text
Worker
├── Health
│
├── Invoke
│
└── Stream (optional)
```

`health` and `invoke` form the basic Worker integration.

`stream` can additionally be implemented when the Worker runtime and application stack support streaming inference.

Conceptually:

```text
Console / Authorized Client
           │
           ▼
        Worker
           │
    ┌──────┼──────┐
    │      │      │
    ▼      ▼      ▼
 Health  Invoke  Stream
```

---

# Health

Workers expose runtime health information through the common health contract provided by `infra-node`.

```http
GET /api/v1/health
```

Infra Console can periodically call this endpoint to determine whether the Worker is available and collect runtime information.

```text
Infra Console
      │
      │ GET /api/v1/health
      ▼
    Worker
      │
      ▼
NodeHealthResponse
```

Depending on the current `infra-node` health contract and runtime environment, health information may include:

- Node status
- Framework information
- Uptime
- Active requests
- Queue state
- Latency information
- Throughput information
- Error information
- CPU information and utilization
- Memory information and utilization
- GPU information and utilization
- GPU memory information

Workers without an NVIDIA GPU are also supported.

In environments where NVIDIA GPU information cannot be collected, GPU information may be absent or empty according to the common health contract.

CPU-only Workers are valid InfraMesh Workers.

---

# WorkerRequest

Inference requests use the Worker request contract defined by `infra-node`.

```java
com.inframesh.node.dto.worker.WorkerRequest
```

The exact fields are defined by the installed `infra-node` version.

Conceptually, a Worker request can contain:

```text
WorkerRequest
├── Messages
├── Chat Options
├── Tool Definitions
├── Tool Choice
└── Other inference information
```

Worker implementations should not redefine this protocol using local DTOs such as:

```text
CustomWorkerRequest
RuntimeRequest
WorkerChatRequest
```

unless those classes are strictly internal runtime adapters.

The common `WorkerRequest` should remain the boundary contract between InfraMesh and the Worker.

---

# Invoke

Blocking inference is performed through:

```http
POST /api/v1/invoke
```

A typical execution flow is:

```text
WorkerRequest
       │
       ▼
     Worker
       │
       ▼
Runtime Adapter
       │
       ▼
  AI Runtime
       │
       ▼
 AI Inference
       │
       ▼
InfraMesh Response
```

The Worker receives the InfraMesh request, converts it into the format expected by its configured AI runtime, performs inference, and converts the runtime result back into the common InfraMesh response contract.

Conceptually:

```text
InfraMesh Protocol
       │
       ▼
Worker Adapter
       │
       ▼
Runtime Protocol
       │
       ▼
AI Runtime
```

This separation allows the Worker contract to remain independent from the underlying runtime.

---

## Request deadline (DIRECT)

Console (with infra-node `0.1.15`, not yet on Maven Central) sends `WorkerRequest.timeoutMillis` on a non-streaming invoke: the
remaining time budget of the whole client request, computed right before sending. Over OUTBOUND the SDK enforces it. It does not
own the DIRECT `/api/v1/invoke` endpoint, so the example controllers do (only there - an OUTBOUND request is never bounded twice):

| `timeoutMillis` | Behaviour |
|---|---|
| absent | as before (an older Console, or a stream - streams are never bounded by it) |
| `0` or negative | already expired: `504`, the runtime is not called |
| positive | the budget, measured from the controller, bounds the invoke; when it runs out the call is stopped and the answer is `504` |

The runtime's own timeouts stay (the shorter limit wins), and the budget is never reset. How the call is stopped: `worker-webmvc-example`
interrupts the request thread (like an OUTBOUND CANCEL - Spring AI's Ollama client aborts its HTTP call); `worker-stream-example` and
`worker-tool-example` cancel the invoke `Mono` (the OpenAI call through `CancellableOpenAiCalls`, the Ollama call through the
`boundedElastic` interrupt). Verified against stub runtimes: the runtime HTTP connection is closed at the budget, the request leaves
`activeRequests`, and the next request runs normally. Whether a real model stops computing when the connection closes depends on
the runtime and is not verified. Console never sends an expired budget and stops waiting at the same budget itself, so this mainly
frees the Worker and its runtime when Console has already given up. No new error code: Console reads DIRECT errors by status only.

# Streaming

Workers may optionally provide streaming inference through:

```http
POST /api/v1/stream
```

Streaming Workers return generated content incrementally rather than waiting for the complete inference result.

Response framing (infra-node `docs/wire-protocol.md` §3.4): `text/event-stream` (one `ChatStreamResponse` per SSE `data:` event) is the **standard** for new Workers; `application/x-ndjson` and a streamed `application/json` array are **accepted for compatibility**. The Java examples here return `Flux<ChatStreamResponse>` without declaring a type, so Spring answers Console's `Accept: */*` with a streamed `application/json` array - checked over real HTTP for `worker-stream-example` (elements sent as produced, read one by one by Console's client). They stay as they are; switching them to SSE is not required.

```text
WorkerRequest
       │
       ▼
     Worker
       │
       ▼
  AI Runtime
       │
       ├── Chunk
       ├── Chunk
       ├── Chunk
       └── Chunk
       │
       ▼
Streaming Response
```

Streaming support belongs to the **Worker**, not the Router.

For a streaming inference request:

```text
Client
   │
   ▼
Console
   │
   │ Determine streaming-capable
   │ Worker candidates
   ▼
Routing
   │
   ▼
Selected Worker
   │
   │ /api/v1/stream
   ▼
AI Runtime
   │
   ▼
Streaming Response
```

If a Router node participates in selection, the Router still uses its normal non-streaming invoke contract.

```text
Console
   │
   │ RoutingRequest
   ▼
Router /api/v1/invoke
   │
   │ workerId
   ▼
Console
   │
   │ WorkerRequest
   ▼
Worker /api/v1/stream
```

The Router never proxies the streaming response.

---

# AI Runtime Integration

InfraMesh does not require Workers to use a specific AI framework, runtime, or provider.

A Worker acts as an adapter between the InfraMesh Worker protocol and an AI runtime.

```text
                    Infra Worker
                         │
          ┌──────────────┼──────────────┐
          │              │              │
          ▼              ▼              ▼
      Spring AI       Custom          Direct
                       Client        Integration
          │              │              │
          ▼              ▼              ▼
       Ollama        AI Service        vLLM
```

Possible integrations include:

- Spring AI
- Ollama
- OpenAI-compatible APIs
- vLLM
- Custom REST APIs
- Local LLM runtimes
- Enterprise AI platforms
- Custom model runtimes

The actual inference implementation remains application-specific.

---

# Runtime Protocol Independence

Workers should isolate runtime-specific protocols from the InfraMesh protocol.

For example:

```text
Console
   │
   │ WorkerRequest
   ▼
Worker
   │
   │ Runtime-specific mapping
   ▼
OpenAI / Ollama / vLLM / Custom Protocol
   │
   ▼
AI Runtime
```

A Worker using an OpenAI-compatible runtime does not mean that the Worker itself must expose an OpenAI-compatible API.

The Worker can continue exposing the InfraMesh Worker contract while translating internally to the runtime protocol.

This keeps external client compatibility separate from Worker implementation details.

---

# OpenAI-Compatible Clients

External protocol compatibility is handled before the request reaches the Worker.

For example:

```text
OpenAI-Compatible Client
          │
          │ OpenAI Protocol
          ▼
       Console
          │
          │ InfraMesh Protocol
          ▼
       Worker
          │
          │ Runtime Protocol
          ▼
      AI Runtime
```

Therefore, a Worker does **not** need to expose:

```text
/v1/chat/completions
```

simply to support OpenAI-compatible clients.

Console can translate the external request into the InfraMesh Worker contract.

The Worker remains focused on inference execution.

---

# Independent Worker

A Worker does not require a Router in order to execute inference.

The normal InfraMesh flow may use built-in Console routing:

```text
Application
     │
     ▼
Infra Console
     │
     │ Built-in Routing
     ▼
   Worker
     │
     ▼
 AI Runtime
```

Or custom Router-based routing:

```text
Application
     │
     ▼
Infra Console
     │
     ▼
   Router
     │
     │ workerId
     ▼
Infra Console
     │
     ▼
   Worker
     │
     ▼
 AI Runtime
```

A Worker can also be invoked directly by an authorized client when standalone operation is desired.

```text
Application
     │
     ▼
   Worker
     │
     ▼
 AI Runtime
```

The Worker contract remains the same regardless of how the Worker was selected.

---

# Authentication

Workers can authenticate requests using node API keys issued and managed through Infra Console.

```http
X-Infra-Api-Key: <NODE_API_KEY>
```

Supported authentication modes may include:

```text
API_KEY
NONE
```

`NONE` should only be used in trusted environments.

When API key authentication is enabled, protected Worker endpoints use the node authentication mechanism provided by `infra-node`.

Typical protected endpoints include:

```text
GET  /api/v1/health
POST /api/v1/invoke
POST /api/v1/stream
```

Callers must provide the appropriate Worker API key when accessing protected endpoints.

Example:

```bash
curl \
  -H "X-Infra-Api-Key: <api-key>" \
  http://localhost:8082/api/v1/health
```

---

# Connection Mode

A Worker can reach Console in one of two ways, controlled by `inframesh.node.connection-mode`. Both modes coexist; OUTBOUND does not replace DIRECT.

```text
DIRECT (default)
   Console -> Worker, over HTTP, per request

OUTBOUND
   Worker -> Console, one persistent WebSocket connection
```

```text
                    DIRECT                               OUTBOUND

              Console                                 Console
                 │                                       ▲
                 │ HTTP request                          │ Persistent WebSocket
                 ▼                                       │
              Worker                         infra-node Connection SDK
                                                         │
                                                      Worker
```

Responsibilities are split between the two projects:

```text
infra-node    Common SDK + Connection Infrastructure
              (WebSocket client, authentication header, heartbeat, reconnect,
               backoff / jitter, lifecycle, graceful shutdown, NodeEnvelope transport)

infra-worker  Worker Reference Implementation + Inference
              (Worker REQUEST handler, WorkerRequest handling, inference service,
               AI runtime call, ChatResponse)
```

A Worker never implements connection infrastructure itself; `infra-worker` contains no WebSocket, heartbeat, or reconnect code.

DIRECT requires no configuration beyond `infra.node.api-key` (the examples read it from `INFRA_NODE_API_KEY` and commit no key - unset, every request is rejected with `401`) and is the default of `worker-webmvc-example` and `worker-tool-example` (`worker-stream-example` starts OUTBOUND - see below). OUTBOUND is opt-in: the `infra-node` dependency already contains the connection, which is auto-configured only when `connection-mode` is `OUTBOUND`:

```yaml
inframesh:
  node:
    connection-mode: OUTBOUND
    console-url: ${INFRAMESH_CONSOLE_URL}
    node-id: ${INFRAMESH_NODE_ID}
    credential: ${INFRAMESH_NODE_CREDENTIAL}

    outbound:
      heartbeat-interval: 10s
      response-timeout: 30s     # infra-node 0.1.13+: no frame from Console this long -> reconnect (0 disables)
      reconnect:
        initial-delay: 1s
        max-delay: 30s
```

`node-id` and `credential` are the values issued by Node Registration; they are read from the environment and are never logged. Since infra-node `0.1.13` each heartbeat also sends a standard WebSocket Ping; if Console sends no frame for `response-timeout` (default 30s, `0` disables) the Worker drops the connection and reconnects with the same `node-id` / `credential` - in-flight requests on that connection are cancelled, never re-run, and their Runtime execution is not guaranteed to stop. A proxy between Worker and Console must pass Ping / Pong frames; a proxy that answers Pings itself hides a stopped Console. Every example module ships this as an `outbound` Spring profile (`src/main/resources/application-outbound.yml`) - opt-in, except in
`worker-stream-example`, whose `application.yml` activates it by default (`spring.profiles.active: outbound`; start it with
`--spring.profiles.active=default` and an `infra.node.api-key` to run it DIRECT):

```bash
INFRAMESH_CONSOLE_URL=https://console.example.com \
INFRAMESH_NODE_ID=<uuid> \
INFRAMESH_NODE_CREDENTIAL=<credential> \
./gradlew --include-build ../infra-node :worker-stream-example:bootRun --args='--spring.profiles.active=outbound'
```

## Inference over Outbound Connection

```text
Console
   │ NodeEnvelope REQUEST (payload: WorkerRequest, requestId)
   ▼
Persistent WebSocket
   │
   ▼
infra-node Connection SDK
   │
   ▼
Worker REQUEST Handler   (NodeRequestHandler<WorkerRequest, ChatResponse> bean)
   │
   ▼
WorkerService.invoke     (same inference pipeline as DIRECT POST /api/v1/invoke)
   │
   ▼
AI Runtime
   │
   ▼
infra-node Connection SDK
   │ NodeEnvelope RESPONSE (payload: ChatResponse, same requestId) — or ERROR
   ▼
Console
```

The only OUTBOUND-specific code in a Worker is its REQUEST handler bean, which reuses the DIRECT inference service (see each example's `Application` class):

```java
@Bean
public NodeRequestHandler<WorkerRequest, ChatResponse> outboundRequestHandler(WorkerService workerService) {
    return NodeRequestHandler.of(WorkerRequest.class, request -> workerService.invoke(request).block());
}
```

The SDK runs the handler off the WebSocket listener thread (blocking is safe; heartbeats and other in-flight requests keep working), replies with `RESPONSE`, and turns an inference exception into an `ERROR` carrying its message. A Worker with no such bean still connects and heartbeats normally but rejects `REQUEST`s with an `ERROR`. Connection details — handshake headers, heartbeat, reconnect with exponential backoff and jitter, graceful shutdown, dropping a late RESPONSE for a replaced connection — are documented in the `infra-node` README.

Streaming over the outbound connection is supported. Register a `NodeStreamRequestHandler` bean: the SDK answers Console's `STREAM_REQUEST` with `STREAM_CHUNK`s and one `STREAM_COMPLETE` / `STREAM_ERROR`, cancels the subscription on `CANCEL` or a lost connection, and counts the stream in `activeRequests` until it ends. `worker-stream-example` and `worker-tool-example` register one (`outboundStreamRequestHandler`, the same pipeline as its DIRECT `/api/v1/stream`); see the `infra-node` README (Serving streams). Cancelling a `worker-stream-example` stream (DIRECT client disconnect, OUTBOUND `CANCEL`) also cancels its OpenAI HTTP call: `CancellableOpenAiCalls` tags the streaming request with an internal header (removed before it is sent) and cancels that call, because closing the Spring AI stream after chunks have started only stops reading - the runtime connection would stay open, and the runtime keep generating, until the call timeout. Verified against a real Ollama (DIRECT, through Console and directly): it stops generating (`stop: cancel task`) right after the disconnect. Also verified against a real Ollama: an OUTBOUND `worker-stream-example` stream ends the same way on Console's `CANCEL`, and `worker-tool-example` closes the runtime connection as well. Before the first token that needs `CancellableOllamaStreams`: Spring AI 2.1.0's `OllamaApi` holds back a cancel until the first chunk, so Ollama kept loading the model and reading the prompt for a caller that was gone.

- Console sends streaming requests only to Workers whose streaming setting (`streamingEnabled`) is on, whatever the connection mode.
- `worker-webmvc-example` registers only the `NodeRequestHandler` - a `STREAM_REQUEST` would get no answer, so keep streaming off for it in OUTBOUND mode.
- Both streaming examples declare with `WorkerCalls` when a cancelled call is really over (`endsOnCancel`: cancelling closes the runtime's HTTP call; `blocking`: the call returned). Console 0.4.0 keeps the slot until then, without delaying the client - over OUTBOUND, and over DIRECT when the Worker declares `DIRECT_WORKER_CALL_STATUS`. If your own handler ignores a cancel and declares nothing, more calls can run than `concurrency` allows after clients leave. A Worker that is killed cannot report: such slots return after 300 s. It is about the handler - whether the runtime stops computing is up to the runtime (checked with Ollama and gemma4:e4b: about 1 second after the cancel).
- Format / tool limits are the same as DIRECT and are checked against the capabilities of the connection the request is sent on.

---

# Example Modules

This repository contains multiple reference Worker implementations built using `infra-node`.

| Module | Stack | Default Port | Purpose |
|---|---|---:|---|
| `worker-webmvc-example` | Spring MVC / Tomcat | `8082` | Blocking inference |
| `worker-stream-example` | Reactive / Netty | `8081` | Streaming inference |
| `worker-tool-example` | Reactive | `8083` | Tool-capable inference |

Each module demonstrates a different Worker integration pattern.

---

# Blocking Worker

`worker-webmvc-example` demonstrates a traditional blocking Worker.

```text
POST /api/v1/invoke
        │
        ▼
   Spring MVC
        │
        ▼
 Runtime Adapter
        │
        ▼
    ChatModel
        │
        ▼
Complete Response
```

This example is useful for runtimes where the complete inference response is returned at once.

The application runs using the Servlet stack and can use Tomcat as its embedded web server.

---

# Streaming Worker

`worker-stream-example` demonstrates a reactive streaming Worker.

```text
POST /api/v1/stream
        │
        ▼
 Reactive Server
        │
        ▼
 Runtime Adapter
        │
        ▼
    ChatModel
        │
        ▼
 Streaming Response
```

This example is useful for AI runtimes capable of returning generated content incrementally.

The streaming example can use a reactive server such as Netty rather than requiring the Servlet stack.

---

# Tool Calling Worker

`worker-tool-example` demonstrates a Worker capable of forwarding tool-related information between InfraMesh and an AI runtime.

Conceptually:

```text
WorkerRequest
(messages, tools, toolChoice)
        │
        ▼
worker-tool-example
        │
        ▼
Runtime Adapter
        │
        ▼
AI Runtime
        │
        ▼
message / tool_calls
```

The Worker translates:

```text
InfraMesh ToolDefinition
        ↕
Runtime Tool Schema
```

and:

```text
Runtime ToolCall
        ↕
InfraMesh ToolCall
```

The Worker does **not execute application tools itself**.

When the runtime returns a tool call:

```text
AI Runtime
    │
    ▼
Tool Call
    │
    ▼
Worker
    │
    ▼
Console / Agent Client
```

the actual tool execution remains the responsibility of the Agent or application layer responsible for that tool.

After tool execution, the resulting tool message can be included in a subsequent inference request.

This keeps the Worker focused on protocol translation and AI inference rather than application-specific tool execution.

What each reference Worker does with a tool request - an unsupported one is refused before the runtime is called (`NodeRequestException`
with the code below; DIRECT answers an error status, OUTBOUND sends `ERROR` / `STREAM_ERROR` with the code), never answered as plain text:

| Worker | Tools (`AUTO` / none set) | `NONE` | `REQUIRED` / named tool (`TOOL`) | Tool history (earlier calls / results) |
|---|---|---|---|---|
| `worker-tool-example` (Ollama) | runs | tool definitions withheld, history kept | refused: `UNSUPPORTED_TOOL_CHOICE` (Ollama has no tool_choice) | kept |
| `worker-webmvc-example`, `worker-stream-example` | refused: `UNSUPPORTED_TOOL_CALLING` | plain request when there is no tool history | refused | refused |

Since `infra-node` `0.1.10` a Worker declares what it serves, and its health reports `capabilityRevision: 2` so Console knows the
declaration is explicit:

- `TOOL_CALLING` - tool definitions (`AUTO` / `NONE`), tool history and results, `invoke` and `stream`. `worker-tool-example` declares it;
  the other two do not.
- `TOOL_CHOICE_REQUIRED` / `TOOL_CHOICE_NAMED` - only with `TOOL_CALLING`, and only when the runtime really forces the choice. None of
  these examples declares them (Ollama has no tool_choice), so Console does not send them.
- `DIRECT_PROTOCOL_V3` - the Worker serves `POST /api/v3/invoke` / `/api/v3/stream`. Over DIRECT, Console sends a request that
  depends on the tool contract (tools, tool history, a forced choice, a format with tools or tool history) only there, to a Worker
  that declares it. `worker-tool-example` declares it. A Worker without the v3 paths answers 404 before running anything and Console
  does not fall back to v1 / v2 (checked by swapping a `0.1.9` build in at the same endpoint). Declaring v3 does not imply v2.

Every endpoint (v1, v2, v3) checks `ResponseFormatGuard` first, then `ToolCallingGuard`, before the runtime is called; OUTBOUND handlers
are wrapped by the SDK the same way. The refusal codes are the SDK's `NodeError.UNSUPPORTED_TOOL_CALLING` / `UNSUPPORTED_TOOL_CHOICE`.
After upgrading to `0.1.10`, a Worker that serves tools must declare `TOOL_CALLING` - without it the SDK refuses every tool request.

---

# Tool Calling and Streaming

A Worker may support tool calling together with streaming when the underlying runtime supports it.

Conceptually:

```text
WorkerRequest
      │
      ▼
Worker /stream
      │
      ▼
AI Runtime
      │
      ├── Content chunks
      │
      └── Tool call information
      │
      ▼
InfraMesh Streaming Response
```

The exact representation of tool calls and streaming events should follow the current `infra-node` protocol.

Custom Workers should not introduce incompatible tool-call formats.

---

# Structured Output (`responseFormat`)

`WorkerRequest.responseFormat` (`infra-node` `0.1.8`) asks for JSON output: `JSON_OBJECT`, or `JSON_SCHEMA` with a schema and
`strict`. Console sends it only to a Worker that declares the matching capability in `infra.node.capabilities`
(`STRUCTURED_OUTPUT_JSON_OBJECT`, `STRUCTURED_OUTPUT_JSON_SCHEMA`, `STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT`); nothing is declared
by default. Declare only what your runtime adapter really does with the model you run - the SDK does not check the runtime.
A declared format covers `invoke` and `stream`. With `infra-node` `0.1.9`:

- `STRUCTURED_OUTPUT_WITH_TOOLS` - declare it only when the formats keep working in a request that offers tools; without it
  the SDK refuses a format together with tools (none of these examples declares it).
- `DIRECT_PROTOCOL_V2` - the Worker also serves `POST /api/v2/invoke` / `/api/v2/stream` (these examples map them to the same
  handlers as v1). Over DIRECT, Console sends format requests only there; plain requests stay on v1.

- OUTBOUND: the SDK refuses an undeclared or malformed format with `UNSUPPORTED_RESPONSE_FORMAT` before your handler runs.
  DIRECT: the SDK does not own `/api/v1/*`, `/api/v2/*` or `/api/v3/*`, so these examples call `ResponseFormatGuard.check` (then
  `ToolCallingGuard.check`) there.
- A final structured answer after the tools ran (tool history, no new tools) needs only the format capability - plus `TOOL_CALLING`
  on `0.1.10`; `STRUCTURED_OUTPUT_WITH_TOOLS` is about new tools offered together with a format.
- Over DIRECT, a Worker on `infra-node` `0.1.7` or older ignores the field on `/api/v1/*` and answers in plain text (checked);
  the v2 paths do not exist there, so a Worker swapped in at the same endpoint answers 404 before running anything.

| Module | Runtime call | `JSON_OBJECT` | `JSON_SCHEMA` | `strict` | With tools | Declared in `application.yml` |
|---|---|---|---|---|---|---|
| `worker-webmvc-example`, `worker-tool-example` | Ollama `format` (`"json"` / the schema object), with `think: false` | yes | yes | refused | refused | `JSON_OBJECT`, `JSON_SCHEMA`, `DIRECT_PROTOCOL_V2` (tool example also `TOOL_CALLING`, `DIRECT_PROTOCOL_V3`) |
| `worker-stream-example` | OpenAI-compatible `response_format`, sent unchanged (`name`, `description`, `schema`; `strict` only when set) | forwarded | forwarded | forwarded | tools are not mapped | `DIRECT_PROTOCOL_V2` only (runtime not checked) |

Checked against Ollama 0.40.21 with `gemma4:e4b` and `qwen3:14b` (other versions / models are not checked):

- The format is honoured only with thinking off. With thinking at the model default or on, Ollama ignored it and answered in
  plain text (`gemma4:e4b`) or with no / broken JSON (`qwen3:14b`). The Ollama adapters therefore send `think: false` with a
  format, and only then - plain requests keep the model's default. InfraMesh has no thinking option of its own to conflict with.
- With a format set, the model stopped calling tools and answered the tool call as JSON content. A request that offers tools
  (unless `toolChoice` is `NONE`) together with a format is refused with `UNSUPPORTED_RESPONSE_FORMAT`.
- Ollama has no strict mode, so a `strict` schema is refused rather than served as best effort. Never declare `_STRICT` for it.
- Ollama refuses a `$ref` outside the document and did not fetch it; a `$schema` URI was not fetched either.
- Ollama's OpenAI-compatible `/v1` (what `worker-stream-example` would call) ignored `json_object` and a strict `json_schema`
  with thinking at the model default, and kept them with `reasoning_effort: "none"` - one more reason that module declares
  no format until its real runtime is checked.

Spring AI 2.0.1 note (`worker-stream-example`): its own `OpenAiChatModel.ResponseFormat` names every schema `"json_schema"`, drops
`description` and sends `strict: true` when strict is not set. The example therefore sends `JSON_SCHEMA` as the whole
`response_format` through `extraBody`; `JSON_OBJECT` uses Spring AI's option. On Spring AI 2.1.0 the example sends the same
request body (checked against a recording OpenAI-compatible stub). Smoke tests against a real runtime run with
`STRUCTURED_OUTPUT_SMOKE=true` (`OllamaStructuredOutputSmokeTest`; `OpenAiCompatibleStructuredOutputSmokeTest` also needs
`OPENAI_COMPAT_SMOKE_BASE_URL` / `OPENAI_COMPAT_SMOKE_MODEL`).

# Request Information Preservation

Workers should preserve information supported by the current `WorkerRequest` contract when translating requests to an AI runtime.

For example, if supported by the current protocol:

```text
Messages
Options
Tools
Tool Choice
Tool Results
Other inference metadata
```

should not be silently discarded by the Worker adapter.

Options a request leaves unset keep the Worker's configured defaults (`spring.ai.*.chat.model`, `temperature`, ...). Spring AI 2.0.1's
`OllamaChatModel` / `OpenAiChatModel` use the Prompt's options as given, without merging those defaults (Ollama refuses options without
a model: `model cannot be null or empty`; OpenAI needs its own options type), so the examples start from
`chatModel.getOptions().mutate()` and override only what the request sets (kept as is on Spring AI 2.1.0).

If an underlying runtime does not support a requested capability, the Worker should handle that limitation explicitly rather than silently changing the meaning of the request.

---

# Session ID and Isolation

Console uses the request `sessionId` only to keep a session on the same Worker (Session Affinity). It is a routing hint, not an identity.

- Do not use `sessionId` as an authentication or authorization mechanism.
- Do not grant access to user or tenant data based on `sessionId` alone.
- Assume that different members of the same team may send the same `sessionId`. Console authenticates each client with its own team member API key, but Session Affinity is shared per team.
- `WorkerRequest` carries the caller as `teamUuid` / `memberUuid` (DIRECT and OUTBOUND, taken from Console's authentication result, never from client input). They are identifiers, not credentials, and are `null` from an older Console - scope per-user state by them, not by `sessionId`, and authenticate any store that keeps it yourself (see the `infra-node` README).
- A stateful Worker that stores conversation history, caches or files per session must enforce its own user / tenant isolation.

Session Affinity selects a Worker. It is not an authorization boundary.

---

# Getting Started

## 1. Requirements

The example projects require:

- JDK 21+
- Gradle
- `infra-node` SDK
- A supported AI runtime

The provided Spring AI examples may use Ollama during local development.

For local Ollama development:

```bash
ollama serve
```

Make sure the configured model is available locally.

For example:

```bash
ollama pull <model>
```

---

## 2. Add infra-node

Add the SDK from Maven Central to the Worker module:

```gradle
repositories {
    mavenCentral()
}

dependencies {
    implementation 'io.github.inframeshai:inframesh-node:0.1.14'
}
```

Until a version is on Maven Central, publish it from the `infra-node` repository with
`./gradlew publishToMavenLocal` and build with the init script in
[Local SDK Development Dependency](#local-sdk-development-dependency) (this repository's build resolves
from Maven Central only).

---

## 3. Configure Worker

Example `application.yml`:

```yaml
server:
  port: 8082

infra:
  node:
    api-key: ${INFRA_NODE_API_KEY:}   # UUID issued by Infra Console - from the environment, never committed

spring:
  ai:
    model:
      chat: ollama

    ollama:
      base-url: http://localhost:11434
      chat:
        model: <model>
        temperature: 0.7
```

The API key is the one Infra Console issued for this Worker (DIRECT). Pass it as `INFRA_NODE_API_KEY`; without it the Worker
starts but answers every request with `401`.

**Do not commit node secrets to the examples.** A Node API key, `nodeId` or `credential` in a committed `application*.yml`, README
or script is public: use an environment placeholder with an empty default (`${INFRA_NODE_API_KEY:}`, `${INFRAMESH_NODE_ID:}`,
`${INFRAMESH_NODE_CREDENTIAL:}`), and if a real value was ever committed, revoke it in the Console that issued it (Git history keeps it).

Configuration for the actual AI runtime is Worker implementation-specific.

---

## 4. Run

Blocking example:

```bash
INFRA_NODE_API_KEY=<node api key> ./gradlew --include-build ../infra-node :worker-webmvc-example:bootRun
```

Streaming example (connects OUTBOUND by default - see above - with `INFRAMESH_NODE_ID` / `INFRAMESH_NODE_CREDENTIAL` from Node
Registration; nothing is committed, and without them Console rejects the handshake). Its runtime is an OpenAI-compatible endpoint,
not Ollama: the default `base-url` is `http://localhost:8000/v1` (vLLM's default port); point `SPRING_AI_OPENAI_BASE_URL` /
`SPRING_AI_OPENAI_CHAT_MODEL` at your runtime. vLLM itself is not verified; an Ollama `/v1` endpoint was used for the cancellation
checks:

```bash
INFRAMESH_NODE_ID=<uuid> INFRAMESH_NODE_CREDENTIAL=<credential> \
SPRING_AI_OPENAI_BASE_URL=<http://host:port/v1> SPRING_AI_OPENAI_CHAT_MODEL=<model> \
  ./gradlew --include-build ../infra-node :worker-stream-example:bootRun
```

Tool-capable example:

```bash
INFRA_NODE_API_KEY=<node api key> ./gradlew --include-build ../infra-node :worker-tool-example:bootRun
```

---

## 5. Check Health

```bash
curl \
  -H "X-Infra-Api-Key: <api-key>" \
  http://localhost:8082/api/v1/health
```

A successful response confirms that the Worker is running and accessible through the InfraMesh node contract.

---

## 6. Invoke

Use the request structure defined by the current `WorkerRequest` contract.

For a simple chat request, conceptually:

```bash
curl -X POST http://localhost:8082/api/v1/invoke \
  -H "Content-Type: application/json" \
  -H "X-Infra-Api-Key: <api-key>" \
  -d '{
        "messages": [
          {
            "role": "USER",
            "content": "Hello"
          }
        ],
        "options": {
          "temperature": 0.7
        }
      }'
```

The exact supported request fields should follow the installed `infra-node` version.

---

# Building a Custom Worker

The examples in this repository are intended to be used as references.

A custom Worker implementation should generally:

1. Add the `infra-node` dependency.
2. Configure InfraMesh node authentication.
3. Expose the health contract provided by `infra-node`.
4. Implement `/api/v1/invoke`.
5. Accept the common `WorkerRequest`.
6. Translate the request into the target runtime protocol.
7. Execute inference using the desired AI runtime.
8. Convert the runtime result into the InfraMesh response contract.
9. Optionally implement `/api/v1/stream` when streaming is supported.
10. Preserve supported tool and request information.

Conceptually:

```text
                    infra-node
                        │
                Worker Contracts
                        │
          ┌─────────────┴─────────────┐
          │                           │
          ▼                           ▼

   Example Worker               Custom Worker

          │                           │
          └─────────────┬─────────────┘
                        │
                        ▼

                    InfraMesh
```

The Worker does not need to use Spring AI.

The important requirement is to follow the **InfraMesh Worker contract defined by `infra-node`**.

---

# DIRECT Call Status

All three examples declare `DIRECT_WORKER_CALL_STATUS` (`infra-node` `0.1.15`). Console holds one capacity slot per call; when the Console
process that sent a call is killed, the Console that takes over asks the Worker whether that call is over and frees the slot at once,
instead of after its lease (5 minutes by default). The SDK does the tracking and answers `GET /api/v1/calls/{callId}`; see "DIRECT call
status" in the `infra-node` README before you declare it in your own Worker.

- `worker-webmvc-example`: nothing else to do - a synchronous handler has ended when it returns.
- `worker-stream-example`, `worker-tool-example`: WebFlux. Their blocking invoke runs through `WorkerCalls.blocking(...)`, so a call that
  ignores its cancel counts as running until it has really returned. Their streams are wrapped in `WorkerCalls.endsOnCancel(...)`, because
  cancelling them closes the runtime connection; without it a cancelled stream would be answered `UNKNOWN`.
- "Ended" is about this Worker's handler. The runtime behind it may go on computing for a while.

---

# Retries of a Failing Runtime

A synchronous Servlet handler is not told that its caller has gone. With Spring AI's defaults (10 attempts, backoff up to 3 minutes) a
failing runtime can keep one abandoned call busy for about 19 minutes, holding its capacity slot. `worker-webmvc-example` therefore limits
`spring.ai.retry` to 3 attempts with 1-2 s in between. A request that carries `timeoutMillis` also ends at its deadline
([Request deadline](#request-deadline-direct)). The WebFlux examples stop retrying when the caller goes away.

---

# Servlet and Reactive Workers

`infra-node` supports Worker implementations using different web application stacks.

For example:

```text
Blocking Worker
    │
    └── Spring MVC / Tomcat


Streaming Worker
    │
    └── Reactive / Netty
```

Use the stack appropriate for the Worker implementation.

Avoid unnecessarily combining Servlet and reactive web stacks in the same Worker application.

Worker behavior should remain compatible with the same InfraMesh protocol regardless of the underlying server stack.

---

# GPU Monitoring

`infra-node` can collect NVIDIA GPU information when supported by the environment.

For NVIDIA environments, GPU information may include:

```text
GPU
├── Index
├── Name
├── Usage
├── Total Memory
├── Used Memory
└── Available Memory
```

The exact representation follows the current `infra-node` health contract.

On environments without an NVIDIA GPU or `nvidia-smi`, such as many local macOS development environments, the Worker can operate normally without NVIDIA GPU information.

CPU-only Workers are valid InfraMesh Workers.

---

# Runtime and Capability Information

Workers may expose runtime and capability information that Console can use for monitoring and routing.

This may include:

```text
Runtime
├── Framework
├── Framework Version
└── Uptime

Load
├── Active Requests
├── Queue
├── Latency
├── Throughput
└── Error Information

Hardware
├── CPU
├── Memory
├── GPU
└── VRAM

Capabilities
├── Models
├── Provider / Runtime
├── Streaming
└── Tool Support
```

Console can use this information to determine Worker eligibility and build routing candidates.

When Router-based routing is used, relevant Worker information can then be represented as `WorkerCandidate` and supplied to the Router.

The Worker itself does not create `WorkerCandidate`.

---

# Deployment

Workers are independently deployable.

Possible deployment environments include:

- Docker containers
- Kubernetes workloads
- GPU servers
- CPU-only servers
- Edge environments
- Local development machines

Different Workers may use different hardware, models, frameworks, and inference runtimes while participating in the same InfraMesh network.

```text
                     InfraMesh

        ┌───────────────┼───────────────┐
        │               │               │
        ▼               ▼               ▼

    Worker A         Worker B         Worker C

    GPU Server       CPU Server       Local Node

      vLLM            Custom           Ollama
```

This heterogeneous execution model is one of the primary goals of InfraMesh.

---

# Local SDK Development Dependency

**Current state:** the three examples declare `inframesh-node:0.1.15`, which is **not on Maven Central yet** (the published
latest is `0.1.14`; `0.1.15` is planned for January 2027). Until it is published a plain `./gradlew build` fails with
`Could not find io.github.inframeshai:inframesh-node:0.1.15` - build against an `infra-node` source checkout next to this
repository instead (Gradle composite build; nothing is read from `~/.m2`):

```bash
./gradlew --include-build ../infra-node build
```

IntelliJ IDEA: open this repository, then in the Gradle tool window use *Link Gradle Project* on `../infra-node` (or add it under
*Settings → Build Tools → Gradle → composite build*) - the IDE then substitutes the SDK sources. `bootRun` / `bootJar` take the same
`--include-build ../infra-node` argument. `./gradlew --include-build ../infra-node :worker-webmvc-example:dependencyInsight
--dependency inframesh-node --configuration runtimeClasspath` must show `project :infra-node:inframesh-node`. Once `0.1.15` is on
Maven Central the plain build works again and the argument is no longer needed.

To try an `infra-node` change through a local Maven repository instead, publish it to Maven Local from the
`infra-node` repository and depend on that version (make sure no older artifact with the same version is left in `~/.m2`):

```bash
cd ../infra-node && ./gradlew publishToMavenLocal
cd ../infra-worker && ./gradlew -I /path/to/local-sdk.gradle build
```

The build itself resolves from Maven Central only. The init script lets just the SDK come from `~/.m2`:

```gradle
// local-sdk.gradle - keep it outside the repository. Only inframesh-node comes from ~/.m2;
// everything else still resolves from Maven Central.
allprojects {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeModule('io.github.inframeshai', 'inframesh-node') }
        }
    }
}
```

Avoid defining duplicate versions of SDK contracts inside Worker modules.

---

# Design Goals

Infra Worker follows several core principles:

- **Execution Focused** — Workers execute AI inference rather than making routing decisions.
- **Protocol First** — Worker implementations follow the `infra-node` contract.
- **Runtime Adapter** — Workers bridge InfraMesh requests and runtime-specific protocols.
- **Runtime Independent** — Different inference runtimes can participate in InfraMesh.
- **Framework Agnostic** — Worker implementations are not restricted to Spring AI.
- **Vendor Neutral** — InfraMesh does not require a specific AI provider.
- **Independent Deployment** — Workers can be deployed separately from Console and Router.
- **Heterogeneous Compute** — Both GPU and CPU Workers are supported.
- **Streaming Capable** — Workers may support streaming when appropriate.
- **Tool Capable** — Workers may forward tool-related information without owning application tool execution.
- **Horizontally Scalable** — Multiple Workers can provide inference capacity.
- **Extensible** — Organizations can implement custom Worker integrations.

---

# Component Responsibilities

```text
Console
────────────────────────────────
Platform management
Organizations / Teams
Node management
Worker eligibility
Routing strategy
Router delegation
Worker invocation
Streaming orchestration


Router
────────────────────────────────
RoutingRequest analysis
WorkerCandidate analysis
Worker selection
RoutingResponse generation


Worker
────────────────────────────────
WorkerRequest handling
Runtime protocol translation
AI inference
Invoke
Streaming
Tool information forwarding
Health / runtime reporting


infra-node
────────────────────────────────
Common SDK
Protocol DTOs
Router contracts
Worker contracts
Health contracts
Authentication integration
Node integration
Outbound Connection SDK
  (WebSocket client, heartbeat, reconnect,
   lifecycle, NodeEnvelope transport)
```

---

# Related Projects

| Project | Description |
|---|---|
| `infra-console` | InfraMesh control plane and inference orchestration layer |
| `infra-node` | Core SDK and common contracts for Router and Worker nodes |
| `infra-router` | Reference implementation for custom Router nodes |
| `infra-worker` | Reference Worker implementations |

---

# Status

`infra-worker` is currently under active development.

Worker contracts, DTOs, configuration properties, example implementations, and runtime integrations may evolve as InfraMesh develops.

The corresponding `infra-node` version should be treated as the source of truth for Worker communication contracts.

---

# Security

To report a vulnerability, see [SECURITY.md](SECURITY.md). Do not open public issues with vulnerability details.

---

# License

Apache License 2.0
