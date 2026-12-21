package org.fuin.porelo.planner.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.planner.store.git.GitHttpsServer;
import org.fuin.porelo.planner.store.git.ServedRepositories;

/**
 * A project of one repository served over HTTPS whose {@code planner.yml} names the local directory
 * store, its stories and issues written by the test into the default items directory, and the
 * environment a planner reads it with: its own home, cache, data, state and Git configuration,
 * trusting only this run's certificate.
 */
final class FixtureProject implements AutoCloseable {

    /** The project's name, as Porelo lists it. */
    static final String NAME = "alpha";

    /** The story the project holds, as the local store names it. */
    static final String STORY = "porelo-store#7";

    /** The story's one issue, as the local store names it. */
    static final String ISSUE = "porelo-store#8";

    private static final java.nio.file.attribute.FileAttribute<?> OWN =
            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));

    private final GitHttpsServer server;

    private final Map<String, String> environment;

    private final Path items;

    private FixtureProject(
            final GitHttpsServer server, final Map<String, String> environment, final Path items) {
        this.server = server;
        this.environment = environment;
        this.items = items;
    }

    /**
     * Writes and serves the project, with the story and its issue in its items directory.
     *
     * @param dir the test's own directory
     * @return the served project
     * @throws Exception when it cannot be served
     */
    static FixtureProject serve(final Path dir) throws Exception {
        final FixtureProject project = serve(dir, "repositories: {}\n");
        Files.writeString(
                project.items.resolve("porelo-store-7.md"),
                "```json\n{\n  \"format\": \"local-item-1\",\n  \"kind\": \"story\",\n"
                        + "  \"title\": \"Served\",\n  \"repository\": \"porelo-store\",\n"
                        + "  \"number\": 7,\n  \"parent\": null,\n"
                        + "  \"issues\": [\""
                        + ISSUE
                        + "\"],\n  \"blockedBy\": [],\n  \"Priority\": \"High\"\n}\n```\n\n"
                        + "A story served to the window.\n");
        project.issueIn("Implementing");
        return project;
    }

    /**
     * Writes and serves the project with its repositories as given and an empty items directory.
     *
     * @param dir the test's own directory
     * @param rest the project file's lines after its name: its repositories
     * @return the served project
     * @throws Exception when it cannot be served
     */
    static FixtureProject serve(final Path dir, final String rest) throws Exception {
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository("porelo-store", files(rest));
        // An owner-only home, whatever the machine's umask: the work record refuses a replaceable
        // one, and the local store refuses an items directory another account may write.
        final Path home = Files.createDirectory(dir.resolve("home"), OWN);
        final Path data = Files.createDirectory(dir.resolve("data"), OWN);
        final Path state = Files.createDirectory(dir.resolve("state"), OWN);
        final Path items =
                Files.createDirectory(
                        Files.createDirectory(
                                        Files.createDirectory(data.resolve("porelo-planner"), OWN)
                                                .resolve("items"),
                                        OWN)
                                .resolve(NAME),
                        OWN);
        final GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null);
        final Path config = dir.resolve("gitconfig");
        Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
        final Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put("HOME", home.toString());
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        environment.put("GIT_CONFIG_GLOBAL", config.toString());
        environment.put("XDG_CACHE_HOME", Files.createDirectories(dir.resolve("cache")).toString());
        environment.put("XDG_DATA_HOME", data.toString());
        environment.put("XDG_STATE_HOME", state.toString());
        return new FixtureProject(server, environment, items);
    }

    /** The own repository's files, its project file ending with the lines given. */
    private static Map<String, String> files(final String rest) {
        return Map.of(
                "project.yml",
                """
                        project:
                            name: "alpha"
                            central: "git@github.com:porelo-ai/porelo-store.git"
                        """
                        + rest,
                "planner.yml",
                """
                        tracker:
                            kind: local
                        """,
                "stories/workflow.yml",
                """
                        states:
                          - {name: Backlog, closed: false}
                          - {name: Implementing, closed: false, measured: true, working: true}
                          - {name: Review, closed: false, measured: true, review: true}
                          - {name: Rework, closed: false}
                          - {name: Finished, closed: true, measured: true}
                        phases:
                          - {name: Open, states: [Backlog]}
                          - {name: Build, states: [Implementing, Review, Rework]}
                          - {name: Done, states: [Finished]}
                        """,
                "stories/work.yml",
                """
                        roles:
                          author: {end: push, workspace: own, rights: [push, reply]}
                        work:
                          Implementing:
                            from: [Backlog]
                            done: Review
                            per: repository
                            modes: [UNATTENDED]
                            order: "Build {issues}."
                            models: {claude: claude-opus-5-5}
                            role: author
                        """);
    }

    /**
     * Answers the project's items directory, where the local store keeps its stories and issues.
     *
     * @return the directory
     */
    Path items() {
        return items;
    }

    /**
     * Answers the body of the {@code PUT} that gives the planner this project.
     *
     * @return the JSON body
     */
    String source() {
        return "{\"repository\": \"" + server.url("porelo-store.git") + "\"}";
    }

    /**
     * Changes the project from elsewhere, as a person editing its items directory would: the
     * story's issue moves to Review.
     *
     * @throws Exception when it cannot be written
     */
    void changeElsewhere() throws Exception {
        issueIn("Review");
    }

    /**
     * Writes the story's issue in the state given, through a second file moved over it, as an
     * editor saves: a read never finds it half written.
     */
    private void issueIn(final String state) throws Exception {
        final Path written = items.resolve(".porelo-store-8.md.saving");
        Files.writeString(
                written,
                "```json\n{\n  \"format\": \"local-item-1\",\n  \"kind\": \"issue\",\n"
                        + "  \"title\": \"Served\",\n  \"repository\": \"porelo-store\",\n"
                        + "  \"number\": 8,\n  \"parent\": \""
                        + STORY
                        + "\",\n  \"issues\": [],\n  \"blockedBy\": [],\n"
                        + "  \"Status\": \""
                        + state
                        + "\",\n  \"Size\": \"S\",\n  \"Priority\": \"Medium\",\n"
                        + "  \"Rank\": 1\n}\n```\n\n"
                        + "**What must be true.** It is served.\n");
        Files.move(
                written,
                items.resolve("porelo-store-8.md"),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Answers the environment a planner reads the project with.
     *
     * @return a copy of it
     */
    Map<String, String> environment() {
        return new HashMap<>(environment);
    }

    @Override
    public void close() {
        server.close();
    }
}
