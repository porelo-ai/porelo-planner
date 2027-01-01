package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.IssueWrites.Fate;
import org.fuin.porelo.planner.analysis.IssueWrites.Known;
import org.fuin.porelo.planner.analysis.IssueWrites.Outcome;
import org.fuin.porelo.planner.analysis.IssueWrites.Saved;
import org.fuin.porelo.planner.analysis.IssueWrites.Shown;
import org.fuin.porelo.planner.analysis.IssueWrites.Write;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandFate;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What an accepted analysis's one save writes, and what is found out about one a stop cut off. */
class AnalysisSavesTest {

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

    private final List<String> ids = new ArrayList<>(List.of("AA1", "AA2"));
    private final Map<String, CommandFate> fates = new HashMap<>();
    private final List<CommandGroup> groups = new ArrayList<>();
    private final List<String> forgotten = new ArrayList<>();
    private @Nullable CommandOutcome outcome;

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return AnalysisSavesTest.this.board(List.of("AA1", "AA2"));
                }

                @Override
                public Board refresh() {
                    return AnalysisSavesTest.this.board(ids);
                }

                @Override
                public boolean textChanges(final String issue, final TextEdit edit) {
                    return true;
                }
            };

    private final CommandQueue queue =
            new CommandQueue() {
                @Override
                public CommandOutcome submit(final CommandGroup group) {
                    groups.add(group);
                    return outcome == null ? new CommandOutcome.Done(null, Map.of()) : outcome;
                }

                @Override
                public Map<String, CommandFate> fates(
                        final String group, final List<String> commands) {
                    return fates;
                }

                @Override
                public void forget(final String group) {
                    forgotten.add(group);
                }
            };

    private final AnalysisSaves saves =
            new AnalysisSaves(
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

    /** The issues named; the third one is the new issue the proposal makes. */
    private Board board(final List<String> shown) {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Backlog", "Done"), List.of(), List.of()),
                List.of(new Story("ST1", "Story", "Backlog", "High", null, shown, "", null)),
                shown.stream().map(this::issue).toList(),
                ProjectRepository.named(List.of("project", "alpha")));
    }

    /** What the board holds as an issue's text, by issue. */
    private final Map<String, String> texts = new HashMap<>();

    private Issue issue(final String id) {
        return new Issue(
                id,
                "alpha",
                id.equals("AA3") ? "Split" : "Issue " + id,
                "Backlog",
                null,
                List.of(),
                null,
                null,
                texts.getOrDefault(id, ""),
                Worker.AGENT,
                Risk.ORDINARY,
                id.equals("AA3") ? 30.0 : null,
                null);
    }

    private static CommandFate fate(final CommandFate.State state, final String made) {
        return new CommandFate(state, made, "");
    }

    private Outcome settled(final Set<String> others) {
        return saves.settled("s1", Map.of("s1/0", Optional.of(SPLIT)), others).getFirst();
    }

    // Harm: an agent is never told that the board refuses its new issue, or is told so of a good
    // one.
    @Test
    void aNewIssueIsJudgedByTheBoardsOwnRules() {
        final Board board = board(List.of("AA1"));

        assertThat(AnalysisSaves.refusal(board, proposed("alpha", "## What must be true\nIt is.")))
                .as("an issue in its usual form")
                .isNull();
        assertThat(AnalysisSaves.refusal(board, proposed("alpha", "It is.\n\n## Plan\nDo it.")))
                .as("a heading after a text without one")
                .contains("heading");
        assertThat(AnalysisSaves.refusal(board, proposed("nowhere", "It is.")))
                .as("a repository of no name")
                .contains("repository");
        assertThat(AnalysisSaves.refusal(board, proposed("alpha", "Ship on 2026-12-24.")))
                .as("a dated line")
                .contains("date", "Ship on 2026-12-24.");
    }

    // Harm: the person accepts an issue no task can ever start on, and learns it only at the start.
    @Test
    void anAgentsNewIssueInTheRepositoryNoTaskWorksInIsRefusedNamingThoseItCanTake() {
        assertThat(AnalysisSaves.refusal(board(List.of("AA1")), proposed("project", "It is.")))
                .as("the project's own repository beside another")
                .isNotNull()
                .contains("No task works in the project's own repository")
                .endsWith(": alpha.");
    }

    // Harm: an analysis of a project of one repository can propose no issue at all.
    @Test
    void anAgentsNewIssueInTheOnlyRepositoryOfAProjectIsTaken() {
        final Board two = board(List.of("AA1"));
        final Board one =
                new Board(
                        two.revision(),
                        two.workflow(),
                        two.stories(),
                        two.issues(),
                        ProjectRepository.named(List.of("alpha")));

        assertThat(AnalysisSaves.refusal(one, proposed("alpha", "It is.")))
                .as("tasks work in the own repository where it is the only one")
                .isNull();
    }

    // Harm: a proposal handed in before is filed where no task can ever start on it.
    @Test
    void theAcceptanceRefusesANewIssueInTheRepositoryNoTaskWorksIn() {
        final IssueWrites.Whole whole =
                new IssueWrites.Whole(
                        Map.of(),
                        List.of(new IssueWrites.Change("alpha/n1", proposed("project", "It is."))),
                        Map.of());

        assertThat(
                        ProposalChecks.refused(
                                board(List.of("AA1")),
                                whole,
                                refused -> String.valueOf(refused.getMessage())))
                .as("the reason the person reads")
                .singleElement()
                .asString()
                .contains(
                        "New issue \"Split\" in ST1",
                        "No task works in the project's own repository",
                        "Reject this proposal");
    }

    private static Result.Proposal proposed(final String repository, final String text) {
        return new Result.Proposal(
                "n1",
                Result.ProposalKind.NEW_ISSUE,
                null,
                "ST1",
                repository,
                "Split",
                text,
                "S",
                30,
                null);
    }

    // Harm: after a stop the new issue is made a second time, though the tracker holds it.
    @Test
    void aNewIssueTheQueueKeepsNothingOfIsLookedForOnTheTrackerBeforeItIsMadeAgain() {
        assertThat(settled(Set.of()))
                .as("not there")
                .extracting(Outcome::fate, Outcome::filed)
                .containsExactly(Fate.REFUSED, null);
        ids.add("AA3");
        assertThat(settled(Set.of()))
                .as("found")
                .extracting(Outcome::fate, Outcome::filed)
                .containsExactly(Fate.SAVED, "AA3");
        assertThat(settled(Set.of("AA3")).fate())
                .as("an issue that was there before is not taken for it")
                .isEqualTo(Fate.REFUSED);
    }

    // Harm: a write that may stand is told as refused and written a second time, or an issue
    // somebody else made is taken for the one of the save.
    @Test
    void aWriteTheQueueHoldsStaysOpenWhateverTheBoardShows() {
        fates.put("s1/0", new CommandFate(CommandFate.State.HELD, "", "It was not told."));
        fates.put("s1/1", fate(CommandFate.State.HELD, ""));
        ids.add("AA3");

        final Map<String, Optional<Result.Proposal>> asked = new LinkedHashMap<>();
        asked.put("s1/0", Optional.of(SPLIT));
        asked.put("s1/1", Optional.empty());
        final List<Outcome> told = saves.settled("s1", asked, Set.of());

        assertThat(told).extracting(Outcome::fate).containsExactly(Fate.UNKNOWN, Fate.UNKNOWN);
        assertThat(told.getFirst().words()).as("with its reason").isEqualTo("It was not told.");
        assertThat(forgotten).as("the queue keeps it").isEmpty();
    }

    // Harm: a save still under way is taken as lost and sent a second time beside it.
    @Test
    void aSaveUnderWayOrNotShownYetIsNeitherSavedNorRefusedAndIsKept() {
        fates.put("s1/0", fate(CommandFate.State.WAITS, ""));
        assertThat(settled(Set.of()).fate()).isEqualTo(Fate.HELD);
        fates.put("s1/0", fate(CommandFate.State.UNSEEN, ""));
        assertThat(settled(Set.of()).fate()).isEqualTo(Fate.UNKNOWN);
        assertThat(forgotten).as("the queue keeps it").isEmpty();

        fates.put("s1/0", fate(CommandFate.State.STANDS, "AA9"));
        assertThat(settled(Set.of()).filed()).as("as the queue tells it").isEqualTo("AA9");
        assertThat(forgotten).as("settled for good").containsExactly("s1");
    }

    /** The body an edit of an issue's text leaves. */
    private static String edited(
            final String text, final List<String> decisions, final List<String> answered) {
        return org.fuin.porelo.planner.store.issues.BodySections.edited(
                "AA1",
                text,
                java.util.Objects.requireNonNull(
                        AnalysisSaves.edit(text, null, decisions, answered)));
    }

    // Harm: a person's own question is deleted with the one answered, or the answered one stays.
    @Test
    void anAnsweredEntryGoesTheEntryBesideItAndOneAPersonRewordedStay() {
        final String text =
                "## Open questions\r\n\r\n- No language is set.\n- Who\r\n  pays?\r\n"
                        + "- Which size, by now?\n";

        assertThat(
                        edited(
                                text,
                                List.of("Which? First."),
                                List.of("No language is set.", "Which size?")))
                .isEqualTo(
                        text.replace("- No language is set.\n", "")
                                + "\r\n## Operator decisions\r\n\r\n- Which? First.\r\n");
    }

    // Harm: one quoted heading refuses a good analysis, or what the agent wrote around it is lost,
    // or the part below it is read as a section of its own.
    @Test
    void aHeadingInAnyPartAnAnalysisWritesStandsInThatPartAsText() {
        final Result.IssueAnalysis analysis =
                new Result.IssueAnalysis(
                        "i1",
                        "AA1",
                        "Add the section:\n\n## How the three libraries belong together\n\nThen link it.",
                        "M",
                        90,
                        List.of("Is <h2> used?"),
                        "The page holds:\n\nOverview\n--------");
        final String written =
                org.fuin.porelo.planner.store.issues.BodySections.edited(
                        "AA1",
                        "Covers.\n",
                        java.util.Objects.requireNonNull(
                                AnalysisSaves.edit(
                                        "Covers.\n",
                                        analysis,
                                        List.of("Keep <h1>? Yes."),
                                        List.of())));

        assertThat(written)
                .isEqualTo(
                        "Covers.\n\n## Plan\n\nAdd the section:\n\n"
                                + "\\## How the three libraries belong together\n\nThen link it.\n\n"
                                + "## Acceptance\n\nThe page holds:\n\nOverview\n\\--------\n\n"
                                + "## To be checked\n\n- Is &lt;h2> used?\n\n"
                                + "## Operator decisions\n\n- Keep &lt;h1>? Yes.\n");
        assertThat(
                        org.fuin.porelo.planner.store.issues.BodySections.edited(
                                "AA1",
                                written,
                                java.util.Objects.requireNonNull(
                                        AnalysisSaves.edit(
                                                written,
                                                analysis,
                                                List.of("Keep <h1>? Yes."),
                                                List.of()))))
                .as("accepted again")
                .isEqualTo(written);
    }

    // Harm: an old open question that holds a date refuses every acceptance, or a new date passes
    // with it.
    @Test
    void aDateInTheWordsCopiedFromTheIssueRefusesNoDecision() {
        final List<String> copied = List.of("Until 2026-12-24 only?");

        AnalysisSaves.judge("AA1", "", decided("- Until 2026-12-24 only? Yes."), copied);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                AnalysisSaves.judge(
                                        "AA1", "", decided("- Until 2026-12-25 only."), copied))
                .as("another date")
                .isInstanceOf(Refusal.class);
    }

    private static TextEdit decided(final String decisions) {
        return new TextEdit(
                TextEdit.Kind.ISSUE,
                null,
                Map.of(),
                Set.of(),
                null,
                List.of(new TextEdit.Section("Operator decisions", decisions)));
    }

    private static Result.IssueAnalysis analysis(final String issue) {
        return new Result.IssueAnalysis("i1", issue, "Do it.", "M", 90, List.of("x"), null);
    }

    private static List<Write> writes() {
        return List.of(
                new Write.NewIssue("s1/0", "alpha/n1", SPLIT),
                new Write.Text("s1/1", "AA1", analysis("AA1"), List.of("Which? First."), List.of()),
                new Write.Sizes("s1/2", "AA1", "M", 90),
                new Write.Text("s1/3", "AA2", analysis("AA2"), List.of(), List.of()),
                new Write.Sizes("s1/4", "AA2", "M", 90));
    }

    // Harm: four issues wait for eight saves, or one refused write holds back all behind it.
    @Test
    void allOfItGoesOutAsOneGroupWhoseWritesNeedOnlyTheirOwnIssuesText() {
        outcome =
                new CommandOutcome.Done(
                        null, Map.of("s1/0", new CommandOutcome.Created("AA3", List.of())));

        final Saved saved = saves.save("s1", writes(), null);

        assertThat(groups).as("one save").hasSize(1);
        final CommandGroup group = groups.getFirst();
        assertThat(group.commands())
                .extracting(Command::id)
                .as("each write by its own id")
                .containsExactly("s1/0", "s1/1", "s1/2", "s1/3", "s1/4");
        assertThat(group.needs())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "s1/0", List.of(),
                                "s1/1", List.of(),
                                "s1/2", List.of("s1/1"),
                                "s1/3", List.of(),
                                "s1/4", List.of("s1/3")));
        assertThat(saved.refusal()).isNull();
        assertThat(saved.outcomes())
                .extracting(Outcome::fate, Outcome::filed)
                .startsWith(tuple(Fate.SAVED, "AA3"), tuple(Fate.SAVED, null));
    }

    /** The issues as an analysis began with them, none with a text, a size or an estimate. */
    private static Shown shown(final String... named) {
        final Map<String, Known> known = new HashMap<>();
        for (final String id : List.of("AA1", "AA2")) {
            known.put(
                    id,
                    new Known(
                            new org.fuin.porelo.planner.analysis.Story.Issue(
                                    id, "Issue", "alpha", "", null, null, "v1"),
                            Map.of()));
        }
        return new Shown(known, Set.of(named));
    }

    // Harm: a person's own plan is replaced without a word where it was written after the
    // comparison the page showed, or half of the acceptance is saved before it is seen.
    @Test
    void aPlanWrittenMeanwhileKeepsTheWholeSaveBackUntilThePersonSaidYesToIt() {
        saves.save("s1", writes(), shown());
        assertThat(groups).as("nothing changed").hasSize(1);
        groups.clear();
        texts.put("AA2", "## Plan\n\nMine.\n");

        final Saved refused = saves.save("s2", writes(), shown());

        assertThat(groups).as("nothing sent").isEmpty();
        assertThat(refused.outcomes())
                .hasSameSizeAs(writes())
                .allMatch(each -> each.fate() == Fate.REFUSED);
        assertThat(refused.differences())
                .extracting(IssueWrites.Difference::words)
                .containsExactly("AA2: its plan");

        saves.save("s3", writes(), shown(refused.differences().getFirst().key()));
        assertThat(groups).as("after the yes").hasSize(1);
    }

    // Harm: a write that stands is told as refused, or one the tracker may hold as unwritten.
    @Test
    void aRefusedSaveTellsOfEachWriteWhatTheQueueKnows() {
        final Map<String, Command> commands = new LinkedHashMap<>();
        saves.save("s0", writes(), null);
        groups.getFirst().commands().forEach(each -> commands.put(each.id(), each));
        outcome =
                new CommandOutcome.Refused(
                        java.util.Objects.requireNonNull(commands.get("s1/1")),
                        new StoreException.Changed(List.of("AA1")),
                        false,
                        List.of(),
                        List.of(java.util.Objects.requireNonNull(commands.get("s1/2"))),
                        Map.of());
        fates.put("s1/0", fate(CommandFate.State.HELD, ""));
        fates.put("s1/1", fate(CommandFate.State.REFUSED, ""));
        fates.put("s1/2", fate(CommandFate.State.REFUSED, ""));
        fates.put("s1/3", fate(CommandFate.State.STANDS, ""));
        fates.put("s1/4", fate(CommandFate.State.WAITS, ""));

        final Saved saved = saves.save("s1", writes(), null);

        assertThat(saved.refusal()).isInstanceOf(StoreException.Changed.class);
        assertThat(saved.outcomes())
                .extracting(Outcome::fate)
                .as("one refused is sent with the rest while the queue holds any of the save")
                .containsExactly(Fate.UNKNOWN, Fate.HELD, Fate.HELD, Fate.SAVED, Fate.HELD);
        assertThat(saved.outcomes().get(1).words()).isEqualTo("Changed");
        assertThat(forgotten).as("the queue keeps what still waits").doesNotContain("s1");
    }
}
