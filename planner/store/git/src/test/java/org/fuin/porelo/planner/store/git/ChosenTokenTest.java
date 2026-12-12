package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** A token the caller holds in an environment variable, given to GitHub in place of Porelo's. */
@EnabledOnOs(OS.LINUX)
class ChosenTokenTest {

    private static final String SECRET = "ghp_chosen_secret_value";

    private static final CloneUrl GITHUB = new CloneUrl("https://github.com/example-org/repo.git");

    @TempDir Path dir;

    /** Porelo stand-in that leaves a mark when it is run, so any call to Porelo is seen. */
    private Map<String, String> environment() throws IOException {
        final Path porelo = dir.resolve("porelo");
        Files.writeString(porelo, "#!/bin/sh\ntouch '" + dir.resolve("asked") + "'\nexit 1\n");
        Files.setPosixFilePermissions(porelo, PosixFilePermissions.fromString("rwx------"));
        final Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put(LentLogin.VARIABLE, porelo.toString());
        environment.put("GH_TOKEN", SECRET);
        return environment;
    }

    @Test
    void theApiIsGivenTheVariablesTokenAndPoreloIsNotAsked() throws IOException {
        // Harm: the release command using Porelo's login, or none, where the CI holds only
        // GH_TOKEN.
        final ForgeTokens tokens =
                ForgeTokens.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThat(tokens.token(URI.create("https://github.com"), "repo"))
                .as("the token the variable holds")
                .isEqualTo(SECRET);
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void theTokenIsNeverSentToAnotherForge() throws IOException {
        // Harm: a CI token handed to a host the project file names.
        final ForgeTokens tokens =
                ForgeTokens.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThatThrownBy(() -> tokens.token(URI.create("https://forge.example.org"), "repo"))
                .as("another forge")
                .isInstanceOf(StoreException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(SECRET));
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void theTokenIsNeverSentToAnotherPortOfGitHubsHost() throws IOException {
        // Harm: the CI's GitHub token handed to whatever answers on another port of github.com,
        // a service that is not GitHub's API.
        final ForgeTokens tokens =
                ForgeTokens.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThatThrownBy(() -> tokens.token(URI.create("https://github.com:8443"), "repo"))
                .as("another port of github.com")
                .isInstanceOf(StoreException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(SECRET));
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void anotherPortOfGitHubsHostIsRefusedBeforeGitIsRunWithTheToken() throws IOException {
        // Harm: Git's credential helper set up to hand GH_TOKEN to another port of github.com.
        final LentLogin login =
                LentLogin.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThatThrownBy(() -> login.config(new CloneUrl("https://github.com:8443/o/r.git")))
                .as("another port of github.com")
                .isInstanceOf(GitFailure.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(SECRET));
    }

    @Test
    void aMissingTokenForAForgeWithItsOwnPortNamesTheOriginWithThatPort() throws IOException {
        // Harm: the window offered to hand on a token for the forge's default port, which the
        // planner never asks with, so the token handed on never reaches the forge refused.
        final ForgeTokens tokens =
                ForgeTokens.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThatThrownBy(() -> tokens.token(URI.create("https://ghes.example:8443"), "repo"))
                .isInstanceOfSatisfying(
                        StoreException.NoForgeAccess.class,
                        missing ->
                                assertThat(missing.subject())
                                        .as("the origin, port included")
                                        .isEqualTo("https://ghes.example:8443"));
    }

    @Test
    void gitIsGivenTheTokenThroughItsEnvironmentAndNoArgument() throws Exception {
        // Harm: the token in a command line, readable by every account; or Git asked for no login.
        final Map<String, String> environment = environment();
        final LentLogin login =
                LentLogin.fromVariable(environment, "GH_TOKEN", LimitFactors.DEFAULT);
        final List<String> line = new ArrayList<>(List.of("/usr/bin/git"));
        line.addAll(login.config(GITHUB));

        assertThat(String.join(" ", line)).as("the command line").doesNotContain(SECRET);

        final List<String> fill = new ArrayList<>(line);
        fill.addAll(List.of("credential", "fill"));
        final ProcessBuilder builder = new ProcessBuilder(fill).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(environment);
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        final Process git = builder.start();
        git.getOutputStream()
                .write(
                        "protocol=https\nhost=github.com\npath=example-org/repo.git\n\n"
                                .getBytes(StandardCharsets.UTF_8));
        git.getOutputStream().close();
        final String answer =
                new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(git.waitFor()).as("git's exit").isZero();
        assertThat(answer).as("git's credential").contains("password=" + SECRET);
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void anotherCentralIsRefusedBeforeGitIsRunWithTheToken() throws IOException {
        // Harm: GH_TOKEN sent to a host that is not GitHub.
        final LentLogin login =
                LentLogin.fromVariable(environment(), "GH_TOKEN", LimitFactors.DEFAULT);

        assertThatThrownBy(() -> login.config(new CloneUrl("https://forge.example.org/o/r.git")))
                .as("a central that is not GitHub")
                .isInstanceOf(GitFailure.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(SECRET));
    }

    @Test
    void anUnsetOrEmptyVariableIsRefusedNotReplacedByPorelo() throws IOException {
        // Harm: a silent fall back to the lent login when the chosen token is missing.
        final Map<String, String> environment = environment();
        environment.put("GH_TOKEN", " ");

        assertThatThrownBy(
                        () -> LentLogin.fromVariable(environment, "GH_TOKEN", LimitFactors.DEFAULT))
                .as("an empty token")
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(e -> assertThat(e.getMessage()).contains("GH_TOKEN"));
    }

    @Test
    void aValueWithLeadingOrTrailingWhitespaceIsRefusedNamingTheVariableNotTheValue()
            throws IOException {
        // Harm: the API and Git's helper using two forms of one token, so one of them fails oddly.
        for (final String value : List.of(" " + SECRET, SECRET + "\n")) {
            final Map<String, String> environment = environment();
            environment.put("GH_TOKEN", value);

            assertThatThrownBy(
                            () ->
                                    LentLogin.fromVariable(
                                            environment, "GH_TOKEN", LimitFactors.DEFAULT))
                    .as("whitespace around the token")
                    .isInstanceOf(IllegalArgumentException.class)
                    .satisfies(
                            e ->
                                    assertThat(e.getMessage())
                                            .contains("GH_TOKEN")
                                            .doesNotContain(SECRET));
        }
    }
}
