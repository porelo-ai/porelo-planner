package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.groups.Tuple;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class IssueMappingTest {

    @Test
    void urgentInTheIssueFieldIsHighestForIssuesAndStories() {
        // Harm: a priority read from the wrong field loses urgent work and orders it too late.
        final Item issue = new Item("example-lib", 1).field(FieldNames.PRIORITY, "Urgent");
        final Item story =
                new Item("example-project", 2).story().field(FieldNames.PRIORITY, "Urgent");
        final IssueMapping.Mapped board = read(issue, story);
        assertThat(board.issues().getFirst().priority())
                .as("GitHub Urgent is the planner's Highest")
                .isEqualTo("Highest");
        assertThat(board.stories().getFirst().priority())
                .as("the story uses the same issue-field translation")
                .isEqualTo("Highest");
    }

    @Test
    void lowestIsNeverReadAsAKnownGitHubPriority() {
        // Harm: an unavailable GitHub option becomes work the planner ranks as if it were valid.
        final IssueMapping.Mapped mapped =
                read(new Item("example-lib", 1).field(FieldNames.PRIORITY, "Lowest"));
        assertThat(mapped.issues().getFirst().priority())
                .as("Lowest has no GitHub option")
                .isNull();
        assertThat(mapped.issues().getFirst().warnings())
                .as("the unknown value holds work")
                .contains(Warning.unknownPriority());
    }

    /** The priorities GitHub's issue field holds, which a priority correction offers. */
    private static final org.fuin.porelo.planner.store.Correction PRIORITIES =
            new org.fuin.porelo.planner.store.Correction(
                    org.fuin.porelo.planner.store.Correction.PRIORITY,
                    List.of("Highest", "High", "Medium", "Low"));

    /**
     * The move offered on an issue outside the workflow under {@link #CONFIG}, which has no rules.
     */
    private static final Warning OFFERED_MOVE =
            Warning.stateOutsideWorkflow()
                    .offering(
                            new org.fuin.porelo.planner.store.Correction(
                                    org.fuin.porelo.planner.store.Correction.MOVE,
                                    List.of("Idea", "Backlog")));

    /** The project's config, its organization's field holding every priority GitHub can. */
    private static ProjectConfig working() {
        return new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.owner(),
                        CONFIG.commit(),
                        WORKFLOW,
                        CONFIG.repositories(),
                        Map.of(),
                        Map.of())
                .withOptions(MemoryTracker.PRIORITIES);
    }

    private static IssueMapping.Mapped read(final ProjectConfig config, final Item... items) {
        return TrackerMapping.read(
                java.util.Arrays.stream(items).map(Item::view).toList(), config, FIRST_OPEN);
    }

    @Test
    void aStorysPriorityIsOfferedOnlyThePrioritiesTheOrganizationsFieldHolds() {
        // Harm: a priority offered that the organization's field cannot hold, so its save is
        // refused only after the person confirmed it.
        final Item story = new Item("example-project", 1).story().field(FieldNames.PRIORITY, "");

        final IssueMapping.Mapped lacking =
                read(
                        working()
                                .withOptions(
                                        new org.fuin.porelo.planner.store.issues.PriorityOptions(
                                                Map.of(
                                                        "High", "High", "Medium", "Medium", "Low",
                                                        "Low"))),
                        story);

        assertThat(lacking.stories().getFirst().warnings())
                .as("a field without Urgent offers no Highest")
                .containsExactly(
                        Warning.noPriority()
                                .offering(
                                        new org.fuin.porelo.planner.store.Correction(
                                                org.fuin.porelo.planner.store.Correction.PRIORITY,
                                                List.of("High", "Medium", "Low"))));
    }

    @Test
    void aTrackerThatKeepsNoPriorityWarnsOfNoneMissing() {
        // Harm: every story of a tracker without priorities asks for one no person can set.
        final IssueMapping.Mapped mapped =
                read(
                        working()
                                .withOptions(
                                        new org.fuin.porelo.planner.store.issues.PriorityOptions(
                                                Map.of())),
                        new Item("example-project", 1).story().field(FieldNames.PRIORITY, ""),
                        new Item("example-lib", 2)
                                .field(FieldNames.STATUS, "Idea")
                                .field(FieldNames.PRIORITY, "Someday"));

        assertThat(mapped.stories().getFirst().warnings()).as("the story").isEmpty();
        assertThat(mapped.issues().getFirst().warnings()).as("the issue").isEmpty();
    }

    @Test
    void aStoryWithoutOrWithAnUnknownPriorityIsOfferedThePrioritiesGitHubCanHoldAnIssueNone() {
        // Harm: a priority offered that GitHub's field cannot hold, so the save half happens, or
        // an issue's priority offered, which no write of the planner holds.
        final IssueMapping.Mapped mapped =
                read(
                        working(),
                        new Item("example-project", 1).story().field(FieldNames.PRIORITY, ""),
                        new Item("example-project", 2)
                                .story()
                                .field(FieldNames.PRIORITY, "Someday"),
                        new Item("example-lib", 3).field(FieldNames.PRIORITY, "Someday"));

        assertThat(mapped.stories())
                .as("each story offered GitHub's priorities, Lowest not among them")
                .extracting(Story::id, Story::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "example-project#1",
                                List.of(Warning.noPriority().offering(PRIORITIES))),
                        Tuple.tuple(
                                "example-project#2",
                                List.of(Warning.unknownPriority().offering(PRIORITIES))));
        assertThat(mapped.issues().getFirst().warnings())
                .as("the issue's priority offered no correction")
                .containsExactly(Warning.unknownPriority());
    }

    @Test
    void anIssueOutsideTheWorkflowIsOfferedAMoveIntoAnOpenStateNoWorkAloneEnters() {
        // Harm: a correction that closes an issue or moves it into a working state as if work were
        // under way.
        final Item somewhere = new Item("example-lib", 6).field(FieldNames.STATUS, "Somewhere");
        final Item elsewhere = new Item("example-lib", 7).field(FieldNames.STATUS, "Elsewhere");

        final IssueMapping.Mapped mapped = read(working(), somewhere, elsewhere);

        final Warning offered =
                Warning.stateOutsideWorkflow()
                        .offering(
                                new org.fuin.porelo.planner.store.Correction(
                                        org.fuin.porelo.planner.store.Correction.MOVE,
                                        List.of("Idea", "Backlog")));
        assertThat(mapped.issues())
                .as("each offered a move into Idea or Backlog alone")
                .extracting(Issue::id, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#6", List.of(offered)),
                        Tuple.tuple("example-lib#7", List.of(offered)));
    }

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Idea", "Backlog", "Implementing", "Finished", "Rejected"),
                            List.of(
                                    new Workflow.Phase(
                                            "All",
                                            List.of(
                                                    "Idea",
                                                    "Backlog",
                                                    "Implementing",
                                                    "Finished",
                                                    "Rejected"))),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), null);

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                            URI.create("https://github.com"),
                            "example-org",
                            "c0ffee0",
                            WORKFLOW,
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("example-project", "example-lib")),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private static final StoryStates FIRST_OPEN = states -> states.isEmpty() ? null : states.get(0);

    /** A workflow the one rule reads: building in Implementing, review in Review. */
    private static final Workflow REVIEWED =
            new Workflow(
                            List.of(
                                    "Idea",
                                    "Backlog",
                                    "Implementing",
                                    "Review",
                                    "Rework",
                                    "Finished",
                                    "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"),
                            List.of("Implementing", "Review"))
                    .marked(List.of("Implementing"), "Review");

    /** The one rule over {@link #REVIEWED}. */
    private static final StoryStates RULED = ruled(REVIEWED);

    /** Story states by the one rule every store derives them by, over [workflow]. */
    private static StoryStates ruled(final Workflow workflow) {
        final org.fuin.porelo.planner.core.StoryState rule =
                org.fuin.porelo.planner.core.StoryState.of(workflow, List.of("Rejected"))
                        .orElseThrow();
        return new StoryStates() {
            @Override
            public @Nullable String storyState(final List<String> issueStates) {
                return rule.state(issueStates);
            }

            @Override
            public java.util.Optional<Warning> behind(
                    final String storyState,
                    final List<String> ids,
                    final List<String> issueStates) {
                return rule.behind(storyState, ids, issueStates);
            }
        };
    }

    private static final String SECRET_TITLE = "a title only GitHub may show";

    private static final String SECRET_BODY = "a body only GitHub may show";

    /** One item as GitHub's answer gives it; its node ids are its repository and number. */
    private static final class Item {
        private final String repository;
        private final int number;
        private final Map<String, String> fields = new LinkedHashMap<>();
        private final List<String> labels = new ArrayList<>();
        private final List<String> subs = new ArrayList<>();
        private final List<String> blockers = new ArrayList<>();
        private final List<ItemView.Blocker> named = new ArrayList<>();
        private @Nullable String parent;
        private @Nullable String type;
        private boolean open = true;
        private @Nullable String reason = "completed";
        private @Nullable Instant closedAt;
        private boolean archived;
        private String body = SECRET_BODY;

        private Item(final String repository, final int number) {
            this.repository = repository;
            this.number = number;
        }

        private Item field(final String name, final String value) {
            fields.put(name, value);
            return this;
        }

        private Item story() {
            type = IssueMapping.STORY_TYPE;
            fields.putIfAbsent(FieldNames.PRIORITY, "Medium");
            return this;
        }

        private Item labeled(final String label) {
            labels.add(label);
            return this;
        }

        private Item sub(final Item child) {
            subs.add(child.node());
            child.parent = node();
            return this;
        }

        private Item blockedBy(final Item blocker) {
            blockers.add(blocker.node());
            return this;
        }

        private Item closed() {
            open = false;
            return this;
        }

        /** Closed by GitHub for a reason, or for none, at a time. */
        private Item closedAs(final @Nullable String why, final Instant at) {
            open = false;
            reason = why;
            closedAt = at;
            return this;
        }

        private Item archived() {
            archived = true;
            return this;
        }

        private Item subNode(final String node) {
            subs.add(node);
            return this;
        }

        private Item blockedByNode(final String node) {
            blockers.add(node);
            return this;
        }

        /** Blocked by an issue GitHub names by its repository and number, as a read gives it. */
        private Item blockedByElsewhere(
                final String node, final String repository, final int number) {
            blockers.add(node);
            named.add(
                    new ItemView.Blocker(
                            node,
                            URI.create(
                                    "https://github.com/"
                                            + repository.replace(' ', '-')
                                            + "/issues/"
                                            + number)));
            return this;
        }

        private Item body(final String text) {
            body = text;
            return this;
        }

        private String node() {
            return repository + "#" + number;
        }

        private ItemView view() {
            return new ItemView(
                    "PVTI_" + repository + "_" + number,
                    node(),
                    repository,
                    new org.fuin.porelo.planner.store.ItemNames(
                            repository + "#" + String.format("%010d", number),
                            "#" + number,
                            "example-org/" + node()),
                    SECRET_TITLE,
                    body,
                    open,
                    open ? null : reason,
                    fields,
                    labels,
                    parent,
                    subs,
                    blockers,
                    URI.create(
                            "https://github.com/example-org/" + repository + "/issues/" + number),
                    Instant.parse("2026-01-01T00:00:00Z"),
                    archived,
                    named,
                    0,
                    type,
                    open ? null : closedAt);
        }
    }

    private static IssueMapping.Mapped read(final Item... items) {
        return TrackerMapping.read(
                java.util.Arrays.stream(items).map(Item::view).toList(), CONFIG, FIRST_OPEN);
    }

    private static IssueMapping.Mapped read(final Map<String, Waited> waits, final Item... items) {
        return TrackerMapping.read(
                java.util.Arrays.stream(items).map(Item::view).toList(),
                java.util.Set.of(),
                CONFIG,
                FIRST_OPEN,
                waits);
    }

    @Test
    void aWorkflowWithoutARuleIsTheBoardsFaultAndPlacesNoOpenStory() {
        // Harm: a workflow the rule cannot read puts every open story in its first state, unwarned.
        final StoryStates none =
                new StoryStates() {
                    @Override
                    public @Nullable String storyState(final List<String> issueStates) {
                        return null;
                    }

                    @Override
                    public java.util.Optional<String> fault() {
                        return java.util.Optional.of("no rule");
                    }
                };
        final Item story = new Item("example-project", 1).story();
        final Item issue = new Item("example-lib", 2).field(FieldNames.STATUS, "Implementing");
        story.sub(issue);

        final IssueMapping.Mapped mapped =
                TrackerMapping.read(
                        java.util.stream.Stream.of(story, issue).map(Item::view).toList(),
                        CONFIG,
                        none);

        assertThat(mapped.faults()).as("the board names the fault").contains("no rule");
        assertThat(mapped.stories())
                .singleElement()
                .satisfies(
                        s -> {
                            assertThat(s.state()).as("no state guessed").isEmpty();
                            assertThat(s.warnings()).contains(Warning.noState());
                        });
    }

    @Test
    void aStoryWithIssuesAcrossRepositoriesIsReadAsTheBoardHoldsIt() {
        // Harm: the board shows another plan than the one kept on GitHub.
        final Item story =
                new Item("example-project", 1).story().field(FieldNames.PRIORITY, "High");
        final Item first =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.SIZE, "M")
                        .field(FieldNames.RISK, "harm")
                        .field(FieldNames.WORKER, "Manual");
        final Item second =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Implementing")
                        .blockedBy(first);
        final Item part = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        final Item done = new Item("example-lib", 5).field(FieldNames.STATUS, "Finished").closed();
        story.sub(first).sub(second).sub(done);
        second.sub(part);

        final IssueMapping.Mapped mapped = read(story, first, second, part, done);

        assertThat(mapped.faults()).as("faults of a plan kept as the planner writes it").isEmpty();
        assertThat(mapped.stories())
                .as("the story")
                .singleElement()
                .satisfies(
                        s -> {
                            assertThat(s.id()).as("its id").isEqualTo("example-project#1");
                            assertThat(s.issues())
                                    .as("its issues, in GitHub's order")
                                    .containsExactly(
                                            "example-project#2", "example-lib#3", "example-lib#5");
                            assertThat(s.state())
                                    .as("the state its issues give")
                                    .isEqualTo("Backlog");
                            assertThat(s.priority()).as("its priority").isEqualTo("High");
                            assertThat(s.issuesWhole()).as("every issue read").isTrue();
                        });
        final Map<String, Issue> issues = new LinkedHashMap<>();
        mapped.issues().forEach(i -> issues.put(i.id(), i));
        assertThat(issues.get("example-project#2"))
                .as("an issue with its fields")
                .extracting(Issue::state, Issue::size, Issue::risk, Issue::worker, Issue::parent)
                .containsExactly("Backlog", "M", Risk.HARM, Worker.MANUAL, null);
        assertThat(issues.get("example-lib#3").blockedBy())
                .as("a dependency across repositories")
                .containsExactly("example-project#2");
        assertThat(issues.get("example-lib#4").parent())
                .as("a Porelo sub-issue's parent")
                .isEqualTo("example-lib#3");
        assertThat(issues.get("example-lib#5").state()).as("a closed issue").isEqualTo("Finished");
    }

    @Test
    void aStoryFollowsItsIssueIntoWorkStartedElsewhereWhateverItsOwnStatusReads() {
        // Harm: a story stays Analyzed beside its issue in Implementing.
        final Workflow porelo =
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Analyzed",
                                        "Backlog",
                                        "Implementing",
                                        "Review",
                                        "Rework",
                                        "Finished",
                                        "Rejected"),
                                List.of(),
                                List.of("Finished", "Rejected"),
                                List.of("Implementing", "Review", "Finished"))
                        .marked(List.of("Implementing"), "Review");
        final StoryStates states = ruled(porelo);
        final ProjectConfig config =
                new ProjectConfig(
                                URI.create("https://github.com"),
                                "example-org",
                                "c0ffee0",
                                porelo,
                                org.fuin.porelo.planner.store.ProjectRepository.named(
                                        List.of("example-project", "example-lib")),
                                Map.of(),
                                Map.of())
                        .withOptions(MemoryTracker.PRIORITIES);
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .field(FieldNames.STATUS, "Analyzed")
                        .field(FieldNames.PRIORITY, "High")
                        .field(FieldNames.SIZE, "M");
        final Item started = new Item("example-lib", 2).field(FieldNames.STATUS, "Implementing");
        final Item waiting = new Item("example-lib", 3).field(FieldNames.STATUS, "Analyzed");
        story.sub(started).sub(waiting);

        final IssueMapping.Mapped mapped =
                TrackerMapping.read(
                        java.util.stream.Stream.of(story, started, waiting)
                                .map(Item::view)
                                .toList(),
                        config,
                        states);

        assertThat(mapped.stories())
                .singleElement()
                .satisfies(
                        s -> {
                            assertThat(s.state())
                                    .as("its issue's work, not its own Status")
                                    .isEqualTo("Implementing");
                            assertThat(s.priority()).as("its priority").isEqualTo("High");
                            assertThat(s.size()).as("its size").isEqualTo("M");
                            assertThat(s.issues())
                                    .as("its issues")
                                    .containsExactly("example-lib#2", "example-lib#3");
                            assertThat(s.warnings())
                                    .as("the issue left behind is named")
                                    .extracting(Warning::kind, Warning::text)
                                    .containsExactly(
                                            Tuple.tuple(
                                                    Warning.ISSUE_BEHIND_STORY,
                                                    "Its issue example-lib#3 stands before its"
                                                            + " state Implementing."));
                        });
    }

    @Test
    void anItemIsNamedByItsRepositoryAndNumberWithNoIdFieldOnTheProject() {
        // Harm: an item made on GitHub after the cut-over, which has no Id, is not on the board,
        // or an old id left in a field names an item in the reference's place.
        final Item story = new Item("example-project", 4).story();
        final Item made = new Item("example-lib", 12).field(FieldNames.STATUS, "Idea");
        final Item carried =
                new Item("example-lib", 13).field(FieldNames.STATUS, "Idea").field("Id", "LB5");
        story.sub(made).sub(carried);

        final IssueMapping.Mapped mapped = read(story, made, carried);

        assertThat(mapped.faults()).as("faults").isEmpty();
        assertThat(mapped.stories())
                .as("the story by its reference, its issues by theirs")
                .extracting(Story::id, Story::issues)
                .containsExactly(
                        Tuple.tuple(
                                "example-project#4", List.of("example-lib#12", "example-lib#13")));
        assertThat(mapped.issues())
                .as("each issue by its reference alone")
                .extracting(Issue::id)
                .containsExactlyInAnyOrder("example-lib#12", "example-lib#13");
    }

    @Test
    void anItemOfARepositoryOutsideTheProjectIsLeftOutAsAFaultNamingRepositoryAndNumber() {
        // Harm: an item of a repository project.yml does not name is read or written as part of
        // the project, or a hand edit there takes the board down.
        final Item story = new Item("example-project", 1).story();
        final Item outside = new Item("elsewhere", 9).field(FieldNames.STATUS, "Idea");
        final Item unnamed = new Item("Example-Lib", 3).field(FieldNames.STATUS, "Idea");
        final Item fine = new Item("example-lib", 2).field(FieldNames.STATUS, "Idea");
        story.sub(outside).sub(unnamed).sub(fine);

        final IssueMapping.Mapped mapped = read(story, outside, unnamed, fine);

        assertThat(mapped.issues())
                .as("only the issue of the project's repositories")
                .extracting(Issue::id)
                .containsExactly("example-lib#2");
        assertThat(mapped.faults())
                .as("each item left out, named by its repository and number")
                .containsExactly(
                        "Item elsewhere#9 lies outside the project's repositories and is left out",
                        "Item Example-Lib#3 lies outside the project's repositories and is left out");
        assertThat(mapped.stories().get(0).warnings())
                .as("the story warned once for its sub-issues outside the project")
                .containsExactly(Warning.issueOutsideProject());
    }

    @Test
    void aStoryWhoseOnlySubIssueLiesOutsideTheProjectSaysSo() {
        // Harm: a story is shown whole while one of its issues stands where the board cannot see.
        final Item story = new Item("example-project", 1).story();
        final Item outside = new Item("elsewhere", 9).field(FieldNames.STATUS, "Idea");
        story.sub(outside);

        final IssueMapping.Mapped mapped = read(story, outside);

        assertThat(mapped.faults())
                .as("the foreign item left out")
                .containsExactly(
                        "Item elsewhere#9 lies outside the project's repositories and is left out");
        assertThat(mapped.stories())
                .as("the story warned on its card and not whole")
                .extracting(Story::warnings, Story::issuesWhole)
                .containsExactly(
                        Tuple.tuple(
                                List.of(Warning.issueOutsideProject(), Warning.noState()), false));
    }

    @Test
    void anItemsLabelsAreReadInGitHubsOrderAndOneNoBoardCanShowIsLeftOut() {
        // Harm: a person's own label vanished from the board, or one that hides or turns text
        // reached the window, which shows labels as they are.
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .labeled("needs-design")
                        .labeled("a\u202Eb")
                        .labeled("usability");
        final Item issue =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Idea")
                        .labeled("x".repeat(1_001))
                        .labeled("tests")
                        .labeled("a\u0085b");
        final Item bare = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");

        final IssueMapping.Mapped mapped = read(story, issue, bare);

        assertThat(mapped.stories())
                .singleElement()
                .extracting(Story::labels)
                .isEqualTo(List.of("needs-design", "usability"));
        assertThat(mapped.issues())
                .extracting(Issue::id, Issue::labels)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#2", List.of("tests")),
                        Tuple.tuple("example-lib#3", List.of()));
    }

    @Test
    void aStoryKnownByItsIssueTypeAloneMapsAsAStoryAndALabelMakesNone() {
        // Harm: a story made by hand on GitHub, typed Story without the label, showed as an issue
        // held in Idea, and an issue labeled story vanished from the board as a story.
        final Item typed = new Item("example-project", 1).story();
        final Item labeled =
                new Item("example-project", 2).labeled("story").field(FieldNames.STATUS, "Idea");

        final IssueMapping.Mapped mapped = read(typed, labeled);

        assertThat(mapped.stories())
                .as("the typed story")
                .extracting(org.fuin.porelo.planner.store.Story::id)
                .containsExactly("example-project#1");
        assertThat(mapped.issues())
                .as("the labeled issue")
                .extracting(org.fuin.porelo.planner.store.Issue::id)
                .containsExactly("example-project#2");
        assertThat(mapped.faults()).as("neither is a fault").isEmpty();
    }

    @Test
    void anItemTypedStoryOutsideTheOwnRepositoryIsAWarnedIssueAndKeepsItsSubIssues() {
        // Harm: one issue typed Story by hand in another repository hides that issue and every
        // issue under it from the board, or shows as a story the board cannot hold.
        final Item own = new Item("example-project", 1).story();
        final Item typed = new Item("example-lib", 3).story();
        final Item under = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        typed.sub(under);

        final IssueMapping.Mapped mapped = read(own, typed, under);

        assertThat(mapped.issues())
                .as("the typed item as an issue, warned, and its sub-issue under it")
                .extracting(Issue::id, Issue::parent, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "example-lib#3",
                                null,
                                List.of(Warning.storyOutsideOwnRepository())),
                        Tuple.tuple("example-lib#4", "example-lib#3", List.of()));
        assertThat(mapped.stories()).extracting(Story::id).containsExactly("example-project#1");
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void aSubIssueOfASubIssueIsShownWithoutItsParentWhicheverOrderItsItemsCome() {
        // Harm: a tree deeper than the board holds hides every issue below its second level, and
        // the issues waiting on them.
        final Item story = new Item("example-project", 1).story();
        final Item issue = new Item("example-lib", 2).field(FieldNames.STATUS, "Idea");
        final Item part = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");
        final Item deep = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        final Item deeper = new Item("example-lib", 5).field(FieldNames.STATUS, "Idea");
        final Item waiting =
                new Item("example-lib", 6).field(FieldNames.STATUS, "Idea").blockedBy(deep);
        story.sub(issue).sub(waiting);
        issue.sub(part);
        part.sub(deep);
        deep.sub(deeper);

        final IssueMapping.Mapped mapped = read(deeper, deep, waiting, part, story, issue);

        assertThat(mapped.issues())
                .as("every issue shown, those below a sub-issue without their parent and warned")
                .extracting(Issue::id, Issue::parent, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#2", null, List.of()),
                        Tuple.tuple("example-lib#3", "example-lib#2", List.of()),
                        Tuple.tuple("example-lib#4", null, List.of(Warning.subIssueOfSubIssue())),
                        Tuple.tuple("example-lib#5", null, List.of(Warning.subIssueOfSubIssue())),
                        Tuple.tuple("example-lib#6", null, List.of()));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
        assertThat(mapped.stories().get(0).issuesWhole())
                .as("the story holds every issue it names")
                .isTrue();
    }

    @Test
    void anItemEditedByHandIntoWhatTheBoardCannotHoldIsShownWarned() {
        // Harm: one hand edit on GitHub hides an issue, or every issue that hangs on it, from
        // the board.
        final Item story = new Item("example-project", 1).story();
        final Item parent = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        final Item badState = new Item("example-lib", 6).field(FieldNames.STATUS, "Somewhere");
        final Item blocked =
                new Item("example-lib", 7).field(FieldNames.STATUS, "Idea").blockedBy(badState);
        final Item wrongRepository =
                new Item("example-project", 8).field(FieldNames.STATUS, "Idea");
        final Item fine = new Item("example-lib", 10).field(FieldNames.STATUS, "Idea");
        final Item again = new Item("example-lib", 10).field(FieldNames.STATUS, "Backlog");
        story.sub(parent).sub(blocked).sub(fine);
        parent.sub(wrongRepository);

        final IssueMapping.Mapped mapped =
                read(story, parent, badState, blocked, wrongRepository, fine, again);

        assertThat(mapped.issues())
                .as("every issue, warned where the board cannot hold it")
                .extracting(
                        Issue::id, Issue::state, Issue::parent, Issue::blockedBy, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#4", "Idea", null, List.of(), List.of()),
                        Tuple.tuple(
                                "example-lib#6",
                                "Somewhere",
                                null,
                                List.of(),
                                List.of(OFFERED_MOVE)),
                        Tuple.tuple(
                                "example-lib#7", "Idea", null, List.of("example-lib#6"), List.of()),
                        Tuple.tuple(
                                "example-project#8",
                                "Idea",
                                null,
                                List.of(),
                                List.of(Warning.parentInOtherRepository())),
                        Tuple.tuple(
                                "example-lib#10",
                                "Idea",
                                null,
                                List.of(),
                                List.of(Warning.idTwice())),
                        Tuple.tuple(
                                "example-lib#10",
                                "Backlog",
                                null,
                                List.of(),
                                List.of(Warning.idTwice())));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
        assertThat(mapped.stories().get(0).issuesWhole())
                .as("the story holds every issue it names")
                .isTrue();
    }

    @Test
    void anOpenIssueUnderAClosedStatusStandsInThatStateWarnedAndCountsAsDone() {
        // Harm: an issue shown in a state GitHub's board does not show it in, because GitHub's
        // open state was read over its Status; or one whose open state disagrees unseen.
        final Item story =
                new Item("example-project", 1).story().field(FieldNames.PRIORITY, "High");
        final Item reopened = new Item("example-lib", 2).field(FieldNames.STATUS, "Finished");
        final Item rejected = new Item("example-lib", 3).field(FieldNames.STATUS, "Rejected");
        final Item agreeing = new Item("example-lib", 4).field(FieldNames.STATUS, "Backlog");
        story.sub(reopened);

        final IssueMapping.Mapped mapped = read(story, reopened, rejected, agreeing);

        assertThat(mapped.issues())
                .as("each open one in the state its Status names, warned")
                .extracting(Issue::id, Issue::state, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "example-lib#2",
                                "Finished",
                                List.of(Warning.openUnderClosedState())),
                        Tuple.tuple(
                                "example-lib#3",
                                "Rejected",
                                List.of(Warning.openUnderClosedState())),
                        Tuple.tuple("example-lib#4", "Backlog", List.of()));
        assertThat(Warning.openUnderClosedState().holdsWork())
                .as("it holds nothing back")
                .isFalse();
        assertThat(mapped.stories())
                .as("its story follows it as done")
                .singleElement()
                .extracting(Story::state)
                .isEqualTo("Finished");
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void aClosedIssueStandsInTheStateItsStatusNamesWhateverGitHubClosedItFor() {
        // Harm: an issue shown Finished or Rejected by GitHub's close while its Status, which
        // GitHub's board shows, names another state; or work GitHub has closed under an open
        // state offered as open work unwarned.
        final Instant at = Instant.parse("2026-02-03T04:05:06Z");
        final Item building =
                new Item("example-lib", 1)
                        .field(FieldNames.STATUS, "Implementing")
                        .closedAs("completed", at);
        final Item unstated = new Item("example-lib", 2).closedAs(null, at);
        final Item done =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Finished")
                        .closedAs("notPlanned", at);
        final Item twin =
                new Item("example-lib", 4)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("DUPLICATE", at);
        final Item finishedAsRejected =
                new Item("example-lib", 5)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("completed", at);

        final IssueMapping.Mapped mapped = read(building, unstated, done, twin, finishedAsRejected);

        assertThat(mapped.issues())
                .as("each by its Status, warned only when closed under an open state")
                .extracting(Issue::id, Issue::state, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "example-lib#1",
                                "Implementing",
                                List.of(Warning.closedUnderOpenState())),
                        Tuple.tuple(
                                "example-lib#2", "Idea", List.of(Warning.closedUnderOpenState())),
                        Tuple.tuple("example-lib#3", "Finished", List.of()),
                        Tuple.tuple("example-lib#4", "Rejected", List.of()),
                        Tuple.tuple("example-lib#5", "Rejected", List.of()));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anIssueClosedUnderAnOpenStateHoldsItsWorkButNeitherAMoveNorAnEdit() {
        // Harm: work started on an issue a person or a merge closed on GitHub; or such an issue
        // that no move can set right, because its warning refuses the move too.
        final Item closed = new Item("example-lib", 1).field(FieldNames.STATUS, "Backlog").closed();
        final Item part = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog");
        closed.sub(part);

        final IssueMapping.Mapped mapped = read(closed, part);
        final Board board =
                new Board(
                        new Revision("r1"),
                        WORKFLOW,
                        mapped.stories(),
                        mapped.issues(),
                        CONFIG.repositories());

        assertThat(board.holdsWork("example-lib#1")).as("no work starts on it").isPresent();
        assertThat(board.holdsWork("example-lib#2")).as("nor on its sub-issue").isPresent();
        assertThat(board.holdsMove("example-lib#1")).as("a move may name it").isEmpty();
        assertThat(board.holdsEdit("example-lib#1")).as("an edit may name it").isEmpty();
        assertThat(board.issue("example-lib#1").orElseThrow().closedOnTracker())
                .as("told closed on its tracker")
                .isTrue();
    }

    @Test
    void aClosedIssueWhoseStatusIsOutsideTheWorkflowIsWarnedForThatAlone() {
        // Harm: an issue outside the workflow warned closed under an open state too, a second
        // holding warning that takes away the move offered to set its state right.
        final Item parked = new Item("example-lib", 1).field(FieldNames.STATUS, "Parked").closed();

        final IssueMapping.Mapped mapped = read(parked);

        assertThat(mapped.issues())
                .singleElement()
                .extracting(Issue::state, Issue::warnings)
                .containsExactly("Parked", List.of(OFFERED_MOVE));
    }

    @Test
    void anIssueUnderAStoryHasNoIssueAsItsParent() {
        // Harm: a story read as an issue's parent, which the board would take for a Porelo
        // sub-issue.
        final Item story = new Item("example-project", 1).story();
        final Item issue = new Item("example-lib", 2).field(FieldNames.STATUS, "Idea");
        story.sub(issue);

        assertThat(read(story, issue).issues().get(0).parent())
                .as("the parent of a story's issue")
                .isNull();
    }

    @Test
    void theFieldsWrittenForAnIssueReadBackAsTheSameIssue() {
        // Harm: a save that changes what it did not mean to, such as a size or a worker lost on the
        // way.
        final Issue issue =
                new Issue(
                        "example-lib#1",
                        "example-lib",
                        SECRET_TITLE,
                        "Backlog",
                        "S",
                        List.of(),
                        null,
                        URI.create("https://github.com/example-org/example-lib/issues/1"),
                        SECRET_BODY,
                        Worker.MANUAL,
                        Risk.SMALL,
                        null,
                        null,
                        "Low",
                        List.of(),
                        List.of());
        final Item item = new Item("example-lib", 1);
        IssueMapping.fields(MemoryTracker.PRIORITIES, issue, "Low", 4).forEach(item::field);

        assertThat(read(item).issues())
                .as("the issue read back, with GitHub's version of its item")
                .containsExactly(
                        issue.withVersion(ItemVersions.of(item.view()))
                                .withNames(
                                        new org.fuin.porelo.planner.store.ItemNames(
                                                "example-lib#0000000001",
                                                "#1",
                                                "example-org/example-lib#1")));
    }

    @Test
    void theFieldsWrittenForAStoryReadBackAsTheSameStory() {
        // Harm: a story's priority or size lost on a save.
        final Story story =
                new Story(
                        "example-project#1",
                        SECRET_TITLE,
                        "Idea",
                        "Low",
                        "L",
                        List.of(),
                        SECRET_BODY,
                        URI.create("https://github.com/example-org/example-project/issues/1"));
        final Item item = new Item("example-project", 1).story();
        IssueMapping.fields(MemoryTracker.PRIORITIES, story, 2).forEach(item::field);

        assertThat(read(item).stories())
                .as("the story read back, with GitHub's version of its item")
                .containsExactly(
                        story.withVersion(ItemVersions.of(item.view()))
                                .withNames(
                                        new org.fuin.porelo.planner.store.ItemNames(
                                                "example-project#0000000001",
                                                "#1",
                                                "example-org/example-project#1")));
    }

    @Test
    void aFaultNeverRepeatsWhatAPersonWroteOnGitHub() {
        // Harm: a private title or body shown in the log or to whoever reads the board's faults.
        final Item bad = new Item("example-lib", 1).field(FieldNames.STATUS, SECRET_TITLE + "\n");
        final Item tooLong =
                new Item("example-lib", 3).field(FieldNames.STATUS, SECRET_BODY.repeat(4));
        final Item badWorker =
                new Item("example-lib", 4)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.WORKER, SECRET_TITLE);
        final Item badSize =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.SIZE, SECRET_BODY);
        final Item accepted = new Item("example-lib", 5).field(FieldNames.STATUS, "Accepted");

        final IssueMapping.Mapped mapped = read(bad, tooLong, badWorker, badSize, accepted);
        final List<String> faults = mapped.faults();

        assertThat(String.join("\n", faults))
                .as("the faults' words")
                .doesNotContain(SECRET_TITLE)
                .doesNotContain(SECRET_BODY);
        assertThat(faults)
                .as("a Status outside the workflow is no fault, whatever it holds")
                .noneMatch(fault -> fault.contains("Status"));
        assertThat(mapped.issues())
                .as("each issue whose Status is outside the workflow warned instead")
                .filteredOn(
                        issue ->
                                issue.warnings().stream()
                                        .anyMatch(
                                                w ->
                                                        w.kind()
                                                                .equals(
                                                                        Warning
                                                                                .STATE_OUTSIDE_WORKFLOW)))
                .extracting(Issue::id)
                .containsExactlyInAnyOrder("example-lib#1", "example-lib#3", "example-lib#5");
    }

    @Test
    void anIssueListedUnderAlsoNeedsBelongsToTheSecondStoryToo() {
        // Harm: a story counted done, or started, while an issue it needs from another story is
        // not.
        final Item shared = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");
        final Item first = new Item("example-project", 1).story().sub(shared);
        final Item second =
                new Item("example-project", 2)
                        .story()
                        .body("Covers it.\n\n## Also needs\n\n- Example-Lib#3\n");
        final Item gone =
                new Item("example-project", 4)
                        .story()
                        .body("## Also needs\n\n- example-lib#3\n- example-lib#99\n");

        final IssueMapping.Mapped mapped = read(first, second, gone, shared);

        assertThat(mapped.stories())
                .as("each story with the issues it holds and those it also needs")
                .extracting(Story::id, Story::issues, Story::issuesWhole)
                .containsExactly(
                        Tuple.tuple("example-project#1", List.of("example-lib#3"), true),
                        Tuple.tuple("example-project#2", List.of("example-lib#3"), true),
                        Tuple.tuple("example-project#4", List.of("example-lib#3"), false));
        assertThat(mapped.stories())
                .as("the story whose line names no issue the board shows is warned")
                .extracting(Story::id, Story::warnings)
                .containsExactly(
                        Tuple.tuple("example-project#1", List.of()),
                        Tuple.tuple("example-project#2", List.of()),
                        Tuple.tuple("example-project#4", List.of(Warning.alsoNeedsNotOnBoard())));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void aNumberFieldSetByHandIsShownAsGitHubHoldsIt() {
        // Harm: a person's override of an issue's minutes replaced on the board by a sum of the
        // stage comments, named as a fault and written back over at the next save.
        final Item edited =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.MINUTES, "99")
                        .field(FieldNames.STAGES, "2");

        final IssueMapping.Mapped mapped = read(edited);

        assertThat(mapped.issues())
                .as("the minutes as the field holds them, with no warning")
                .extracting(Issue::minutes, Issue::warnings)
                .containsExactly(Tuple.tuple(99.0, List.of()));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void aStoryBodyTooLongToReadIsWarnedNotABoardThatFailsToLoad() {
        // Harm: one story edited by hand on GitHub keeps every person from seeing the board.
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .body("## Also needs\n\n" + "x".repeat(BodySections.LONGEST));

        final IssueMapping.Mapped mapped = read(story);

        assertThat(mapped.stories())
                .as("the story stays, its issues not known whole")
                .extracting(Story::id, Story::issuesWhole)
                .containsExactly(Tuple.tuple("example-project#1", false));
        assertThat(mapped.stories().get(0).warnings())
                .as("the story warned, its body not shown")
                .containsExactly(Warning.bodyTooLong(null), Warning.noState());
        assertThat(mapped.faults()).as("no fault").isEmpty();
        assertThat(mapped.stories().get(0).description())
                .as("the board holds no body beyond its bound")
                .isEmpty();
    }

    @Test
    void anIssueBodyBeyondTheBoundStaysOnTheBoardWithoutItsBody() {
        // Harm: a body of megabytes held and sent to the window on every look at the board.
        final Item issue =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .body(SECRET_BODY + "x".repeat(BodySections.LONGEST));

        final IssueMapping.Mapped mapped = read(issue);

        assertThat(mapped.issues())
                .as("the issue stays, without its body")
                .extracting(Issue::id, Issue::text)
                .containsExactly(Tuple.tuple("example-lib#3", ""));
        assertThat(mapped.issues().get(0).warnings())
                .as("the issue warned in fixed words, never its body's text")
                .containsExactly(Warning.bodyTooLong(null));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anIssueWhoseBodyCannotBeSplitIntoSectionsStaysOnTheBoardNamedWithWhatToRepair() {
        // Harm: a body whose sections a person must repair hides the issue, or no stage result
        // reaches it and nobody is told why.
        final Item unclear =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .body("Covers.\n\n## Plan\n\n```\n" + SECRET_BODY + "\n");

        final IssueMapping.Mapped mapped = read(unclear);

        assertThat(mapped.issues())
                .as("the issue on the board")
                .extracting(Issue::id)
                .containsExactly("example-lib#3");
        assertThat(mapped.faults())
                .as("the item named by its repository and number, with what to repair")
                .containsExactly(
                        "Item example-lib#3 has a body whose sections are unclear, so no stage"
                                + " result is written into it; repair: the code block opened in"
                                + " line 5 under Plan never closes");
    }

    @Test
    void aLineUnderAlsoNeedsThatNamesNoIssueOfTheProjectIsWarnedWithoutItsText() {
        // Harm: a story counted whole while a needed issue is unread, and a person's words in a
        // log.
        final Item shared = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .body("## Also needs\n\n- LB5\n- secret_words#1\n- example-lib#3\n");

        final IssueMapping.Mapped mapped = read(story, shared);

        assertThat(mapped.stories())
                .as("the issue named rightly is read, the story not whole")
                .extracting(Story::issues, Story::issuesWhole)
                .containsExactly(Tuple.tuple(List.of("example-lib#3"), false));
        assertThat(mapped.stories().get(0).warnings())
                .as("warned once on the story, its fixed words repeating no line")
                .containsExactly(Warning.alsoNeedsNotOnBoard());
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void aSubIssueIsWorkedAsItsParentAndStandsInItsParentsRepository() {
        // Harm: an agent sent to a manual issue's part, at a lower risk than the issue it belongs
        // to; or a part in another repository than its parent hidden from the board.
        final Item part = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        final Item parent =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.WORKER, "Manual")
                        .field(FieldNames.RISK, "harm")
                        .sub(part);
        final Item elsewhere = new Item("example-project", 6).field(FieldNames.STATUS, "Idea");
        final Item other =
                new Item("example-lib", 5).field(FieldNames.STATUS, "Idea").sub(elsewhere);

        final IssueMapping.Mapped mapped = read(parent, part, other, elsewhere);

        assertThat(mapped.issues())
                .as("the part worked as its parent, the one in another repository without it")
                .extracting(Issue::id, Issue::parent, Issue::worker, Issue::risk, Issue::warnings)
                .containsExactly(
                        Tuple.tuple("example-lib#3", null, Worker.MANUAL, Risk.HARM, List.of()),
                        Tuple.tuple(
                                "example-lib#4",
                                "example-lib#3",
                                Worker.MANUAL,
                                Risk.HARM,
                                List.of()),
                        Tuple.tuple("example-lib#5", null, Worker.AGENT, Risk.ORDINARY, List.of()),
                        Tuple.tuple(
                                "example-project#6",
                                null,
                                Worker.AGENT,
                                Risk.ORDINARY,
                                List.of(Warning.parentInOtherRepository())));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void aStoryUnderAnIssueOrWithAnUnknownSizeOrPriorityIsShownWarned() {
        // Harm: a story a person put under an issue, or gave a Size or Priority the planner does
        // not know, shown as if GitHub held it so, with no sign on its card.
        final Item parent = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .field(FieldNames.SIZE, "XXL")
                        .field(FieldNames.PRIORITY, "Unexpected");
        story.parent = parent.node();

        final IssueMapping.Mapped mapped = read(story, parent);

        assertThat(mapped.stories())
                .as("the story without a parent, a size or its priority, each warned")
                .extracting(Story::size, Story::priority, Story::warnings)
                .containsExactly(
                        Tuple.tuple(
                                null,
                                "Medium",
                                List.of(
                                        Warning.storyUnderIssue(),
                                        Warning.unknownPriority()
                                                .offering(
                                                        org.fuin.porelo.planner.store.Correction
                                                                .ofPriority(
                                                                        MemoryTracker.PRIORITIES
                                                                                .words())),
                                        Warning.unknownSize())));
        assertThat(Warning.storyUnderIssue().holdsWork()).as("work goes on").isFalse();
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anIssueWithASizeThePlannerDoesNotKnowIsShownWithoutOneAndWarned() {
        // Harm: an issue's Size set by hand to an option the planner lacks shown as having no
        // size, with no sign why on its card.
        final Item issue =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.SIZE, "XXL");

        final IssueMapping.Mapped mapped = read(issue);

        assertThat(mapped.issues())
                .extracting(Issue::size, Issue::warnings)
                .containsExactly(Tuple.tuple(null, List.of(Warning.unknownSize())));
        assertThat(Warning.unknownSize().holdsWork()).as("work goes on").isFalse();
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void aStoryWithASubIssueOutsideTheProjectOrNoPriorityIsWarned() {
        // Harm: a story shown whole and in its place while GitHub holds it otherwise, with no
        // sign on its card.
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .field(FieldNames.PRIORITY, "")
                        .subNode("elsewhere#9");

        final IssueMapping.Mapped mapped = read(story);

        assertThat(mapped.stories())
                .as("shown as Medium and not whole")
                .extracting(Story::priority, Story::issuesWhole)
                .containsExactly(Tuple.tuple("Medium", false));
        assertThat(mapped.stories().get(0).warnings())
                .as("both warned")
                .containsExactly(
                        Warning.issueOutsideProject(), Warning.noState(), Warning.noPriority());
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anOpenStoryNeverFollowsItsIssuesIntoAClose() {
        // Harm: a story shown Finished, its work taken for tested, while it is still open on
        // GitHub, or while an issue of it the board cannot see is still open.
        final Item partial =
                new Item("example-project", 1)
                        .story()
                        .field(FieldNames.PRIORITY, "High")
                        .subNode("elsewhere#9");
        final Item done =
                new Item("example-project", 2).field(FieldNames.STATUS, "Finished").closed();
        partial.sub(done);
        final Item whole =
                new Item("example-project", 3).story().field(FieldNames.PRIORITY, "High");
        final Item alsoDone =
                new Item("example-project", 4).field(FieldNames.STATUS, "Finished").closed();
        whole.sub(alsoDone);

        final IssueMapping.Mapped mapped =
                TrackerMapping.read(
                        java.util.stream.Stream.of(partial, done, whole, alsoDone)
                                .map(Item::view)
                                .toList(),
                        new ProjectConfig(
                                        URI.create("https://github.com"),
                                        "example-org",
                                        "c0ffee0",
                                        REVIEWED,
                                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                                List.of("example-project", "example-lib")),
                                        Map.of(),
                                        Map.of())
                                .withOptions(MemoryTracker.PRIORITIES),
                        RULED);

        assertThat(mapped.stories())
                .as("each open story waits in review, whole or not")
                .extracting(Story::id, Story::issuesWhole, Story::state)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-project#1", false, "Review"),
                        Tuple.tuple("example-project#3", true, "Review"));
    }

    @Test
    void anOpenStoryWithNoIssueLeftStandsInItsOwnStateBeforeBuilding() {
        // Harm: a story whose issues are all rejected, or that has none, shown in the workflow's
        // first state while its tracker, its page and a move of it say Backlog.
        final Item rejected =
                new Item("example-project", 1).story().field(FieldNames.STATUS, "Backlog");
        final Item dropped =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("notPlanned", Instant.parse("2026-02-03T04:05:06Z"));
        rejected.sub(dropped);
        final Item empty =
                new Item("example-project", 3).story().field(FieldNames.STATUS, "Backlog");
        final Item building =
                new Item("example-project", 4).story().field(FieldNames.STATUS, "Implementing");
        final Item unset = new Item("example-project", 5).story();
        // A story whose list is not whole may hold an issue the board does not see.
        final Item unseen =
                new Item("example-project", 6)
                        .story()
                        .field(FieldNames.STATUS, "Backlog")
                        .subNode("elsewhere#9");
        final Item droppedAlso =
                new Item("example-project", 7)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("notPlanned", Instant.parse("2026-02-03T04:05:06Z"));
        unseen.sub(droppedAlso);
        // A closed state is no state before building, so the story is told.
        final Item closing =
                new Item("example-project", 8).story().field(FieldNames.STATUS, "Rejected");

        final IssueMapping.Mapped mapped =
                TrackerMapping.read(
                        java.util.stream.Stream.of(
                                        rejected,
                                        dropped,
                                        empty,
                                        building,
                                        unset,
                                        unseen,
                                        droppedAlso,
                                        closing)
                                .map(Item::view)
                                .toList(),
                        new ProjectConfig(
                                        URI.create("https://github.com"),
                                        "example-org",
                                        "c0ffee0",
                                        REVIEWED,
                                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                                List.of("example-project", "example-lib")),
                                        Map.of(),
                                        Map.of())
                                .withOptions(MemoryTracker.PRIORITIES),
                        RULED);

        assertThat(mapped.stories())
                .as("the own state before building, else the first state, told when it is another")
                .extracting(
                        Story::id,
                        Story::state,
                        story -> story.warnings().contains(Warning.noState()))
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-project#1", "Backlog", false),
                        Tuple.tuple("example-project#3", "Backlog", false),
                        Tuple.tuple("example-project#4", "Idea", true),
                        Tuple.tuple("example-project#5", "Idea", false),
                        Tuple.tuple("example-project#6", "Idea", true),
                        Tuple.tuple("example-project#8", "Idea", true));
    }

    @Test
    void aStoryWhoseListIsInDoubtIsToldEvenWhenItsStatusIsTheFirstState() {
        // Harm: a story with an issue outside the project reads without a warning here, when its
        // stated state is the first.
        final Item story =
                new Item("example-project", 1)
                        .story()
                        .field(FieldNames.STATUS, "Idea")
                        .subNode("elsewhere#9");

        final IssueMapping.Mapped mapped = read(story);

        assertThat(mapped.stories().get(0).warnings()).contains(Warning.noState());
    }

    @Test
    void theReadAndTheWriteSideAgreeWhichStoryHasNoIssueLeft() {
        // Harm: a story shown in its own state that a move then refuses, or one moved by its own
        // state that the board shows in the state of an issue.
        final Item rejected =
                new Item("example-project", 1).story().field(FieldNames.STATUS, "Backlog");
        final Item dropped =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("notPlanned", Instant.parse("2026-02-03T04:05:06Z"));
        rejected.sub(dropped);
        final Item empty =
                new Item("example-project", 3).story().field(FieldNames.STATUS, "Backlog");
        final Item unseen =
                new Item("example-project", 4)
                        .story()
                        .field(FieldNames.STATUS, "Backlog")
                        .subNode("elsewhere#9");
        final Item droppedAlso =
                new Item("example-project", 5)
                        .field(FieldNames.STATUS, "Rejected")
                        .closedAs("notPlanned", Instant.parse("2026-02-03T04:05:06Z"));
        unseen.sub(droppedAlso);
        final Item left =
                new Item("example-project", 6).story().field(FieldNames.STATUS, "Backlog");
        final Item reviewing = new Item("example-project", 7).field(FieldNames.STATUS, "Review");
        left.sub(reviewing);
        final ProjectConfig config =
                new ProjectConfig(
                                URI.create("https://github.com"),
                                "example-org",
                                "c0ffee0",
                                REVIEWED,
                                org.fuin.porelo.planner.store.ProjectRepository.named(
                                        List.of("example-project", "example-lib")),
                                Map.of(),
                                Map.of())
                        .withOptions(MemoryTracker.PRIORITIES);

        final IssueMapping.Mapped mapped =
                TrackerMapping.read(
                        java.util.stream.Stream.of(
                                        rejected,
                                        dropped,
                                        empty,
                                        unseen,
                                        droppedAlso,
                                        left,
                                        reviewing)
                                .map(Item::view)
                                .toList(),
                        config,
                        RULED);
        final org.fuin.porelo.planner.store.Board board =
                new org.fuin.porelo.planner.store.Board(
                        new org.fuin.porelo.planner.store.Revision("r"),
                        REVIEWED,
                        mapped.stories(),
                        mapped.issues(),
                        config.repositories(),
                        List.of());

        assertThat(mapped.stories())
                .as("the stories the read side shows in their own state, as the write side says")
                .extracting(Story::id, Story::state, story -> board.noIssueLeft(story.id()))
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-project#1", "Backlog", true),
                        Tuple.tuple("example-project#3", "Backlog", true),
                        Tuple.tuple("example-project#4", "Idea", false),
                        Tuple.tuple("example-project#6", "Review", false));
    }

    @Test
    void theBoardIsOrderedByThePriorityAndRankWrittenToTheFields() {
        // Harm: work started in another order than the person set, after a priority or rank is
        // saved.
        final List<Item> items = new ArrayList<>();
        int number = 1;
        for (final String[] given :
                List.of(
                        new String[] {"Low", "1"},
                        new String[] {"High", "7"},
                        new String[] {"High", "2"},
                        new String[] {"Medium", "1"},
                        new String[] {"Highest", "8"})) {
            final Issue issue =
                    new Issue(
                            "example-lib#" + number,
                            "example-lib",
                            SECRET_TITLE,
                            "Idea",
                            null,
                            List.of(),
                            null,
                            null,
                            SECRET_BODY,
                            Worker.AGENT,
                            Risk.ORDINARY);
            final Item item = new Item("example-lib", number++);
            IssueMapping.fields(
                            MemoryTracker.PRIORITIES, issue, given[0], Integer.parseInt(given[1]))
                    .forEach(item::field);
            items.add(item);
        }

        assertThat(read(items.toArray(Item[]::new)).issues())
                .as("by priority, then by rank")
                .extracting(Issue::id)
                .containsExactly(
                        "example-lib#5",
                        "example-lib#3",
                        "example-lib#2",
                        "example-lib#4",
                        "example-lib#1");
    }

    @Test
    void itemsOfEqualPriorityAndRankShowInTheOrderOfTheirNumbers() {
        // Harm: two stories of one rank swap places between reads, so a person's list jumps.
        final List<Item> items = new ArrayList<>();
        for (final int number : List.of(10, 2, 9)) {
            items.add(
                    new Item("example-project", number)
                            .story()
                            .field(FieldNames.PRIORITY, "High")
                            .field(FieldNames.RANK, "3"));
        }

        assertThat(read(items.toArray(Item[]::new)).stories())
                .as("equal ranks by number, not by text")
                .extracting(Story::id)
                .containsExactly("example-project#2", "example-project#9", "example-project#10");
    }

    @Test
    void anArchivedItemIsNotOnTheBoardAndItsSubIssueIsShownWithoutIt() {
        // Harm: an archived issue shown as open work, or its part hidden with it or shown under a
        // parent the board does not hold.
        final Item archived =
                new Item("example-lib", 1).field(FieldNames.STATUS, "Idea").archived();
        final Item part = new Item("example-lib", 2).field(FieldNames.STATUS, "Idea");
        archived.sub(part);
        final Item live = new Item("example-lib", 3).field(FieldNames.STATUS, "Idea");

        final IssueMapping.Mapped mapped = read(archived, part, live);

        assertThat(mapped.issues())
                .as("the live items, the part without its archived parent and warned")
                .extracting(Issue::id, Issue::parent, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-lib#2",
                                null,
                                List.of(Warning.parentArchived("example-lib#1"))),
                        Tuple.tuple("example-lib#3", null, List.of()));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void anIssueUnderAnArchivedStoryIsWarnedOfItAndNotAsUnderNone() {
        // Harm: an issue left open under a story its tracker archived is shown without a word, so
        // nobody sees why it stands in no story.
        final Item story = new Item("example-project", 1).story().closed().archived();
        final Item left = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog");
        story.sub(left);

        final IssueMapping.Mapped mapped = read(story, left);

        assertThat(mapped.stories()).as("the archived story is not shown").isEmpty();
        assertThat(mapped.issues())
                .as("the issue, no longer under it and warned")
                .extracting(Issue::id, Issue::parent, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-lib#2",
                                null,
                                List.of(Warning.parentArchived("example-project#1"))));
    }

    @Test
    void aParentTheItemsLackIsToldArchivedOnlyWhereAReadSaidSo() {
        // Harm: a parent removed from the project, or one that could not be read, told as archived,
        // so an issue is closed under a parent the planner cannot see.
        final Item left = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog");
        left.parent = "example-project#1";
        for (final Map<String, Boolean> told :
                List.of(
                        Map.of("example-project#1", true),
                        Map.of("example-project#1", false),
                        Map.<String, Boolean>of())) {
            final boolean archived = told.containsValue(true);
            assertThat(
                            TrackerMapping.readPlaced(
                                            List.of(left.view()),
                                            java.util.Set.of(),
                                            CONFIG,
                                            FIRST_OPEN,
                                            Map.of(),
                                            told)
                                    .mapped()
                                    .issues())
                    .as("told " + told)
                    .singleElement()
                    .extracting(Issue::warnings)
                    .isEqualTo(
                            List.of(
                                    archived
                                            ? Warning.parentArchived("example-project#1")
                                            : Warning.parentOutsideProject()));
        }
    }

    @Test
    void anIssueBlockedByAClosedArchivedIssueWaitsOnItAsDoneAndIsNotHeld() {
        // Harm: GitHub archives a finished, closed issue on its own, and every issue it blocked is
        // held for good, while a closed blocker outside the project would have let it start.
        final Item done =
                new Item("example-lib", 3).field(FieldNames.STATUS, "Finished").closed().archived();
        final Item blocked =
                new Item("example-lib", 4).field(FieldNames.STATUS, "Backlog").blockedBy(done);

        final IssueMapping.Mapped mapped = read(done, blocked);

        assertThat(mapped.issues())
                .as("the blocked issue, unwarned, waiting on its blocker as done")
                .extracting(Issue::id, Issue::blockedBy, Issue::waitsOn, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-lib#4",
                                List.of(),
                                List.of(
                                        new Wait(
                                                "example-lib#3",
                                                true,
                                                URI.create(
                                                        "https://github.com/example-org/example-lib/issues/3"))),
                                List.of()));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void anIssueBlockedByAnOpenArchivedIssueIsShownWithoutThatBlockerAndHeld() {
        // Harm: an issue blocked by open work someone archived starts as if that work were done.
        final Item open = new Item("example-lib", 3).field(FieldNames.STATUS, "Backlog").archived();
        final Item blocked =
                new Item("example-lib", 4).field(FieldNames.STATUS, "Backlog").blockedBy(open);

        final IssueMapping.Mapped mapped = read(open, blocked);

        assertThat(mapped.issues())
                .as("the blocked issue without the link, warned, and no wait")
                .extracting(Issue::id, Issue::blockedBy, Issue::waitsOn, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-lib#4",
                                List.of(),
                                List.of(),
                                List.of(Warning.dependsOnUnplaced())));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void anIssueBlockedByAnIssueOutsideTheProjectStandsOnTheBoardWaitingOnIt() {
        // Harm: an issue waiting on another repository's vanishes from the board with everything
        // under it and everything blocked by it, so nobody sees the work at all.
        final Item story = new Item("example-project", 1).story();
        final Item blocked =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .blockedByElsewhere("other-org/elsewhere#7", "other-org/elsewhere", 7)
                        .blockedByElsewhere("other-org/elsewhere#8", "other-org/elsewhere", 8);
        final Item part = new Item("example-lib", 3).field(FieldNames.STATUS, "Backlog");
        final Item after =
                new Item("example-lib", 4).field(FieldNames.STATUS, "Backlog").blockedBy(blocked);
        story.sub(blocked).sub(after);
        blocked.sub(part);

        final IssueMapping.Mapped mapped =
                read(
                        Map.of(
                                "other-org/elsewhere#7",
                                        new Waited(
                                                URI.create(
                                                        "https://github.com/other-org/elsewhere/issues/7"),
                                                false),
                                "other-org/elsewhere#8",
                                        new Waited(
                                                URI.create(
                                                        "https://github.com/other-org/elsewhere/issues/8"),
                                                true)),
                        story,
                        blocked,
                        part,
                        after);

        assertThat(mapped.faults()).as("no fault for a wait").isEmpty();
        assertThat(mapped.issues())
                .as("the waiting issue, its part and the issue blocked by it")
                .extracting(Issue::id)
                .containsExactlyInAnyOrder("example-lib#2", "example-lib#3", "example-lib#4");
        final Issue waiting =
                mapped.issues().stream()
                        .filter(i -> i.id().equals("example-lib#2"))
                        .findFirst()
                        .orElseThrow();
        assertThat(waiting.blockedBy()).as("no blocker of the board").isEmpty();
        assertThat(waiting.warnings()).as("a wait, never a fault or a warning").isEmpty();
        assertThat(waiting.waitsOn())
                .as("each wait, open and done, with its link")
                .containsExactly(
                        new Wait(
                                "other-org/elsewhere#7",
                                false,
                                URI.create("https://github.com/other-org/elsewhere/issues/7")),
                        new Wait(
                                "other-org/elsewhere#8",
                                true,
                                URI.create("https://github.com/other-org/elsewhere/issues/8")));
        assertThat(
                        mapped.issues().stream()
                                .filter(i -> i.id().equals("example-lib#4"))
                                .findFirst()
                                .orElseThrow()
                                .blockedBy())
                .as("the issue blocked by the waiting one keeps it as its board blocker")
                .containsExactly("example-lib#2");
    }

    @Test
    void aWaitWhoseStateWasNotReadIsNotKnownDoneAndOneGitHubNamesBadlyIsNotReadable() {
        // Harm: a wait the person's token cannot read taken as done, so its issue is offered.
        final Item blocked =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .blockedByElsewhere("other-org/private#7", "other-org/private", 7)
                        .blockedByElsewhere("no owner#3", "no owner", 3);

        final IssueMapping.Mapped mapped =
                read(
                        Map.of(
                                "other-org/private#7",
                                new Waited(
                                        URI.create("https://github.com/other-org/private/issues/7"),
                                        null)),
                        blocked);

        assertThat(mapped.issues().getFirst().waitsOn())
                .as("the unread state unknown, the odd name not readable")
                .containsExactly(
                        new Wait(
                                "other-org/private#7",
                                null,
                                URI.create("https://github.com/other-org/private/issues/7")),
                        Wait.unreadable());
    }

    @Test
    void anIssueBlockedByAStoryIsShownWithoutThatBlockerAndHeld() {
        // Harm: an issue a person blocked by a story vanishes with everything under it; or the
        // story is taken as a wait, so the issue waits on a whole story's issues unseen.
        final Item story = new Item("example-project", 1).story();
        final Item blocked =
                new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog").blockedBy(story);
        final Item part = new Item("example-lib", 3).field(FieldNames.STATUS, "Backlog");
        blocked.sub(part);

        final IssueMapping.Mapped mapped = read(story, blocked, part);

        assertThat(mapped.issues())
                .as("the issue without the story as a blocker, warned, and its part under it")
                .extracting(
                        Issue::id, Issue::parent, Issue::blockedBy, Issue::waitsOn, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-lib#2",
                                null,
                                List.of(),
                                List.of(),
                                List.of(Warning.blockedByStory())),
                        Tuple.tuple(
                                "example-lib#3", "example-lib#2", List.of(), List.of(), List.of()));
        assertThat(Warning.blockedByStory().holdsWork()).as("no work starts on it").isTrue();
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void anIssueWhoseStatusTheWorkflowDoesNotHoldStandsUnderItsStoryWarned() {
        // Harm: an issue a person set to a Status the workflow lacks leaves its story for a list
        // of its own, so the story is judged without it and the window shows it apart.
        final Item story = new Item("example-project", 1).story();
        final Item accepted =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Accepted")
                        .field(FieldNames.WORKER, "Manual");
        final Item none = new Item("example-lib", 3);
        final Item fine = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        story.sub(accepted).sub(fine);

        final IssueMapping.Mapped mapped = read(story, accepted, none, fine);

        assertThat(mapped.issues())
                .as("every issue on the board, one without a Status in the first state")
                .extracting(Issue::id, Issue::state, Issue::worker, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "example-lib#2", "Accepted", Worker.MANUAL, List.of(OFFERED_MOVE)),
                        Tuple.tuple("example-lib#3", "Idea", Worker.AGENT, List.of()),
                        Tuple.tuple("example-lib#4", "Idea", Worker.AGENT, List.of()));
        assertThat(mapped.stories())
                .as("the issue under its story")
                .singleElement()
                .extracting(Story::issues)
                .isEqualTo(List.of("example-lib#2", "example-lib#4"));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void aCopyOfAnIdNamedTwiceWhoseStatusIsOutsideTheWorkflowLeavesTheBoardReadable() {
        // Harm: one copy of a twice-named issue set to a Status the workflow lacks makes the
        // whole board unreadable, so no story or issue of the project is shown.
        final Item somewhere = new Item("example-lib", 2).field(FieldNames.STATUS, "Somewhere");
        final Item idea = new Item("example-lib", 2).field(FieldNames.STATUS, "Idea");

        final IssueMapping.Mapped mapped = read(somewhere, idea);

        assertThat(mapped.issues())
                .as("both copies, the one outside the workflow warned for that too")
                .extracting(Issue::state, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple(
                                "Somewhere",
                                List.of(Warning.idTwice(), Warning.stateOutsideWorkflow())),
                        Tuple.tuple("Idea", List.of(Warning.idTwice())));
        assertThat(
                        new Board(
                                        new Revision("r"),
                                        WORKFLOW,
                                        mapped.stories(),
                                        mapped.issues(),
                                        CONFIG.repositories(),
                                        mapped.faults(),
                                        true)
                                .issues())
                .as("the board built")
                .hasSize(2);
    }

    @Test
    void aStoryIsNeverFinishedByItsIssuesWhileOneOfThemStandsOutsideTheWorkflow() {
        // Harm: a story shows as finished over an issue in doubt, which a person's own move to
        // Finished is refused for, or one whose issues all stand outside the workflow shows in
        // the first state here and as having none on a Git board.
        final Item finishing = new Item("example-project", 1).story();
        final Item done = new Item("example-lib", 2).field(FieldNames.STATUS, "Finished");
        final Item accepted = new Item("example-lib", 3).field(FieldNames.STATUS, "Accepted");
        finishing.sub(done).sub(accepted);
        final Item lost = new Item("example-project", 4).story();
        final Item parked = new Item("example-lib", 5).field(FieldNames.STATUS, "Parked");
        lost.sub(parked);
        final Item open = new Item("example-project", 6).story();
        final Item backlog = new Item("example-lib", 7).field(FieldNames.STATUS, "Backlog");
        final Item elsewhere = new Item("example-lib", 8).field(FieldNames.STATUS, "Accepted");
        open.sub(backlog).sub(elsewhere);

        final IssueMapping.Mapped mapped =
                read(finishing, done, accepted, lost, parked, open, backlog, elsewhere);

        assertThat(mapped.stories())
                .as("the first state while one is in doubt, told, an open one still told")
                .extracting(Story::id, Story::state, Story::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-project#1", "Idea", List.of(Warning.noState())),
                        Tuple.tuple("example-project#4", "Idea", List.of(Warning.noState())),
                        Tuple.tuple("example-project#6", "Backlog", List.of()));
    }

    @Test
    void anIssueUnderAParentOutsideTheWorkflowIsWorkedAsItsParentAndStandsUnderIt() {
        // Harm: a sub-issue moved by hand into a working state an agent's parent enters only by
        // work, or moved open under a parent closed in the same batch.
        final Item parent =
                new Item("example-lib", 1)
                        .field(FieldNames.STATUS, "Accepted")
                        .field(FieldNames.WORKER, "Agent");
        final Item sub =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Accepted")
                        .field(FieldNames.WORKER, "Manual");
        parent.sub(sub);

        assertThat(read(parent, sub).issues())
                .as("the sub-issue under its parent, with its parent's worker")
                .filteredOn(issue -> issue.id().equals("example-lib#2"))
                .singleElement()
                .extracting(Issue::parent, Issue::worker)
                .containsExactly("example-lib#1", Worker.AGENT);
    }

    @Test
    void anIssueOutsideTheWorkflowStandsOnTheBoardWarnedForItAndForEachOtherFault() {
        // Harm: an issue outside the workflow that the board cannot hold for another reason too
        // is hidden; or it is offered for a move back that the next read refuses again.
        final Item story = new Item("example-project", 10).story();
        final Item blockedElsewhere =
                new Item("example-lib", 1).field(FieldNames.STATUS, "Accepted").blockedBy(story);
        final Item otherRepository =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.WORKER, "Manual");
        final Item crossing = new Item("example-lib", 3).field(FieldNames.STATUS, "Accepted");
        otherRepository.sub(crossing);
        final Item top = new Item("example-lib", 4).field(FieldNames.STATUS, "Idea");
        final Item middle = new Item("example-lib", 5).field(FieldNames.STATUS, "Idea");
        final Item deep = new Item("example-lib", 6).field(FieldNames.STATUS, "Accepted");
        top.sub(middle);
        middle.sub(deep);
        final Item blockedByStory =
                new Item("example-lib", 7).field(FieldNames.STATUS, "Idea").blockedBy(story);
        final Item waiting =
                new Item("example-lib", 8)
                        .field(FieldNames.STATUS, "Accepted")
                        .blockedBy(blockedByStory);
        final Item orphan = new Item("example-lib", 9).field(FieldNames.STATUS, "Accepted");
        orphan.parent = "elsewhere#7";

        final IssueMapping.Mapped mapped =
                read(
                        story,
                        blockedElsewhere,
                        otherRepository,
                        crossing,
                        top,
                        middle,
                        deep,
                        blockedByStory,
                        waiting,
                        orphan);

        final Warning outside = Warning.stateOutsideWorkflow();
        assertThat(mapped.issues())
                .as("each warned issue on the board, outside the workflow warned too")
                .filteredOn(issue -> !issue.warnings().isEmpty())
                .extracting(Issue::id, Issue::warnings)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#1", List.of(Warning.blockedByStory(), outside)),
                        Tuple.tuple(
                                "example-lib#3",
                                List.of(Warning.parentInOtherRepository(), outside)),
                        Tuple.tuple(
                                "example-lib#6", List.of(Warning.subIssueOfSubIssue(), outside)),
                        Tuple.tuple("example-lib#7", List.of(Warning.blockedByStory())),
                        Tuple.tuple("example-lib#8", List.of(OFFERED_MOVE)),
                        Tuple.tuple(
                                "example-lib#9", List.of(Warning.parentOutsideProject(), outside)));
        assertThat(mapped.faults()).as("nothing left out").isEmpty();
    }

    @Test
    void anIssuesTokensAreReadFromTheirFieldAndOneMissingOrUnreadableIsUnknown() {
        // Harm: an issue nobody measured counts as one that cost no tokens, and lowers the figure
        // every estimate is made on.
        final Item known =
                new Item("example-lib", 1)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.TOKENS, "300");
        final Item missing = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog");
        final Item unreadable =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.TOKENS, "1.5");

        assertThat(read(known, missing, unreadable).issues())
                .as("only the sound one is known")
                .extracting(Issue::id, Issue::tokens)
                .containsExactly(
                        Tuple.tuple("example-lib#1", 300.0),
                        Tuple.tuple("example-lib#2", null),
                        Tuple.tuple("example-lib#3", null));
    }

    @Test
    void aStageSumFieldOutOfItsBoundsIsWarnedByNameThoughTheBoardShowsItNot() {
        // Harm: a VM minutes, Tokens or Stages set by hand to what no stage can add to, with no
        // sign on the card until a stage's save is refused over it.
        final Item fine =
                new Item("example-lib", 1)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.VM_MINUTES, "3")
                        .field(FieldNames.TOKENS, "300")
                        .field(FieldNames.STAGES, "2");
        final Item bad =
                new Item("example-lib", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.VM_MINUTES, "-1")
                        .field(FieldNames.TOKENS, "1.5")
                        .field(FieldNames.STAGES, "1e300");

        final IssueMapping.Mapped mapped = read(fine, bad);

        assertThat(mapped.issues())
                .as("each field out of its bounds warned by its name")
                .extracting(Issue::id, Issue::warnings)
                .containsExactly(
                        Tuple.tuple("example-lib#1", List.of()),
                        Tuple.tuple(
                                "example-lib#2",
                                List.of(
                                        Warning.unreadableNumber(FieldNames.VM_MINUTES),
                                        Warning.unreadableNumber(FieldNames.TOKENS),
                                        Warning.unreadableNumber(FieldNames.STAGES))));
    }

    @Test
    void anIssuesEstimateAndMinutesAreReadFromTheirFieldsAndAnUnreadableOneIsWarned() {
        // Harm: minutes left from another figure than GitHub holds, or a bad one taken silently.
        final Item story = new Item("example-project", 1).story();
        final Item estimated =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.ESTIMATE, "32.5")
                        .field(FieldNames.MINUTES, "12");
        final Item bad =
                new Item("example-project", 3)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.ESTIMATE, SECRET_BODY);
        final Item none = new Item("example-project", 4).field(FieldNames.STATUS, "Backlog");
        story.sub(estimated).sub(bad).sub(none);

        final IssueMapping.Mapped mapped = read(story, estimated, bad, none);

        assertThat(mapped.issues())
                .as("each issue's estimate and minutes")
                .extracting(Issue::id, Issue::estimate, Issue::minutes)
                .containsExactly(
                        Tuple.tuple("example-project#2", 32.5, 12.0),
                        Tuple.tuple("example-project#3", null, null),
                        Tuple.tuple("example-project#4", null, null));
        assertThat(mapped.issues())
                .as("the unreadable estimate warned in fixed words, never its value")
                .extracting(Issue::id, Issue::warnings)
                .containsExactly(
                        Tuple.tuple("example-project#2", List.of()),
                        Tuple.tuple(
                                "example-project#3",
                                List.of(Warning.unreadableNumber(FieldNames.ESTIMATE))),
                        Tuple.tuple("example-project#4", List.of()));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anEstimateOrMinutesOutOfRangeIsWarnedAndReadAsNone() {
        // Harm: one huge figure on GitHub overflows the sums and fails every stories read.
        final Item story = new Item("example-project", 1).story();
        final Item huge =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.ESTIMATE, "1e308")
                        .field(FieldNames.MINUTES, "-3");
        final Item zero =
                new Item("example-project", 3)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.ESTIMATE, "0");
        story.sub(huge).sub(zero);

        final IssueMapping.Mapped mapped = read(story, huge, zero);

        assertThat(mapped.issues())
                .as("no figure out of its range is taken")
                .extracting(Issue::estimate, Issue::minutes)
                .containsOnly(Tuple.tuple(null, null));
        assertThat(mapped.issues())
                .as("each field warned on its card, by its name")
                .extracting(Issue::warnings)
                .containsExactly(
                        List.of(
                                Warning.unreadableNumber(FieldNames.ESTIMATE),
                                Warning.unreadableNumber(FieldNames.MINUTES)),
                        List.of(Warning.unreadableNumber(FieldNames.ESTIMATE)));
        assertThat(Warning.unreadableNumber(FieldNames.MINUTES).holdsWork())
                .as("work goes on")
                .isFalse();
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anIssuesPriorityIsReadFromItsFieldAndAnUnknownOneIsWarnedAndReadAsNone() {
        // Harm: a story's rank judged against a priority GitHub does not hold, or a bad one
        // taken silently.
        final Item story = new Item("example-project", 1).story();
        final Item high =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.PRIORITY, "High");
        final Item unknown =
                new Item("example-project", 3)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.PRIORITY, SECRET_BODY);
        final Item none = new Item("example-project", 4).field(FieldNames.STATUS, "Backlog");
        story.sub(high).sub(unknown).sub(none);

        final IssueMapping.Mapped mapped = read(story, high, unknown, none);

        assertThat(mapped.issues())
                .as("each issue's priority")
                .extracting(Issue::id, Issue::priority)
                .containsExactly(
                        Tuple.tuple("example-project#2", "High"),
                        Tuple.tuple("example-project#3", null),
                        Tuple.tuple("example-project#4", null));
        assertThat(mapped.issues())
                .as("the unknown priority warned in fixed words, never its value; none is no sign")
                .extracting(Issue::id, Issue::warnings)
                .containsExactly(
                        Tuple.tuple("example-project#2", List.of()),
                        Tuple.tuple("example-project#3", List.of(Warning.unknownPriority())),
                        Tuple.tuple("example-project#4", List.of()));
        assertThat(mapped.faults()).as("no fault").isEmpty();
    }

    @Test
    void anUnknownWorkerOrRiskIsWarnedOnItsIssueAndNamedNowhereElse() {
        // Harm: an issue a person gave a Worker or Risk the planner does not know is proposed to
        // an agent under ordinary care, with nothing on its card to say so.
        final Item story = new Item("example-project", 1).story();
        final Item worker =
                new Item("example-project", 2)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.WORKER, SECRET_TITLE);
        final Item risk =
                new Item("example-project", 3)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.RISK, "Harm");
        final Item known =
                new Item("example-project", 4)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.WORKER, "Manual")
                        .field(FieldNames.RISK, "harm");
        story.sub(worker).sub(risk).sub(known);

        final IssueMapping.Mapped mapped = read(story, worker, risk, known);

        assertThat(mapped.issues())
                .as(
                        "each issue shown, an unknown worker as an agent's, an unknown risk at the most care, and warned")
                .extracting(Issue::id, Issue::worker, Issue::risk, Issue::warnings)
                .containsExactly(
                        Tuple.tuple(
                                "example-project#2",
                                Worker.AGENT,
                                Risk.ORDINARY,
                                List.of(Warning.unknownWorker())),
                        Tuple.tuple(
                                "example-project#3",
                                Worker.AGENT,
                                Risk.HARM,
                                List.of(Warning.unknownRisk())),
                        Tuple.tuple("example-project#4", Worker.MANUAL, Risk.HARM, List.of()));
        assertThat(mapped.faults()).as("the item carries it, not the project").isEmpty();
    }

    @Test
    void anIssuesPriorityStaysThroughItsStagesSumAndItsParentsWorker() {
        // Harm: a priority dropped on the way, so a story is judged against issues without one.
        final Item part =
                new Item("example-lib", 4)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.PRIORITY, "Urgent");
        final Item parent =
                new Item("example-lib", 3)
                        .field(FieldNames.STATUS, "Idea")
                        .field(FieldNames.WORKER, "Manual")
                        .field(FieldNames.PRIORITY, "Low")
                        .field(FieldNames.MINUTES, "10")
                        .field(FieldNames.STAGES, "1")
                        .sub(part);

        final IssueMapping.Mapped mapped = read(parent, part);

        assertThat(mapped.issues())
                .as("the summed parent and its part, worked as the parent, each with its own")
                .extracting(Issue::id, Issue::minutes, Issue::worker, Issue::priority)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("example-lib#3", 10.0, Worker.MANUAL, "Low"),
                        Tuple.tuple("example-lib#4", null, Worker.MANUAL, "Highest"));
    }

    private static org.fuin.porelo.planner.store.Version versionOf(
            final IssueMapping.Mapped mapped, final String id) {
        return java.util.stream.Stream.concat(
                        mapped.issues().stream()
                                .filter(i -> i.id().equals(id))
                                .map(org.fuin.porelo.planner.store.Issue::version),
                        mapped.stories().stream()
                                .filter(s -> s.id().equals(id))
                                .map(org.fuin.porelo.planner.store.Story::version))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void anItemsVersionChangesWithItsOwnStateOnly() {
        // Harm: a write to one item is refused because another changed, or let through over a
        // change to the item itself.
        final Item story = new Item("example-project", 1).story();
        final Item first = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog");
        final Item second =
                new Item("example-lib", 3).field(FieldNames.STATUS, "Backlog").blockedBy(first);
        story.sub(first).sub(second);
        final IssueMapping.Mapped before = read(story, first, second);
        assertThat(versionOf(read(story, first, second), "example-lib#2"))
                .as("the same item read again")
                .isEqualTo(versionOf(before, "example-lib#2"));

        first.field(FieldNames.STATUS, "Implementing");
        final IssueMapping.Mapped after = read(story, first, second);

        assertThat(versionOf(after, "example-lib#2"))
                .as("the issue that moved")
                .isNotEqualTo(versionOf(before, "example-lib#2"));
        assertThat(versionOf(after, "example-lib#3"))
                .as("the issue its blocker moved")
                .isEqualTo(versionOf(before, "example-lib#3"));
        assertThat(versionOf(after, "example-project#1"))
                .as("the story whose state follows its issues")
                .isEqualTo(versionOf(before, "example-project#1"));

        story.field(FieldNames.PRIORITY, "Urgent");
        assertThat(versionOf(read(story, first, second), "example-project#1"))
                .as("the story whose own priority changed")
                .isNotEqualTo(versionOf(before, "example-project#1"));
    }

    @Test
    void whenGitHubLastTouchedAnItemIsNoPartOfItsVersion() {
        // Harm: a comment, which moves an issue's updatedAt, refuses every write to it.
        final ItemView view = new Item("example-lib", 2).field(FieldNames.STATUS, "Backlog").view();
        final ItemView touched =
                new ItemView(
                        view.itemId(),
                        view.issueId(),
                        view.repository(),
                        view.names(),
                        view.title(),
                        view.body(),
                        view.open(),
                        view.stateReason(),
                        view.fields(),
                        view.labels(),
                        view.parentIssueId(),
                        view.subIssueIds(),
                        view.blockedByIds(),
                        view.link(),
                        view.updatedAt().plusSeconds(3600),
                        view.archived(),
                        view.blockers(),
                        view.unseenBlockers(),
                        view.issueType(),
                        view.closedAt());

        assertThat(ItemVersions.of(touched)).isEqualTo(ItemVersions.of(view));
        assertThat(
                        ItemVersions.of(
                                new Item("example-lib", 2)
                                        .blockedByNode("I_b")
                                        .blockedByNode("I_a")
                                        .view()))
                .as("its blockers in another order, which GitHub does not keep")
                .isEqualTo(
                        ItemVersions.of(
                                new Item("example-lib", 2)
                                        .blockedByNode("I_a")
                                        .blockedByNode("I_b")
                                        .view()));
        assertThat(ItemVersions.of(new Item("example-lib", 2).blockedByNode("I_a").view()))
                .as("a blocker added")
                .isNotEqualTo(ItemVersions.of(new Item("example-lib", 2).view()));
        assertThat(ItemVersions.of(new Item("example-lib", 2).body("Changed.").view()))
                .as("its body changed")
                .isNotEqualTo(ItemVersions.of(new Item("example-lib", 2).view()));
    }
}
