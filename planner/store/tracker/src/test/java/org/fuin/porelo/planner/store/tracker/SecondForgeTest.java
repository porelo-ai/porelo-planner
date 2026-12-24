package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.Priority;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A board on a forge that differs in all an adapter declares: its name, limits and words. */
class SecondForgeTest {

    private static final ScopeRef SCOPE =
            new ScopeRef("https://forge.example/projects/ORG/repos/example-project");

    /** The forge's own field for the priority, which its board's fields do not name. */
    private static final FieldName URGENCY = new FieldName("Urgency");

    private static final Priority FOUR_WORDS =
            new Priority(URGENCY, "Blocker", "Major", "Normal", "Minor", null);

    private static final Schema.Limits LIMITS =
            new Schema.Limits(
                    40,
                    120,
                    90,
                    3,
                    2,
                    null,
                    null,
                    new Schema.Attachment(
                            Map.of("image/png", 10L),
                            20,
                            30,
                            List.of("image/png"),
                            List.of("https://files.example.org/a/"),
                            "The file stays."));

    private final List<Access> accesses = new ArrayList<>();

    private final MemoryTracker tracker = new MemoryTracker(List.of("Idea", "Finished"), SCOPE);

    /** The name the adapter gives, which it tells only once it runs. */
    private @Nullable String shown = "Elsewhere";

    private PlanningStore store(
            final @Nullable List<String> defaultLabels, final @Nullable Priority priority) {
        tracker.declares(LIMITS, defaultLabels, priority);
        final NamedTrackers named =
                new NamedTrackers() {
                    @Override
                    public IssueTracker open(final Access access, final BoardRef board) {
                        accesses.add(access);
                        return tracker;
                    }

                    @Override
                    public @Nullable String displayName() {
                        return shown;
                    }
                };
        final TrackedProject project =
                new TrackedProject(
                        URI.create("https://forge.example"),
                        "org",
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of("example-project")),
                        new Workflow(
                                List.of("Idea", "Finished"),
                                List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                                List.of("Finished")),
                        "c0ffee0",
                        states -> null,
                        "elsewhere",
                        "https://forge.example/boards/7");
        return new IssuesStoreOpener(
                        new TokenHold(origin -> "invented-token-0123456789", Duration.ofMinutes(1)),
                        named,
                        Duration.ofSeconds(1))
                .labelling(Runnable::run)
                .refreshing(task -> {})
                .open(project, () -> project);
    }

    private static CommandWritten written(final PlanningStore store, final Command command) {
        final List<Command> commands = List.of(command);
        return store.write(store.judgment(new CommandGroup("group", commands)), commands)
                .commands()
                .getFirst();
    }

    @Test
    void theAdapterIsGivenTheInstancesWebAddress() {
        // Harm: an adapter that knows no instance of its own asks nobody, or the wrong one.
        store(null, null).board();

        assertThat(accesses).as("the tracker was opened").isNotEmpty();
        assertThat(accesses)
                .allSatisfy(
                        access ->
                                assertThat(access.api())
                                        .isEqualTo(URI.create("https://forge.example/")));
    }

    @Test
    void theTrackerIsToldByItsAdapterAndTheNameToShow() {
        final PlanningStore store = store(null, null);
        store.board();

        assertThat(store.tracker()).isEqualTo(Tracker.adapter("elsewhere", "Elsewhere"));
        shown = null;
        assertThat(store.tracker())
                .as("an adapter that gives no name")
                .isEqualTo(Tracker.adapter("elsewhere", null));
        assertThat(store.refresh().takes().tracker())
                .as("its refusals then name the adapter")
                .isEqualTo("elsewhere");
    }

    @Test
    void theBoardCarriesTheTrackersLimitsAndPriorities() {
        // Harm: a text is measured by another forge's numbers and refused only by the tracker.
        final Board board = store(null, FOUR_WORDS).board();

        assertThat(board.takes().title()).as("a title").isEqualTo(40);
        assertThat(board.takes().text()).as("a text").isEqualTo(120);
        assertThat(board.takes().comment()).as("a comment").isEqualTo(90);
        assertThat(board.takes().children()).as("the issues of a story").isEqualTo(3);
        assertThat(board.takes().blockers()).as("the blockers").isEqualTo(2);
        assertThat(board.takes().labels()).as("the labels, no limit named").isNull();
        assertThat(board.takes().labelName()).as("a label's name, no limit named").isNull();
        assertThat(board.takes().priorities())
                .as("no Lowest")
                .containsExactly("Highest", "High", "Medium", "Low");
        final org.fuin.porelo.planner.store.AttachmentLimits attachments =
                new org.fuin.porelo.planner.store.AttachmentLimits(
                        Map.of("image/png", 10L),
                        20,
                        30,
                        List.of("image/png"),
                        List.of("https://files.example.org/a/"),
                        "The file stays.");
        assertThat(board.takes().attachments()).as("the attachments").isEqualTo(attachments);
    }

    @Test
    void aPriorityFieldTheBoardsFieldsDoNotNameIsReadOfferedAndSet() {
        // Harm: a priority kept outside the board's own fields is read as none, so every item is
        // ranked as Medium and a priority the person sets is written to a field nobody has.
        final IssueRef urgent = tracker.seed("Urgent", "Idea");
        tracker.asPerson(
                urgent, entry -> entry.fields.put(URGENCY, new FieldValue.Option("Blocker")));
        final PlanningStore store = store(null, FOUR_WORDS);

        final Board board = store.board();

        assertThat(board.issue("example-project#1").orElseThrow().priority())
                .as("read by the forge's own word")
                .isEqualTo("Highest");
        assertThat(
                        written(
                                store,
                                new Command.SetFields(
                                        "set",
                                        "example-project#1",
                                        new Fields(
                                                Set.of(Fields.Field.PRIORITY),
                                                null,
                                                null,
                                                "Low",
                                                null),
                                        Basis.of(board),
                                        Recheck.none())))
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(tracker.copyOf(urgent).fields)
                .as("set in the forge's own field and word")
                .containsEntry(URGENCY, new FieldValue.Option("Minor"));
        assertThat(store.board().issue("example-project#1").orElseThrow().priority())
                .as("read back")
                .isEqualTo("Low");
    }

    @Test
    void aTrackerWithoutAPriorityWarnsOfNoneAndTakesNewItems() {
        // Harm: every item of such a tracker warns of a priority no person can set, or nothing
        // can be made there.
        tracker.asPerson(
                tracker.seed("An issue", "Idea"),
                entry ->
                        entry.fields.put(
                                new FieldName("Priority"), new FieldValue.Option("Someday")));
        final PlanningStore store = store(null, null);
        final Board board = store.board();

        assertThat(board.takes().priorities()).as("none offered").isEmpty();
        assertThat(
                        written(
                                store,
                                new Command.CreateIdea(
                                        "idea",
                                        new NewIdea(
                                                "A story",
                                                "A gain",
                                                "A test",
                                                "Medium",
                                                List.of(
                                                        new NewIssue(
                                                                "example-project",
                                                                "Its issue",
                                                                "It is so.",
                                                                null))),
                                        Basis.none(),
                                        Recheck.none())))
                .as("an idea is made")
                .isInstanceOf(CommandWritten.Done.class);
        final Board after = store.board();
        assertThat(after.stories()).as("the story made").hasSize(1);
        assertThat(after.stories())
                .flatExtracting(story -> story.warnings().stream().map(Warning::kind).toList())
                .as("the story's warnings")
                .doesNotContain(Warning.NO_PRIORITY, Warning.UNKNOWN_PRIORITY);
        assertThat(after.issues())
                .hasSize(2)
                .flatExtracting(issue -> issue.warnings().stream().map(Warning::kind).toList())
                .as("the issues' warnings")
                .doesNotContain(Warning.NO_PRIORITY, Warning.UNKNOWN_PRIORITY);
    }

    @Test
    void aBodyGrownOverTheTrackersLimitIsRefusedBeforeItIsSentWithItsName() {
        // Harm: a part that fits alone makes the whole text too long, which only the tracker
        // refuses, after the person's save was taken.
        final IssueRef ref = tracker.seed("An issue", "Idea");
        tracker.asPerson(ref, entry -> entry.body = "x".repeat(80));
        final PlanningStore store = store(null, FOUR_WORDS);
        final Board board = store.board();

        assertThatThrownBy(
                        () ->
                                written(
                                        store,
                                        new Command.SetText(
                                                "text",
                                                "example-project#1",
                                                new TextEdit(
                                                        TextEdit.Kind.ISSUE,
                                                        null,
                                                        Map.of(TextEdit.Part.PLAN, "y".repeat(60)),
                                                        Set.of()),
                                                Basis.of(board),
                                                Recheck.none())))
                .isInstanceOf(TextEdit.Refused.class)
                .hasMessageContaining("longer than the 120 characters Elsewhere takes");
        assertThat(tracker.copyOf(ref).body).as("nothing was written").hasSize(80);
    }

    private CommandWritten resulted(
            final PlanningStore store, final StageResult result, final @Nullable StageEntry stage) {
        return written(
                store,
                new Command.SaveResult(
                        "result",
                        "example-project#1",
                        result,
                        stage,
                        Basis.of(store.board()),
                        Recheck.none(),
                        Map.of()));
    }

    @Test
    void aResultThatGrowsTheBodyOverTheTrackersLimitWritesNothing() {
        // Harm: size and estimate are written, the text is refused by the tracker, and the issue
        // looks planned without its plan.
        final IssueRef ref = tracker.seed("An issue", "Idea");
        tracker.asPerson(ref, entry -> entry.body = "x".repeat(80));
        final Map<FieldName, FieldValue> before = Map.copyOf(tracker.copyOf(ref).fields);
        final StageResult result =
                new StageResult(
                        StageResult.Kind.ANALYSIS,
                        List.of(
                                new StageResult.ForIssue(
                                        "example-project#1",
                                        "Idea",
                                        "Idea",
                                        "y".repeat(60),
                                        "M",
                                        "One module.",
                                        60,
                                        List.of(),
                                        List.of())));

        assertThatThrownBy(() -> resulted(store(null, FOUR_WORDS), result, null))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("longer than the 120 characters Elsewhere takes");
        assertThat(tracker.copyOf(ref).body).as("the text").hasSize(80);
        assertThat(tracker.copyOf(ref).fields).as("the fields").isEqualTo(before);
    }

    @Test
    void aCommentThePlannerWritesOverTheTrackersLimitWritesNothing() {
        // Harm: the rest of the result is written, and the reason the person needs is lost.
        final IssueRef ref = tracker.seed("An issue", "Idea");
        final StageResult result =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(
                                new StageResult.Verdict(
                                        "example-project#1", "Idea", "Idea", "z".repeat(100))));

        assertThatThrownBy(() -> resulted(store(null, FOUR_WORDS), result, null))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("longer than the 90 characters Elsewhere takes");
        assertThat(tracker.copyOf(ref).comments).isEmpty();
    }

    @Test
    void anOptionDeclaredForTwoPrioritiesStandsForTheHigherOne() {
        // Harm: a forge with fewer levels than the planner opens no board at all.
        final Board board =
                store(null, new Priority(URGENCY, "Major", "Major", "Normal", "Minor", "Minor"))
                        .board();

        assertThat(board.takes().priorities()).containsExactly("Highest", "Medium", "Low");
    }

    @Test
    void aTextTooLongToShowIsWarnedWithTheTrackersName() {
        final IssueRef ref = tracker.seed("An issue", "Idea");
        tracker.asPerson(ref, entry -> entry.body = "x".repeat(262_145));

        assertThat(
                        store(null, FOUR_WORDS)
                                .board()
                                .issue("example-project#1")
                                .orElseThrow()
                                .warnings())
                .extracting(Warning::text)
                .contains("Its text is longer than Elsewhere takes, so it is shown without it.");
    }

    private void labels(final String... names) {
        for (final TopicLabels.Label each : TopicLabels.ALL) {
            tracker.label(SCOPE, new Label(each.name(), each.color(), each.description()));
        }
        for (final String name : names) {
            tracker.label(SCOPE, new Label(name, "d73a4a", ""));
        }
    }

    private static List<RepositoryWarning> warnings(final PlanningStore store) {
        store.board();
        return store.refresh().repositoryWarnings();
    }

    @Test
    void noLabelIsReportedAsADefaultWhereTheForgeNamesNone() {
        // Harm: a label of the project's own is offered for deletion since another forge makes one
        // of that name.
        labels("bug", "wontfix");

        assertThat(warnings(store(null, FOUR_WORDS))).isEmpty();
    }

    @Test
    void theForgesOwnDefaultLabelsAreReportedButNeverOneOfThePlanners() {
        // Harm: a default of the same name as a topic label takes that label from every item.
        labels("bug", "Triage");

        final RepositoryWarning warning =
                warnings(store(List.of("documentation", "Triage", "Security"), FOUR_WORDS))
                        .getFirst();

        assertThat(warning.defaults()).as("the defaults still there").containsExactly("Triage");
        assertThat(warning.calls())
                .extracting(RepositoryWarning.Call::label)
                .as("what the correction deletes")
                .containsExactly("Triage");
    }
}
