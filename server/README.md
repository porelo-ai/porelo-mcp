# Server

The `porelo-mcp` program: it reads the daemon's OpenAPI document and offers each of its calls marked
for agents as an MCP tool, passing every call on unchanged and every answer and refusal back as it came. It holds no
rule of its own, and it never parses the `porelo` command's output or reads Porelo's files; it reaches the planner over
the planner's own sockets.

- Besides the JSpecify annotations, it depends on `porelo-contracts-http`, for HTTP to the daemon and the planner, on
  `porelo-contracts-base`, for JSON, on `porelo-wire`, for the limits, and on the planner's `porelo-planner-client`,
  which finds and checks the planner's sockets and builds its task form. Failsafe paces the tries of a call that
  never reached the daemon; why it is taken, and why no MCP SDK is in
  [doc/decisions.md](../doc/decisions.md). It uses no other Porelo package, which `PackageRelationsTest` holds against
  the pom's direct dependencies.
- Its tests run against a stand-in daemon serving the document from porelo-contracts' jar, and a stand-in planner on
  the planner's two Unix sockets that verifies a task's signature with `ssh-keygen`; the planner's forms are held to
  its test vectors by the client's own tests.
- Its `native` profile builds the native executable and its DEB and RPM; `PackagesIT` and `NativeServeIT` run what
  they install, and porelo-release's `check-linkage` and `check-package-version` read what they declare.
