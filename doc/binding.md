# How the daemon starts porelo-mcp

The contract between `porelo-mcp` and `porelod`. It changes only together with porelo. What a task may call is decided
by `porelod` alone; `porelo-mcp` passes every answer and refusal on as it came.

## Start for a task

- `porelod` starts one `porelo-mcp` process per task it allows one, as the person's own user, again on resume, and
  stops it with the task:

        porelo-mcp serve --task <container> --socket <dir>/<container>.sock \
            --daemon-socket <dir>/<container>.daemon.sock --limits <line>

- `<dir>` is `$XDG_RUNTIME_DIR/porelo/mcp`, made by `porelod` with mode `0700`. `porelod` removes a stale socket of the
  task before a start or a resume.
- `--task` is the task's container. It names the process in its log and in `task status`, and is never sent to the
  daemon.
- Porelo sets `PORELO_TASK_PRINCIPAL` in the process's environment, at every start and resume, to the task's principal,
  `task:<project>:<task>` with the full names, as `SignFor` answers it. On a socket that signs for the planner the
  principal signed must be this one. A value that is no such principal, the empty one included, exits 2 before the token
  is read. It is no option, so a `porelo-mcp` that does not know it serves all the same.
  - Where it is not set, the principal signed must fit the container instead: `porelo-<project>_<task>`, or for the
    project `porelo` `porelo_<task>`, and `porelo-<task>` for one made before. A task whose container holds a short name
    is then refused the planner's tools.
- `--limits` is the limits line of porelo's `doc/limits.md`, read by `LimitFactors` of `porelo-wire`:
  - Each connection's deadline is 30 seconds times `services`, for the client to send its request and, apart, to
    take its answer. It never runs while a call waits for the daemon, which has
    [limits of its own](#how-long-a-call-waits-for-the-daemon).
  - Every time limit below that names a factor follows it. Without the option all four are 1.0.
  - A refused line exits 64 with `porelo-mcp: --limits: <what is wrong>` on standard error before anything else is
    done. The option without a value, or given twice, is a wrong argument and exits 2.
- The start goes in this order, and nothing of a later step happens when an earlier one failed:
  1. the arguments and `PORELO_TASK_PRINCIPAL` are read;
  2. the token is read from standard input;
  3. the daemon's description is read from the daemon socket;
  4. `--socket` is checked and bound;
  5. `ready` is printed on standard output and flushed.

## The daemon socket

- `--daemon-socket` is a socket `porelod` opens for this one process, bound to the task. It speaks HTTP/1.1 in the form
  of porelo-contracts: each call is a `POST` with its parameters as the JSON body. It serves only the calls the task's
  start grants, bounded by the `mcp` section of the signed project file, and takes the caller from
  the socket it is reached on, never from a field.
- `GET /openapi` answers the daemon's description, one OpenAPI 3.1 document in JSON that porelo-contracts generates from
  all of the daemon's contracts:
  - On the person's socket it is the full one. On a task's socket it is the one for a task, without the seven members of
    `Start` a task is not offered (`waitForSignIn`, `stopOnExit`, `endWithAgent`, `allRepositories`, `readOnly`, `given`
    and `conversation`), and without the paths the task's file does not allow. It keeps every schema and every error.
  - Every operation carries `x-mcp`, and an `operationId` stands once: the call's bare name. `porelo-mcp` takes every
    path from the document and holds none of its own.
  - `GET /openapi` and `Info` are on both kinds of socket, `SignFor` only where the task may reach the planner,
    `McpMethods` only on the person's. A path that was cut answers `404` as an unknown one does.
  - A document without `Info` is not the daemon's and is refused.
- `Info` answers the vendor, the product, its version and URL, and each contract's name and version, at once.
- `porelo-mcp` never opens the person's own daemon socket in this mode.

### How long a call waits for the daemon

- On both kinds of socket each call is bound from its begin, the connect included:

  | Call | Limit |
  |---|---|
  | every call not named below, `SignFor` and `porelo-mcp`'s own questions (the description, `Info`, `McpMethods`, `ToolsGranted`, each part of `HandInFetched`) among them | 30 seconds times `services` |
  | `Stop`, `Show`, `WorkHeld`, `Pending`, `Review`, `ReviewPage` | 60 seconds times the larger of `services` and `machines` |
  | every call asked for as a stream, but `Start` | 30 seconds times `services` to its first answer, none after it |
  | `Start` | 30 seconds times `services` until the daemon is shown to take calls, none after it |

- Which calls stream is what the daemon's description says, so a call added to the contract has the first limit, or the
  third as a stream, without a change here.
- Before a `Start` is sent, `porelo-mcp` asks `Info` on the same socket, on a connection of its own. Any answer shows
  that the daemon takes calls; without one in time the `Start` is refused and never sent. A daemon that hangs between
  the two is not noticed.
- A call past its limit is a [broken call](#tools) whose message says `porelod did not answer within <n> seconds`, names
  the socket, and says whether the call was sent and so may have run, or was not sent. The daemon goes on with a `Stop`
  whose caller is gone.
- **A call that never reached the daemon is tried again**: when the connect fails before its limit is over, as while
  `porelod` restarts, `porelo-mcp` tries again after a pause of 200 milliseconds that doubles up to 2 seconds, each times
  `retries`, for at most 10 seconds times `services`. A pause is at most half that time, and is then varied by up to
  a fifth.
  - All tries and pauses together stay within the call's own limit above; a `Start` has the limit until the daemon is
    shown to take calls, and once more for its own connect.
  - A call of which anything was sent is never sent again, whatever its method.
  - A cancel ends a pause, and nothing is sent after it. While one call waits, others go on.
  - This holds for the first question at the start too, so `serve` and `tasks` take up to 10 seconds times `services`
    to say that no daemon is there. `--check` asks once.
- **A daemon that is down is answered for at once**: after 5 calls in a row without an answer every further one is
  refused without a connect, for 10 seconds times `retries`. The refusal is a [broken call](#tools) that names the
  count, the time until the daemon is asked again and the last failure, and says that the call was not sent.
  - Then one call is let through at a time. Any answer to it, a refusal by name too, ends the refusing; a failure begins
    it anew. A `Start` counts as answered with the answer to `Info`, a stream with its first one.
  - A call counts once, however often it was tried; one that a cancel ended does not count.
- **Failed tries are said on standard error**, each in one line with the call's name, the number of the try, how long it
  took, a fixed word for the failure, with the system's own words when the connect failed, and the pause that follows.
  So are the beginning and the end of the refusing. A call answered at its first try has no line, and no line holds a
  parameter or an answer.

## The MCP socket

- Before binding, `porelo-mcp` refuses to start when `--socket` already exists, or when its directory is a symbolic
  link, is not owned by its own uid, or has a mode other than `0700`.
- It binds `--socket` and sets its mode to `0600`. It speaks MCP streamable HTTP on the path `/mcp` and listens on no
  TCP port. The gateway on the host connects to it; the task's container never sees it.
- On every connection it reads the peer's credentials (`SO_PEERCRED`) and closes, without an answer, a connection whose
  peer uid is not its own.
- It serves at most 128 connections at once, twice the calls that may run; the next one waits in the kernel's backlog.
- MCP's `ping` on a connection of its own is answered at once, beside as many calls as may run, without asking the
  daemon: the gateway asks it while a call is silent. It is the first era's plain request, a `POST` on `/mcp` with the
  token and `{"jsonrpc": "2.0", "id": ..., "method": "ping"}`, whatever era the silent call speaks.
- A connection that ends by a fault of `porelo-mcp`'s own is named on standard error in one line,
  `porelo-mcp: <task>: connection failed: <exception class> at <class.method>(<file>:<line>)`: the exception's first
  frame in `porelo-mcp`'s own code, else its top frame (`Unknown Source` and no line where a frame lacks them), and no
  frame when it has none. An `Error` is named the same way. The exception's message is never written, since it may
  quote what the client sent. A client
  that closes, breaks the connection or runs past its deadline leaves no line, also when its close reaches
  `porelo-mcp` wrapped in another exception.

## The token

- `porelod` writes the token on standard input as one line: 32 to 1023 printable ASCII bytes (`0x21` to `0x7e`),
  ended by `\n`. `porelo-mcp` reads at most 1024 bytes. Input that ends before the `\n`, is longer, or holds any other
  byte is refused before anything is bound. Standard input is then closed. The token is never on the command line or in
  the environment.
- A request without `Authorization: Bearer <token>`, or with another token, gets `401` with no detail. The SHA-256
  digests of the two tokens are compared in constant time, so the comparison does not depend on where or whether the
  lengths differ. The token is never logged.
- The gateway adds the header as the destination's key, so the agent in the task never holds the token.

## Tools

- Each call the daemon's description offers and marks for agents is one tool, named by its `operationId`, such as
  `List`. The members of its request body are the tool's arguments; its schemas and its words are the description's.
  - An enumeration is closed in the arguments. In an answer the contract writes plain text and names the known words in
    `x-porelo-words`, which an agent reads as `examples`: a client must take a word it does not know. The contracts'
    other `x-` marks stay out of what an agent reads.
- The marker is the operation's `x-mcp`: `true`, or `"false <reason>"` with a reason of 1 to 200 characters.
  - A call marked false is no tool and is left out without a word.
  - `SignFor`, `ToolsGranted`, `HandInFetched`, `Info` and the description itself are `porelo-mcp`'s own calls and never
    tools: one marked for agents all the same is named on standard error.
  - A call with no marker or a malformed one is no tool either and is named on standard error, so a fault in the
    contract opens nothing.
  - The tools are read once per process; when the allowed set changes, `porelod` restarts it.
- The arguments of a call go to the daemon unchanged; `porelo-mcp` does not check them against the schema, so a
  parameter the daemon refuses comes back as the daemon's own `InvalidParameter`.
- A refusal, the body `{"error", "parameters"}` with a status of its kind, reaches the agent as an MCP tool result with
  `isError: true`. It is read by its name, never by its status alone. Its structured content is
  `{"error": "<the error's name>", "parameters": {<the error's parameters as they came>}}`, and its text holds the
  same.
- A reply's structured content is the reply as it came, and its text is the same as JSON.
- A reply that carries the run's `result` as a string, as `Start`'s last one does, gets two texts instead:
  1. the result, after a line saying it is no answer when `resultKind` is `LAST_LINES` (or naming a kind this build
     does not know), and before a line saying it was cut when `resultCut` is true;
  2. the rest of the reply as JSON, without those three fields.

  The field decides, not the method, so `porelo-mcp` keeps no list of methods.
- A name that is no tool is a JSON-RPC error (`-32602`). A call the daemon cannot be reached for, because its socket
  is gone or the connection broke, is a JSON-RPC error (`-32603`) naming the socket; the process does not exit for it.
  When the call was already written, the error says that it may have run: `porelo-mcp` never repeats a call. An answer
  that is neither a JSON object nor a refusal with a name is such a broken call too.
- A call without a progress token, or from a client that takes no event stream, is made without asking for a stream. A
  call that needs one gets the daemon's own `StreamRequired` then, passed on as any other error.

## MCP versions

`porelo-mcp` speaks both eras of MCP, over stdio and over a task's socket alike; each request is read by itself, so a
client may use either. In both, `serverInfo.version` is the version its packages carry, such as `0.1.0~snapshot.5`, so
a client can tell which build it talks to.

- **The first era**, with `initialize`: it answers with the version the client asks when that is `2025-11-25`,
  `2025-06-18` or `2025-03-26`, and with `2025-11-25` otherwise.
- **`2026-07-28`**, without a handshake: a request whose `params._meta` names `io.modelcontextprotocol/protocolVersion`
  or `io.modelcontextprotocol/clientCapabilities`. A bare `server/discover` stays the first era's unknown method
  (`-32601`), which a client of both eras falls back on.
  - The version must be the string `2026-07-28`, else `-32602`, or `-32022` with `data: {"supported": [...],
    "requested": "..."}` naming every version of both eras. `io.modelcontextprotocol/clientCapabilities` must be an
    object, else `-32602`.
  - `server/discover` names every version spoken, newest first, the `tools` capability, `ttlMs` and `cacheScope:
    "private"`. Only it, `tools/list` and `tools/call` exist; `initialize` and `ping` are `-32601` in this era.
  - Every result carries `resultType: "complete"` and `_meta` naming `io.modelcontextprotocol/serverInfo`; `tools/list`
    also `ttlMs` and `cacheScope`. Tools, arguments, refusals and progress are as above; an unknown tool is `-32602` in
    both eras.
  - A notification need not name its version; one that names a version not spoken changes nothing, so its cancel
    cancels no call.
- **Over a task's socket**, a request is of `2026-07-28` when its body is, or it carries `Mcp-Method`, `Mcp-Name`, or
  `MCP-Protocol-Version: 2026-07-28`.
  - It must then carry `MCP-Protocol-Version` and `Mcp-Method` as its body says, a request's `_meta` the same
    version, and `Mcp-Name` exactly on `tools/call`, as the tool's name. None of these headers may appear twice.
  - A header that is missing or says otherwise, or a body that is no JSON object, gets `400` with `-32020` before the
    request is served.
  - A notification is taken with `202` without its version in `_meta`, and refused with `400` and `-32022` for a
    version not spoken.
  - A request the session refuses as such (`-32700`, `-32600`, `-32602`, `-32022`) gets `400` too.
  - A request of the first era with an `MCP-Protocol-Version` neither era has gets `400`.

## Ready and exit

- `porelo-mcp` prints `ready` on standard output once it listens, and logs on standard error. `porelod` waits for that
  line, as it does for the gate.
- On `SIGTERM` or `SIGINT` it closes `--socket` and removes the path it bound itself, never a path it found. A call the
  daemon still works on is cancelled. An answer being written is still written whole: the process waits for its
  connections, at most 2 seconds times the `machines` factor, and then exits.
- On `SIGQUIT` it prints its threads' stacks on standard error, a call that waits for the daemon among them, and goes on
  serving, in every mode; nothing of it reaches standard output. For a task `porelod` appends it to `mcp.log` in the
  task's state folder.
- Exit codes:

  | Code | Meaning | `task status` shows |
  |---|---|---|
  | 0 | stopped on `SIGTERM` or `SIGINT` | stopped |
  | 1 | failed while running, after `ready` | failed, with the code |
  | 2 | refused at start: wrong arguments, a refused `PORELO_TASK_PRINCIPAL` or token, or a socket path or directory refused | failed, with the code |
  | 3 | the daemon socket was not reachable, or its description not readable, before `ready` | could not reach its daemon socket, with the code |
  | 64 | refused at start: the limits line | failed, with the code |

## What is recorded

- `porelo-mcp` records each `tools/call` with OpenTelemetry, by the library `porelo-telemetry`, and sends spans,
  durations and its log lines as OTLP over HTTP to a collector: the one place it connects to over TCP. It records
  nothing of `initialize`, `ping`, `tools/list` or a refused HTTP request, and `--check` records nothing at all.
- The environment it is started with decides, in every mode. `porelod` gives `serve` these three:

  | Variable | Meaning |
  |---|---|
  | `OTEL_EXPORTER_OTLP_ENDPOINT` | the collector's address; without it `http://127.0.0.1:4318`, where nothing is said when no collector answers |
  | `OTEL_SDK_DISABLED` | `true` records and sends nothing |
  | `TRACEPARENT` | the trace the process was started in, which each call's span links |

- **The span of a call** is `tools/call <tool>`, or `tools/call unknown` for a name nobody offers. It ends with the
  answer or with the cancel, whichever comes first.
  - Over stdio it continues the trace the client names as `traceparent` in the request's `_meta`.
  - On a task's socket it continues the one in the HTTP header `traceparent`, which Porelo's gateway sets after it took
    the agent's off. One in `_meta` is the agent's own choice and is only linked.
  - Without a trace, or with a malformed or doubled one, the call opens a trace of its own. It is never refused for it.
    A `tracestate` is never read or passed on.
- **Each request a call makes** to the daemon or the planner is a span below it and carries that span's `traceparent` as
  a header, on both of the planner's sockets outside what a task signs. `GET /run`, the reading of a description,
  `SignFor`, `ToolsGranted` and `McpMethods` have no span and carry no trace.
- **What it holds** is names alone:
  - The call: `mcp.method.name`, `gen_ai.tool.name`, `network.transport`, `porelo.mcp.mode`, and in `serve`
    `porelo.task`.
  - A request to the daemon: `rpc.system`, `rpc.service`, `rpc.method`.
  - A request to the planner: `http.request.method`, `url.template`, which is the path with its parameters not filled
    in, and `http.response.status_code`.
  - `error.type` of what failed: a refusal's name where the backend's description names it, else `_OTHER`; the reason
    the planner was not reached; `cancelled`; or JSON-RPC's code.
- **The duration** is the histogram `mcp.server.operation.duration`, by tool, mode and `error.type`. It counts the
  finding of the tool too, which may read the planner's description; the span starts once the tool is found.
- **A log line** is printed whole and exported with its fixed words and names alone, without a path or what a client,
  the daemon or the planner said. The line of a failed connection carries its call's trace.
- No argument, answer, token, request id or name a client made up is recorded.
- On its way out `porelo-mcp` sends what is left for at most half a second. In `serve` this comes after the wait for its
  connections and stays with it well below the time `porelod` gives it. `tasks` and `planner` end at once on a signal,
  and what they had not sent by then is lost; the end of standard input loses nothing.

## Outside a task: stdio

- `porelo-mcp tasks [--daemon-socket <path>] [--limits <line>]` serves a person's own MCP client on the host over
  standard input and output, on the person's own daemon socket, by default `$XDG_RUNTIME_DIR/porelo/porelod.sock`.
- `porelo-mcp planner [--limits <line>]` serves a person's own MCP client over standard input and output with the
  operations of the planner of the person's account on this machine (see
  [The person's planner's operations](#the-persons-planners-operations)), on the planner's own socket.
- It offers the methods the daemon marks for agents (see [Tools](#tools)), and never one of porelo's hand-kept
  never-set - such as stopping every task, clearing the vault, or panic - whatever its marker says.
- The never-set comes from the daemon at run time, by `McpMethods`, whose answer `never` lists
  each by its bare name, as a tool is named. A method marked for agents that the set names is no
  tool and is named on standard error as a contradiction, so a fault on one side alone opens nothing. A daemon that does
  not answer `McpMethods`, or answers no list of names, gets no tools offered.

### Streams

- A call over stdio, or over a task's socket from a client whose `Accept` names `text/event-stream`, that carries
  `_meta.progressToken` asks the daemon for a stream (`Accept: text/event-stream`), when the call's description
  declares one. Each event `more` and `last` goes to the
  client at once as `notifications/progress`, with that token, a `progress` counting from 1, and the reply as JSON text
  in `message`. The reply of `last` is also the tool's result; the event `error`
  is a refusal. A stream that ends with neither is a broken call, never an end.
- Without a progress token a call is answered once, as the daemon answers a call without a stream. A call that
  declares no stream gives its one reply as progress too.
- A call answered once is cancelled as a stream is: by `notifications/cancelled` naming it, and over a task's socket by
  its client closing the connection. `porelo-mcp` then closes its daemon connection and frees its place.
  - Over stdio it runs beside the next messages, so its answer may come after theirs. The end of standard input ends
    every stream but waits for the answers of the calls answered once.
  - A cancelled call of `porelo-mcp planner` gets no answer, while its request to the planner runs on within the
    planner request's own limit, except the transfer of a [file](#files), which ends.
  - A task's call is cancelled also while its request to the planner is
    [signed for](#the-planner-on-a-tasks-socket).
- A stream that sends only on a change, such as `Watch`, ends only when the client sends `notifications/cancelled` for
  its request. `porelo-mcp` then closes that daemon connection and sends no answer, as MCP has it. What the stream sent
  is in its progress notifications.
- At most 64 calls, streamed or answered once, run at once in one stdio session or on one task's socket, and only one
  per request id; one more, or a second one under an id still running, is refused at once with JSON-RPC error
  `-32600`. When standard output fails, every call ends.
- Over a task's socket such a call is answered `200` with `Content-Type: text/event-stream` and
  `Transfer-Encoding: chunked` as soon as the stream starts:
  - Each message, the progress and then the result, is one `data:` line and an empty line in a chunk of its own. The
    stream's end is the last chunk, after which the connection closes.
  - A stream cancelled, or whose client is gone, ends without the last chunk.
  - The connection's deadline bounds the request, the taking of a single answer and of the last chunk, not a stream.
  - A client that closes the connection - or only its sending half, which MCP clients do not do - has cancelled the
    stream.
  - `notifications/cancelled` on another connection cancels it by its request id, and closes its connection, so a
    write the client no longer reads is let go. A cancel that comes a moment, up to 10 seconds, before the call it
    names ends that call as it starts.
  - The bound of 64 and one stream per id hold for the whole socket.
  - A client whose `Accept` takes no `text/event-stream` (its media range in any case, without `q=0`) gets one
    answer, as without a token.

## The planner of this machine

`porelo-mcp` calls the planner of the account it runs under, on the machine it runs on, by the planner's own contract
(`Planner` in porelo-contracts), over the HTTP library `porelo-contracts-http`. The planner's `porelo-planner-client`
holds the sockets' checks and the task form below. It reads no file of the planner's and holds no token.

- **The sockets.** `porelo-planner/planner.sock` and `porelo-planner/tasks.sock` in the account's runtime directory
  (`XDG_RUNTIME_DIR` when set and not empty, else `/run/user/<uid>`), found anew for every call:
  - every directory above is closed to other accounts and no symbolic link;
  - `porelo-planner` is this account's, mode `0700`; each socket is this account's, mode `0600`, no symbolic link;
  - a path longer than a socket's 107 bytes is refused.

  No socket means no planner runs (`NOT_RUNNING`); anything else is refused by name (`SOCKET_REFUSED`).
- **Which machine.** It reaches no planner but the one of the account it runs under on the machine it runs on: it
  takes no option, host name or address for it. For a task that is the planner of the person's account on the
  machine the task runs on, also when that account has no login session and the planner runs as its user service, and
  also when the person's own computer runs a planner of its own. `porelo-mcp planner` over stdio reaches the planner
  of the machine the client runs on, and what it writes there has the person as its maker. A project that planner
  does not plan is its refusal `404 NoSuchProject`, which reaches the agent as it came.
- **Which socket.** Over stdio, `porelo-mcp planner` calls `planner.sock`, whose mode and folder are the access: no
  token, no signature, no proof. For a task, `serve` calls `tasks.sock` alone, every request signed by the task's key
  (see [The planner on a task's socket](#the-planner-on-a-tasks-socket)). Neither ever opens the other's socket.
- **Each request** is HTTP/1.1 on one connection of its own, `Host: localhost`, following no redirect; an answer is
  read framed by `Content-Length`, in chunks or to the connection's end, at most 16 MiB. The time limits:

  | Request | Limit, times `services` |
  |---|---|
  | a read (`GET`), the run's `GET /run` among them | 30 seconds |
  | a write (`POST`, `PUT`, `DELETE`), and a file either way | 10 minutes |

## The person's planner's operations

- At start, `porelo-mcp planner` reads the running planner's description, `GET /openapi` (OpenAPI 3.1, JSON), once. Each
  operation marked `x-mcp: true` is one tool, named by its `operationId`, described by its group, its summary and its
  description; every other operation is no tool. An operation added to the planner and marked arrives as a tool
  without a change here.
- An operation whose body or answer is a schema of `format: binary` carries a file; see
  [Files](#files). Its media type decides nothing.
- The group is the operation's one tag in the description. MCP's tool list has no group of its own, so each tool's
  description opens with the line `Group: <tag>.`, over stdio and on a task's socket alike; `porelo-mcp` holds no list
  of groups.
- A tool's input is one object: the operation's path and query parameters by name, and its JSON request body as
  `body`; its schemas come from the description, every `$ref` resolved into the tool's own `$defs`, named by its
  decoded pointer and written back percent-encoded where a URI fragment needs it. Its output schema is the lowest 2xx
  answer's JSON schema when its type is `object`; `{"type": "object", "properties": {"result": <schema>},
  "required": ["result"]}` when its type allows no object, since such an answer comes under `result`; and a bare
  object schema when it may be either.
- A description is refused whole when a schema's own `$defs` holds the name a reached component takes, when an
  `x-mcp: false <reason>` carries a reason that is empty, not its stripped form or longer than 200 characters, or when
  an operation marked `x-mcp: true` has not exactly one tag or no `x-mcp-access` of `read` or `write`.
- A call fills the path, each argument percent-encoded as one segment (an empty one, `.` and `..` are refused), adds the
  query in the declared order and sends `body` as JSON on the planner's socket as above. An argument that cannot be
  sent, or one the description requires and the call leaves out (a path parameter, a query parameter marked required,
  a required `body`), is refused as `InvalidArgument` naming it, before anything is sent.
- A 2xx answer's body is the result, an object as it came, any other JSON value or text under `result`.
- Any other status is a tool error named by the problem body's `title` (or `HttpStatus<code>`), with
  `{"status": <code>, "body": <the body>}` as it came. A `Retry-After` header of plain seconds up to 3600, such as the
  planner's while the board loads or its `503 VerifierBusy` to a task's call, is added as `"retryAfter": <seconds>`;
  any other value is left out. No other header is passed on, and the planner's tools stay offered. The planner's 503
  `VaultLocked` while
  the Porelo-Vault is locked also names its wait in the body as `parameters.retryAfter` (seconds).
- A planner that is not running, or whose socket is refused, is named on standard error at start with its reason
  (`NOT_RUNNING`, `SOCKET_REFUSED`, ...), and the client is offered no tools; a call that finds it gone later is a
  JSON-RPC error (`-32603`) naming the reason.
- A request that may have reached the planner but got no answer within its limit, lost its connection before one, or
  was answered with more than 16 MiB or in no form HTTP allows, fails as `NO_ANSWER`: the planner may still carry it
  out. The error names the way back: a call whose body carried a `requestKey` is sent again unchanged with the same key,
  or, since the planner keeps a key only for a while, asked for with `getSave` first when much time has passed or the
  planner was started anew; any other is sent again only after the caller read what the planner holds. porelo-mcp passes
  the key on as the caller wrote it and never makes one up. `NOT_RUNNING` means not one byte was sent.
  A `401` on `planner.sock` is `NOT_ACCEPTED` at once. porelo-mcp never sends a request again itself, except a task's
  after a `401` to a planner started anew.

## Files

An operation of the planner whose body or answer is a schema of `format: binary` carries a file, unless JSON is offered
beside it.

- **A file as the body.** The tool takes `file`, a path relative to the working folder, in place of `body`; its bytes
  are sent as `application/octet-stream` with their `Content-Length`, read as they are sent.
- **A file as the answer.** The tool lists an object of `contentType`, `size` and `url`, with `path` for a written file and
  `name` for a shown one:
  - A PNG, JPEG, GIF or WebP whose `Content-Length` is at most 5,000,000 and whose first bytes are those of its type
    comes back as an image beside a text with its name, type, size and address, and is written nowhere.
  - Any other file is written: outside a task into `attachments` in the working folder, inside one through
    `HandInFetched`.
  - `contentType` is the type the planner declares; for a written file it is not checked against the content.
  - `url` is the planner's `Content-Location` without query and fragment, since a tracker's query can carry a signature.
    An attachment's id can name another file once the item was changed, so the tool's description has the agent compare
    `url` with the attachment's own. `porelo-mcp` compares and refuses nothing.
- **The name** is the one in `Content-Disposition`, `filename*` before `filename`, read strictly. Letters, digits, `.`,
  `_` and `-` stay, everything else becomes `_`, and so does a leading `-`; it is cut to 100 characters and 254 bytes
  with its extension kept. No space stays, since `porelod` types the name into the task's terminal, where words would
  read as its own. A header without a readable name, an empty name and one that starts with a dot give `attachment` with
  the extension of the type.
- **The bounds.** A file has at most 25,000,000 bytes either way; which types and sizes the forge takes is the planner's
  answer alone. At most two files are under way at once in one process; a third waits, at most as long as a write may
  take, and is then refused with nothing sent. A cancel closes the connection of its transfer and keeps no file, but for
  a last part already on its way to `porelod`.

**The working folder** is the folder `porelo-mcp planner` was started in, held by its descriptor from then on, so a
folder exchanged later leads nowhere else.

- It is refused when it is `/`, the person's home folder or one above it, when that home folder, as the account or as
  `HOME` names it, is not there, and when the kernel lacks `openat2`. Then both file tools refuse before anything is
  sent, and every other tool works.
- A path is refused before the kernel is asked when it is absolute or empty, holds a control character, or has a part
  that is empty or starts with a dot. It is opened beneath the folder's descriptor, over no symbolic link, no magic link
  and no mount.
- What was opened must be a regular file with one name and at most 25,000,000 bytes, and is read by the same descriptor.
- A fetched file lies in the subfolder `attachments` alone, never in the folder itself, since a stranger names it and a
  build or an agent would take a `Makefile` or an `AGENTS.md` there as the project's own. The subfolder is made when it
  is missing and opened with the same guard; when a link or a file has its name, the call is refused.
- Its name there gets a leading `_`, so an agent, a build or a test run takes no `CLAUDE.md`, `conftest.py` or
  `x_test.go` among them as the project's own. A Python name that ends in `_test.py` is not covered: a test run over the
  whole folder still finds it.
- It is written there under a random name `.porelo-mcp-<hex>` and moved to its own name without ever replacing one that
  is there; when it fails, it is removed. Only a process ended by a signal in the middle can leave such a file.
- `porelo-mcp`'s own refusals are `FileRefused` with `{"file", "why"}` and `FileExists` with `{"file"}`: the agent's own
  path or the file's name and fixed words, never a path of the machine.

**Inside a task** a fetched file goes to the task's own daemon socket with `HandInFetched`, `porelo-mcp`'s own call and
never a tool, and the tool answers `/porelo/files/<name>`.

- It is held in memory until it is whole, since the first part already names the SHA-256 of the whole file. The parts
  have at most 2 MiB; each names the file, its size, its SHA-256, its offset and in `from` the planner's
  `Content-Location` as it came.
- One file is handed in after another, since the daemon takes one fetched file at a time from a task. One that broke off
  keeps the others out as `HandInInProgress` until the daemon drops it, 10 minutes after its last part.
- When `PartOutOfOrder` says that the daemon holds a beginning of the same file, it goes on from there, once. Every
  other refusal, such as `FileNameRefused`, `FileTooLarge` or `HandInInProgress`, reaches the agent by its name; no
  other name is tried.
- A task has no working folder here, so a call that takes a file is refused as `FileRefused`.

## The planner on a task's socket

- **The switch.** `serve` looks for the planner beside the daemon's tools only when the task's daemon socket describes
  `SignFor`. `porelod` carries that call, marked `x-mcp: false`, on a task's own socket only
  while the task's signed project file names a service under its top-level `signed` key, apart from `mcp`; it is never
  on the person's own socket, and it is never a tool: one the daemon marks for agents all the same is named on standard
  error and not offered. A project with `signed` and no `mcp` section gets a task socket that carries `SignFor` alone,
  and its task is offered the planner's tools only. No argument of `serve` turns it on. porelod announces no list of
  the services: a project whose `signed` lacks `planner` gets the refusal `ServiceNotSigned` at the first signature,
  shown by the status tool.
- **The signature.** For each request, `GET /openapi` included, `porelo-mcp` builds the bytes of form
  `porelo-service-planner-task-request-1`: the label, a zero byte, then each field as its length in four bytes big
  endian and its bytes: the method, the raw request target, `Host`, `Content-Type` (empty when absent), the SHA-256 of
  the body, the time in UTC seconds in decimal and the 16-byte nonce; `Host` is `localhost`.
  - An eighth field binds the planner's run: the SHA-256 of the 32 bytes `GET /run` answers on `tasks.sock`, read for
    each call, unsigned and not secret, new at each start of the planner. A signature made for one run fails at the
    next; that planner answers `401`, the sockets are found and checked anew, the run is read once more, and the
    request is signed and sent again once, only
    when the run changed, else it is `NOT_ACCEPTED`. A run that cannot be read is `NOT_RUNNING` or `NO_ANSWER` with
    the call itself not sent.
  - It calls `SignFor(service: string, bytes: string) -> (signature: string, principal: string)` with the service
    `planner` and the standard base64 of those bytes (at most 4 KiB). `porelod` refuses a service the project does not
    list, and bytes without the label `porelo-service-planner-task-request-1`; it signs in the namespace
    `porelo-service-planner` with the task's key and certificate, and answers the armored SSHSIG, which carries the
    certificate, and the principal `task:<project>:<task>`.
  - `SignFor` is asked for at most 30 seconds times `services`; without an answer the call ends as `NOT_SIGNED`, naming
    it. A cancel of the agent's call closes the `SignFor` connection at once, also while a first call reads the
    planner's description, and the call's request is not sent to the planner. A request already sent runs on.
  - The request carries `Porelo-Task-Signature: porelo-service-planner-task-request-1;t=<time>;n=<nonce>;s=<SSHSIG>`,
    nonce and SSHSIG blob in base64url without padding.
  - A principal outside Porelo's project and task name forms, or of a task other than the one served, as
    [the start](#start-for-a-task) names it, is refused and nothing is sent.
- **The project.** Only the planner's operations marked `x-mcp: true` that take a `project` path parameter are tools.
  `project` is left out of each tool's input, a call naming it is refused as `InvalidArgument`, and every call's path
  names the project of the principal, so a task never names another project.
- **What is not for a task.** An operation the planner marks `x-porelo-task: "false <reason>"` is not offered on a
  task's socket, and the grant is not asked about it. A call that names it all the same is the tool error `NotForAgents`
  with `{"operation", "why"}`, the mark's reason, before anything is asked, signed or sent. Only the mark says so, never
  what the operation carries. The mark has the form of `x-mcp`; any other refuses the description, and an operation
  without it is open.
- **What the task's grant allows.** Of these operations a task is offered only those its grant allows. `porelo-mcp`
  asks the task's daemon socket with `ToolsGranted` for the service `planner`, each operation with its name, the kind
  `tool` and its `x-mcp-access`, and offers what is answered of those it asked for. It reads no pattern and compares no
  access itself.
  - It asks at each `tools/list`, and at a first call without one, for at most 30 seconds times `services`. It does
    not ask before each call: the planner asks `porelod` for every call, and only that check counts. A grant narrowed
    since the last list is the planner's `403 OperationNotGranted` for that call.
  - A call of an operation the grant does not allow is the tool error `OperationNotGranted` with
    `{"operation": <name>}`, before anything is signed or sent for it; the granted tools stay offered.
  - Where the socket has no `ToolsGranted`, refuses it or grants nothing, no planner tool is offered and the status
    tool says `NOT_GRANTED`; a grant known before is dropped when the question fails.
  - `ToolsGranted` is never a tool. `porelo-mcp` offers no resource and no prompt and asks for no sampling, so a grant
    for those changes nothing here.
- **When the planner runs.** Its description is read at the first `tools/list`, or the first call of a name that is no
  daemon tool, and again at each while it could not be read, so a planner started after the task is offered. A call
  that finds the planner no longer running drops what was read, so its tools are absent again until it runs. While
  they are absent the daemon's keep working, and such a call is a JSON-RPC error (`-32603`) naming the reason,
  `NOT_RUNNING` among them. The reason is named on standard error once while it lasts. One reading runs at a time; a
  look while it runs gets the daemon's tools at once, and a call of a planner tool then is a JSON-RPC error saying the
  description is still being read. Tool names of the
  planner and the daemon never meet: a planner whose operation is named as a daemon method offers no tools.
- **The status tool.** While the planner's tools cannot be offered, the task's tools hold one more, `plannerStatus`,
  the one tool not generated from a contract. Its description and its call answer say why:
  - `offered: false` and a `reason`: one of the reasons above, or `DESCRIPTION_REFUSED`.
  - Fixed `words` for that reason, never a path or an address.
  - For a refusal of `porelod`'s, the refusal's name as `refusal`, its `parameters` as they came, and the words
    of that error in the socket's own description as `description`, its parameters cut at 500 characters there.
  - Its call reads the planner again; once it can be offered, the call answers `offered: true`, the next
    `tools/list` holds the planner's tools, and `plannerStatus` is gone. A look that comes while another reads the
    description is told `READING`.
  - A task socket without `SignFor` never shows it. A daemon call named `plannerStatus` stops `serve`; a
    planner operation of that name refuses the planner's description, as `DESCRIPTION_REFUSED`.
- **Refusals.** A refusal of `SignFor`, such as `ServiceNotSigned`, `TaskUncertified` or `CertificateEnded`, is a
  JSON-RPC error (`-32603`) naming `NOT_SIGNED` and the refusal; nothing is sent to the planner. A planner's refusal,
  such as `403 PersonOnly`, is a tool error as in [The person's planner's operations](#the-persons-planners-operations).
- **The tool list may change** on a task's socket: its `ttlMs` is 0.

## Checking it

- `porelo-mcp --check [--daemon-socket <path>] [--limits <line>]` says whether it reaches the daemon, with the version
  of porelod from `Info` and the calls it is offered.
- The daemon socket is by default `$XDG_RUNTIME_DIR/porelo/porelod.sock`.
- It exits 0 when it reached the daemon: `Info` named a version and `GET /openapi` answered the
  daemon's description. It exits 3, naming what it tried, when it did not, or when `XDG_RUNTIME_DIR` is unset or
  empty and no socket was given. It exits 2 for a wrong argument, and 64 for a refused limits line.
- `tasks`, `planner` and `--check` take `--limits` as `serve` does, so a client that passes the line on to what it
  starts is never refused for it: `tasks` and `--check` hold each call of the daemon within
  [its limit](#how-long-a-call-waits-for-the-daemon), and `planner` each request to the planner within its limit times
  `services`.
