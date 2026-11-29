# porelo-mcp

<img src="doc/images/crazy-chicken.svg" width="350" alt="Crazy chicken - just hatched">

> **Crazy chicken - just hatched.** Interfaces, formats and even the purpose may change any day. Use it only to try ideas, never to build on.

`porelo-mcp` gives an AI coding agent such as Claude Code or Codex Porelo's tools, over MCP.

- **Your tasks**: list, start, stop and watch them, and read their logs (`porelo-mcp tasks`).
- **The planner's board**: read and move stories and issues, change their fields and texts (`porelo-mcp planner`).
- **Porelo decides**: every answer and every refusal is Porelo's own.

For example, you ask the agent "which of my tasks are still running, and what does the last one's log say?"; it calls
the tools `List` and `Tail`, and Porelo answers. What it does: [Porelo MCP](doc/index.md).

## How it is installed

From the same package repositories as Porelo, as the `.deb` or `.rpm` package `porelo-mcp`, then added to the agent as
the MCP server command `porelo-mcp tasks` or `porelo-mcp planner`: [How it is installed](doc/index.md#how-it-is-installed).

## A short technical overview

Every method of the daemon's `org.fuin.porelo.Tasks1` interface marked for agents becomes a tool, generated from the
interface the daemon describes, so a method added and marked there arrives as a tool without hand work.

- [server](server/README.md) - the `porelo-mcp` program.
- [How the daemon starts and binds it for a task](doc/binding.md).
- [Building it from source](doc/building.md).

## License

GPL-3.0-or-later, see [LICENSE](LICENSE).
