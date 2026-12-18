package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** How many tasks of one ordered run the planner offers, and what chains of rules it keeps. */
class OrderedRunOffersTest extends WorkRunSupport {

    private static final List<String> STATES =
            List.of("Backlog", "Building", "Polishing", "Checking", "Review", "Finished");

    private static final List<String> SEED_STATES =
            List.of(
                    "Backlog",
                    "Rework",
                    "Implementing",
                    "Reading",
                    "Reworking",
                    "Review",
                    "Finished");

    /** Three agent issues in the given repositories, a story over them and the given rules. */
    private static void board(
            final Fixture f, final List<String> repositories, final Map<String, WorkRule> rules) {
        board(f, repositories, rules, STATES);
    }

    private static void board(
            final Fixture f,
            final List<String> repositories,
            final Map<String, WorkRule> rules,
            final List<String> states) {
        final Board base = f.store.board();
        final List<Issue> issues = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            issues.add(
                    new Issue(
                            "AA" + (i + 1),
                            repositories.get(i),
                            "Issue " + (i + 1),
                            "Backlog",
                            null,
                            List.of(),
                            null,
                            null,
                            "**What must be true.** Sleep."));
        }
        f.store.current =
                new Board(
                        base.revision(),
                        new Workflow(states, List.of(), List.of("Finished"))
                                .marked(
                                        List.copyOf(rules.keySet()),
                                        states.contains("Review") ? "Review" : null),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2", "AA3"),
                                        "",
                                        null)),
                        issues,
                        new Work(rules, List.of()),
                        ProjectRepository.named(
                                java.util.stream.Stream.concat(
                                                java.util.stream.Stream.of("project"),
                                                repositories.stream())
                                        .distinct()
                                        .toList()));
    }

    private static Map<String, WorkRule> single() {
        return Map.of("Building", rule(List.of("Backlog"), null, null, WorkRule.Per.REPOSITORY));
    }

    private static Map<String, WorkRule> chain() {
        return Map.of(
                "Building", rule(List.of("Backlog"), "Polishing", null, WorkRule.Per.REPOSITORY),
                "Polishing", rule(List.of("Building"), "Checking", null, WorkRule.Per.REPOSITORY),
                "Checking", rule(List.of("Polishing"), null, null, WorkRule.Per.REPOSITORY));
    }

    private static List<Offered> toStart(final Fixture f) {
        return OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates().stream()
                .map(OfferStarts.Candidate::offered)
                .toList();
    }

    // Harm: a walk that claims tasks following one another when the planner offers them together;
    // the seed's three
    // issues share one repository, so this is no case of it.
    @Test
    void oneTaskPerRepositoryOffersThreeTasksTogetherWhenTheIssuesAreInThreeRepositories() {
        final Fixture f = new Fixture();
        board(f, List.of("alpha", "beta", "gamma"), single());

        final var order = f.order();

        assertThat(order.tasks())
                .as("one task for each repository, all of them offered by the one order")
                .hasSize(3);
        assertThat(toStart(f))
                .as("the planner has all three to start at once; no rule holds one back")
                .hasSize(3);
    }

    // Harm: three issues of one repository assumed to give three tasks, when they give one.
    @Test
    void threeIssuesOfOneRepositoryAreOneTaskAndNoWorkRuleGivesOneTaskPerIssue() {
        final Fixture f = new Fixture();
        board(f, List.of("alpha", "alpha", "alpha"), single());

        final var order = f.order();

        assertThat(order.tasks()).as("one task for the repository").hasSize(1);
        assertThat(order.tasks().getFirst().task().issues())
                .as("it takes all three issues")
                .containsExactly("AA1", "AA2", "AA3");
    }

    // Harm: a walk seeded with a chain of author rules that the planner drops, so no task starts.
    @Test
    void aWorkRuleThatLeadsOnToAnotherBuildingRuleIsDroppedAndSoNoChainOfBuildsExists() {
        final Fixture f = new Fixture();
        board(f, List.of("alpha", "alpha", "alpha"), chain());
        final Board board = f.store.board();

        final WorkRules.Checked checked = WorkRules.check(board.workflow(), board.work());

        assertThat(checked.rules())
                .as("the first rule leads on to work that reads nothing, so the planner drops it")
                .doesNotContainKey("Building");
        assertThat(checked.faults())
                .as("it says why")
                .anyMatch(fault -> fault.contains("reads no work"));
    }

    // Harm: a task meant to receive an exact order is given more than the rule's text.
    @Test
    void theTaskPromptWrapsTheRulesOrderInTheWorkOrderAndTheIssuesAndNothingComesBefore() {
        final Fixture f = new Fixture();
        final WorkRule base = rule(List.of("Backlog"), null, null, WorkRule.Per.REPOSITORY);
        board(
                f,
                List.of("alpha", "alpha", "alpha"),
                Map.of(
                        "Building",
                        new WorkRule(
                                base.from(),
                                base.done(),
                                null,
                                null,
                                base.per(),
                                base.modes(),
                                "stub sleeps 300",
                                base.models(),
                                base.role())));

        final String prompt = f.order().tasks().getFirst().task().prompt();

        assertThat(prompt)
                .as("the order stands alone between the planner's own lines")
                .startsWith("Work order:\nstub sleeps 300\n\nRelevant issues:\n")
                .contains("\n\nSuccessful work reaches Review.");
    }

    // Harm: a walk whose reading task needs a person to order it after the build ended.
    @Test
    void whenTheAuthorTaskEndsTheReadingTaskIsOfferedAtOnceAndNeedsNoNewOrder() {
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        assertThat(toStart(f)).as("only the author task waits at the start").containsExactly(build);
        f.start(build);

        final List<Offered> after =
                f.run.report(
                                "task",
                                new org.fuin.porelo.planner.core.work.Report(
                                        build.offer(),
                                        org.fuin.porelo.planner.core.work.Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks();

        assertThat(after).as("the end of the build offers one task, the reading").hasSize(1);
        assertThat(after.getFirst().task().role().reads()).as("it is the reader's task").isTrue();
        assertThat(toStart(f))
                .as("the planner has it to start without any new order")
                .containsExactlyElementsOf(after);
    }

    /**
     * The rules {@code tool/walk-seed.sh} writes for its projects: the build, its reading and its
     * rework, each for one repository, the author's order ending in a push.
     */
    private static Map<String, WorkRule> seedRules() {
        return Map.of(
                "Implementing",
                walk(
                        List.of("Backlog", "Rework"),
                        "Reading",
                        null,
                        List.of("UNATTENDED", "AGENT"),
                        "stub sleeps 300\nstub pushes",
                        Roles.AUTHOR),
                "Reading",
                walk(
                        List.of("Implementing", "Reworking", "Review"),
                        null,
                        "Reworking",
                        List.of("UNATTENDED"),
                        "stub sleeps 300",
                        Roles.READER),
                "Reworking",
                walk(
                        List.of("Reading"),
                        "Reading",
                        null,
                        List.of("UNATTENDED", "AGENT"),
                        "stub sleeps 300",
                        Roles.AUTHOR));
    }

    private static Offered seedAuthor(final Fixture f) {
        board(f, List.of("alpha", "alpha", "alpha"), seedRules(), SEED_STATES);
        final var order =
                f.run.order(
                        "ST1",
                        "Implementing",
                        new WorkOrder.Decision(
                                "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                        Start.NONE);
        assertThat(order.tasks())
                .as("the seed's story of three issues in one repository is one author task")
                .hasSize(1);
        final Offered author = order.tasks().getFirst();
        assertThat(author.task().issues())
                .as("it takes the three issues")
                .containsExactly("AA1", "AA2", "AA3");
        assertThat(author.task().prompt())
                .as("the stub is told its two lines, each of its own, after the work order's own")
                .startsWith("Work order:\nstub sleeps 300\nstub pushes\n\nRelevant issues:\n");
        f.start(author);
        return author;
    }

    // Harm: a walk that claims its readers follow the author's end, when its work has not landed.
    @Test
    void theSeedsReadersAreNotOfferedWhenTheAuthorEndsWithItsWorkNotLanded() {
        final Fixture f = new Fixture();
        final Offered author = seedAuthor(f);

        final List<Offered> after =
                f.run.report(
                                "task",
                                new Report(
                                        author.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        unlanded("Built")))
                        .tasks();

        assertThat(after)
                .as("the end alone offers no reader: its work waits at the gate")
                .isEmpty();
        assertThat(toStart(f))
                .as("nothing is left to start, however long the walk waits for a landing")
                .isEmpty();
    }

    // Harm: a walk that claims three readers when the author's work landed, one per issue or not.
    @Test
    void theSeedsReadersAreOfferedOncePorelosReportsTheAuthorsWorkLanded() {
        final Fixture f = new Fixture();
        final Offered author = seedAuthor(f);
        f.run.report(
                "task",
                new Report(author.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));

        final List<Offered> after = f.run.report("task", landed(author, "porelo/task")).tasks();

        assertThat(after)
                .as("the landing offers the readers, with no new order")
                .isNotEmpty()
                .allMatch(offered -> offered.task().role().reads(), "each is a reader's task");
        assertThat(toStart(f))
                .as("the planner has them to start together")
                .containsExactlyElementsOf(after);
        assertThat(after.stream().flatMap(offered -> offered.task().issues().stream()).toList())
                .as("together they read each of the three issues")
                .containsExactlyInAnyOrder("AA1", "AA2", "AA3");
        assertThat(after).as("the number of reader tasks the walk sees").hasSize(3);
    }

    private static WorkRule walk(
            final List<String> from,
            final String then,
            final String blocked,
            final List<String> modes,
            final String order,
            final org.fuin.porelo.planner.store.Role role) {
        return new WorkRule(
                from,
                "Review",
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                modes,
                order,
                Map.of("stub", "stub-large"),
                role);
    }
}
