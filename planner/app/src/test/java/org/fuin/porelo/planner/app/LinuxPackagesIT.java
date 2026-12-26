package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * The .deb and the .rpm the profile {@code dist} packs, read with the system's own {@code dpkg-deb}
 * and {@code rpm}, as an installation would put them down; run by its verify.
 */
@EnabledIfSystemProperty(named = "planner.deb", matches = ".+")
class LinuxPackagesIT {

    /**
     * Where both packages put the user unit, the place systemd reads a package's user units from.
     */
    private static final String UNIT = "/usr/lib/systemd/user/porelo-planner.service";

    /** Where both packages put the bound of the person's user manager for the planner's stop. */
    private static final String USER_MANAGER =
            "/usr/lib/systemd/system/user@.service.d/zz-porelo-planner.conf";

    private final Path deb = Path.of(System.getProperty("planner.deb", "missing"));
    private final Path rpm = Path.of(System.getProperty("planner.rpm", "missing"));
    private final Path unit = Path.of(System.getProperty("planner.unit", "missing"));
    private final Path userManager = Path.of(System.getProperty("planner.user.manager", "missing"));

    @Test
    void theDebInstallsTheUserUnitAsWrittenAndEnablesItForNoAccount(@TempDir final Path into)
            throws Exception {
        // Without the unit no account can opt in; a link under a .wants folder, or a script that
        // enables it, would start the planner for every account without its say.
        assertThat(deb).as("the .deb the profile packed").isRegularFile();
        final String listed = run("dpkg-deb", "--contents", deb.toString());
        assertThat(listed).as("the .deb's files").contains("." + UNIT);
        assertThat(listed).as("the .deb links the unit into no target").doesNotContain(".wants/");
        assertThat(run("dpkg-deb", "--info", deb.toString()))
                .as("the .deb's control files: no script that could enable the unit")
                .doesNotContain("postinst")
                .doesNotContain("preinst");
        run("dpkg-deb", "-x", deb.toString(), into.toString());
        final Path installed = into.resolve(UNIT.substring(1));
        assertThat(Files.readString(installed, UTF_8))
                .as("the installed unit is the one written")
                .isEqualTo(Files.readString(unit, UTF_8))
                .contains("ExecStart=/usr/libexec/porelo/planner\n");
        // Harm: without it the user manager kills the planner at a shutdown, whatever its unit
        // says.
        assertThat(Files.readString(into.resolve(USER_MANAGER.substring(1)), UTF_8))
                .as("the installed drop-in of the user manager is the one written")
                .isEqualTo(Files.readString(userManager, UTF_8));
        assertThat(Files.isExecutable(into.resolve("usr/libexec/porelo/planner")))
                .as("the executable the unit starts is in the package")
                .isTrue();
    }

    @Test
    void theRpmInstallsTheUserUnitAsWrittenAndEnablesItForNoAccount() throws Exception {
        assertThat(rpm).as("the .rpm the profile packed").isRegularFile();
        final List<String> files = run("rpm", "-qlp", rpm.toString()).lines().toList();
        assertThat(files)
                .as("the .rpm's files")
                .contains(UNIT, USER_MANAGER, "/usr/libexec/porelo/planner")
                .noneMatch(file -> file.contains(".wants/"));
        assertThat(run("rpm", "-qp", "--scripts", rpm.toString()).strip())
                .as("the .rpm runs no script that could enable the unit")
                .isEmpty();
        // rpm --dump: path size mtime digest mode owner group ...; the digest is the file's
        // SHA-256.
        final String dump = run("rpm", "-qp", "--dump", rpm.toString());
        asWritten(dump, UNIT, unit);
        asWritten(dump, USER_MANAGER, userManager);
    }

    @Test
    void bothPackagesAskForANewerAdapterWhereOneIsInstalledAndRequireNone() throws Exception {
        // Harm: a planner upgraded beside an adapter that names no priority field shows every item
        // without one, or the planner can only be installed with GitHub's adapter.
        final String outdated = System.getProperty("planner.adapter.outdated", "missing");
        assertThat(run("dpkg-deb", "--field", deb.toString(), "Breaks").strip())
                .isEqualTo("porelo-adapter-github (<= " + outdated + ")");
        assertThat(run("dpkg-deb", "--field", deb.toString(), "Depends"))
                .doesNotContain("porelo-adapter");
        assertThat(run("rpm", "-qp", "--conflicts", rpm.toString()).lines().toList())
                .containsExactly("porelo-adapter-github <= " + outdated);
        assertThat(run("rpm", "-qp", "--requires", rpm.toString()))
                .doesNotContain("porelo-adapter");
    }

    @Test
    void bothPackagesAreForTheMachineThatBuiltThem() throws Exception {
        // Harm: a package named for the other architecture is refused where it runs, or is
        // installed where its executable cannot start.
        final String machine = System.getProperty("os.arch");
        final String debian =
                switch (machine) {
                    case "amd64" -> "amd64";
                    case "aarch64" -> "arm64";
                    default -> throw new AssertionError("no package is built on " + machine);
                };
        final String rpmName = "amd64".equals(machine) ? "x86_64" : "aarch64";
        assertThat(run("dpkg-deb", "--field", deb.toString(), "Architecture").strip())
                .as("the .deb's architecture")
                .isEqualTo(debian);
        assertThat(deb.getFileName().toString()).endsWith("_" + debian + ".deb");
        assertThat(run("rpm", "-qp", "--qf", "%{ARCH}", rpm.toString()))
                .as("the .rpm's architecture")
                .isEqualTo(rpmName);
        assertThat(rpm.getFileName().toString()).endsWith("." + rpmName + ".rpm");
    }

    private static void asWritten(final String dump, final String installed, final Path written)
            throws IOException {
        final String dumped =
                dump.lines()
                        .filter(line -> line.startsWith(installed + " "))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("rpm --dump names no " + installed));
        final String[] fields = dumped.split(" ");
        assertThat(fields[3])
                .as("%s in the .rpm is the one written, by its SHA-256", installed)
                .isEqualTo(sha256(Files.readAllBytes(written)));
        assertThat(fields[4]).as("the mode of %s", installed).isEqualTo("0100644");
    }

    /** Standard output alone: rpm warns on standard error of a host without an rpm database. */
    private static String run(final String... command) throws IOException, InterruptedException {
        final Path errors = Files.createTempFile("linux-packages", ".err");
        try {
            final Process process =
                    new ProcessBuilder(command)
                            .redirectError(ProcessBuilder.Redirect.to(errors.toFile()))
                            .start();
            final byte[] out = process.getInputStream().readAllBytes();
            assertThat(process.waitFor(60, TimeUnit.SECONDS))
                    .as("%s ends", String.join(" ", command))
                    .isTrue();
            final String text = new String(out, UTF_8);
            assertThat(process.exitValue())
                    .as(
                            "%s exits 0; it said: %s%s",
                            String.join(" ", command), text, Files.readString(errors, UTF_8))
                    .isZero();
            return text;
        } finally {
            Files.deleteIfExists(errors);
        }
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java has SHA-256", e);
        }
    }
}
