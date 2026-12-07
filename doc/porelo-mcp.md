# Porelo MCP

`porelo-mcp` gives an AI coding agent tools to list, start, stop, and watch Porelo tasks and inspect their logs and
gate pushes over MCP, the Model Context Protocol.

- **On your own computer**: `porelo-mcp tasks` runs as a local MCP server so your agent can control tasks with your own
  rights.
- **Inside a Porelo task**: `porelod`, the Porelo daemon on the machine the task runs on, starts `porelo-mcp` for a task when the
  project's signed project file allows it, so a coordinating task can start, follow, and stop other tasks.
- **Live updates or single replies**: your agent can stream task changes and log lines as they arrive, or ask once for
  a snapshot.
- **Porelo decides**: every tool comes from the running daemon, and every answer or refusal is Porelo's own.

## How to add it

On your own computer:

1. Install the `porelo-mcp` package (see [How it is installed](index.md#how-it-is-installed)).
2. Check that it reaches your running Porelo daemon:

   ```sh
   porelo-mcp --check
   ```

   It prints the running Porelo version and the tools offered to agents, then exits `0`.
3. Add it to your agent. In Claude Code:

   ```sh
   claude mcp add porelo-tasks -- porelo-mcp tasks
   ```

   In another MCP client, add a server with the command `porelo-mcp` and the argument `tasks`.

Inside a Porelo task, you do not need to add anything. `porelod` starts `porelo-mcp` for the task automatically when
the signed project file allows it.

In detail: [Outside a task: stdio](binding.md#outside-a-task-stdio)

## You want to see what your tasks are doing and read a log

You ask your agent: "Which of my tasks are running, and what are the last three lines of `demo-1`'s log?"

The agent calls `List`:

```json
{}
```

Porelo returns the tasks on your computer:

```json
{
  "tasks": [
    {
      "name": "porelo-example_demo-1",
      "project": "example",
      "repository": "app",
      "task": "demo-1",
      "running": true,
      "activity": "WORKING",
      "state": "Up 4 minutes"
    }
  ],
  "unrecognized": []
}
```

The agent then calls `Tail` for that task's log:

```json
{
  "task": "porelo-example_demo-1",
  "log": "task.log",
  "last": 3,
  "formatted": true
}
```

Porelo returns the recent lines and an offset for reading earlier ones:

```json
{
  "lines": [
    "Running unit tests...",
    "42 passed, 0 failed",
    "Pushing branch to gate"
  ],
  "offset": 12480,
  "of": "log-1"
}
```

When your client requests progress updates, tools such as `Watch` and `Tail` stream new events and lines as they
happen.

In detail: [Streams](binding.md#streams)

## You want to start a task and stop it later

You ask your agent: "Start an unattended task `demo-2` in project `example` on repository `app` to run the test suite."

The agent calls `Start`:

```json
{
  "project": "example",
  "repository": "app",
  "task": "demo-2",
  "mode": "UNATTENDED",
  "prompt": "Run the test suite and fix any failing test."
}
```

Porelo creates the container and returns the result:

```json
{
  "container": "porelo-example_demo-2",
  "action": "CREATE",
  "baseBranch": "main",
  "exitCode": 0
}
```

Later, you ask your agent: "Stop `demo-2`." The agent calls `Stop`:

```json
{
  "task": "porelo-example_demo-2"
}
```

Porelo stops the container and its helpers while keeping its workspace intact:

```json
{
  "outcome": "STOPPED",
  "helpers": 2,
  "surviving": 0,
  "detail": ""
}
```

## You want to inspect work waiting at a project's gate

A gate holds commits pushed by a task until a person reviews and approves them. You ask your agent: "What is waiting at
the gate for project `example`, and what files did `demo-1` change?"

The agent calls `Pending`:

```json
{
  "project": "example",
  "repository": "app"
}
```

Porelo lists the pushes waiting at the gate:

```json
{
  "mirror": "/var/lib/porelo/example/app.git",
  "mode": "gatekeeping",
  "seededFrom": "",
  "pending": [
    {
      "name": "demo-1",
      "commit": "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2",
      "subject": "Fix retry loop in worker",
      "waiting": "6 minutes"
    }
  ]
}
```

The agent then calls `Review`:

```json
{
  "project": "example",
  "repository": "app",
  "name": "demo-1"
}
```

Porelo returns the commit summary, ranked file list, and diff:

```json
{
  "commit": "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2",
  "arrival": "accepted",
  "files": [
    {
      "path": "src/worker.java",
      "status": "M",
      "added": 14,
      "removed": 3,
      "rank": "ORDINARY",
      "reason": ""
    }
  ],
  "log": "a1b2c3d Fix retry loop in worker\n",
  "diff": "--- a/src/worker.java\n+++ b/src/worker.java\n..."
}
```

## You want an agent inside a task to report progress and finish

Inside a Porelo task, the agent sees only the tools the signed project file grants. You brief the task: "Report when
the tests pass, then mark the task done."

The agent calls `Report`:

```json
{
  "task": "porelo-example_demo-1",
  "kind": "progress",
  "text": "All 42 unit tests passed."
}
```

Porelo stores the report and returns its sequence number:

```json
{
  "seq": 1
}
```

The agent then calls `Done`:

```json
{
  "task": "porelo-example_demo-1",
  "outcome": "DONE",
  "why": "Tests pass and changes are pushed to the gate."
}
```

Porelo records the declaration and returns an empty object:

```json
{}
```

## Its tools

Every method of the daemon's interface marked for agents appears as a tool with the same name.

In detail: [Tools](binding.md#tools)

| Tool | What it does |
|---|---|
| `List` | List every task on this machine, running or stopped. |
| `Done` | Declare from inside a task that its work is done or blocked. |
| `Report` | Send a numbered text report from inside a task to its caller. |
| `Watch` | List all tasks and stream updates whenever task state changes. |
| `Start` | Create a new task or resume a stopped one. |
| `Stop` | Stop a running task and its helpers while keeping its workspace. |
| `Logs` | List the log files available for a task. |
| `WorkHeld` | Check a task's uncommitted files and unpushed commits. |
| `ImageSettings` | Show the settings recorded when a task's container image was built. |
| `Tail` | Read a task's log file and follow new lines as they arrive. |
| `LogBefore` | Read older log lines before an offset returned by `Tail`. |
| `HandIns` | List the history of files handed into a task across its runs. |
| `Usage` | Read current or last retained token and resource usage for a task. |
| `Projects` | List the projects known to the daemon on this machine. |
| `WatchProjects` | List all projects and stream updates whenever project state changes. |
| `ProjectFileSchema` | Return the allowed sections and keys of a project file. |
| `ProviderModels` | Show the default model each provider would use for a project. |
| `Sets` | List the curated outbound network host sets installed on this machine. |
| `Reach` | Show what a task can reach, hold, spend, and produce. |
| `Pending` | List pushes waiting for review at a project's gate. |
| `Review` | Inspect a pending gate push's commits, ranked files, and diff. |
| `ReviewPage` | Fetch the next page of a large `Review` result. |
| `Arrivals` | Read the host's arrival ledger for a project repository. |
| `Peers` | List the peers a task may message and their trust state. |
| `Held` | List messages currently held for a person's decision. |
| `Limits` | Read the machine's four timeout scaling factors from account settings. |
| `AccountSettings` | Read the account's retention and duration settings in days. |
| `McpMethods` | List the daemon methods that are never offered as MCP tools. |
| `Events` | Read the account's hash-chained log of security-relevant events. |
