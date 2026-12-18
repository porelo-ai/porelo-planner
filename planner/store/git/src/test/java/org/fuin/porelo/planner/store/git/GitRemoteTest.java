package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitRemoteTest {

    @TempDir Path dir;

    private GitHttpsServer server;

    private Path served;

    private Path cache;

    private Map<String, String> person;

    private String commit;

    @BeforeEach
    void serveAStore() throws Exception {
        final Path work = Files.createDirectories(dir.resolve("work"));
        git(work, "init", "--quiet", "--initial-branch=main");
        write(work, "stories/workflow.yml", "states: [Idea]\n");
        write(work, "planner.yml", "tracker: {kind: local}\n");
        write(work, "project.yml", "project: alpha\n");
        write(work, "big.yml", "x".repeat(2000));
        Files.createSymbolicLink(work.resolve("link.yml"), Path.of("/etc/hostname"));
        write(work, "stories/run.sh", "#!/bin/sh\n");
        Files.setPosixFilePermissions(
                work.resolve("stories/run.sh"), PosixFilePermissions.fromString("rwxr-xr-x"));
        git(work, "add", "-A");
        git(
                work,
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.org",
                "commit",
                "--quiet",
                "-m",
                "store");
        commit = git(work, "rev-parse", "HEAD").strip();
        served = Files.createDirectories(dir.resolve("served"));
        git(
                dir,
                "clone",
                "--quiet",
                "--bare",
                work.toString(),
                served.resolve("store.git").toString());
        cache = Files.createDirectories(dir.resolve("cache"));
        person = new HashMap<>();
        person.put("PATH", "/usr/bin:/bin");
        person.put("HOME", dir.toString());
        person.put("GIT_CONFIG_NOSYSTEM", "1");
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private GitRemote remote(final String login) throws Exception {
        server = GitHttpsServer.start(served, dir, login);
        final Path config = dir.resolve("gitconfig");
        Files.writeString(
                config,
                "[http]\n\tsslCAInfo = "
                        + server.ca()
                        + "\n[user]\n\tname = A Person\n\temail = person@example.org\n");
        person.put("GIT_CONFIG_GLOBAL", config.toString());
        return new GitRemote(
                cache,
                person,
                Duration.ofSeconds(5),
                new GitRunner(Duration.ofSeconds(20), 1 << 20),
                1000);
    }

    private CloneUrl url() {
        return new CloneUrl(server.url("store.git"));
    }

    @Test
    void aStoreIsFetchedAndReadAtTheCommitItsRemoteNames() throws Exception {
        final GitRemote remote = remote(null);
        assertThat(remote.head("store", url(), "main")).as("the remote's branch").isEqualTo(commit);
        assertThat(remote.head("store", url(), null))
                .as("the remote's default branch")
                .isEqualTo(commit);
        assertThat(remote.fetch("store", url(), null)).as("the commit fetched").isEqualTo(commit);
        assertThat(remote.read("store", commit, "project.yml"))
                .as("a file")
                .hasValue("project: alpha\n");
        assertThat(remote.read("store", commit, "missing.yml"))
                .as("a file the commit lacks")
                .isEmpty();
    }

    @Test
    void aBranchAndTheDefaultBranchAreAnsweredTogether() throws Exception {
        // Harm: a file that counts from the default branch read from the branch's commit, or
        // a branch the remote lacks answered by another's commit.
        final Path work = dir.resolve("work");
        git(work, "checkout", "--quiet", "-b", "feature");
        write(work, "project.yml", "project: beta\n");
        git(
                work,
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.org",
                "commit",
                "--quiet",
                "-am",
                "feature");
        final String feature = git(work, "rev-parse", "HEAD").strip();
        git(work, "push", "--quiet", served.resolve("store.git").toString(), "feature");
        final GitRemote remote = remote(null);

        assertThat(remote.heads("store", url(), "feature"))
                .as("the branch's commit and the default branch's")
                .isEqualTo(new Remote.Heads(feature, commit));
        assertThatThrownBy(() -> remote.heads("store", url(), "missing"))
                .as("a branch the remote lacks")
                .isInstanceOf(GitFailure.class)
                .hasMessageContaining("refs/heads/missing");
    }

    @Test
    void aRemoteWithoutADefaultBranchStillAnswersTheBranchAsked() throws Exception {
        // Harm: a project on a branch of its own is refused whole for a default branch only its
        // work rules are read from.
        git(served.resolve("store.git"), "symbolic-ref", "HEAD", "refs/heads/gone");

        assertThat(remote(null).heads("store", url(), "main"))
                .as("the branch's commit and no default branch")
                .isEqualTo(new Remote.Heads(commit, null));
    }

    @Test
    void aLinkOrAnOversizedFileIsRefused() throws Exception {
        // A link in the store points at a file of the person's; a huge file fills the planner's
        // memory.
        final GitRemote remote = remote(null);
        remote.fetch("store", url(), "main");
        assertThat(remote.read("store", commit, "planner.yml"))
                .as("a plain file beside them, read with them")
                .hasValue("tracker: {kind: local}\n");
        assertThatThrownBy(() -> remote.read("store", commit, "link.yml"))
                .as("a link")
                .isInstanceOf(GitFailure.class)
                .hasMessageContaining("is not a plain file (mode 120000)");
        assertThatThrownBy(() -> remote.read("store", commit, "big.yml"))
                .as("a file over the bound")
                .isInstanceOf(GitFailure.class)
                .hasMessageContaining("is larger than 1000 bytes");
    }

    @Test
    void aPathOutOfTheRepositoryIsRefusedBeforeGitRuns() throws Exception {
        final GitRemote remote = remote(null);
        remote.fetch("store", url(), "main");
        for (final String path :
                List.of(
                        "../store.git/config",
                        "/etc/hostname",
                        "-p",
                        "issues/../../x",
                        ":(top)x")) {
            assertThatThrownBy(() -> remote.read("store", commit, path))
                    .as("'%s'", path)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theCloneKeepsNoUrlAndRunsNoHook() throws Exception {
        // A URL kept in the clone may carry a login; a hook placed in the clone would run as the
        // person.
        final GitRemote remote = remote(null);
        remote.fetch("store", url(), "main");
        final Path hook = cache.resolve("store.git/hooks/reference-transaction");
        final Path marker = dir.resolve("hook-ran");
        Files.writeString(hook, "#!/bin/sh\ntouch " + marker + "\n");
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwx------"));
        remote.fetch("store", url(), "main");
        assertThat(marker).as("the hook did not run").doesNotExist();
        assertThat(Files.readString(cache.resolve("store.git/config")))
                .as("the clone's configuration names no remote")
                .doesNotContain("localhost")
                .doesNotContain("[remote");
    }

    @Test
    void aMissingLoginIsRefusedAtOnceWithoutAPrompt() throws Exception {
        // Without a working login the planner must answer at once, not wait on a prompt nobody
        // sees.
        final GitRemote remote = remote("person:right");
        final long start = System.nanoTime();
        assertThatThrownBy(() -> remote.fetch("store", url(), "main"))
                .as("a fetch without a login")
                .isInstanceOf(GitFailure.class)
                .satisfies(
                        e ->
                                assertThat(((GitFailure) e).kind())
                                        .as("the kind of: %s", e.getMessage())
                                        .isEqualTo(GitFailure.Kind.LOGIN));
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("refused at once")
                .isLessThan(Duration.ofSeconds(10));
    }

    private static void write(final Path root, final String path, final String text)
            throws IOException {
        final Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static String git(final Path where, final String... arguments) throws Exception {
        final List<String> line = new ArrayList<>(List.of("git"));
        line.addAll(List.of(arguments));
        final ProcessBuilder builder =
                new ProcessBuilder(line).directory(where.toFile()).redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        final Process process = builder.start();
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException("git " + String.join(" ", arguments) + ": " + out);
        }
        return out;
    }
}
