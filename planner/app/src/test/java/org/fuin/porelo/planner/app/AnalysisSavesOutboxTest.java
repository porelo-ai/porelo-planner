package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.analysis.IssueWrites.Fate;
import org.fuin.porelo.planner.analysis.IssueWrites.Outcome;
import org.fuin.porelo.planner.analysis.IssueWrites.Write;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What is found out about an analysis's save over the outbox itself, after a lost answer, a stop of
 * the planner and what the person does with the held save.
 */
class AnalysisSavesOutboxTest {

    private static final String SAVE = "s1";

    private static final Result.Proposal SPLIT =
            new Result.Proposal(
                    "n1",
                    Result.ProposalKind.NEW_ISSUE,
                    null,
                    "ST1",
                    "alpha",
                    "Split",
                    "Needed.",
                    "S",
                    30,
                    null);

    @TempDir Path directory;

    /** Every queue opened, drained after the test, so none writes into the folder being deleted. */
    private final List<ProjectQueue> queues = new ArrayList<>();

    /** The issues the tracker holds, by id. */
    private final Map<String, Issue> tracker = new LinkedHashMap<>();

    /** What the next write is answered with, or null when its answer comes. */
    private @Nullable RuntimeException answer;

    /** Whether a write whose answer is lost stands all the same. */
    private boolean stands = true;

    private int creates;

    private Instant now = Instant.parse("2026-05-06T07:00:00Z");

    private final Clock clock =
            new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            };

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return AnalysisSavesOutboxTest.this.board();
                }

                @Override
                public Board refresh() {
                    return AnalysisSavesOutboxTest.this.board();
                }

                @Override
                public boolean textChanges(final String issue, final TextEdit edit) {
                    return true;
                }

                @Override
                public NewIssue.Added createIssue(
                        final Basis basis, final NewIssue issue, final Recheck recheck) {
                    creates++;
                    final String id = "AA" + (tracker.size() + 1);
                    if (stands) {
                        tracker.put(id, tracked(id, issue.title(), 30.0));
                    }
                    answered();
                    return new NewIssue.Added(id, board());
                }

                @Override
                public Board setText(
                        final Basis basis,
                        final String id,
                        final TextEdit edit,
                        final Recheck recheck) {
                    answered();
                    return board();
                }

                @Override
                public Board setFields(
                        final Basis basis,
                        final String issue,
                        final Fields fields,
                        final Recheck recheck) {
                    answered();
                    return board();
                }
            };

    @BeforeEach
    void started() {
        tracker.put("AA1", tracked("AA1", "Issue AA1", null));
        open();
    }

    @AfterEach
    void drained() {
        queues.forEach(each -> each.drain(Duration.ofSeconds(5)));
    }

    private void answered() {
        final RuntimeException lost = answer;
        if (lost != null) {
            throw lost;
        }
    }

    private Board board() {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Backlog", "Done"), List.of(), List.of()),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Backlog",
                                "High",
                                null,
                                List.copyOf(tracker.keySet()),
                                "",
                                null)),
                List.copyOf(tracker.values()),
                ProjectRepository.named(List.of("project", "alpha")));
    }

    private static Issue tracked(
            final String id, final String title, final @Nullable Double estimate) {
        return new Issue(
                id,
                "alpha",
                title,
                "Backlog",
                null,
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null);
    }

    private ProjectQueue queue() {
        return queues.getLast();
    }

    private void open() {
        final ProjectQueue queue =
                new RunnerQueues(clock)
                        .queue(
                                new ProjectQueues.Place(
                                        Map.of("XDG_STATE_HOME", directory.toString()),
                                        directory,
                                        "planning",
                                        "alpha",
                                        "main",
                                        PrivateFiles.ofSystem()),
                                store,
                                () -> {});
        queues.add(queue);
        queue.open(ids -> board());
    }

    /** Stops the planner and starts it on what it left on the disk. */
    private void restarted() {
        queue().drain(Duration.ofSeconds(5));
        open();
    }

    private AnalysisSaves saves() {
        final ProjectQueue queue = queue();
        return new AnalysisSaves(
                new BoardProjects.Given() {
                    @Override
                    public String repository() {
                        return "file:///alpha";
                    }

                    @Override
                    public @Nullable String branch() {
                        return null;
                    }

                    @Override
                    public PlanningStore store() {
                        return store;
                    }

                    @Override
                    public ItemSaves saves() {
                        return new ItemSaves(store, queue);
                    }

                    @Override
                    public ProjectFileLacks projectFile() {
                        throw new UnsupportedOperationException();
                    }
                },
                queue,
                refused -> refused.getClass().getSimpleName());
    }

    private static List<Write> split() {
        return List.of(new Write.NewIssue("s1/0", "alpha/n1", SPLIT));
    }

    private static List<Write> plan() {
        return List.of(
                new Write.Text(
                        "s1/1",
                        "AA1",
                        new Result.IssueAnalysis(
                                "i1", "AA1", "Do it.", "M", 90, List.of("x"), null),
                        List.of(),
                        List.of()),
                new Write.Sizes("s1/2", "AA1", "M", 90));
    }

    /** What the next acceptance is told of the new issue, long after the try. */
    private Outcome split(final String save) {
        return saves().settled(save, Map.of("s1/0", Optional.of(SPLIT)), Set.of("AA1")).getFirst();
    }

    /** What the next acceptance is told of the issue's text and of its size. */
    private List<Fate> planned() {
        final Map<String, Optional<Result.Proposal>> asked = new LinkedHashMap<>();
        asked.put("s1/1", Optional.empty());
        asked.put("s1/2", Optional.empty());
        return saves().settled(SAVE, asked, Set.of()).stream().map(Outcome::fate).toList();
    }

    private void lost(final boolean written, final List<Write> writes) {
        stands = written;
        answer = new StoreException.Unreachable("alpha", "timed out");
        saves().save(SAVE, writes, null);
        answer = null;
        stands = true;
        now = now.plus(Duration.ofHours(1));
    }

    // Harm: the issue stands under a title somebody changed, and the next acceptance makes it a
    // second time.
    @Test
    void aNewIssueWhoseAnswerWasLostStaysOpenAlsoAfterARestartUntilSomebodyCanTell() {
        lost(true, split());
        tracker.put("AA2", tracked("AA2", "Split in two", 30.0));

        assertThat(split(SAVE).fate()).as("long after the try").isEqualTo(Fate.UNKNOWN);
        restarted();

        assertThat(split(SAVE).fate()).as("after a restart").isEqualTo(Fate.UNKNOWN);
        assertThat(queue().held().groups())
                .as("it stands among the project's held saves")
                .extracting(CommandOutbox.Group::id)
                .containsExactly(SAVE);
        assertThat(creates).as("sent once").isEqualTo(1);
    }

    // Harm: the person sends the held save again, somebody changes the issue it made, and no
    // acceptance ever ends, or one makes the issue again.
    @Test
    void aHeldNewIssueThePersonSendsAgainIsToldWithItsNumberAlsoAfterARestart() {
        lost(false, split());
        queue().held().resend(SAVE);
        tracker.put("AA2", tracked("AA2", "Renamed", 60.0));
        restarted();

        final Outcome told = split(SAVE);

        assertThat(told.fate()).isEqualTo(Fate.SAVED);
        assertThat(told.filed()).as("the issue the save made").isEqualTo("AA2");
    }

    // Harm: the person drops the held save, and the acceptance never ends or makes an issue that
    // stands a second time.
    @Test
    void afterAHeldNewIssueWasDroppedTheBoardTellsWhetherItIsMadeAgain() {
        lost(true, split());
        queue().held().drop(SAVE);
        restarted();
        assertThat(split(SAVE).filed()).as("it stands").isEqualTo("AA2");

        tracker.put("AA3", tracked("AA3", "Split", 30.0));
        final Outcome two = split(SAVE);
        assertThat(two.fate()).as("either could be it").isEqualTo(Fate.UNKNOWN);
        assertThat(two.words()).as("both are named").contains("AA2", "AA3");

        tracker.keySet().removeAll(Set.of("AA2", "AA3"));
        assertThat(split(SAVE).fate()).as("nothing of it is there").isEqualTo(Fate.REFUSED);
    }

    // Harm: an issue somebody made is taken for the one of a save that never went out, which is
    // then never made.
    @Test
    void aNewIssueOfASaveThatNeverReachedTheOutboxIsToldAsUnwritten() {
        tracker.put("AA2", tracked("AA2", "Split", 30.0));

        assertThat(split(SAVE).fate()).isEqualTo(Fate.REFUSED);
    }

    // Harm: the text stands, a person edits it, and the next acceptance writes over the edit; or
    // the size, held back behind the text, is sent a second time beside the held one.
    @Test
    void aPlanWhoseAnswerWasLostStaysOpenWithAllThatIsHeldBesideItUntilItIsDropped() {
        lost(true, plan());

        assertThat(planned())
                .as("the text may stand, the size waits behind it")
                .containsExactly(Fate.UNKNOWN, Fate.HELD);
        restarted();
        assertThat(planned()).as("after a restart").containsExactly(Fate.UNKNOWN, Fate.HELD);

        queue().held().resend(SAVE);
        assertThat(planned()).as("sent again").containsExactly(Fate.SAVED, Fate.SAVED);
    }

    // Harm: a dropped save keeps the analysis open for ever.
    @Test
    void aHeldPlanThePersonDroppedIsToldAsUnwritten() {
        lost(false, plan());
        queue().held().drop(SAVE);
        restarted();

        assertThat(planned()).containsExactly(Fate.REFUSED, Fate.REFUSED);
    }

    // Harm: writes sent in a second group under an id nobody asks for later are made twice.
    @Test
    void aNewIssueRefusedSinceItsStoryChangedIsSentInNoSecondGroup() {
        stands = false;
        answer = new StoreException.Changed(List.of("ST1"));

        final Outcome refused = saves().save(SAVE, split(), null).outcomes().getFirst();
        answer = null;
        restarted();

        assertThat(refused.fate()).isEqualTo(Fate.REFUSED);
        assertThat(creates).as("sent once").isEqualTo(1);
        assertThat(queue().known(SAVE + "+1"))
                .as("no second group")
                .isInstanceOf(org.fuin.porelo.planner.store.CommandQueue.Known.NeverTaken.class);
        assertThat(split(SAVE).fate()).as("asked again").isEqualTo(Fate.REFUSED);
    }
}
