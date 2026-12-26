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

## Finishing a release whose upload broke off

A release's packages are uploaded one after the other. When that breaks off, choose *Re-run failed jobs* of the same run on
GitHub: it uploads the packages that are missing, with the bytes that run built.

- **Never *Re-run all jobs* first**: it builds the packages anew with other bytes and is refused once one is published, since
  a published package is never replaced by another. *Re-run failed jobs* may then find those packages in place of the first
  ones and be refused too.
- **Soon**: it works only as long as GitHub allows the run to be run again and keeps its artifacts.
- **A version whose packages are all published** is refused. When the run broke off after its last upload, the packages'
  index and the second copies of what the build pins are checked by hand.
