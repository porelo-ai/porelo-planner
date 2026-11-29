package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.FileProjectLock;
import org.fuin.porelo.planner.store.git.stories.IssueHead;
import org.fuin.porelo.planner.store.git.stories.IssueSource;
import org.fuin.porelo.planner.store.git.stories.IssuesIndex;
import org.fuin.porelo.planner.store.git.stories.StageRecords;
import org.fuin.porelo.planner.store.git.stories.StoriesIndex;
import org.fuin.porelo.planner.store.git.stories.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Saves moves into two repositories served over HTTPS, as the planner saves a project's moves: one
 * commit per repository changed, pushed all or reported as partly saved.
 */
class GitStoreSaveTest {

    private static final String OWN = "porelo-store";

    private static final String OTHER = "porelo-other";

    /**
     * The work rules a real store carries: without a readable work.yml the store records a fault,
     * and neither a move nor a correction is offered. Review alone is entered by work.
     */
    private static final String WORK =
            """
            roles:
              author: {end: push, workspace: own, rights: [push, reply]}
            work:
              Review:
                from: [Backlog]
                done: New
                per: story
                modes: [UNATTENDED]
                order: "Look at {story}."
                models: {codex: gpt-6.1-sol}
                role: author
            """;

    private static final String WORKFLOW =
            """
            states:
              - {name: New, closed: false}
              - {name: Backlog, closed: false}
              - {name: Review, closed: false, measured: true}
              - {name: Rework, closed: false}
              - {name: Finished, closed: true}
              - {name: Rejected, closed: true}
            phases:
              - {name: Open, states: [New, Backlog]}
              - {name: Build, states: [Review, Rework]}
              - {name: Done, states: [Finished, Rejected]}
            """;

    /** A closed line as the build tools' stage command writes it for an agent's work. */
    private static final String AGENT_LINE =
            "{\"issue\":\"CD01\",\"stage\":\"implement\",\"n\":1,\"actor\":\"agent\","
                    + "\"model\":null,\"effort\":null,\"size\":\"S\",\"status_before\":\"Backlog\","
                    + "\"status_after\":\"Backlog\",\"start\":\"2026-01-01T10:00:00Z\","
                    + "\"end\":\"2026-01-01T10:04:00Z\",\"wall_min\":4.0,\"vm_min\":0,"
                    + "\"estimate_min\":null,\"result\":\"done\",\"wait_reason\":null,"
                    + "\"note\":\"no-session\",\"claude_input_tokens\":null,"
                    + "\"claude_output_tokens\":null,\"claude_cache_read_tokens\":null,"
                    + "\"claude_cache_write_tokens\":null,\"claude_messages\":null,"
                    + "\"codex_input_tokens\":null,\"codex_cached_tokens\":null,"
                    + "\"codex_output_tokens\":null,\"codex_reasoning_tokens\":null,"
                    + "\"agy_input_tokens\":null,\"agy_cache_read_tokens\":null,"
                    + "\"agy_output_tokens\":null}\n";

    @TempDir Path dir;

    private GitHttpsServer server;

    private GitRemote remote;

    private ServedRepositories repositories;

    private Map<String, String> person;

    /** The branch the store opens the own repository on, null for the remote's default. */
    private String ownBranch;

    @BeforeEach
    void serve() throws Exception {
        final Map<String, String> own = new LinkedHashMap<>();
        own.put(
                "project.yml",
                "project:\n  name: \"store\"\n  central: \"git@github.com:porelo-ai/porelo-store.git\"\n"
                        + "repositories:\n  other:\n"
                        + "    central: \"git@github.com:porelo-ai/porelo-other.git\"\n"
                        + "    issues: [\"CD\"]\n");
        own.put("stories/workflow.yml", WORKFLOW);
        own.put("issues/workflow.yml", WORKFLOW);
        own.put(
                "stories/ST1-Served.md",
                story("ST1", "", "\"porelo-store#AB01\", \"porelo-other#CD01\""));
        own.put("stories/ST2-Alone.md", story("ST2", "  \"state\": \"New\",\n", ""));
        // A head shown as an example in the body stands above the story's own, at the end.
        own.put(
                "stories/ST3-Shown.md",
                story("ST3", "  \"state\": \"New\",\n", "")
                        .replace(
                                "What a person wrote.\n",
                                "A head reads:\n\n## Data\n\n```json\n{\n  \"state\": \"New\",\n"
                                        + "  \"issues\": []\n}\n```\n"));
        own.put("issues/AB01-Own.md", issue("AB01", "Backlog"));
        own.put("issues/AB02-Kept.md", issue("AB02", "Backlog"));
        final Map<String, String> other = new LinkedHashMap<>();
        other.put("issues/workflow.yml", WORKFLOW);
        other.put("issues/CD01-Other.md", issue("CD01", "Backlog"));
        repositories = new ServedRepositories(dir);
        serveWithIndexes(own, other);
        person = new HashMap<>();
        person.put("PATH", "/usr/bin:/bin");
        person.put("HOME", dir.toString());
        person.put("GIT_CONFIG_NOSYSTEM", "1");
        person.put("XDG_CACHE_HOME", Files.createDirectories(dir.resolve("cache")).toString());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void anIssueMoveCommitsTheIssueAndBothIndexesAndPushesTheOthersFirst() throws Exception {
        // A save that left an index behind would show the board otherwise than the files say.
        // CD01 to New leaves its story in Backlog, the furthest of New and Backlog, so the stories
        // index stays as it stands while the story's text names its issue's new state.
        final GitStore store = store();
        final Board board = store.board();
        final String ownBefore = head(OWN);

        final Board saved = store.save(board.revision(), writes(Map.of("CD01", "New"), Map.of()));

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the board after the save shows the move")
                .isEqualTo("New");
        assertThat(saved.revision()).as("a new revision").isNotEqualTo(board.revision());
        assertThat(names(OTHER, head(OTHER)))
                .as(
                        "the other repository's commit changes its issue, its index and its record alone")
                .containsExactlyInAnyOrder(
                        "issues/CD01-Other.md", "issues/README.md", "stats/CD01.jsonl");
        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the head carries the new state")
                .contains("\"state\": \"New\"");
        assertThat(names(OWN, head(OWN)))
                .as("the own repository's commit rewrites the story's text; its index is current")
                .containsExactlyInAnyOrder("stories/ST1-Served.md");
        assertThat(saved.story("ST1").orElseThrow().state())
                .as("the story stands where it stood")
                .isEqualTo("Backlog");
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
        assertThat(git(OWN, "rev-parse", head(OWN) + "^").strip())
                .as("the own commit follows the commit the board was read at")
                .isEqualTo(ownBefore);
        assertThat(log(OTHER, head(OTHER), "%an <%ae>%n%B"))
                .as("the person's own login and a subject naming no item, with no trailer")
                .hasSize(3)
                .satisfies(
                        lines -> {
                            assertThat(lines.get(0))
                                    .as("the person's own login")
                                    .isEqualTo("A Person <person@example.org>");
                            assertThat(lines.get(1)).as("no build started").endsWith(" [skip ci]");
                            assertThat(lines.get(2)).as("no trailer").isEmpty();
                        });
    }

    @Test
    void anIssueMovedToFinishedIsSettledAndAMentionOutsideTheIssuesIsAFaultAfterwards()
            throws Exception {
        // A finished issue's file left behind, or its number left in a document, sends a reader
        // to an issue nobody keeps any more.
        repositories.repository(OTHER, Map.of("doc/guide.md", "How it works.\nAs CD01 asked.\n"));
        final GitStore store = store();
        final Board board = store.board();
        assertThat(board.faults())
                .as("an open issue's number is not judged here")
                .noneMatch(fault -> fault.contains("doc/guide.md"));

        final Board saved =
                store.save(board.revision(), writes(Map.of("CD01", "Finished"), Map.of()));

        assertThat(names(OTHER, head(OTHER)))
                .as("one commit deletes the file, rewrites the index and records the move")
                .containsExactlyInAnyOrder(
                        "issues/CD01-Other.md", "issues/README.md", "stats/CD01.jsonl");
        assertThat(
                        StageRecords.read(
                                read(OTHER, "stats/CD01.jsonl"),
                                "CD01.jsonl",
                                true,
                                Workflow.read(WORKFLOW)))
                .as("the settled issue's record stays, its last line the move to Finished")
                .last()
                .satisfies(
                        record ->
                                assertThat(record)
                                        .as("the move")
                                        .containsEntry("stage", "move")
                                        .containsEntry("status_after", "Finished"));
        assertThat(git(OTHER, "ls-tree", "-r", "--name-only", head(OTHER)))
                .as("the issue's file is gone")
                .doesNotContain("issues/CD01-Other.md");
        assertThat(read(OTHER, "issues/README.md"))
                .as(
                        "its row is kept under Finished, anchored, with its title and no link to the file")
                .contains("## Finished")
                .contains("| <a id=\"cd01\"></a>CD01 | An issue | Something. |")
                .doesNotContain("CD01-Other.md");
        assertThat(saved.issue("CD01").orElseThrow())
                .as("the board answers the settled issue from its row")
                .satisfies(
                        issue -> {
                            assertThat(issue.state()).as("state").isEqualTo("Finished");
                            assertThat(issue.title()).as("title").isEqualTo("An issue");
                            assertThat(issue.repository()).as("repository").isEqualTo(OTHER);
                            assertThat(issue.text()).as("no text").isEmpty();
                        });
        assertThat(saved.faults())
                .as("the document still naming the settled number, with its line")
                .contains("porelo-other: doc/guide.md:2: CD01 names an issue that is settled");
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
        assertThat(freshBoard().issue("CD01").orElseThrow().state())
                .as("a fresh clone reads the settled issue back from its row")
                .isEqualTo("Finished");
    }

    @Test
    void aSaveChecksARepositorysIssuesAgainstTheProjectsWorkflowAndNotItsOwnFile()
            throws Exception {
        // A file the board no longer reads must not refuse a move the board offers.
        repositories.repository(OTHER, Map.of("issues/workflow.yml", "states: [\n"));
        final GitStore store = store();
        final Board board = store.board();

        final Board saved = store.save(board.revision(), writes(Map.of("CD01", "New"), Map.of()));

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the move is saved against the project's workflow")
                .isEqualTo("New");
    }

    // Prevents a credential in a central the saved project.yml names from reaching the window.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "me:s3cret@git.example.org:porelo-ai/porelo-other.git | s3cret",
                "https://me:pa@ssword@git.example.org/porelo-ai/porelo-other.git | ssword",
                "https://ghp_secretToken@git.example.org/porelo-ai/porelo-other.git | secretToken",
                "https://git.example.org/porelo-ai/porelo-other.git?access_token=s3cret | s3cret"
            })
    void aSaveOverACentralWithACredentialIsRefusedWithoutIt(
            final String central, final String secret) throws Exception {
        final Path file = repositories.work(OWN).resolve("project.yml");
        Files.writeString(
                file,
                Files.readString(file)
                        .replace("git@github.com:porelo-ai/porelo-other.git", central));
        repositories.commit(OWN);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException refused =
                catchThrowableOfType(
                        StoreException.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("AB01", "Review"), Map.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.getMessage())
                .as("the refusal never shows the credential %s", secret)
                .contains("central")
                .doesNotContain(secret);
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void aSaveOverAChangeToOtherFilesItDidNotSeeIsMadeAgainOnTheChangeAndKeepsIt()
            throws Exception {
        // A save lost, or pushed over another's change, because the remote moved meanwhile.
        final GitStore store = store();
        final Board board = store.board();
        repositories.repository(OTHER, Map.of("doc/notes.md", "Someone else's note.\n"));
        final String theirs = head(OTHER);

        final Board saved = store.save(board.revision(), writes(Map.of("CD01", "New"), Map.of()));

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the answer shows the move")
                .isEqualTo("New");
        assertThat(git(OTHER, "rev-parse", head(OTHER) + "^").strip())
                .as("the save follows the other's change")
                .isEqualTo(theirs);
        assertThat(read(OTHER, "doc/notes.md"))
                .as("the other's change kept")
                .isEqualTo("Someone else's note.\n");
        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the move pushed")
                .contains("\"state\": \"New\"");
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
        assertThat(store.refresh().issue("CD01").orElseThrow().state())
                .as("the next check reads the move from the remote")
                .isEqualTo("New");
    }

    @Test
    void aSaveAgainstARevisionTheStoreNeverShowedIsRefusedWhileTheRemotesStayPut()
            throws Exception {
        // A window's revision that is not the board's means it checked its moves on another board.
        final GitStore store = store();
        store.board();
        final String own = head(OWN);

        final StoreException.StaleRevision stale =
                catchThrowableOfType(
                        StoreException.StaleRevision.class,
                        () ->
                                store.save(
                                        new org.fuin.porelo.planner.store.Revision("old"),
                                        writes(Map.of("AB01", "Review"), Map.of())));

        assertThat(stale).as("refused as stale").isNotNull();
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void aPushOntoABranchRewoundSinceTheFetchIsRejectedAndRestoresNothing() throws Exception {
        // Pushed without a lease, a commit made on the dropped tip would bring dropped work back;
        // the clone knows the commit the branch is rewound to, as it does after an earlier fetch.
        final GitStore store = store();
        store.board();
        final String rewound = head(OTHER);
        Files.writeString(
                repositories.work(OTHER).resolve("issues/CD01-Other.md"), issue("CD01", "New"));
        repositories.commit(OTHER);
        final String fetched = head(OTHER);
        store.refresh();
        git(OTHER, "update-ref", "refs/heads/main", rewound);
        final Path root = Files.createDirectories(dir.resolve("push"));
        Files.createDirectories(root.resolve("issues"));
        Files.writeString(root.resolve("issues/CD01-Other.md"), issue("CD01", "Review"));
        final String commit =
                remote.commit(
                        OTHER, fetched, root, List.of("issues/CD01-Other.md"), "Move an issue");

        final GitFailure rejected =
                catchThrowableOfType(
                        GitFailure.class,
                        () ->
                                remote.push(
                                        OTHER,
                                        new CloneUrl(server.url(OTHER + ".git")),
                                        "main",
                                        commit,
                                        fetched));

        assertThat(rejected).as("the push is refused").isNotNull();
        assertThat(rejected.kind()).as("as a moved branch").isEqualTo(GitFailure.Kind.REJECTED);
        assertThat(head(OTHER)).as("the branch stays rewound").isEqualTo(rewound);
    }

    @Test
    void aFailedPushIsToldOnTheBoardAndTheOwnWaitsUntilTheOthersArePushed() throws Exception {
        // A save told as saved while it never reached a remote, or a stories index pushed naming
        // states its repositories do not hold.
        final Path hook = repositories.served().resolve(OTHER + ".git/hooks/pre-receive");
        Files.writeString(hook, "#!/bin/sh\necho refused by the test >&2\nexit 1\n");
        hook.toFile().setExecutable(true);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final Board saved =
                store.save(
                        board.revision(),
                        writes(Map.of("AB01", "Review", "CD01", "Review"), Map.of()));

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the answer shows the move")
                .isEqualTo("Review");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("neither pushed: the own waits for the other")
                .containsExactly(own, other);
        assertThat(store.board().faults())
                .as("the board tells the push that failed")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .as("names the repository and the refusal")
                                        .startsWith(OTHER + ": ")
                                        .contains("refused by the test"));

        Files.delete(hook);
        store.refresh();
        final Board checked = store.board();

        assertThat(List.of(head(OWN), head(OTHER)))
                .as("the next check pushes both")
                .doesNotContain(own, other);
        assertThat(checked.faults())
                .as("and the fault is gone")
                .noneMatch(fault -> fault.contains("refused by the test"));
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
    }

    @Test
    void aMoveOfAnIssueWithoutARecordWritesAMoveLineTheRecordsReaderTakesBack() throws Exception {
        // A move left out of the issue's records loses when its state changed, and a repository
        // that records stats would refuse the planner's commit without them.
        Files.createDirectories(repositories.work(OTHER).resolve("stats"));
        Files.writeString(
                repositories.work(OTHER).resolve("stats/seed.csv"),
                "size,minutes\nXS,8\nS,27\nM,53\nL,80\n");
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();
        final Instant before = Instant.now();

        store.save(board.revision(), writes(Map.of("CD01", "Review"), Map.of()));

        final Instant after = Instant.now();
        assertThat(names(OTHER, head(OTHER)))
                .as("the record is written in the move's own commit")
                .containsExactlyInAnyOrder(
                        "issues/CD01-Other.md", "issues/README.md", "stats/CD01.jsonl");
        final List<Map<String, @Nullable Object>> records =
                StageRecords.read(
                        read(OTHER, "stats/CD01.jsonl"),
                        "CD01.jsonl",
                        true,
                        Workflow.read(WORKFLOW));
        assertThat(records).as("one closed line, read back by the records' reader").hasSize(1);
        final Map<String, @Nullable Object> record = records.get(0);
        assertThat(record)
                .as("a person's move with the old and new state and the issue's size")
                .containsEntry("issue", "CD01")
                .containsEntry("stage", "move")
                .containsEntry("n", 1)
                .containsEntry("actor", "person")
                .containsEntry("size", "S")
                .containsEntry("status_before", "Backlog")
                .containsEntry("status_after", "Review")
                .containsEntry("result", "done")
                .containsEntry("wall_min", null)
                .containsEntry("vm_min", null)
                .containsEntry("note", null)
                .doesNotContainKey("session");
        assertThat(record.get("end"))
                .as("closed the moment it starts")
                .isEqualTo(record.get("start"));
        assertThat(Instant.parse((String) record.get("start")))
                .as("the time of the move")
                .isBetween(before, after);
        assertThat(read(OTHER, "stats/CD01.jsonl"))
                .as("no local path, account or machine in the public record")
                .doesNotContain(dir.toString())
                .doesNotContain("person@example.org")
                .doesNotContain("A Person");
    }

    @Test
    void aMoveIsAppendedToAnIssuesRecordKeepingEveryEarlierLineAndNumberedAfterItsMoves()
            throws Exception {
        // A move that rewrote or dropped an agent's line would lose measured work.
        Files.createDirectories(repositories.work(OTHER).resolve("stats"));
        Files.writeString(repositories.work(OTHER).resolve("stats/CD01.jsonl"), AGENT_LINE);
        repositories.commit(OTHER);
        final GitStore store = store();
        Board board = store.board();

        board = store.save(board.revision(), writes(Map.of("CD01", "Review"), Map.of()));
        store.save(board.revision(), writes(Map.of("CD01", "New"), Map.of()));

        final String text = read(OTHER, "stats/CD01.jsonl");
        assertThat(text).as("the agent's line is kept as it was, first").startsWith(AGENT_LINE);
        final List<Map<String, @Nullable Object>> records =
                StageRecords.read(text, "CD01.jsonl", true, Workflow.read(WORKFLOW));
        assertThat(records.stream().map(record -> record.get("stage")).toList())
                .as("the agent's stage and then the two moves")
                .containsExactly("implement", "move", "move");
        assertThat(records.stream().map(record -> record.get("n")).toList())
                .as("moves numbered among themselves, after the agent's own")
                .containsExactly(1, 1, 2);
        assertThat(records.get(2))
                .as("the second move leaves the state the first one set")
                .containsEntry("status_before", "Review")
                .containsEntry("status_after", "New");
    }

    @Test
    void aMoveOfAnIssueWhoseRecordIsBrokenIsRefusedNamingTheFileAndPushesNothing()
            throws Exception {
        // A line added to a record nobody can read would hide the fault under one more commit.
        Files.createDirectories(repositories.work(OTHER).resolve("stats"));
        Files.writeString(repositories.work(OTHER).resolve("stats/CD01.jsonl"), "{\"issue\":\n");
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(
                                                Map.of("AB01", "Review", "CD01", "Review"),
                                                Map.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).as("names the issue").isEqualTo("CD01");
        assertThat(refused.getMessage())
                .as("names the record's file and why")
                .startsWith("stats/CD01.jsonl cannot take the move: ");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed")
                .containsExactly(own, other);
    }

    @Test
    void anIssueSavedInTheStateItHasRecordsNoMoveAndCommitsNothing() throws Exception {
        // A line for a move nobody made would stand in the issue's history as a state change.
        final GitStore store = store();
        final Board board = store.board();
        final String other = head(OTHER);

        store.save(board.revision(), writes(Map.of("CD01", "Backlog"), Map.of()));

        assertThat(head(OTHER)).as("no commit, so no record").isEqualTo(other);
    }

    @Test
    void aSubIssueIsMovedWithoutARecordSinceNoRecordFileCanNameIt() throws Exception {
        // Stage records name top-level issues only, and refusing the move would strand a sub-issue.
        final Path issues = repositories.work(OTHER).resolve("issues");
        Files.writeString(
                issues.resolve("CD01.1-Part.md"),
                issue("CD01.1", "Backlog")
                        .replace(
                                "\"Something.\"\n}",
                                "\"Something.\",\n  \"parent\": \"CD01\",\n  \"role\": \"builder\"\n}"));
        IssuesIndex.write(issues);
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();

        store.save(board.revision(), writes(Map.of("CD01.1", "Review"), Map.of()));

        assertThat(names(OTHER, head(OTHER)))
                .as("the move is committed, with no record file")
                .containsExactlyInAnyOrder("issues/CD01.1-Part.md", "issues/README.md");
        assertThat(read(OTHER, "issues/CD01.1-Part.md")).contains("\"state\": \"Review\"");
    }

    @Test
    void anIssueWhoseFileIsGoneIsRefusedBeforeAnyWrite() throws Exception {
        // Only an index row is left, and rewriting the index would drop the move again.
        Files.delete(repositories.work(OWN).resolve("issues/AB02-Kept.md"));
        repositories.commit(OWN);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("AB02", "Review"), Map.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).isEqualTo("AB02");
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void aSaveKeepingAReasonIsRefusedBeforeAnythingIsWrittenSinceTheGitStoreKeepsNone()
            throws Exception {
        // Harm: the person's sentence dropped unsaid while the close is committed and pushed.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        assertThat(store.keepsReasons()).as("the window offers no reason here").isFalse();
        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        new Writes(
                                                Map.of("AB02", "Finished"),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(
                                                        "AB02",
                                                        new Writes.Reason("Finished", "Built.")),
                                                Map.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).isEqualTo("AB02");
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
        assertThat(store.board().revision()).as("nothing committed").isEqualTo(board.revision());
    }

    @Test
    void aSaveBesideAnIssueAndAStoryTheBoardWarnsAboutIsMadeAndLeavesTheirFilesAsTheyStood()
            throws Exception {
        // One hand-edited file, refused by the index writers, would refuse every save of the
        // project until someone mends it outside the planner.
        final String parked = issue("AB03", "Parked");
        final String naming = story("ST4", "", "\"porelo-store#AB03\"");
        repositories.repository(
                OWN, Map.of("issues/AB03-Parked.md", parked, "stories/ST4-Warned.md", naming));
        final GitStore store = store();
        final Board board = store.board();
        assertThat(board.issue("AB03").orElseThrow().warnings())
                .as("the hand-edited issue stands on the board, warned of")
                .extracting(warning -> warning.offering(null))
                .containsExactly(org.fuin.porelo.planner.store.Warning.stateOutsideWorkflow());

        final Board saved =
                store.save(board.revision(), writes(Map.of("AB01", "Review"), Map.of()));

        assertThat(saved.issue("AB01").orElseThrow().state())
                .as("the move beside it is saved")
                .isEqualTo("Review");
        assertThat(read(OWN, "issues/AB03-Parked.md"))
                .as("the warned issue's file as it stood")
                .isEqualTo(parked);
        assertThat(read(OWN, "stories/ST4-Warned.md"))
                .as("the story naming it, as it stood")
                .isEqualTo(naming);
        assertThat(read(OWN, "issues/README.md"))
                .as("the warned issue has no row")
                .doesNotContain("<a id=\"ab03\">");
        assertThat(read(OWN, "stories/README.md"))
                .as("nor has the story naming it")
                .doesNotContain("[ST4]");
        assertThat(saved.story("ST4")).as("the board still shows the story").isPresent();
    }

    @Test
    void aMoveOfAnIssueOutsideTheWorkflowIntoItIsSavedAndRepairsIt() throws Exception {
        // Harm: the move that repairs an issue a person set to a state the workflow lacks is
        // refused, because its stage record cannot name the state it leaves.
        repositories.repository(OWN, Map.of("issues/AB03-Parked.md", issue("AB03", "Parked")));
        final GitStore store = store();
        final Board board = store.board();

        final Board saved =
                store.save(board.revision(), writes(Map.of("AB03", "Backlog"), Map.of()));

        assertThat(saved.issue("AB03").orElseThrow())
                .as("in the state it was moved to, no longer warned")
                .extracting(
                        org.fuin.porelo.planner.store.Issue::state,
                        org.fuin.porelo.planner.store.Issue::warnings)
                .containsExactly("Backlog", List.of());
        assertThat(read(OWN, "issues/README.md"))
                .as("its row back in the index")
                .contains("<a id=\"ab03\">");
        assertThat(names(OWN, head(OWN)))
                .as(
                        "its head and the index written, no move recorded from a state the workflow lacks")
                .contains("issues/README.md")
                .doesNotContain("stats/AB03.jsonl");
    }

    @Test
    void aStoryWithoutAStateTheBoardCanTellIsClosedByItsMove() throws Exception {
        // Written as an empty state, the close would leave the story without one still, and a
        // head the index refuses.
        repositories.repository(
                OWN,
                Map.of(
                        "issues/AB03-Parked.md",
                        issue("AB03", "Parked"),
                        "stories/ST5-Bare.md",
                        story("ST5", "", "\"porelo-store#AB03\"")));
        final GitStore store = store();
        final Board board = store.board();
        assertThat(board.story("ST5").orElseThrow())
                .as("the first state while an issue is in doubt, warned of")
                .extracting(
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly("New", List.of(org.fuin.porelo.planner.store.Warning.noState()));

        final Board saved =
                store.save(board.revision(), writes(Map.of(), Map.of("ST5", "Rejected")));

        assertThat(read(OWN, "stories/ST5-Bare.md"))
                .as("the head carries the state the story was closed in")
                .contains("\"state\": \"Rejected\"");
        assertThat(saved.story("ST5").orElseThrow())
                .as("the story stands closed, no longer without a state")
                .extracting(
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly("Rejected", List.of());
    }

    @Test
    void aStorysCloseIsWrittenInItsHeadAndItsReopenRemovesIt() throws Exception {
        // Harm: a closed story reopened by a person that stays closed, or one closed that is read
        // open again from its issues.
        final GitStore store = store();
        Board board = store.board();

        board = store.save(board.revision(), writes(Map.of(), Map.of("ST1", "Rejected")));
        assertThat(board.story("ST1").orElseThrow().state()).isEqualTo("Rejected");
        assertThat(read(OWN, "stories/ST1-Served.md")).contains("\"state\": \"Rejected\"");

        board = store.save(board.revision(), writes(Map.of(), Map.of("ST1", "Backlog")));
        assertThat(board.story("ST1").orElseThrow().state())
                .as("open again, following its issues")
                .isNotIn("Finished", "Rejected");
        assertThat(read(OWN, "stories/ST1-Served.md")).doesNotContain("\"state\"");
    }

    @Test
    void aStoryReopenedWithEveryIssueRejectedStandsInTheStateItsReopenNames() throws Exception {
        // Harm: a story rejected with its issues and reopened stands without a state, held by a
        // warning nobody can correct.
        final GitStore store = store();
        Board board = store.board();

        board =
                store.save(
                        board.revision(),
                        writes(
                                Map.of("AB01", "Rejected", "CD01", "Rejected"),
                                Map.of("ST1", "Rejected")));
        board = store.save(board.revision(), writes(Map.of(), Map.of("ST1", "Backlog")));

        assertThat(board.story("ST1").orElseThrow())
                .as("kept in its head as a story without issues is")
                .extracting(
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly("Backlog", List.of());
        assertThat(read(OWN, "stories/ST1-Served.md")).contains("\"state\": \"Backlog\"");
    }

    @Test
    void anOpenStateItsHeadStillNamesIsNoPartOfItsVersionWhenItsIssuesGiveTheState()
            throws Exception {
        // Harm: an issue's move changes its story's version, so a person's edit of the story is
        // refused as made on a stale copy.
        final String parked = story("ST4", "  \"state\": \"Parked\",\n", "\"porelo-store#AB01\"");
        repositories.repository(
                OWN, Map.of("stories/ST4-Parked.md", parked, "stories/work.yml", WORK));
        final org.fuin.porelo.planner.store.Version before =
                store().board().story("ST4").orElseThrow().version();

        // Only the issue's file changes, so the story's own text and head stay as they were.
        repositories.repository(OWN, Map.of("issues/AB01-Own.md", issue("AB01", "New")));
        final org.fuin.porelo.planner.store.Story after = freshBoard().story("ST4").orElseThrow();

        assertThat(after.state()).as("its issue's state, not its head's").isEqualTo("New");
        assertThat(after.version())
                .as("the same stored values, the same version")
                .isEqualTo(before);
    }

    @Test
    void aStorysCloseChangesItsStateLineAloneMovesNoIssueAndIsIndexed() throws Exception {
        // Harm: closing a story with a hand-edited state moves its issues along, or rewrites more
        // of the person's file than its state.
        final String parked = story("ST4", "  \"state\": \"Parked\",\n", "\"porelo-store#AB01\"");
        repositories.repository(
                OWN, Map.of("stories/ST4-Parked.md", parked, "stories/work.yml", WORK));
        final GitStore store = store();
        final Board board = store.board();
        assertThat(board.story("ST4").orElseThrow().warnings())
                .as("an open stated state yields to its issues, so nothing is warned")
                .isEmpty();
        final String issue = read(OWN, "issues/AB01-Own.md");

        final Board saved =
                store.save(board.revision(), writes(Map.of(), Map.of("ST4", "Rejected")));

        final String now = read(OWN, "stories/ST4-Parked.md");
        assertThat(data(now))
                .as("only the state line of its head differs")
                .isEqualTo(
                        data(parked).replace("\"state\": \"Parked\"", "\"state\": \"Rejected\""));
        assertThat(now).as("what the person wrote, kept").contains("What a person wrote.");
        assertThat(read(OWN, "issues/AB01-Own.md")).as("its issue as it stood").isEqualTo(issue);
        assertThat(saved.story("ST4").orElseThrow())
                .as("closed, unwarned")
                .extracting(
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly("Rejected", List.of());
        assertThat(read(OWN, "stories/README.md")).as("now indexed").contains("[ST4]");
    }

    @Test
    void aStorysCloseCommitsItsFileAndTheIndexAloneAndItsRepeatChangesNothing() throws Exception {
        // Harm: a close rewrites other files of the person's repository, or a confirm sent again
        // after a lost answer commits a second time.
        final String parked = story("ST4", "  \"state\": \"Parked\",\n", "\"porelo-store#AB01\"");
        repositories.repository(
                OWN, Map.of("stories/ST4-Parked.md", parked, "stories/work.yml", WORK));
        final GitStore store = store();
        final Board board = store.board();
        final String before = head(OWN);
        final String headOther = head(OTHER);

        final Board saved =
                store.save(board.revision(), writes(Map.of(), Map.of("ST4", "Rejected")));

        final String after = head(OWN);
        assertThat(git(OWN, "rev-list", "--count", before + ".." + after).strip())
                .as("one commit")
                .isEqualTo("1");
        assertThat(names(OWN, after))
                .as("the story's file and the stories index, nothing else")
                .containsExactlyInAnyOrder("stories/ST4-Parked.md", "stories/README.md");
        assertThat(head(OTHER)).as("the other repository untouched").isEqualTo(headOther);

        store.save(saved.revision(), writes(Map.of(), Map.of("ST4", "Rejected")));

        assertThat(head(OWN)).as("the same correction again commits nothing").isEqualTo(after);
    }

    @Test
    void aStoryWithoutAStateClosedGetsItsStateLineAloneAndKeepsEveryOtherByte() throws Exception {
        // Harm: closing a story without a state rewrites more of the person's head than the one
        // line it adds.
        // Its one issue stands outside the workflow, so no state can be told from it.
        final String bare = story("ST5", "", "\"porelo-store#AB03\"");
        repositories.repository(
                OWN,
                Map.of(
                        "issues/AB03-Parked.md",
                        issue("AB03", "Parked"),
                        "stories/ST5-Bare.md",
                        bare,
                        "stories/work.yml",
                        WORK));
        final GitStore store = store();
        final Board board = store.board();
        assertThat(board.story("ST5").orElseThrow().warnings())
                .as("warned of, with no correction offered")
                .singleElement()
                .satisfies(
                        warning ->
                                assertThat(warning.kind())
                                        .isEqualTo(org.fuin.porelo.planner.store.Warning.NO_STATE))
                .satisfies(warning -> assertThat(warning.correction()).isNull());

        store.save(board.revision(), writes(Map.of(), Map.of("ST5", "Rejected")));

        final String now = read(OWN, "stories/ST5-Bare.md");
        final List<String> added = new java.util.ArrayList<>(data(now).lines().toList());
        assertThat(added.remove("  \"state\": \"Rejected\",")).as("one state line added").isTrue();
        assertThat(added)
                .as("every other line of its head as it stood")
                .isEqualTo(data(bare).lines().toList());
        assertThat(now).as("what the person wrote, kept").contains("What a person wrote.");
        assertThat(now.endsWith("\n"))
                .as("its last line break kept")
                .isEqualTo(bare.endsWith("\n"));
    }

    @Test
    void aStoryWhoseStateIsWrittenByHandOtherwiseIsRefusedAndGivenNoSecondState() throws Exception {
        // Harm: a second state inserted beside the hand-written one leaves a head no reader
        // takes, and the story drops off every board.
        final String hand = story("ST4", "  \"state\" : \"Parked\",\n", "");
        repositories.repository(OWN, Map.of("stories/ST4-Hand.md", hand));
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of(), Map.of("ST4", "Rejected"))));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).as("naming the story").isEqualTo("ST4");
        assertThat(read(OWN, "stories/ST4-Hand.md")).as("its file as it stood").isEqualTo(hand);
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void aSaveNamingAnIdTwoFilesCarryWritesNeitherFile() throws Exception {
        // Harm: the write lands on whichever file was read, not the copy the person meant.
        final String copy = issue("AB01", "Backlog").replace("An issue", "A copy");
        repositories.repository(OWN, Map.of("issues/AB01-Copy.md", copy));
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String first = read(OWN, "issues/AB01-Own.md");

        final Throwable refused =
                org.assertj.core.api.Assertions.catchThrowable(
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("AB01", "Review"), Map.of())));

        assertThat(refused).as("refused").isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(board.twice("AB01")).as("with words naming both").isPresent();
        assertThat(read(OWN, "issues/AB01-Own.md")).as("the first as it stood").isEqualTo(first);
        assertThat(read(OWN, "issues/AB01-Copy.md")).as("the copy as it stood").isEqualTo(copy);
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void thePlannersCommitsPassTheRepositorysCommitCheck() throws Exception {
        // A commit the repository's own check refuses would turn its next build red.
        final GitStore store = store();
        final String own = head(OWN);
        final String other = head(OTHER);
        Board board = store.board();
        board = store.save(board.revision(), writes(Map.of("AB01", "Review"), Map.of()));
        store.save(
                board.revision(),
                writes(
                        Map.of("AB01", "Finished", "AB02", "Finished", "CD01", "Rejected"),
                        Map.of()));

        assertThat(checkCommits(OWN, own)).as("the own repository's check").isZero();
        assertThat(checkCommits(OTHER, other)).as("the other repository's check").isZero();
        assertThat(log(OWN, head(OWN), "%s"))
                .first()
                .as("a batch of planning files starts no build")
                .asString()
                .endsWith(" [skip ci]");
    }

    @Test
    void aMoveTheIndexRefusesIsRefusedNamingItAndPushesNothing() throws Exception {
        // A head pushed without its index would turn the repository's index check red.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of(), Map.of("ST2", "Finished"))));

        assertThat(refused).as("refused, a finished story needs its tested day").isNotNull();
        assertThat(refused.subject()).as("naming the story").isEqualTo("ST2");
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    @Test
    void aStorysStateIsWrittenInTheHeadAtItsEndNotInAnExampleAbove() throws Exception {
        // An edit of the body's example would change the person's text and leave the state.
        final GitStore store = store();
        final Board board = store.board();

        final Board saved = store.save(board.revision(), writes(Map.of(), Map.of("ST3", "Review")));

        // The story has no issue left and Review is a working state, so the board shows the first
        // state, told, while the head carries the state written.
        assertThat(saved.story("ST3").orElseThrow().state())
                .as("the board shows the first state")
                .isEqualTo("New");
        assertThat(saved.story("ST3").orElseThrow().warnings())
                .as("and tells it")
                .contains(org.fuin.porelo.planner.store.Warning.noState());
        assertThat(store.board().story("ST3").orElseThrow().state())
                .as("as a board read again")
                .isEqualTo("New");
        assertThat(read(OWN, "stories/ST3-Shown.md"))
                .as("the story's own head carries the state")
                .contains("\"state\": \"Review\"");
        assertThat(read(OWN, "stories/ST3-Shown.md"))
                .as("the example keeps its state")
                .contains("A head reads:\n\n## Data\n\n```json\n{\n  \"state\": \"New\",");
    }

    @Test
    void aStoryWithNoIssueLeftMovedBeforeBuildingShowsTheStateWrittenAndItsVersionChanges()
            throws Exception {
        // Harm: a story moved to a state before building shows another state, or keeps its version
        // so a stale write over the new head is not refused.
        final GitStore store = store();
        final Board board = store.board();

        final Board saved =
                store.save(board.revision(), writes(Map.of(), Map.of("ST3", "Backlog")));

        assertThat(saved.story("ST3").orElseThrow().state())
                .as("the board shows the state written")
                .isEqualTo("Backlog");
        assertThat(saved.story("ST3").orElseThrow().version())
                .as("the version covers the head's state now")
                .isNotEqualTo(board.story("ST3").orElseThrow().version());
    }

    @Test
    void aLinkAmongTheIssuesIsRefusedAsTheStoresFailure() throws Exception {
        // The board passes a file it does not read; the save must not fail on it unchecked.
        Files.createSymbolicLink(
                repositories.work(OTHER).resolve("issues/notes.txt"), Path.of("CD01-Other.md"));
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();
        final String other = head(OTHER);

        final Throwable thrown =
                org.assertj.core.api.Assertions.catchThrowable(
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("CD01", "Review"), Map.of())));

        assertThat(thrown)
                .as("refused as the store's own failure")
                .isInstanceOf(StoreException.class);
        assertThat(head(OTHER)).as("nothing pushed").isEqualTo(other);
    }

    @Test
    void anIssueWhoseHeadCannotBeEditedIsRefusedNamingIt() throws Exception {
        // A refusal naming no item leaves the window unable to say which move stays unsaved.
        Files.writeString(
                repositories.work(OTHER).resolve("issues/CD01-Other.md"),
                issue("CD01", "Backlog").replace("\n", "\r\n"));
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("CD01", "Review"), Map.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).as("naming the issue").isEqualTo("CD01");
    }

    @Test
    void aPushOverAChangeToTheSameIssueDropsTheSaveAndTheBoardNamesIt() throws Exception {
        // A save written over another's move of the same issue.
        final GitStore store =
                store(
                        real ->
                                remote(
                                        real,
                                        "push",
                                        () -> {
                                            if (!read(OTHER, "issues/CD01-Other.md")
                                                    .contains("\"state\": \"New\"")) {
                                                Files.writeString(
                                                        repositories
                                                                .work(OTHER)
                                                                .resolve("issues/CD01-Other.md"),
                                                        issue("CD01", "New"));
                                                repositories.commit(OTHER);
                                            }
                                        }));
        final Board board = store.board();
        final String own = head(OWN);

        store.save(board.revision(), writes(Map.of("CD01", "Review"), Map.of()));
        final String theirs = head(OTHER);

        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the other's move stays the remote's")
                .contains("\"state\": \"New\"");
        assertThat(store.board().faults())
                .as("the board names the repository and the issue dropped")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .as("the fault")
                                        .startsWith(OTHER + ": ")
                                        .contains("CD01"));
        final Board checked = store.refresh();
        assertThat(checked.issue("CD01").orElseThrow().state())
                .as("the next check reads the other's move")
                .isEqualTo("New");
        assertThat(head(OTHER)).as("nothing pushed over it").isEqualTo(theirs);
        assertThat(head(OWN))
                .as("the own stories index, naming the dropped move, dropped with it")
                .isEqualTo(own);
    }

    @Test
    void aSaveWhosePushTookIsToldSavedWhenTheCloneCannotRecordIt() throws Exception {
        // A pushed save told as failed would have the window offer it again over its own result.
        final GitStore store =
                store(
                        real ->
                                remote(
                                        real,
                                        "advance",
                                        () -> {
                                            throw new GitFailure(
                                                    GitFailure.Kind.FAILED, "cannot record");
                                        }));
        final Board board = store.board();

        final Board saved =
                store.save(board.revision(), writes(Map.of("CD01", "Review"), Map.of()));

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the board shows the pushed move")
                .isEqualTo("Review");
        assertThat(read(OTHER, "issues/CD01-Other.md")).contains("\"state\": \"Review\"");
    }

    @Test
    void anIdeaIsReadBackFromAFreshCloneWithItsHeadItsIndexRowAndANumberNoIndexRowHolds()
            throws Exception {
        // A number taken twice would give two issues one id, and the finished one lives on only
        // in its index row once its file is deleted.
        Files.writeString(
                repositories.work(OTHER).resolve("issues/CD02-Done.md"), issue("CD02", "Finished"));
        IssuesIndex.write(repositories.work(OTHER).resolve("issues"));
        Files.delete(repositories.work(OTHER).resolve("issues/CD02-Done.md"));
        repositories.commit(OTHER);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final NewIssue.Added added =
                store.createIssue(
                        board.revision(),
                        new NewIssue(OTHER, "A new idea's words", "It is there.\n", "S"));

        assertThat(added.id()).as("the number after the one only a row holds").isEqualTo("CD03");
        assertThat(added.board().issue("CD03").orElseThrow().state())
                .as("the board after the save holds it in New")
                .isEqualTo("New");
        assertThat(names(OTHER, head(OTHER)))
                .as("one commit adds the issue's file and rewrites the index")
                .containsExactlyInAnyOrder("issues/CD03-A-new-ideas-words.md", "issues/README.md");
        assertThat(head(OWN)).as("the own repository is left alone").isEqualTo(own);
        final Path clone = dir.resolve("fresh");
        git(
                null,
                "clone",
                "--quiet",
                repositories.served().resolve(OTHER + ".git").toString(),
                clone.toString());
        final String text = Files.readString(clone.resolve("issues/CD03-A-new-ideas-words.md"));
        final IssueHead head =
                IssueHead.read(
                        text,
                        Workflow.read(Files.readString(clone.resolve("issues/workflow.yml"))));
        assertThat(head).as("the file opens with a head the schema takes").isNotNull();
        assertThat(List.of(head.id(), head.title(), head.state(), head.size()))
                .as("its id, title, state and size")
                .containsExactly("CD03", "A new idea's words", "New", "S");
        assertThat(text)
                .as("the heading and what must be true")
                .startsWith("# CD03 — A new idea's words\n")
                .contains("\n**What must be true.** It is there.\n");
        assertThat(text).as("no task proposed it, so none is named").doesNotContain("Porelo task");
        assertThat(Files.readString(clone.resolve("issues/README.md")))
                .as("the index has its row")
                .contains("<a id=\"cd03\"></a>");
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
        assertThat(log(OTHER, head(OTHER), "%s"))
                .as("a subject starting no build")
                .singleElement()
                .satisfies(subject -> assertThat(subject).as("marked").endsWith(" [skip ci]"));
    }

    @Test
    void anIssueATaskProposedNamesThatTaskInItsOwnParagraphUnderWhatMustBeTrue() throws Exception {
        // A person reading the issue must learn which task to ask, and the line must not glue
        // itself onto what must be true.
        final GitStore store = store();
        final Board board = store.board();

        final NewIssue.Added added =
                store.createIssue(
                        board.revision(),
                        new NewIssue(
                                OTHER,
                                "From a task",
                                "It is there.\n",
                                "S",
                                Worker.AGENT,
                                "t-7.2"));

        assertThat(read(OTHER, "issues/" + added.id() + "-From-a-task.md"))
                .as("what must be true, a blank line, then the task's own line")
                .endsWith(
                        "**What must be true.** It is there.\n\nProposed by Porelo task `t-7.2`.\n");
    }

    @Test
    void aNewIssueWithLabelsIsNotOfferedAndNothingIsWritten() throws Exception {
        // Harm: an issue made without the labels asked, as the work format holds none.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        assertThatThrownBy(
                        () ->
                                store.createIssue(
                                        board.revision(),
                                        new NewIssue(
                                                OTHER,
                                                "Labelled",
                                                "It is there.\n",
                                                "S",
                                                Worker.AGENT,
                                                null,
                                                null,
                                                null,
                                                null,
                                                List.of("tests"))))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(head(OWN)).as("the own repository is left alone").isEqualTo(own);
        assertThat(head(OTHER)).as("nothing is written").isEqualTo(other);
    }

    @Test
    void anIdeaInTheOwnRepositoryTakesThePrefixItsIssuesUse() throws Exception {
        // project.yml names no prefix for the own repository; a wrong one would file it elsewhere.
        final GitStore store = store();
        final Board board = store.board();

        final NewIssue.Added added =
                store.createIssue(board.revision(), new NewIssue(OWN, "Own", "Own.", null));

        assertThat(added.id()).as("the own issues' prefix, the next number").isEqualTo("AB03");
        assertThat(read(OWN, "issues/AB03-Own.md")).as("no size yet").contains("\"size\": \"-\"");
    }

    @Test
    void aRefusalOfTheIssueIndexKeepsTheFieldItNamesAndNamesNoLocalDirectory() throws Exception {
        // A refusal that drops the field leaves the person guessing what to fix; one naming the
        // scratch directory hands the window the person's home.
        final GitStore store = store();
        store.createIssue(store.board().revision(), new NewIssue(OWN, "Own", "Own.", null));
        final Board board = store.board();

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        writes(Map.of("AB03", "Finished"), Map.of())));

        assertThat(refused).as("refused, a finished issue needs a size").isNotNull();
        assertThat(refused.getMessage())
                .as("the field the index names stands as it is")
                .contains("AB03-Own.md: /size: a dash, but Finished needs a size")
                .doesNotContain(dir.toString())
                .doesNotContain("<path>");
    }

    @Test
    void anIdeaForARepositoryOutsideTheProjectWritesNothingAnywhere() throws Exception {
        // Written to a repository the project does not name, the idea would land where nobody
        // plans.
        final java.util.concurrent.atomic.AtomicBoolean begun =
                new java.util.concurrent.atomic.AtomicBoolean();
        final GitStore store = store(real -> remote(real, "scratch", () -> begun.set(true)));
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () ->
                                store.createIssue(
                                        board.revision(),
                                        new NewIssue("porelo-elsewhere", "Idea", "Text.", null)));

        assertThat(refused).as("refused").isNotNull();
        assertThat(begun.get()).as("refused before a save begins to write").isFalse();
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed")
                .containsExactly(own, other);
    }

    @Test
    void anIdeaOverAnIssueAddedElsewhereIsDroppedSoNoNumberIsTakenTwice() throws Exception {
        // An idea numbered on an old board could take a number someone has taken since.
        final GitStore store = store();
        final Board board = store.board();
        repositories.repository(OTHER, Map.of("issues/CD02-Elsewhere.md", issue("CD02", "New")));
        final String theirs = head(OTHER);

        store.createIssue(board.revision(), new NewIssue(OTHER, "Idea", "Text.", null));

        assertThat(head(OTHER)).as("nothing pushed over the other's issue").isEqualTo(theirs);
        assertThat(store.board().faults())
                .as("the board tells the idea dropped")
                .anySatisfy(fault -> assertThat(fault).as("the fault").startsWith(OTHER + ": "));
    }

    @Test
    void anIdeaIsReadBackFromFreshClonesAsAStoryInNewNamingItsNewIssueInAnotherRepository()
            throws Exception {
        // A story lost, numbered twice or naming an issue that is not there would plan work nobody
        // can find.
        final GitStore store = store();
        final Board board = store.board();

        final NewIdea.Added added =
                store.createIdea(
                        board.revision(),
                        idea("A new story", new NewIssue(OTHER, "Its issue", "It is there.", "S")));

        assertThat(List.of(added.story(), added.issues()))
                .as("the next story number without a leading zero, the next issue number")
                .containsExactly("ST4", List.of("CD02"));
        assertThat(names(OWN, head(OWN)))
                .as("one commit adds the story and rewrites the stories index")
                .containsExactlyInAnyOrder("stories/ST4-A-new-story.md", "stories/README.md");
        assertThat(names(OTHER, head(OTHER)))
                .as("one commit adds the issue and rewrites its index")
                .containsExactlyInAnyOrder("issues/CD02-Its-issue.md", "issues/README.md");
        assertThat(freshBoard())
                .as("a fresh clone reads both back")
                .satisfies(
                        fresh -> {
                            final org.fuin.porelo.planner.store.Story story =
                                    fresh.story("ST4").orElseThrow();
                            assertThat(List.of(story.state(), story.issues()))
                                    .as("the story in New naming its issue")
                                    .containsExactly("New", List.of("CD02"));
                            assertThat(fresh.issue("CD02").orElseThrow().state())
                                    .as("the issue in New")
                                    .isEqualTo("New");
                        });
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
        assertThat(List.of(log(OWN, head(OWN), "%s"), log(OTHER, head(OTHER), "%s")))
                .as("subjects starting no build")
                .allSatisfy(
                        subject ->
                                assertThat(subject)
                                        .as("marked")
                                        .singleElement()
                                        .satisfies(
                                                line ->
                                                        assertThat(line)
                                                                .as("its end")
                                                                .endsWith(" [skip ci]")));
    }

    @Test
    void anIdeaNamingTheOwnRepositoryWritesItsStoryAndItsIssueThereInOneCommit() throws Exception {
        // A story pushed in a commit apart from its own issue could stand without it.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final NewIdea.Added added =
                store.createIdea(
                        board.revision(),
                        idea(
                                "Both",
                                new NewIssue(OWN, "Own part", "Own.", null),
                                new NewIssue(OTHER, "Other part", "Other.", null)));

        assertThat(added.issues()).as("an id in each repository").containsExactly("AB03", "CD02");
        assertThat(git(OWN, "rev-list", "--count", own + "..refs/heads/main").strip())
                .as("one commit in the own repository")
                .isEqualTo("1");
        assertThat(names(OWN, head(OWN)))
                .as("holding the story, the issue and both indexes")
                .containsExactlyInAnyOrder(
                        "stories/ST4-Both.md",
                        "stories/README.md",
                        "issues/AB03-Own-part.md",
                        "issues/README.md");
        assertThat(freshBoard().story("ST4").orElseThrow().issues())
                .as("the story names both")
                .containsExactly("AB03", "CD02");
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
    }

    @Test
    void aStoryNumberOnlyAnIndexRowHoldsIsNotGivenAgain() throws Exception {
        // A finished story lives on only in its row once its file is deleted; its number taken
        // again would give two stories one id.
        keepStoryRow("st7");
        final GitStore store = store();
        final Board board = store.board();

        final NewIdea.Added added =
                store.createIdea(
                        board.revision(), idea("Later", new NewIssue(OTHER, "I", "I.", null)));

        assertThat(added.story()).as("the number after the row's").isEqualTo("ST8");
    }

    @Test
    void anIdeaPastTheHighestStoryNumberIsRefusedAndNothingStands() throws Exception {
        // A story number the schema refuses would stand in a file no index reads.
        keepStoryRow("st99999");
        refusedIdeaLeavingAllAlone(idea("Too many", new NewIssue(OTHER, "I", "I.", null)));
    }

    @Test
    void anIdeaNamingARepositoryOutsideTheProjectWritesNothingAnywhere() throws Exception {
        // An issue written where the project does not plan would leave its story incomplete.
        refusedBeforeAnyWrite(idea("Elsewhere", new NewIssue("porelo-elsewhere", "I", "I.", null)));
    }

    @Test
    void anIdeaNamingARepositoryTwiceWritesNothingAnywhere() throws Exception {
        // Two issues in one repository would both be numbered from the same index.
        refusedBeforeAnyWrite(
                idea(
                        "Twice",
                        new NewIssue(OTHER, "First", "I.", null),
                        new NewIssue(OTHER, "Second", "I.", null)));
    }

    @Test
    void aLineBreakInTheStorysTitleIsRefusedAfterTheOtherIssueWasWrittenAndNothingStands()
            throws Exception {
        // A head refused by the index, or one with a field added, would stand beside its issue.
        refusedIdeaLeavingAllAlone(
                new NewIdea(
                        "A\n\"state\": \"Finished\"",
                        "Gain.",
                        "Test.",
                        "High",
                        List.of(new NewIssue(OTHER, "I", "I.", null))));
    }

    @Test
    void anIssueTitleThatWouldAddAHeadAboveItsOwnIsRefusedAndNothingStands() throws Exception {
        // The heading repeats the title unquoted, so its line break could put a forged head first.
        refusedIdeaLeavingAllAlone(
                idea(
                        "Forged",
                        new NewIssue(
                                OTHER,
                                "I\n\n```json\n{\n  \"$schema\": \"issue-1.json\",\n  \"id\":"
                                        + " \"CD02\",\n  \"title\": \"I\",\n  \"state\": \"New\","
                                        + "\n  \"size\": \"-\",\n  \"priority\": \"Highest\",\n "
                                        + " \"rank\": 1,\n  \"blockedBy\": [],\n  \"covers\":"
                                        + " \"I\"\n}\n```",
                                "I.",
                                null)));
    }

    @Test
    void aStorysFreeTextWithQuotesColonsAndRulesReadsBackAsItWasWritten() throws Exception {
        // Words changed on their way into the head, or a field forged by them, would plan another
        // story than the one the person agreed.
        final GitStore store = store();
        final Board board = store.board();
        final NewIdea idea =
                new NewIdea(
                        "A \"quoted\" idea: --- with a colon",
                        "Gains: \"this\" --- and \\that",
                        "---",
                        "Low",
                        List.of(new NewIssue(OTHER, "I", "I.", null)));

        final NewIdea.Added added = store.createIdea(board.revision(), idea);

        final org.fuin.porelo.planner.store.git.stories.StoryHead head =
                org.fuin.porelo.planner.store.git.stories.StoryHead.read(
                        read(OWN, "stories/" + added.story() + "-A-quoted-idea-with-a-colon.md"),
                        Workflow.read(WORKFLOW));
        assertThat(List.of(head.title(), head.gain(), head.test(), head.priority()))
                .as("each field as the idea gave it")
                .containsExactly(idea.title(), idea.gain(), idea.test(), idea.priority());
        assertThat(freshBoard().story(added.story()).orElseThrow().title())
                .as("the board reads the title back")
                .isEqualTo(idea.title());
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
    }

    @Test
    void anIdeaDroppedAfterItsAnswerIsNamedByItsStoryBesideAMoveDroppedWithIt() throws Exception {
        // A story the answer told saved and a push dropped must be told, or the person believes it
        // planned; its issue pushed elsewhere stays an ordinary idea.
        final Path hook = repositories.served().resolve(OTHER + ".git/hooks/pre-receive");
        Files.writeString(hook, "#!/bin/sh\necho refused by the test >&2\nexit 1\n");
        hook.toFile().setExecutable(true);
        final GitStore store = store();
        final Board moved =
                store.save(
                        store.board().revision(),
                        writes(Map.of("CD01", "Review"), Map.of("ST2", "Backlog")));
        final NewIdea.Added added =
                store.createIdea(
                        moved.revision(), idea("Dropped", new NewIssue(OTHER, "I", "I.", null)));
        Files.delete(hook);
        repositories.repository(OTHER, Map.of("issues/CD02-Elsewhere.md", issue("CD02", "New")));
        store.refresh();

        // The next check reads the remotes, which hold no file of the dropped story.
        store.refresh();

        assertThat(store.board().faults())
                .as("the own repository's drop names the new story and the moved one")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .as("the fault")
                                        .startsWith(OWN + ": ")
                                        .contains(added.story(), "ST2"));
        assertThat(read(OWN, "stories/README.md"))
                .as("the story never reached the remote")
                .doesNotContain(added.story());
    }

    /** Saves the idea, expects a refusal, and checks no repository moved, here or remote. */
    private void refusedIdeaLeavingAllAlone(final NewIdea idea) throws Exception {
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () -> store.createIdea(board.revision(), idea));

        assertThat(refused).as("refused").isNotNull();
        assertThat(store.board().revision())
                .as("no save stands in the planner's clones")
                .isEqualTo(board.revision());
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed")
                .containsExactly(own, other);
    }

    /** Saves the idea, expects a refusal before a save begins, and checks nothing moved. */
    private void refusedBeforeAnyWrite(final NewIdea idea) throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean begun =
                new java.util.concurrent.atomic.AtomicBoolean();
        final GitStore store = store(real -> remote(real, "scratch", () -> begun.set(true)));
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () -> store.createIdea(board.revision(), idea));

        assertThat(refused).as("refused").isNotNull();
        assertThat(begun.get()).as("refused before a save begins to write").isFalse();
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed")
                .containsExactly(own, other);
    }

    /** Leaves a story's row in the served stories index with no file behind it. */
    private void keepStoryRow(final String anchor) throws Exception {
        final Path index = repositories.work(OWN).resolve("stories/README.md");
        Files.writeString(
                index,
                Files.readString(index)
                        + "\n## Finished\n\n| <a id=\""
                        + anchor
                        + "\"></a>"
                        + anchor.toUpperCase(java.util.Locale.ROOT)
                        + " Gone |\n");
        repositories.commit(OWN);
    }

    private static NewIdea idea(final String title, final NewIssue... issues) {
        return new NewIdea(title, "Something gained.", "A test runs.", "High", List.of(issues));
    }

    @Test
    void aWorkerSavedAloneCommitsItsHeadAloneAndIsReadBackFromAFreshClone() throws Exception {
        // A worker lost, or written with an index rewritten around it, would start work nobody
        // chose or change files nobody touched.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final Board saved =
                store.save(
                        board.revision(),
                        new Writes(Map.of(), Map.of(), Map.of("CD01", Worker.MANUAL)));

        assertThat(saved.issue("CD01").orElseThrow().worker())
                .as("the board after the save shows the worker")
                .isEqualTo(Worker.MANUAL);
        assertThat(git(OTHER, "rev-parse", head(OTHER) + "^").strip())
                .as("one commit on the one read")
                .isEqualTo(other);
        assertThat(names(OTHER, head(OTHER)))
                .as("the issue's file alone, the index as it was")
                .containsExactly("issues/CD01-Other.md");
        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the worker written last in the head")
                .contains("  \"covers\": \"Something.\",\n  \"worker\": \"Manual\"\n}\n```");
        assertThat(head(OWN)).as("the own repository is left alone").isEqualTo(own);
        assertThat(log(OTHER, head(OTHER), "%s"))
                .as("a worker's subject starting no build")
                .singleElement()
                .satisfies(subject -> assertThat(subject).as("marked").endsWith(" [skip ci]"));
        assertThat(freshBoard().issue("CD01").orElseThrow().worker())
                .as("a fresh clone reads the worker back")
                .isEqualTo(Worker.MANUAL);
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();

        final String after = head(OTHER);
        store.save(saved.revision(), new Writes(Map.of(), Map.of(), Map.of("CD01", Worker.MANUAL)));

        assertThat(head(OTHER)).as("an unchanged worker commits nothing").isEqualTo(after);
    }

    @Test
    void aWorkerSavedInAnotherRepositoryLeavesTheOwnRepositoryAloneThoughItsStoriesIndexIsStale()
            throws Exception {
        // A worker's save that rewrote a stale stories index would push a commit nobody asked for.
        Files.writeString(
                repositories.work(OWN).resolve("stories/ST4-Unindexed.md"),
                story("ST4", "  \"state\": \"New\",\n", ""));
        repositories.commit(OWN);
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final Board saved =
                store.save(
                        board.revision(),
                        new Writes(Map.of(), Map.of(), Map.of("CD01", Worker.MANUAL)));

        assertThat(saved.issue("CD01").orElseThrow().worker())
                .as("the worker is saved")
                .isEqualTo(Worker.MANUAL);
        assertThat(git(OTHER, "rev-parse", head(OTHER) + "^").strip())
                .as("one commit on the repository whose head changed")
                .isEqualTo(other);
        assertThat(head(OWN))
                .as("the own repository's stale stories index is left as it was")
                .isEqualTo(own);
    }

    @Test
    void aWorkerAndAMoveOfOneSaveGoInOneCommitWhoseSubjectSaysBoth() throws Exception {
        // Split over two commits, a push failing between them would save half of what was asked.
        final GitStore store = store();
        final Board board = store.board();
        final String other = head(OTHER);

        final Board saved =
                store.save(
                        board.revision(),
                        new Writes(Map.of("CD01", "New"), Map.of(), Map.of("CD01", Worker.MANUAL)));

        assertThat(git(OTHER, "rev-parse", head(OTHER) + "^").strip())
                .as("one commit holds both")
                .isEqualTo(other);
        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the head carries the state and the worker")
                .contains("\"state\": \"New\"")
                .contains("\"worker\": \"Manual\"");
        assertThat(saved.issue("CD01").orElseThrow())
                .as("the board shows both")
                .extracting(
                        org.fuin.porelo.planner.store.Issue::state,
                        org.fuin.porelo.planner.store.Issue::worker)
                .containsExactly("New", Worker.MANUAL);
        assertThat(log(OTHER, head(OTHER), "%s"))
                .as("a move's and worker's subject starting no build")
                .singleElement()
                .satisfies(subject -> assertThat(subject).as("marked").endsWith(" [skip ci]"));
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
    }

    @Test
    void aWorkerOnASubIssueIsRefusedNamingItAndPushesNothing() throws Exception {
        // A sub-issue is worked as its parent is; its own worker would be saved but never read.
        final Path issues = repositories.work(OTHER).resolve("issues");
        Files.writeString(
                issues.resolve("CD01.1-Part.md"),
                issue("CD01.1", "Backlog")
                        .replace(
                                "\"Something.\"\n}",
                                "\"Something.\",\n  \"parent\": \"CD01\",\n  \"role\": \"builder\"\n}"));
        IssuesIndex.write(issues);
        repositories.commit(OTHER);

        refusedPushingNothing(
                new Writes(Map.of("CD01", "New"), Map.of(), Map.of("CD01.1", Worker.MANUAL)),
                "CD01.1");
    }

    @Test
    void aWorkerOnAnIssueTheSameSaveClosesIsRefusedNamingItAndPushesNothing() throws Exception {
        // A closed issue's file is deleted, so the worker would be written into a file that goes.
        refusedPushingNothing(
                new Writes(Map.of("AB01", "Finished"), Map.of(), Map.of("AB01", Worker.MANUAL)),
                "AB01");
    }

    @Test
    void aWorkerOnAnIssueNotOnTheBoardIsRefusedNamingItAndPushesNothing() throws Exception {
        // A worker for an issue nobody reads would be dropped while the rest of the save went out.
        refusedPushingNothing(
                new Writes(Map.of("CD01", "New"), Map.of(), Map.of("CD09", Worker.MANUAL)), "CD09");
    }

    @Test
    void aWorkerTheHeadEditCannotPlaceIsRefusedNamingTheIssueAndPushesNothing() throws Exception {
        // A head with the worker twice no longer reads, and the issue would drop off every board.
        final Path issues = repositories.work(OTHER).resolve("issues");
        Files.writeString(
                issues.resolve("CD01-Other.md"),
                issue("CD01", "Backlog")
                        .replace("\"Something.\"\n}", "\"Something.\", \"worker\": \"Agent\"\n}"));
        repositories.commit(OTHER);

        refusedPushingNothing(
                new Writes(Map.of(), Map.of(), Map.of("CD01", Worker.MANUAL)), "CD01");
    }

    @Test
    void anIdeaWorkedByAPersonIsReadBackManualAndOneWorkedByAnAgentNamesNoWorker()
            throws Exception {
        // A new issue started under the wrong worker would be worked by whom nobody chose, and a
        // head naming Agent would fail the build tools' schema until they publish the field.
        final GitStore store = store();
        final Board board = store.board();

        final NewIssue.Added manual =
                store.createIssue(
                        board.revision(),
                        new NewIssue(OTHER, "By hand", "A person works it.", null, Worker.MANUAL));
        final NewIssue.Added agent =
                store.createIssue(
                        manual.board().revision(),
                        new NewIssue(OWN, "By an agent", "An agent works it.", null, Worker.AGENT));

        assertThat(read(OTHER, "issues/CD02-By-hand.md"))
                .as("the person's worker written last in the head")
                .contains("\"covers\": \"By hand\",\n  \"worker\": \"Manual\"\n}");
        assertThat(read(OWN, "issues/AB03-By-an-agent.md"))
                .as("an agent's issue names no worker")
                .doesNotContain("worker");
        assertThat(freshBoard())
                .as("a fresh clone reads both back")
                .satisfies(
                        fresh -> {
                            assertThat(fresh.issue("CD02").orElseThrow().worker())
                                    .as("the person's")
                                    .isEqualTo(Worker.MANUAL);
                            assertThat(fresh.issue("AB03").orElseThrow().worker())
                                    .as("the agent's")
                                    .isEqualTo(Worker.AGENT);
                        });
        assertThat(agent.id()).as("the own issue's id").isEqualTo("AB03");
    }

    @Test
    void aPrioritySavedAloneCommitsTheStorysHeadAndTheStoriesIndexInOneCommitStartingNoBuild()
            throws Exception {
        // A priority pushed without its index row turns the stories index check red, and one
        // without the marker starts a build for a planning file.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final Board saved =
                store.save(
                        board.revision(),
                        new Writes(Map.of(), Map.of(), Map.of(), Map.of("ST2", "Lowest")));

        assertThat(saved.story("ST2").orElseThrow().priority())
                .as("the board after the save shows the priority")
                .isEqualTo("Lowest");
        assertThat(git(OWN, "rev-parse", head(OWN) + "^").strip())
                .as("one commit on the one read")
                .isEqualTo(own);
        assertThat(names(OWN, head(OWN)))
                .as("the story's head and the stories index, nothing else")
                .containsExactly("stories/README.md", "stories/ST2-Alone.md");
        // The text above the data the stories index writes; the head below is the save's.
        assertThat(data(read(OWN, "stories/ST2-Alone.md")))
                .as("the head carries the new priority in its place")
                .isEqualTo(
                        data(
                                story("ST2", "  \"state\": \"New\",\n", "")
                                        .replace(
                                                "\"priority\": \"High\"",
                                                "\"priority\": \"Lowest\"")));
        assertThat(log(OWN, head(OWN), "%s"))
                .as("a priority's subject")
                .singleElement()
                .satisfies(
                        subject ->
                                assertThat(subject)
                                        .as("marked, within the subject's limit")
                                        .endsWith(" [skip ci]")
                                        .hasSizeLessThanOrEqualTo(72));
        assertThat(head(OTHER)).as("the other repository is left alone").isEqualTo(other);
        assertThat(checkCommits(OWN, own)).as("the own repository's commit check").isZero();
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
        assertThat(freshBoard().story("ST2").orElseThrow().priority())
                .as("a fresh clone reads the priority back")
                .isEqualTo("Lowest");

        final String after = head(OWN);
        store.save(
                saved.revision(),
                new Writes(Map.of(), Map.of(), Map.of(), Map.of("ST2", "Lowest")));

        assertThat(head(OWN)).as("an unchanged priority commits nothing").isEqualTo(after);
    }

    @Test
    void aStoryMovedAndGivenAPriorityInOneSaveHasBothInItsHeadInOneCommit() throws Exception {
        // Split over two edits or commits, one would overwrite the other or a failed push would
        // save half of what was asked.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final Board saved =
                store.save(
                        board.revision(),
                        new Writes(
                                Map.of(),
                                Map.of("ST2", "Review"),
                                Map.of(),
                                Map.of("ST2", "Highest")));

        assertThat(git(OWN, "rev-parse", head(OWN) + "^").strip())
                .as("one commit holds both")
                .isEqualTo(own);
        // The text above the data the stories index writes; the head below is the save's.
        assertThat(data(read(OWN, "stories/ST2-Alone.md")))
                .as("the head carries the state and the priority, the rest as it was")
                .isEqualTo(
                        data(
                                story("ST2", "  \"state\": \"Review\",\n", "")
                                        .replace(
                                                "\"priority\": \"High\"",
                                                "\"priority\": \"Highest\"")));
        // A story with no issue left shows its own state only before building, so the state
        // written is read in the head above; the board shows the priority.
        assertThat(saved.story("ST2").orElseThrow().state())
                .as("the board shows the first state, the written one being a working state")
                .isEqualTo("New");
        assertThat(saved.story("ST2").orElseThrow().priority())
                .as("the board shows the priority")
                .isEqualTo("Highest");
        assertThat(log(OWN, head(OWN), "%s"))
                .as("a move's and priority's subject")
                .singleElement()
                .satisfies(subject -> assertThat(subject).as("marked").endsWith(" [skip ci]"));
        assertThat(indexFaults()).as("what is pushed is what the index check accepts").isEmpty();
    }

    @Test
    void aPriorityForAStoryTheBoardLacksIsRefusedAndPushesNothing() throws Exception {
        // A priority for no story would be dropped while the rest of the save went out.
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException.NoSuchStory refused =
                catchThrowableOfType(
                        StoreException.NoSuchStory.class,
                        () ->
                                store.save(
                                        board.revision(),
                                        new Writes(
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of("ST9", "Low"))));

        assertThat(refused).as("refused as no such story").isNotNull();
        assertThat(refused.subject()).as("naming the story").isEqualTo("ST9");
        assertThat(head(OWN)).as("nothing pushed").isEqualTo(own);
    }

    /** An issue file with each part a stage's result writes, and the parts it must not touch. */
    private static final String RICH_BODY =
            "\n**Size:** S - a guess\n\n**What must be true.** Something.\n\n"
                    + "## Why\n\nA reason the result keeps.\n\n"
                    + "## Plan\n\n- Old plan.\n\n"
                    + "## Acceptance\n\n- Measured.\n\n"
                    + "## To be checked\n\n- Old check.\n";

    @Test
    void aResultRewritesTheIssuesHeadSizePlanAndChecksAndItsIndexRowAndLeavesTheRestAlone()
            throws Exception {
        // Prevents an issue's description, its other sections or a sibling issue from being lost
        // or garbled by a save nobody reviews.
        writeRich();
        final GitStore store = store();
        store.board();
        final String sibling = read(OWN, "issues/AB02-Kept.md");
        final List<String> siblingRows = rows(read(OWN, "issues/README.md"), "ab02");
        final String other = head(OTHER);

        final Board saved = store.saveResult(analysis("Backlog", "Review", List.of("Measure.")));

        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the head's state and size, the size line, the plan and the checks rewritten")
                .isEqualTo(
                        issue("AB01", "Review")
                                        .replace("\"size\": \"S\"", "\"size\": \"M\"")
                                        .replace("\n**What must be true.** Something.\n", "")
                                + RICH_BODY
                                        .replace("S - a guess", "M - one module")
                                        .replace("- Old plan.", "- Read it.\n- Change it.")
                                        .replace("- Old check.", "- Measure."));
        assertThat(read(OWN, "issues/AB02-Kept.md"))
                .as("the sibling issue byte for byte")
                .isEqualTo(sibling);
        assertThat(rows(read(OWN, "issues/README.md"), "ab02"))
                .as("the sibling's index row as it was")
                .isEqualTo(siblingRows);
        assertThat(rows(read(OWN, "issues/README.md"), "ab01"))
                .as("the issue's index row with its new size")
                .singleElement()
                .asString()
                .contains("| M |");
        assertThat(head(OTHER)).as("the other repository untouched").isEqualTo(other);
        assertThat(saved.issue("AB01").orElseThrow())
                .as("the board after the save")
                .satisfies(
                        issue -> {
                            assertThat(issue.state()).as("state").isEqualTo("Review");
                            assertThat(issue.size()).as("size").isEqualTo("M");
                        });
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
    }

    @Test
    void aReadinessCheckMovesEachIssueAndKeepsWhyOneIsNotReadyInItsFindingsOnly() throws Exception {
        // Harm: a readiness check pushes a size or rewrites a body it never gave, or loses why an
        // issue went back, in a save nobody reviews.
        writeRich();
        final GitStore store = store();
        store.board();
        final String why = "Not ready: it lacks a size. Thin.";

        final Board saved =
                store.saveResult(
                        new StageResult(
                                WorkRule.Result.READINESS,
                                List.of(),
                                List.of(
                                        new StageResult.Verdict("AB01", "Backlog", "New", why),
                                        new StageResult.Verdict(
                                                "AB02", "Backlog", "Review", null))));

        assertThat(read(OWN, "issues/AB02-Kept.md"))
                .as("the ready issue's head moved, no finding written")
                .isEqualTo(issue("AB02", "Review"));
        assertThat(saved.issue("AB02").orElseThrow().state())
                .as("the ready issue on the board after the save")
                .isEqualTo("Review");
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the head's state and one finding, the rest as it was")
                .isEqualTo(
                        issue("AB01", "New").replace("\n**What must be true.** Something.\n", "")
                                + RICH_BODY
                                + "\n## Findings\n\n- "
                                + why
                                + "\n");
        assertThat(saved.issue("AB01").orElseThrow().state())
                .as("the board after the save")
                .isEqualTo("New");
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
    }

    @Test
    void anEstimateWritesItsMinutesRightAfterTheSizeLine() throws Exception {
        // Prevents an estimate from being lost while the issue moves on as if it had one.
        writeRich();
        final GitStore store = store();
        store.board();

        store.saveResult(
                new StageResult(
                        WorkRule.Result.ESTIMATE,
                        List.of(
                                new StageResult.ForIssue(
                                        "AB01",
                                        "Backlog",
                                        "Review",
                                        null,
                                        "L",
                                        "several modules",
                                        90,
                                        List.of(),
                                        List.of()))));

        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the size and the estimate, the plan as it was")
                .contains("\n**Size:** L - several modules\n\n**Estimate:** 90 min\n\n**What")
                .contains("## Plan\n\n- Old plan.\n");
    }

    @Test
    void aResultTheWorkflowOrTheFileCannotTakeIsRefusedAndNothingIsPushed() throws Exception {
        // Prevents a result from closing an issue, naming a state nobody knows or rewriting the
        // line endings of a file, each pushed without review.
        Files.writeString(
                repositories.work(OWN).resolve("issues/AB02-Kept.md"),
                issue("AB02", "Backlog").replace("**What", "\r\n**What"));
        repositories.commit(OWN);
        final GitStore store = store();
        store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        for (final StageResult refused :
                List.of(
                        analysis("Backlog", "Finished", List.of()),
                        analysis("Backlog", "Nowhere", List.of()),
                        new StageResult(
                                WorkRule.Result.ANALYSIS,
                                List.of(
                                        forIssue("AB01", "Backlog", "Review", List.of()),
                                        forIssue("AB02", "Backlog", "Review", List.of()))))) {
            assertThatThrownBy(() -> store.saveResult(refused))
                    .as("the result %s", refused)
                    .isInstanceOf(StoreException.NotSavable.class);
        }
        assertThatThrownBy(
                        () ->
                                store.saveResult(
                                        new StageResult(
                                                WorkRule.Result.ANALYSIS,
                                                List.of(
                                                        forIssue(
                                                                "AB09", "Backlog", "Review",
                                                                List.of())))))
                .as("an issue the board does not have")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed to either repository")
                .containsExactly(own, other);
    }

    @Test
    void aResultIsWrittenOnTheTipAndKeepsAChangeToTheSameIssueMadeWhileTheStageRan()
            throws Exception {
        // Prevents a stage's long run from losing another's change, or its own result, when the
        // central repository moved meanwhile.
        writeRich();
        final GitStore store = store();
        store.board();
        final Path work = repositories.work(OWN);
        final Path file = work.resolve("issues/AB01-Own.md");
        Files.writeString(file, Files.readString(file).replace("- Measured.", "- Measured twice."));
        Files.writeString(
                work.resolve("issues/AB02-Kept.md"),
                Files.readString(work.resolve("issues/AB02-Kept.md")) + "\nAnother's note.\n");
        repositories.commit(OWN);
        final String theirs = head(OWN);

        final Board saved = store.saveResult(analysis("Backlog", "Review", List.of()));

        assertThat(git(OWN, "rev-parse", head(OWN) + "^").strip())
                .as("the result follows the other's change")
                .isEqualTo(theirs);
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the other's change and the result in one file")
                .contains("- Measured twice.")
                .contains("- Read it.\n- Change it.")
                .contains("\"state\": \"Review\"")
                .doesNotContain("## To be checked");
        assertThat(read(OWN, "issues/AB02-Kept.md"))
                .as("the other's change to another issue kept")
                .endsWith("\nAnother's note.\n");
        assertThat(saved.issue("AB01").orElseThrow().state())
                .as("the board after the save")
                .isEqualTo("Review");
    }

    @Test
    void aResultForAnIssueMovedOutOfTheStagesStateMeanwhileIsRefusedAndNothingIsPushed()
            throws Exception {
        // Prevents a stale result from overwriting an issue someone moved on while the stage ran.
        final GitStore store = store();
        store.board();
        final Path issues = repositories.work(OWN).resolve("issues");
        Files.writeString(issues.resolve("AB01-Own.md"), issue("AB01", "New"));
        IssuesIndex.write(issues);
        repositories.commit(OWN);
        final String theirs = head(OWN);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () -> store.saveResult(analysis("Backlog", "Review", List.of())));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).as("naming the issue").isEqualTo("AB01");
        assertThat(head(OWN)).as("nothing pushed over the move").isEqualTo(theirs);
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the issue as the other left it")
                .isEqualTo(issue("AB01", "New"));
    }

    @Test
    void anItemsVersionIsItsFilesBlobIdAndChangesWithItsOwnFileAlone() throws Exception {
        // Harm: a save refused over another item's change, or let through over a change to its own
        // target, because an item's version follows more or less than its own file.
        final GitStore store = store();
        final Board board = store.board();

        assertThat(version(board, "AB01"))
                .as("an issue's version is its file's blob id")
                .isEqualTo(blob(OWN, "issues/AB01-Own.md"));
        assertThat(version(board, "CD01"))
                .as("in another repository too")
                .isEqualTo(blob(OTHER, "issues/CD01-Other.md"));
        final Path kept = repositories.work(OWN).resolve("issues/AB02-Kept.md");
        Files.writeString(kept, Files.readString(kept) + "\nAnother's note.\n");
        repositories.commit(OWN);
        final Board after = store.refresh();

        assertThat(version(after, "AB01"))
                .as("unchanged beside another issue's change")
                .isEqualTo(version(board, "AB01"));
        assertThat(version(after, "AB02"))
                .as("changed with its own file")
                .isNotEqualTo(version(board, "AB02"))
                .isEqualTo(blob(OWN, "issues/AB02-Kept.md"));
    }

    @Test
    void aSaveWithTheVersionsSeenWhileAnotherIssueWasMovedIsBuiltOnTheNewTipKeepingBoth()
            throws Exception {
        // Harm: a save dropped at its push, or its issues index written from the old base and the
        // other's row lost, because another issue of the same repository moved meanwhile.
        final GitStore store = store();
        final Board board = store.board();
        final Path issues = repositories.work(OWN).resolve("issues");
        Files.writeString(issues.resolve("AB02-Kept.md"), issue("AB02", "New"));
        IssuesIndex.write(issues);
        repositories.commit(OWN);
        final String theirs = head(OWN);
        // A check fetches the other's move after the person read the board.
        store.refresh();

        final Board saved =
                store.save(
                        Basis.none().with("AB01", board.issue("AB01").orElseThrow().version()),
                        writes(Map.of("AB01", "Review"), Map.of()));

        assertThat(git(OWN, "rev-parse", head(OWN) + "^").strip())
                .as("the save's commit stands on the other's, pushed")
                .isEqualTo(theirs);
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the move pushed")
                .contains("\"state\": \"Review\"");
        assertThat(read(OWN, "issues/AB02-Kept.md"))
                .as("the other's move kept")
                .isEqualTo(issue("AB02", "New"));
        assertThat(rows(read(OWN, "issues/README.md"), "ab02"))
                .as("the index, written from the new base, keeps the other's row once")
                .hasSize(1);
        assertThat(heading(read(OWN, "issues/README.md"), "ab02"))
                .as("under the other's new state")
                .isEqualTo("## New");
        assertThat(saved.issue("AB02").orElseThrow().state())
                .as("the answer reads the other's move")
                .isEqualTo("New");
        assertThat(saved.issue("AB01").orElseThrow().state())
                .as("and the save's")
                .isEqualTo("Review");
        assertThat(store.board().faults()).as("no save dropped or failed").isEmpty();
        assertThat(indexFaults())
                .as("what is pushed is what the repositories' index check accepts")
                .isEmpty();
    }

    @Test
    void aSaveOverAnotherChangeToATargetsFileIsRefusedNamingItAndPushesNothing() throws Exception {
        // Harm: another's edit of an issue written over by a save the person made on what they
        // saw before it.
        final GitStore store = store();
        final Board board = store.board();
        final Path file = repositories.work(OWN).resolve("issues/AB01-Own.md");
        Files.writeString(file, Files.readString(file) + "\nAnother's note.\n");
        repositories.commit(OWN);
        final String own = head(OWN);
        final String other = head(OTHER);
        // A check fetches the other's edit after the person read the board.
        store.refresh();

        final StoreException.Changed refused =
                catchThrowableOfType(
                        StoreException.Changed.class,
                        () ->
                                store.save(
                                        Basis.none()
                                                .with(
                                                        "AB01",
                                                        board.issue("AB01").orElseThrow().version())
                                                .with(
                                                        "CD01",
                                                        board.issue("CD01")
                                                                .orElseThrow()
                                                                .version()),
                                        writes(
                                                Map.of("AB01", "Review", "CD01", "Review"),
                                                Map.of())));

        assertThat(refused).as("refused as changed").isNotNull();
        assertThat(refused.ids()).as("naming the changed target alone").containsExactly("AB01");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed to either repository")
                .containsExactly(own, other);
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the other's edit stands")
                .endsWith("\nAnother's note.\n")
                .contains("\"state\": \"Backlog\"");
    }

    @Test
    void aSaveWhoseRepositoryMovedBeforeItsCommitsStoodIsBuiltAgainOnTheNewTip() throws Exception {
        // Harm: a save refused, or its commit kept on a parent the repository left, because the
        // repository moved between the save's read and its commits standing.
        final java.util.concurrent.atomic.AtomicInteger commits =
                new java.util.concurrent.atomic.AtomicInteger();
        final GitStore store =
                store(
                        real ->
                                onCommit(
                                        real,
                                        repository -> {
                                            if (repository.equals(OTHER)
                                                    && commits.incrementAndGet() == 1) {
                                                movedOther("Someone else's note.\n");
                                            }
                                        }));
        final Board board = store.board();

        store.save(
                Basis.none().with("CD01", board.issue("CD01").orElseThrow().version()),
                writes(Map.of("CD01", "New"), Map.of()));
        final String theirs = git(OTHER, "rev-parse", "refs/heads/main^").strip();

        assertThat(commits.get()).as("built a second time on the new tip").isEqualTo(2);
        assertThat(read(OTHER, "doc/notes.md"))
                .as("the other's change kept beneath the save")
                .isEqualTo("Someone else's note.\n");
        assertThat(log(OTHER, theirs, "%s"))
                .as("the save's commit stands right on the other's")
                .containsExactly(OTHER);
        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the move pushed")
                .contains("\"state\": \"New\"");
    }

    @Test
    void aSaveWhoseRepositoryKeepsMovingUnderItIsRefusedAsBusyAfterItsAttemptsAndPushesNothing()
            throws Exception {
        // Harm: a save tried without end while a repository keeps moving, or one of its attempts
        // kept on a parent the repository left.
        final java.util.concurrent.atomic.AtomicInteger commits =
                new java.util.concurrent.atomic.AtomicInteger();
        final GitStore store =
                store(
                        real ->
                                onCommit(
                                        real,
                                        repository -> {
                                            if (repository.equals(OTHER)) {
                                                movedOther(
                                                        "Note "
                                                                + commits.incrementAndGet()
                                                                + ".\n");
                                            }
                                        }));
        final Board board = store.board();
        final String own = head(OWN);

        final StoreException.Busy refused =
                catchThrowableOfType(
                        StoreException.Busy.class,
                        () ->
                                store.save(
                                        Basis.none()
                                                .with(
                                                        "CD01",
                                                        board.issue("CD01")
                                                                .orElseThrow()
                                                                .version()),
                                        writes(Map.of("CD01", "New"), Map.of())));
        final String theirs = head(OTHER);

        assertThat(refused).as("refused loud").isNotNull();
        assertThat(commits.get())
                .as("built once per attempt, never more")
                .isEqualTo(GitStore.TIP_ATTEMPTS);
        assertThat(List.of(head(OWN), read(OTHER, "issues/CD01-Other.md")))
                .as("nothing of the save pushed")
                .containsExactly(own, issue("CD01", "Backlog"));
        assertThat(log(OTHER, theirs, "%s"))
                .as("the repository's tip is the other's last change")
                .containsExactly(OTHER);
    }

    @Test
    void aStorysVersionStaysWhenOnlyAnIssueOfItMovesAndChangesWithItsOwnText() throws Exception {
        // Harm: a story edit refused as changed after only one of its issues moved, since the
        // stories index rewrote the part of its file that its issues give.
        final GitStore store = store();
        final Board board = store.board();
        final String file = blob(OWN, "stories/ST1-Served.md");

        final Board moved = store.save(board.revision(), writes(Map.of("CD01", "New"), Map.of()));

        assertThat(blob(OWN, "stories/ST1-Served.md"))
                .as("the stories index rewrote the story's file")
                .isNotEqualTo(file);
        assertThat(moved.story("ST1").orElseThrow().version())
                .as("the story's version stays after its issue moved")
                .isEqualTo(board.story("ST1").orElseThrow().version());

        final Path story = repositories.work(OWN).resolve("stories/ST1-Served.md");
        Files.writeString(
                story,
                Files.readString(story)
                        .replace("What a person wrote.\n", "What a person wrote, and more.\n"));
        repositories.commit(OWN);

        assertThat(store.refresh().story("ST1").orElseThrow().version())
                .as("the story's own text edited changes its version")
                .isNotEqualTo(moved.story("ST1").orElseThrow().version());
    }

    @Test
    void aStorysVersionStaysWhenAnIssueOfItInItsOwnRepositoryMoves() throws Exception {
        // Harm: a story edit refused as changed after an issue of its own repository moved, since
        // the same commit rewrote the part of the story's file that its issues give.
        final GitStore store = store();
        final Board board = store.board();
        final String file = blob(OWN, "stories/ST1-Served.md");

        final Board moved =
                store.save(
                        Basis.none().with("AB01", board.issue("AB01").orElseThrow().version()),
                        writes(Map.of("AB01", "New"), Map.of()));

        assertThat(blob(OWN, "stories/ST1-Served.md"))
                .as("the stories index rewrote the story's file")
                .isNotEqualTo(file);
        assertThat(moved.story("ST1").orElseThrow().version())
                .as("the story's version stays after its own repository's issue moved")
                .isEqualTo(board.story("ST1").orElseThrow().version());
    }

    @Test
    void aSaveOverAnotherChangeToAStorysOwnTextIsRefusedNamingItAndPushesNothing()
            throws Exception {
        // Harm: another's edit of a story written over by a save of its stated state the person
        // made on what they saw before it.
        final GitStore store = store();
        final Board board = store.board();
        final Path story = repositories.work(OWN).resolve("stories/ST2-Alone.md");
        Files.writeString(
                story,
                Files.readString(story)
                        .replace("What a person wrote.\n", "What a person wrote, and more.\n"));
        repositories.commit(OWN);
        final String own = head(OWN);
        final String other = head(OTHER);
        // A check fetches the other's edit after the person read the board.
        store.refresh();

        final StoreException.Changed refused =
                catchThrowableOfType(
                        StoreException.Changed.class,
                        () ->
                                store.save(
                                        Basis.none()
                                                .with(
                                                        "ST2",
                                                        board.story("ST2").orElseThrow().version()),
                                        writes(Map.of(), Map.of("ST2", "Backlog"))));

        assertThat(refused).as("refused as changed").isNotNull();
        assertThat(refused.ids()).as("naming the story").containsExactly("ST2");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed to either repository")
                .containsExactly(own, other);
        assertThat(read(OWN, "stories/ST2-Alone.md"))
                .as("the other's edit stands")
                .contains("What a person wrote, and more.\n");
    }

    @Test
    void aSaveOfAWorkerOverAnotherChangeToItsIssueIsRefusedNamingItAndPushesNothing()
            throws Exception {
        // Harm: another's edit of an issue written over by a save of its worker the person made on
        // what they saw before it.
        final GitStore store = store();
        final Board board = store.board();
        final Path file = repositories.work(OWN).resolve("issues/AB01-Own.md");
        Files.writeString(file, Files.readString(file) + "\nAnother's note.\n");
        repositories.commit(OWN);
        final String own = head(OWN);
        final String other = head(OTHER);
        // A check fetches the other's edit after the person read the board.
        store.refresh();

        final StoreException.Changed refused =
                catchThrowableOfType(
                        StoreException.Changed.class,
                        () ->
                                store.save(
                                        Basis.none()
                                                .with(
                                                        "AB01",
                                                        board.issue("AB01")
                                                                .orElseThrow()
                                                                .version()),
                                        new Writes(
                                                Map.of(),
                                                Map.of(),
                                                Map.of("AB01", Worker.MANUAL))));

        assertThat(refused).as("refused as changed").isNotNull();
        assertThat(refused.ids()).as("naming the issue").containsExactly("AB01");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed to either repository")
                .containsExactly(own, other);
        assertThat(read(OWN, "issues/AB01-Own.md"))
                .as("the other's edit stands, its worker unwritten")
                .endsWith("\nAnother's note.\n")
                .doesNotContain("\"worker\"");
    }

    @ParameterizedTest
    @CsvSource({"basis", "revision"})
    void aSaveWhileTheRemotesCannotBeReachedStandsLocallyAndIsToldUnpushed(final String path)
            throws Exception {
        // Harm: a save refused while offline on the basis path that the revision path keeps in
        // the clone and pushes once the remote answers again.
        final java.util.concurrent.atomic.AtomicBoolean offline =
                new java.util.concurrent.atomic.AtomicBoolean();
        final GitStore store = store(real -> unreachableWhile(real, offline));
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);
        offline.set(true);
        final Writes writes = writes(Map.of("CD01", "New"), Map.of());

        final Board saved =
                path.equals("basis")
                        ? store.save(
                                Basis.none()
                                        .with("CD01", board.issue("CD01").orElseThrow().version()),
                                writes)
                        : store.save(board.revision(), writes);

        assertThat(saved.issue("CD01").orElseThrow().state())
                .as("the answer shows the move")
                .isEqualTo("New");
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing reached a remote")
                .containsExactly(own, other);
        assertThat(store.board().faults())
                .as("the board tells the push that failed")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .as("names the repository")
                                        .startsWith(OTHER + ": "));

        offline.set(false);
        store.refresh();

        assertThat(read(OTHER, "issues/CD01-Other.md"))
                .as("the next check pushes the save")
                .contains("\"state\": \"New\"");
    }

    @Test
    void aCheckWhileTheRemotesCannotBeReachedAsksNoDefaultBranchForTheOwnsUnpushedSave()
            throws Exception {
        // Harm: a store opened on a named branch fails every check while offline once its own
        // repository holds a save not pushed, which it reads at that save as any store does.
        ownBranch = "main";
        final java.util.concurrent.atomic.AtomicBoolean offline =
                new java.util.concurrent.atomic.AtomicBoolean();
        final GitStore store = store(real -> unreachableWhile(real, offline));
        final Board board = store.board();
        offline.set(true);
        store.save(board.revision(), writes(Map.of("AB01", "Review", "CD01", "Review"), Map.of()));

        final Board checked = store.refresh();

        assertThat(List.of(checked.issue("AB01"), checked.issue("CD01")))
                .as("both saves read at their tips, no remote asked")
                .allSatisfy(
                        issue ->
                                assertThat(issue.orElseThrow().state())
                                        .as("the saved state")
                                        .isEqualTo("Review"));
    }

    /** A remote whose head, fetch and push fail as unreachable while the flag is set. */
    private static Remote unreachableWhile(
            final Remote real, final java.util.concurrent.atomic.AtomicBoolean offline) {
        return (Remote)
                java.lang.reflect.Proxy.newProxyInstance(
                        Remote.class.getClassLoader(),
                        new Class<?>[] {Remote.class},
                        (proxy, called, arguments) -> {
                            if (offline.get()
                                    && List.of("head", "fetch", "push")
                                            .contains(called.getName())) {
                                throw new GitFailure(
                                        GitFailure.Kind.UNREACHABLE, "the remote gave no answer");
                            }
                            try {
                                return called.invoke(real, arguments);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    /** A step run before each of the remote's commits, given the repository committed to. */
    @FunctionalInterface
    private interface BeforeCommit {
        void run(String repository) throws Exception;
    }

    private static Remote onCommit(final Remote real, final BeforeCommit before) {
        return (Remote)
                java.lang.reflect.Proxy.newProxyInstance(
                        Remote.class.getClassLoader(),
                        new Class<?>[] {Remote.class},
                        (proxy, called, arguments) -> {
                            if (called.getName().equals("commit")) {
                                before.run((String) arguments[0]);
                            }
                            try {
                                return called.invoke(real, arguments);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    /**
     * Pushes another's change of a file no planning reads to the other repository, and fetches it.
     */
    private void movedOther(final String note) throws Exception {
        repositories.repository(OTHER, Map.of("doc/notes.md", note));
        remote.fetch(OTHER, new CloneUrl(server.url(OTHER + ".git")), "main");
    }

    private static String version(final Board board, final String id) {
        return board.issue(id).orElseThrow().version().value();
    }

    /** A file's blob id at the served repository's branch. */
    private String blob(final String repository, final String path) throws Exception {
        return git(repository, "rev-parse", "refs/heads/main:" + path).strip();
    }

    /** Gives AB01 a file with every part a result writes, its index unchanged. */
    private void writeRich() throws Exception {
        Files.writeString(
                repositories.work(OWN).resolve("issues/AB01-Own.md"),
                issue("AB01", "Backlog").replace("\n**What must be true.** Something.\n", "")
                        + RICH_BODY);
        repositories.commit(OWN);
    }

    /** The index's lines that carry an issue's anchor. */
    /** The state heading the row with the given anchor stands under, or null without one. */
    private static @org.jspecify.annotations.Nullable String heading(
            final String index, final String anchor) {
        String heading = null;
        for (final String line : index.lines().toList()) {
            if (line.startsWith("## ")) heading = line.strip();
            if (line.contains("<a id=\"" + anchor + "\">")) return heading;
        }
        return null;
    }

    private static List<String> rows(final String index, final String anchor) {
        return index.lines().filter(line -> line.contains("<a id=\"" + anchor + "\">")).toList();
    }

    private static StageResult analysis(
            final String from, final String to, final List<String> toBeChecked) {
        return new StageResult(
                WorkRule.Result.ANALYSIS, List.of(forIssue("AB01", from, to, toBeChecked)));
    }

    private static StageResult.ForIssue forIssue(
            final String id, final String from, final String to, final List<String> toBeChecked) {
        return new StageResult.ForIssue(
                id,
                from,
                to,
                "- Read it.\n- Change it.\n",
                "M",
                "one module",
                null,
                toBeChecked,
                List.of());
    }

    /** Saves the writes, expects a refusal naming the issue, and checks nothing was pushed. */
    private void refusedPushingNothing(final Writes writes, final String issue) throws Exception {
        final GitStore store = store();
        final Board board = store.board();
        final String own = head(OWN);
        final String other = head(OTHER);

        final StoreException.NotSavable refused =
                catchThrowableOfType(
                        StoreException.NotSavable.class,
                        () -> store.save(board.revision(), writes));

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.subject()).as("naming the issue").isEqualTo(issue);
        assertThat(List.of(head(OWN), head(OTHER)))
                .as("nothing pushed to either repository")
                .containsExactly(own, other);
    }

    /** A step run before one of the remote's calls, to make the race or failure it needs. */
    @FunctionalInterface
    private interface Before {
        void run() throws Exception;
    }

    private static Remote remote(final Remote real, final String method, final Before before) {
        return (Remote)
                java.lang.reflect.Proxy.newProxyInstance(
                        Remote.class.getClassLoader(),
                        new Class<?>[] {Remote.class},
                        (proxy, called, arguments) -> {
                            if (called.getName().equals(method)) {
                                before.run();
                            }
                            try {
                                return called.invoke(real, arguments);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    /** The faults the repositories' own index checks find in what the remotes hold. */
    private List<String> indexFaults() throws Exception {
        final Path checks = Files.createDirectories(dir.resolve("index-check"));
        for (final String repository : List.of(OWN, OTHER)) {
            git(
                    null,
                    "clone",
                    "--quiet",
                    repositories.served().resolve(repository + ".git").toString(),
                    checks.resolve(repository).toString());
        }
        final List<String> faults = new ArrayList<>();
        faults.addAll(IssuesIndex.check(checks.resolve(OWN).resolve("issues")).faults());
        faults.addAll(IssuesIndex.check(checks.resolve(OTHER).resolve("issues")).faults());
        faults.addAll(
                StoriesIndex.check(
                                checks.resolve(OWN).resolve("stories"),
                                IssueSource.local(checks.resolve(OWN)))
                        .faults());
        return faults;
    }

    private GitStore store() throws Exception {
        return store(real -> real);
    }

    private GitStore store(final java.util.function.UnaryOperator<Remote> wrap) throws Exception {
        server = GitHttpsServer.start(repositories.served(), dir, null);
        final Path config = dir.resolve("gitconfig");
        Files.writeString(
                config,
                "[http]\n\tsslCAInfo = "
                        + server.ca()
                        + "\n[user]\n\tname = A Person\n\temail = person@example.org\n");
        person.put("GIT_CONFIG_GLOBAL", config.toString());
        final Path cache = CacheDirectory.of(person, "project");
        final GitRunner runner = new GitRunner(Duration.ofSeconds(20), 1 << 20);
        remote = new GitRemote(cache, person, Duration.ofSeconds(5), runner, 1 << 16);
        final List<Repository> served =
                List.of(
                        new Repository(OWN, new CloneUrl(server.url(OWN + ".git")), ownBranch),
                        new Repository(OTHER, new CloneUrl(server.url(OTHER + ".git")), "main"));
        final Remote wrapped = wrap.apply(remote);
        return new GitStore(
                served,
                wrapped,
                new StoreReader(remote, 1000),
                new FileProjectLock(cache),
                Clock.systemUTC(),
                Duration.ofSeconds(10),
                4,
                Runnable::run,
                new LocalSaves(
                        served,
                        wrapped,
                        new GitLocalRefs(cache, person, Duration.ofSeconds(5), runner),
                        Runnable::run));
    }

    /** The board as a store with a cache of its own reads it from the served repositories. */
    private Board freshBoard() throws Exception {
        final Map<String, String> other = new HashMap<>(person);
        other.put("XDG_CACHE_HOME", Files.createDirectories(dir.resolve("fresh-cache")).toString());
        final Path cache = CacheDirectory.of(other, "project");
        final GitRemote fresh =
                new GitRemote(
                        cache,
                        other,
                        Duration.ofSeconds(5),
                        new GitRunner(Duration.ofSeconds(20), 1 << 20),
                        1 << 16);
        return new GitStore(
                        List.of(
                                new Repository(OWN, new CloneUrl(server.url(OWN + ".git")), null),
                                new Repository(
                                        OTHER, new CloneUrl(server.url(OTHER + ".git")), "main")),
                        fresh,
                        new StoreReader(fresh, 1000),
                        new FileProjectLock(cache),
                        Clock.systemUTC(),
                        Duration.ofSeconds(10),
                        4,
                        Runnable::run)
                .board();
    }

    /** The fixture's indexes as the library writes them, so a save changes only what it moves. */
    private void serveWithIndexes(final Map<String, String> own, final Map<String, String> other)
            throws Exception {
        final Path layout = dir.resolve("layout");
        write(layout.resolve(OWN), own);
        write(layout.resolve(OTHER), other);
        IssuesIndex.write(layout.resolve(OWN).resolve("issues"));
        IssuesIndex.write(layout.resolve(OTHER).resolve("issues"));
        StoriesIndex.write(
                layout.resolve(OWN).resolve("stories"), IssueSource.local(layout.resolve(OWN)));
        repositories.repository(OWN, files(layout.resolve(OWN)));
        repositories.repository(OTHER, files(layout.resolve(OTHER)));
    }

    private static void write(final Path root, final Map<String, String> files) throws IOException {
        for (final Map.Entry<String, String> file : files.entrySet()) {
            final Path path = root.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
    }

    private static Map<String, String> files(final Path root) throws IOException {
        final Map<String, String> files = new LinkedHashMap<>();
        try (Stream<Path> all = Files.walk(root)) {
            for (final Path path : all.filter(Files::isRegularFile).toList()) {
                files.put(root.relativize(path).toString(), Files.readString(path));
            }
        }
        return files;
    }

    private int checkCommits(final String repository, final String from) throws Exception {
        final Path clone = dir.resolve("check-" + repository);
        git(
                null,
                "clone",
                "--quiet",
                repositories.served().resolve(repository + ".git").toString(),
                clone.toString());
        final ProcessBuilder builder =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                "org.fuin.porelo.release.Main",
                                "check-commits",
                                from + "..HEAD")
                        .directory(clone.toFile())
                        .redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        final Process process = builder.start();
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        final int code = process.waitFor();
        assertThat(out).as("what check-commits said, read when it fails").isNotNull();
        if (code != 0) {
            System.out.println(out);
        }
        return code;
    }

    private String head(final String repository) throws Exception {
        return git(repository, "rev-parse", "refs/heads/main").strip();
    }

    private String read(final String repository, final String path) throws Exception {
        return git(repository, "show", "refs/heads/main:" + path);
    }

    private List<String> names(final String repository, final String commit) throws Exception {
        return git(repository, "show", "--format=", "--name-only", commit)
                .lines()
                .filter(line -> !line.isEmpty())
                .toList();
    }

    private List<String> log(final String repository, final String commit, final String format)
            throws Exception {
        return git(repository, "show", "--no-patch", "--format=" + format, commit).lines().toList();
    }

    private String git(final String repository, final String... arguments) throws Exception {
        final List<String> line = new ArrayList<>(List.of("git"));
        if (repository != null) {
            line.add("--git-dir=" + repositories.served().resolve(repository + ".git"));
        }
        line.addAll(List.of(arguments));
        final ProcessBuilder builder = new ProcessBuilder(line).redirectErrorStream(true);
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

    private static Writes writes(
            final Map<String, String> issues, final Map<String, String> stories) {
        return new Writes(issues, stories);
    }

    private static String story(final String id, final String state, final String issues) {
        return "# "
                + id
                + " — A story\n\nWhat a person wrote.\n\n## Data\n\n```json\n{\n  \"$schema\": \"story-2.json\",\n  \"id\": \""
                + id
                + "\",\n  \"title\": \"A story\",\n"
                + state
                + "  \"gain\": \"Something.\",\n  \"test\": \"A test.\",\n  \"priority\": \"High\",\n"
                + "  \"issues\": ["
                + issues
                + "],\n  \"tested\": null\n}\n```\n";
    }

    /** A story's text from its last data heading on: its head, below what the index writes. */
    private static String data(final String story) {
        return story.substring(story.lastIndexOf("## Data"));
    }

    private static String issue(final String id, final String state) {
        return "# "
                + id
                + " — An issue\n\n```json\n{\n  \"$schema\": \"issue-1.json\",\n  \"id\": \""
                + id
                + "\",\n  \"title\": \"An issue\",\n  \"state\": \""
                + state
                + "\",\n  \"size\": \"S\",\n  \"priority\": \"Medium\",\n  \"rank\": 1,\n  \"blockedBy\": [],\n"
                + "  \"covers\": \"Something.\"\n}\n```\n\n**What must be true.** Something.\n";
    }
}
