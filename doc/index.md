# Porelo MCP

`porelo-mcp` gives an AI coding agent such as Claude Code or Codex Porelo's tools, over MCP, the Model Context
Protocol through which an agent calls tools outside itself.

## What it does

- **Your tasks, with your own rights**: `porelo-mcp tasks` lets the agent you run yourself list, start, stop and
  watch your tasks and read their logs.
- **The planner's board**: `porelo-mcp planner` lets it list and read stories and issues, move them and change
  their fields and texts, while the planner runs for your account on that machine.
- **Tools inside a Porelo task**: `porelod`, the part of Porelo that runs on the machine the task runs on, starts one
  `porelo-mcp` for a task when the project file allows it, so a coordinating task can start, follow and stop the tasks
  it needs, and read and change its project's board with that machine's planner.
  Nothing has to be set up for this beyond the package.
- **Porelo decides**: the agent can do only what Porelo offers to agents, and every answer and every refusal is
  Porelo's own. What a task may call is set in the project's signed project file and decided by `porelod`, never by
  `porelo-mcp`.
- **No files, no commands**: the agent never reads Porelo's files or types `porelo` commands.
- **[Porelo MCP](porelo-mcp.md)**: controlling tasks on your computer and inside a Porelo task.
- **[Planner MCP](planner-mcp.md)**: reading and updating the planner's board.

For example, you ask the agent in your terminal "which of my tasks are still running, and what does the last one's
log say?" The agent calls the tools `List` and `Tail`, and Porelo answers.

## How it is installed

- **From the same package repositories as Porelo**, as `porelo-mcp`, a `.deb` and an `.rpm`, each for x86-64 and for
  arm64. It puts the executable `/usr/bin/porelo-mcp` on the path and installs no service of its own. It needs glibc
  2.34 or newer and zlib.

        sudo apt install porelo-mcp     # Debian, Ubuntu
        sudo dnf install porelo-mcp     # Fedora

- **See that it works**: `porelo-mcp --check` names the version of the running Porelo and every tool it offers to
  agents, and exits 0. Exit 3 says that it could not reach Porelo, and why.
- **Add it to your agent** as an MCP server that is started as a command. In Claude Code:

        claude mcp add porelo-tasks -- porelo-mcp tasks
        claude mcp add porelo-planner -- porelo-mcp planner

  Another MCP client takes the same: the command `porelo-mcp` with the argument `tasks` or `planner`. The agent
  lists the tools in its MCP view; a tool Porelo refuses comes back as an error with Porelo's reason.
- **The licenses of what it compiles in** stand in full in `THIRD-PARTY-NOTICES`, under
  `/usr/share/doc/porelo-mcp/` from the `.deb` and as a `%license` file from the `.rpm`.

## A short technical overview

- **The tools are generated, never written by hand**: from the OpenAPI description Porelo's daemon serves at
  run time, every call marked for agents, and from the planner's OpenAPI description, every operation marked for
  agents. A call or operation added there and marked arrives as a tool without a change here.
- **It holds no rule of its own** and passes every call on unchanged. For a task it serves MCP over HTTP on a Unix
  socket only the person's own account can open, with a token, and never listens on a network port; on your own
  computer it speaks over standard input and output.
- **How `porelod` starts and binds it**, its tools, refusals, streams and exit codes:
  [How the daemon starts porelo-mcp](binding.md).
- **Why it is built as it is**: [Decisions](https://github.com/porelo-ai/porelo-mcp/blob/main/doc/decisions.md). **Building it from source**:
  [Building porelo-mcp](building.md).
