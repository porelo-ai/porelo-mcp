# Server

The `porelo-mcp` program: it reads the daemon's `org.fuin.porelo.Tasks1` interface and offers each of its methods marked
for agents as an MCP tool, passing every call on unchanged and every answer and refusal back as it came. It holds no
rule of its own, and it never parses the `porelo` command's output or reads Porelo's files; it reaches the planner over
the planner's own sockets.

- Besides the JSpecify annotations, it depends on `porelo-wire-varlink`, for Varlink, on `porelo-wire`, for JSON and
  the limits, and on the planner's `porelo-planner-client`, which finds and checks the planner's sockets, speaks HTTP
  over them and builds its task form; why no MCP SDK is in [doc/decisions.md](../doc/decisions.md). It uses no other
  Porelo package, which `PackageRelationsTest` holds against the pom's direct dependencies.
- Its tests run against a stand-in daemon serving the real interface, kept under `src/test/resources/varlink` with the
  porelo commit it was taken from, and a stand-in planner on the planner's two Unix sockets that verifies a task's
  signature with `ssh-keygen`; the planner's forms are held to its test vectors by the client's own tests.
- Its `native` profile builds the native executable and its DEB and RPM; `PackagesIT` and `NativeServeIT` run what
  they install, and porelo-release's `check-linkage` and `check-package-version` read what they declare.
