# Decisions

What holds and why: one row per decision, and its full text below.

| Covers | What holds |
|---|---|
| MCP layer | [MCP is spoken by a small layer of its own, not by an SDK](#mcp-is-spoken-by-a-small-layer-of-its-own-not-by-an-sdk) |
| MCP version | [It speaks both eras: `initialize` up to `2025-11-25`, and `2026-07-28`](#it-speaks-both-eras-initialize-up-to-2025-11-25-and-2026-07-28) |
| Daemon and planner | [The daemon and the planner are called by one plain call of porelo-contracts](#the-daemon-and-the-planner-are-called-by-one-plain-call-of-porelo-contracts) |
| A daemon that is not there | [A call that never reached the daemon is tried again, by Failsafe](#a-call-that-never-reached-the-daemon-is-tried-again-by-failsafe) |
| Files | [The working folder is guarded by system calls](#the-working-folder-is-guarded-by-system-calls) |

## MCP is spoken by a small layer of its own, not by an SDK

`porelo-mcp` speaks MCP through its own JSON-RPC 2.0 layer over `porelo-wire`'s `Json`. For a task it reads HTTP/1.1
itself, on a Unix socket bound through the JDK's `UnixDomainSocketAddress`. It does not use the MCP project's Java SDK.

Measured on two spikes, each serving one tool over stdio and over streamable HTTP on a Unix socket, built as native
images with the pinned GraalVM and `-march=x86-64`:

| | Own layer | Java SDK 2.1.0 with Jetty 12.1.14's Unix-socket connector |
|---|---|---|
| Native executable | 13.6 MB | 35.5 MB |
| Native build | 31 s | 114 s |
| Start to the first `initialize` answer, HTTP | 5-6 ms | 35-52 ms |
| Start to the first `initialize` answer, stdio | 4-5 ms | 37 ms |
| Libraries pulled in | none beyond the Porelo libraries already needed to reach the daemon | 23 jars, 9.4 MB: Jackson 3, Reactor, a JSON Schema validator, YAML, Jetty, the servlet API |
| Their licenses | `porelo-wire`: GPL-3.0-or-later in 0.5.0's pom | MIT (the SDK, SLF4J), Apache-2.0 (Jackson, Reactor, the validator, YAML, `itu`), MIT-0 (Reactive Streams), EPL-2.0 or Apache-2.0 (Jetty), EPL-2.0 or GPL-2.0 with the Classpath Exception (the servlet API) |
| Reachability metadata | none | 26 KB, traced by the agent; one library's metadata uses an experimental option |
| TCP sockets in the process while it serves | 0 | 0 |
| MCP versions | as built | `2024-11-05` to `2025-11-25`; `2026-07-28` only in the milestone 2.2.0-M2 |

- The own layer's spike read JSON with `Json.parse`; the product reads with `Json.parseDecimals`, which the size and
  start above did not include. Neither spike called the daemon, checked a peer or a token: both measured the MCP layer
  and its transport alone.
- The TCP check lists the process's socket descriptors under `/proc/<pid>/fd` and looks for each inode in that network
  namespace's `tcp` and `tcp6`. A process listening on loopback TCP was seen to fail it.
- The MCP clients of Claude Code, Codex and agy each offer the versions from `2024-11-05` to `2026-07-28`, read from their
  executables. The gateway on the host forwards HTTP unchanged and adds no version of its own.
- The SDK does no work here that `porelo-mcp` needs. The tools are generated from the daemon's description; arguments go
  to the daemon unchecked; the session is one process per task. What it would bring - a schema validator, reactive
  sessions, a servlet container - is size, start time and attack surface without a use.
- The cost is an HTTP reader of its own, on a socket any process of the person's own user may connect to, with or
  without the token. It stays bounded to what streamable HTTP needs, each bound held by a test:
  - one request per connection: every answer says `Connection: close`, and the connection is closed after it, so no
    second request can hide behind the first;
  - a read deadline per connection, so a peer that stalls in the head or the body is closed, and connections are served
    apart, so one stalled peer holds up no other; at most 128 at once, twice the calls that may run, so the gateway's
    ping has a place beside each; the next waits in the kernel's backlog;
  - after its answer a connection is let go at once: what has already arrived beyond the request, at most 64 KiB, is
    read away without waiting, so closing does not reset the answer;
  - the head at most 16 KiB and 64 header lines, counted while it is read, else `431`; the body at most 8 MiB, checked
    against `Content-Length` before anything is allocated, else `413`; twice the daemon's 4 MiB request bound, room
    for the JSON-RPC envelope and a client's escaping around a call the daemon takes, such as a hand-in part of the size
    its contract recommends; a stdio message has the same bound;
  - lines ended by `\r\n` only: a bare `\n`, a folded line, white space before a header's `:`, or a control byte in a
    value other than a tab is refused; only spaces and tabs around a value are dropped;
  - refused with `400` and closed: any `Transfer-Encoding`; a missing, repeated, or not purely decimal `Content-Length`;
    a body shorter than `Content-Length`; a repeated `Authorization` or `Host`;
  - the token checked once the head is read and before anything else, so a request without it gets `401` whatever its
    path or method; then a path other than `/mcp` gets `404`, and a method other than `POST` gets `405`;
  - an answer as `application/json`, or, for a call with a progress token from a client that takes it, as
    `text/event-stream` in chunks, ended by the last chunk, until the stream ends or the client closes the connection,
    which cancels it; the chunks frame it, since porelo's gateway refuses an answer without a length or chunks; the
    deadline bounds the request, a single answer and the last chunk, not a stream; the stream holds one of the 128
    places while it runs, and what arrives beyond the request meanwhile is read away up to 64 KiB.
- A number must travel exactly as it came: the JSON-RPC `id` back to the client, an `int` argument on to the daemon.
  `Json.parse` reads every number as a double and writes `2` back as `2.0`; `Json.parseDecimals`, from `porelo-wire`
  0.5.1 on, reads it as a `BigDecimal` and writes `2`. The layer reads with `parseDecimals`.
- The daemon's replies and refusals are read exactly too, so a number the daemon wrote, 67108864 or one beyond 2^53, reaches the agent with the same digits.

What would change the answer: a fault found in the HTTP reader that a bound does not settle; a need for request bodies
in chunked encoding, for many sessions at once, or for server-to-client streams beyond what one process per task needs.
Then Jetty's Unix-socket connector carries HTTP, still without the SDK.

## It speaks both eras: `initialize` up to `2025-11-25`, and `2026-07-28`

`porelo-mcp` answers `initialize` with the version the client asks when it is `2025-11-25`, `2025-06-18` or `2025-03-26`,
and with `2025-11-25` otherwise. Beside it, it speaks `2026-07-28`, built against that version's published text, whose
pages call it neither final nor draft. Each request says its era by itself, so the two need no state between them; how
each is answered is in [binding.md](binding.md#mcp-versions).

- `2026-07-28` removes `initialize`, `ping` and sessions, carries the version and the client's capabilities in every
  request's `_meta`, requires `server/discover`, a `resultType` in every result, and on HTTP the headers
  `MCP-Protocol-Version`, `Mcp-Method` and `Mcp-Name` checked against the body. That is a protocol of its own beside the
  first, not a field more, and it is answered beside the first era, not in its place.
- The MCP clients of Claude Code, Codex and agy each offer both eras. The specification has such a client fall back to
  `initialize` when a server does not answer `server/discover` as a modern server does; a client that offers only
  `2026-07-28` has nothing to fall back to, and reaches the tools only because the second era is spoken.
- Claude Code's client checks `structuredContent` against a tool's `outputSchema` only when `isError` is false, read in
  its executable. So a refusal can carry `{"error", "parameters"}` as its structured content, although that is not the
  method's reply.

What would change the answer: no client the agents use offering the first era any more, when it is dropped; or a later
version of the second era, which is added beside `2026-07-28`.

## The daemon and the planner are called by one plain call of porelo-contracts

`porelo-mcp` reaches the daemon and the planner through the plain call of `porelo-contracts-http`, and takes neither a
generated client nor a generated record.

- Its tools are built from what the running daemon and planner describe, so a call added to a contract is a tool
  without a new build of `porelo-mcp`; a generated client would know only the calls of its own build.
- A task's signature covers the exact bytes of a planner request, so the call has to send method, target, headers and
  body as given, which the plain call does.
- Its tests read both contracts from porelo-contracts' jars, so no copy here can fall behind.

What would change the answer: a tool that needs more than the description says.

## The working folder is guarded by system calls

`porelo-mcp` opens the files an agent names through `openat2`, and gives a fetched one its name through `renameat2`,
called by Java's foreign function interface in one class, `SystemCalls`.

- Java's file API follows links in every part of a path but the last, and checks a path in one call and opens it in
  another. What changes in between leads elsewhere, and here that is a key of the person's sent to a forge.
- `openat2` refuses every link and every mount beneath a held descriptor in the one call that opens the file; the checks
  and the reading then use that descriptor.
- `renameat2` never replaces a file that is there; Java's atomic move does.
- A kernel without `openat2`, before Linux 5.6, gets no file tool that works rather than a weaker guard.

What would change the answer: a Java API that opens beneath a folder without following links.

## A call that never reached the daemon is tried again, by Failsafe

`porelo-mcp` lives as long as its task or its client, so it meets a `porelod` that restarts or is down. The pauses
between tries and the refusing after several failures come from `dev.failsafe:failsafe`.

- Only a call of which nothing was sent is tried again. The HTTP client says so exactly, and nothing else tells a
  `Start` that began from one that did not, so no list of methods that may be repeated is needed.
- A measured `porelod` takes connections again about 1 second after a restart and 3 seconds after a crash, whose unit
  waits 2 seconds, so 10 seconds of tries bridge both.
- Failsafe is one jar of 144 KB under Apache-2.0 without a dependency, and uses no reflection, so the native executable
  needs no reachability metadata for it.
- Its breaker and its retry are asked step by step, not wrapped around a call. A wrapped call would hold the one trial
  until a `Start` or a stream ends, count a cancelled call as answered, and sleep where a cancel does not reach it.
- Failsafe hands back no permit of a trial that said nothing, so after a cancelled one the breaker is opened and half
  opened anew.

What would change the answer: a daemon that tells a repeated call from a new one.

## The planner's sockets and forms come from the planner's client

`porelo-mcp` finds and checks the planner's sockets and builds the task request form only through
`org.fuin.porelo:porelo-planner-client`, the planner's own jar; it holds no copy of them.

- The planner owns its sockets, their checks and its forms in Java once, with the test vectors in its own tests. A
  second copy would be held equal only by a pinned vector, so a change of form would reach `porelo-mcp` as a red test
  at best.
- The jar depends on the JDK and JSpecify alone and uses no reflection, so the native executable needs no
  reachability metadata for it.
- What stays here: the time limits, the choice of socket, the read of the run and the one resend after a `401`, the
  mapping of failures to `NOT_RUNNING`, `SOCKET_REFUSED` and `NO_ANSWER`, and the signer seam, whose task signer has
  `porelod`'s `SignFor` sign, for the service `planner`, the bytes the jar builds. `PlannerFormsTest` refuses a class of
  `porelo-mcp` that holds a form label, the address file's name, a token form or the JDK's HTTP client.

What would change the answer: a planner form that cannot be built without a dependency the native executable cannot
take.
