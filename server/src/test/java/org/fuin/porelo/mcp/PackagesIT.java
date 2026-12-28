package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The packages the build made, read and unpacked as a machine would: what they hold, what they
 * declare, and whether the executable in each starts where it is installed.
 */
class PackagesIT {

    private static final Path TARGET = Path.of("target");

    private static final String LIBC = "libc6 (>= " + System.getProperty("mcp.glibc.floor") + ")";

    private static final String RPM_LIBC =
            "libc.so.6(GLIBC_" + System.getProperty("mcp.glibc.floor") + ")(64bit)";

    /**
     * Each library the executable may link, with the DEB's dependency that brings it; arm64's
     * loader comes with the C library.
     */
    private static final Map<String, String> DECLARED =
            Map.of(
                    "libc.so.6",
                    LIBC,
                    "ld-linux-aarch64.so.1",
                    LIBC,
                    "libz.so.1",
                    "zlib1g (>= 1:" + System.getProperty("mcp.zlib.floor") + ")");

    /** Each library the executable may link, with the RPM's requirement on it at its floor. */
    private static final Map<String, String> RPM_DECLARED =
            Map.of(
                    "libc.so.6",
                    RPM_LIBC,
                    "ld-linux-aarch64.so.1",
                    RPM_LIBC,
                    "libz.so.1",
                    "libz.so.1(ZLIB_" + System.getProperty("mcp.zlib.floor") + ")(64bit)");

    /**
     * What the packages of one architecture say and ask for.
     *
     * @param deb The DEB's name of it.
     * @param rpm The RPM's name of it.
     * @param baseline The CPU features the architecture itself guarantees: nothing beyond them may
     *     be asked for.
     */
    private record Machine(String deb, String rpm, Set<String> baseline) {}

    /** The machine the test runs on, which is the one the packages were built on. */
    private static final Machine MACHINE = machine(System.getProperty("os.arch"));

    /** A released version: numbers joined by single dots. */
    private static final String DOTTED = "[0-9]+(?:\\.[0-9]+)*";

    @TempDir Path directory;

    // Harm: a package that installs an executable which cannot run there, for want of a variable or
    // a library.
    @Test
    void
            theExecutableFromEachPackageRunsWithAnEmptyEnvironmentAndExitsThreeNamingTheRuntimeDirectory()
                    throws Exception {
        for (Path executable : List.of(fromDeb(), fromRpm())) {
            ProcessBuilder builder =
                    new ProcessBuilder(executable.toString(), "--check").redirectErrorStream(true);
            builder.environment().clear();
            Process started = builder.start();
            String said =
                    new String(started.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(started.waitFor()).as("%s: %s", executable, said).isEqualTo(3);
            assertThat(said).as("names what is missing").contains("XDG_RUNTIME_DIR");
        }
    }

    // Harm: a package whose executable starts but cannot reach a daemon, or reports another's
    // methods.
    @Test
    void theExecutableFromEachPackageReachesADaemonAndNamesItsVersionAndMethods() throws Exception {
        String description = StandInDaemon.document();
        try (var daemon = new StandInDaemon(directory, description, Map.of())) {
            for (Path executable : List.of(fromDeb(), fromRpm())) {
                Process started =
                        new ProcessBuilder(
                                        executable.toString(),
                                        "--check",
                                        "--daemon-socket",
                                        daemon.socket().toString())
                                .start();
                String out =
                        new String(started.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

                assertThat(started.waitFor()).as("%s reached the daemon", executable).isEqualTo(0);
                List<String> lines = new ArrayList<>(out.lines().toList());
                assertThat(lines.remove(0)).as("the version").contains("9.9.9-standin");
                assertThat(lines)
                        .as("every method marked for agents")
                        .containsExactlyElementsOf(StandInDaemon.meantIn(description));
            }
        }
    }

    // Harm: an executable that starts on the machine that built it and refuses an older one.
    @Test
    void theExecutableFromEachPackageAsksForNoCpuFeatureBeyondItsArchitecturesBaseline()
            throws Exception {
        for (Path executable : List.of(fromDeb(), fromRpm())) {
            String image = new String(Files.readAllBytes(executable), StandardCharsets.ISO_8859_1);

            Matcher required =
                    Pattern.compile("required by the image: \\[([A-Z0-9_, ]+)\\]").matcher(image);

            assertThat(required.find())
                    .as("%s: the image's own start-up check", executable)
                    .isTrue();
            assertThat(required.group(1).split(", "))
                    .as("%s: the baseline of %s only", executable, MACHINE.deb())
                    .containsExactlyInAnyOrderElementsOf(MACHINE.baseline());
        }
    }

    // Harm: an executable whose compiled-in Java has the Base64 decoder of CVE-2026-114938
    // (Java4Shell), which decodes what an agent sends with it.
    @Test
    void theExecutableFromEachPackageIsBuiltByAGraalVmCeAtOrAboveTheJavaFloor() throws Exception {
        // porelo-parent's enforcer range, such as [25.0.5-1,): its lower bound, where Maven's
        // "-1" is the fourth number the image writes.
        String parents = System.getProperty("mcp.java.floor");
        assertThat(parents).as("the system property mcp.java.floor").isNotNull();
        Matcher range = Pattern.compile("\\[(" + DOTTED + ")(?:-([0-9]+))?,\\)").matcher(parents);
        assertThat(range.matches()).as("the parent's floor %s as a range", parents).isTrue();
        String floor =
                range.group(2) == null ? range.group(1) : range.group(1) + "." + range.group(2);
        for (Path executable : List.of(fromDeb(), fromRpm())) {
            String image = new String(Files.readAllBytes(executable), StandardCharsets.ISO_8859_1);

            Matcher vm =
                    Pattern.compile("com\\.oracle\\.svm\\.core\\.VM=([^\\x00]+)").matcher(image);
            Matcher java =
                    Pattern.compile("com\\.oracle\\.svm\\.core\\.VM\\.Java\\.Version=([^\\x00]+)")
                            .matcher(image);

            assertThat(vm.find()).as("%s: the image names its VM", executable).isTrue();
            assertThat(vm.group(1))
                    .as("%s: built by GraalVM CE", executable)
                    .startsWith("GraalVM CE ");
            assertThat(java.find()).as("%s: the image names its Java", executable).isTrue();
            assertThat(java.group(1))
                    .as("%s: a released Java, numbers only", executable)
                    .matches(DOTTED);
            assertThat(compareVersions(java.group(1), floor))
                    .as("%s: Java %s at or above %s", executable, java.group(1), floor)
                    .isGreaterThanOrEqualTo(0);
        }
    }

    // Harm: a DEB that installs where the executable it carries cannot start, or that no machine
    // can install.
    @Test
    void theDebDependsOnExactlyTheLibrariesItsExecutableLinksAtTheDeclaredFloors()
            throws Exception {
        Path executable = fromDeb();
        Matcher libraries =
                Pattern.compile("NEEDED\\s+(\\S+)")
                        .matcher(run("objdump", "-p", executable.toString()));
        Set<String> expected = new LinkedHashSet<>();
        while (libraries.find()) {
            String library = libraries.group(1);
            assertThat(DECLARED)
                    .as("a library %s the DEB knows a package for", library)
                    .containsKey(library);
            expected.add(DECLARED.get(library));
        }

        String depends = run("dpkg-deb", "-f", deb().toString(), "Depends").strip();

        assertThat(expected).as("the executable links some library").isNotEmpty();
        assertThat(List.of(depends.split(",\\s*")))
                .as("the DEB's Depends, one entry per library's package")
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    // Harm: a package another name, another machine, or no bill, so it is not the one published.
    @Test
    void bothPackagesAreNamedForThisProgramAndThisMachineAndCarryItsBill() throws Exception {
        String debFields = run("dpkg-deb", "-f", deb().toString(), "Package", "Architecture");
        String rpmFields =
                run("rpm", "-qp", "--queryformat", "\n%{NAME} %{ARCH}", rpm().toString());
        String debFiles = run("dpkg-deb", "-c", deb().toString());
        String rpmFiles = run("rpm", "-qlp", rpm().toString());

        assertThat(debFields)
                .as("the DEB's name and machine")
                .contains("Package: porelo-mcp", "Architecture: " + MACHINE.deb());
        assertThat(rpmFields.substring(rpmFields.lastIndexOf('\n') + 1).strip())
                .as("the RPM's name and machine")
                .isEqualTo("porelo-mcp " + MACHINE.rpm());
        assertThat(deb().getFileName().toString())
                .as("the DEB's file name, by which it is published")
                .endsWith("_" + MACHINE.deb() + ".deb");
        assertThat(rpm().getFileName().toString())
                .as("the RPM's file name, by which it is published")
                .endsWith("." + MACHINE.rpm() + ".rpm");
        assertThat(debFiles)
                .as("the DEB's executable, bill and copyright")
                .contains(
                        "./usr/bin/porelo-mcp",
                        "./usr/share/doc/porelo-mcp/sbom.cdx.json",
                        "./usr/share/doc/porelo-mcp/copyright");
        assertThat(rpmFiles)
                .as("the RPM's executable and bill")
                .contains("/usr/bin/porelo-mcp", "/usr/share/doc/porelo-mcp/sbom.cdx.json");
    }

    // Harm: a package that ships third-party code without the license texts that code asks to
    // travel with it.
    @Test
    void bothPackagesShipTheFullNoticesOfEveryComponentInTheirBillAndOfTheRuntime()
            throws Exception {
        Path debDoc = unpackDeb().resolve("usr/share/doc/porelo-mcp");
        Path rpmRoot = unpackRpm();
        String notices = Files.readString(debDoc.resolve("THIRD-PARTY-NOTICES"));
        List<String> components = billedComponents(debDoc.resolve("sbom.cdx.json"));

        assertThat(Files.readString(debDoc.resolve("copyright")))
                .as("the DEB's copyright names the notices")
                .contains("/usr/share/doc/porelo-mcp/THIRD-PARTY-NOTICES");
        assertThat(components)
                .as("the bill's OpenTelemetry components, its exporter among them")
                .anyMatch(c -> c.startsWith("io.opentelemetry:opentelemetry-exporter-otlp:"));
        assertThat(components)
                .as("the bill's other components, each as group:artifact:version")
                .filteredOn(c -> !c.startsWith("io.opentelemetry"))
                .extracting(c -> c.substring(0, c.lastIndexOf(':')))
                .containsExactlyInAnyOrder(
                        "org.fuin.porelo:porelo-wire",
                        "org.fuin.porelo:porelo-contracts-base",
                        "org.fuin.porelo:porelo-contracts-http",
                        "org.fuin.porelo:porelo-planner-client",
                        "org.fuin.porelo:porelo-telemetry",
                        "org.fuin.porelo:porelo-forge-http",
                        "dev.failsafe:failsafe",
                        "org.jspecify:jspecify");
        assertThat(notices)
                .as("the full Apache-2.0 and LGPL-3.0 texts the bill names for them")
                .contains(
                        "TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION",
                        "GNU LESSER GENERAL PUBLIC LICENSE");
        for (String component : components) {
            String license =
                    Stream.of("planner-client", "telemetry", "forge-http")
                                    .anyMatch(
                                            each ->
                                                    component.startsWith(
                                                            "org.fuin.porelo:porelo-" + each + ":"))
                            ? "LGPL-3.0"
                            : "Apache-2.0";
            assertThat(section(notices, component))
                    .as("the section for %s gives %s", component, license)
                    .contains("--- standard text of " + license);
        }
        assertThat(notices.substring(notices.indexOf("\nGraalVM runtime ") + 1))
                .as("the runtime's section, with its GPLv2 and the Classpath exception")
                .startsWith("GraalVM runtime ")
                .contains("GNU GENERAL PUBLIC LICENSE", "CLASSPATH EXCEPTION");
        assertThat(stdout("rpm", "-qLp", rpm().toString()).lines().toList())
                .as("the RPM's %license files")
                .containsExactlyInAnyOrder(
                        "/usr/share/licenses/porelo-mcp/LICENSE",
                        "/usr/share/licenses/porelo-mcp/THIRD-PARTY-NOTICES");
        assertThat(rpmRoot.resolve("usr/share/licenses/porelo-mcp/THIRD-PARTY-NOTICES"))
                .as("the RPM's notices, the same as the DEB's")
                .hasSameBinaryContentAs(debDoc.resolve("THIRD-PARTY-NOTICES"));
        assertThat(rpmRoot.resolve("usr/share/licenses/porelo-mcp/LICENSE"))
                .as("the RPM's LICENSE, the program's own")
                .hasSameBinaryContentAs(Path.of("..", "LICENSE"));
    }

    // Harm: an RPM that installs where the executable it carries cannot start.
    @Test
    void theRpmRequiresExactlyTheLibrariesItsExecutableLinksAtTheDeclaredFloors() throws Exception {
        Matcher libraries =
                Pattern.compile("NEEDED\\s+(\\S+)")
                        .matcher(run("objdump", "-p", fromRpm().toString()));
        Set<String> expected = new LinkedHashSet<>();
        while (libraries.find()) {
            String library = libraries.group(1);
            assertThat(RPM_DECLARED)
                    .as("a library %s the RPM knows a requirement for", library)
                    .containsKey(library);
            expected.add(RPM_DECLARED.get(library));
        }

        List<String> requires =
                stdout("rpm", "-qRp", rpm().toString())
                        .lines()
                        .filter(line -> !line.startsWith("rpmlib("))
                        .toList();

        assertThat(expected).as("the executable links some library").isNotEmpty();
        assertThat(requires)
                .as("the RPM's requirements, one per library's package")
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    private static Machine machine(String architecture) {
        return switch (architecture) {
            case "amd64" ->
                    new Machine(
                            "amd64", "x86_64", Set.of("CX8", "CMOV", "FXSR", "MMX", "SSE", "SSE2"));
            case "aarch64" -> new Machine("arm64", "aarch64", Set.of("FP", "ASIMD"));
            default -> throw new IllegalStateException("no packages are built for " + architecture);
        };
    }

    /** Each component the bill names but the program itself, as {@code group:artifact:version}. */
    private static List<String> billedComponents(Path bill) throws IOException {
        Matcher purl =
                Pattern.compile("\"purl\"\\s*:\\s*\"pkg:maven/([^/\"]+)/([^@\"]+)@([^?\"]+)")
                        .matcher(Files.readString(bill));
        List<String> components = new ArrayList<>();
        while (purl.find()) {
            if (!purl.group(2).equals("porelo-mcp")) {
                components.add(purl.group(1) + ":" + purl.group(2) + ":" + purl.group(3));
            }
        }
        return components;
    }

    /** Compares two dotted versions number by number, a missing number counting as 0. */
    private static int compareVersions(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? Integer.parseInt(a[i]) : 0;
            int y = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    /** The notices' section of one component: its heading, up to the rule that opens the next. */
    private static String section(String notices, String component) {
        String rule = "=".repeat(78);
        int start = notices.indexOf(rule + "\n" + component + "\n");
        assertThat(start).as("a section headed %s", component).isNotNegative();
        int body = notices.indexOf("\n" + rule + "\n", start + rule.length()) + rule.length() + 2;
        int next = notices.indexOf("\n" + rule + "\n", body);
        return notices.substring(start, next < 0 ? notices.length() : next);
    }

    private Path unpackDeb() throws Exception {
        Path into = Files.createTempDirectory(directory, "deb");
        run("dpkg-deb", "-x", deb().toString(), into.toString());
        return into;
    }

    private Path unpackRpm() throws Exception {
        Path into = Files.createTempDirectory(directory, "rpm");
        run(
                "sh",
                "-c",
                "rpm2cpio \"$1\" | (cd \"$2\" && cpio -idm --quiet)",
                "sh",
                rpm().toAbsolutePath().toString(),
                into.toString());
        return into;
    }

    private Path fromDeb() throws Exception {
        return unpackDeb().resolve("usr/bin/porelo-mcp");
    }

    private Path fromRpm() throws Exception {
        return unpackRpm().resolve("usr/bin/porelo-mcp");
    }

    static Path deb() throws IOException {
        return newest(TARGET, "porelo-mcp_", ".deb");
    }

    static Path rpm() throws IOException {
        return newest(TARGET, "porelo-mcp-", ".rpm");
    }

    /** The newest package whose file name starts so: the build may leave older ones beside it. */
    private static Path newest(Path dir, String prefix, String suffix) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(
                            f ->
                                    f.getFileName().toString().startsWith(prefix)
                                            && f.toString().endsWith(suffix))
                    .max(Comparator.comparing(f -> f.toFile().lastModified()))
                    .orElseThrow(
                            () ->
                                    new IllegalStateException(
                                            "no " + prefix + "*" + suffix + " under " + dir));
        }
    }

    /** What a command writes to standard output alone: rpm warns there of the host's own state. */
    static String stdout(String... command) throws IOException, InterruptedException {
        Process process =
                new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("%s: %s", List.of(command), output).isZero();
        return output;
    }

    static String run(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("%s: %s", List.of(command), output).isZero();
        return output;
    }
}
