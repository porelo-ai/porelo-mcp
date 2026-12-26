# Building porelo-mcp

```
./mvnw -B -s settings.xml verify
```

JDK 25, the pinned GraalVM. See [AGENTS.md](https://github.com/porelo-ai/porelo-mcp/blob/main/AGENTS.md) for the
conventions.

The native executable and its packages, with `rpm` and zlib's headers installed:

```
./mvnw -B -s settings.xml -Pnative verify
```

This leaves `server/target/porelo-mcp` and, beside it, the DEB and the RPM, all three for the architecture of the
building machine, x86-64 or arm64; the parent pom names it, and on any other the build fails. Their integration tests
run the executable unpacked from each package and fail when it asks for a CPU feature beyond its architecture's
baseline: `x86-64`, or on arm64 `armv8-a`, which is `FP` and `ASIMD`. porelo-release's `check-linkage`
fails the build when the executable links a library, or a symbol version, the packages do not declare, and
`check-package-version` when either package's version is not the project's.

## Third-party notices

The license and notice texts of everything compiled into the native executable, the GraalVM runtime included, ship in
both packages as `THIRD-PARTY-NOTICES`: in the DEB under `/usr/share/doc/porelo-mcp/`, named in its `copyright`, and in
the RPM as a `%license` file under `/usr/share/licenses/porelo-mcp/`.
