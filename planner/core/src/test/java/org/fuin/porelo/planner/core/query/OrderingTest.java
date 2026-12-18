package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.core.query.Fixtures.first;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.views.Caller;
import org.fuin.porelo.planner.core.views.PlanViews;
import org.fuin.porelo.planner.core.views.TrackerViews;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Order, stability, NULL as the largest value, and the projection of the asked columns. */
class OrderingTest {

    // NULL is the largest value, so it ends an ascending order and starts a descending one.
    @Test
    void nullIsTheLargestValue() {
        assertThat(first("SELECT id FROM issues ORDER BY priority"))
                .containsExactly("A1", "A2", "B2", "A3", "B1", "C1");
        assertThat(first("SELECT id FROM issues ORDER BY priority DESC"))
                .containsExactly("B1", "C1", "A3", "A1", "A2", "B2");
    }

    // A later key must decide ties in an earlier key.
    @Test
    void laterKeysBreakEarlierKeyTies() {
        assertThat(first("SELECT id FROM issues ORDER BY priority DESC, id DESC"))
                .containsExactly("C1", "B1", "A3", "B2", "A2", "A1");
        assertThat(first("SELECT id FROM issues ORDER BY atWork, id"))
                .containsExactly("A2", "A3", "B2", "C1", "A1", "B1");
    }

    // The order of a column that is not selected must still apply.
    @Test
    void anOrderByColumnNeedNotBeSelected() {
        assertThat(first("SELECT id FROM issues ORDER BY minutes"))
                .containsExactly("B2", "A2", "A1", "B1", "A3", "C1");
        assertThat(first("SELECT id FROM issues ORDER BY since DESC"))
                .containsExactly("A2", "B2", "C1", "A3", "A1", "B1");
    }

    @Test
    void withoutAnOrderByTheViewsOwnOrderIsKept() {
        assertThat(first("SELECT id FROM issues"))
                .containsExactly("A1", "A2", "A3", "B1", "B2", "C1");
    }

    // The view's row list belongs to the caller; sorting must not reorder it.
    @Test
    void sortingNeverChangesTheViewsOwnRows() {
        final var rows = Fixtures.issueRows();
        final var before = List.copyOf(rows);

        Query.answer("SELECT id FROM issues ORDER BY id DESC", Fixtures.catalog(rows));

        assertThat(rows).containsExactlyElementsOf(before);
    }

    // The columns come back in the order asked, with their cells.
    @Test
    void theProjectionKeepsTheAskedOrderOfColumns() {
        final Answer answer =
                Query.answer(
                        "SELECT state, id, labels FROM issues WHERE id = 'A3'", Fixtures.issues());

        assertThat(answer.columns())
                .extracting(Column::name)
                .containsExactly("state", "id", "labels");
        assertThat(answer.rows()).containsExactly(List.of("Backlog", "A3", List.of("y", "z")));
    }

    // Harm: an id in a repository's own numbering sorts as text, so #54 stands after #403 and an
    // agent reading the newest issues first reads them in the wrong order.
    @Test
    void referencesSortByRepositoryThenNumberBeforeOtherText() {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        for (final String id :
                List.of("porelo#403", "other#9", "porelo#54", "ST5", "porelo#7", "Zeta")) {
            rows.add(Fixtures.row(id, "Backlog", null, null, null, null, false, List.of(), null));
        }
        final Catalog catalog = Fixtures.catalog(rows);

        assertThat(
                        Query.answer("SELECT id FROM issues ORDER BY id", catalog).rows().stream()
                                .map(row -> row.get(0))
                                .toList())
                .as("references precede text, with repository and numeric ordering")
                .containsExactly("other#9", "porelo#7", "porelo#54", "porelo#403", "ST5", "Zeta");
        assertThat(
                        Query.answer("SELECT id FROM issues ORDER BY id DESC", catalog)
                                .rows()
                                .stream()
                                .map(row -> row.get(0))
                                .toList())
                .as("descending is the reverse")
                .containsExactly("Zeta", "ST5", "porelo#403", "porelo#54", "porelo#7", "other#9");
    }

    /** Distinct spellings must not move unpredictably across answer pages. */
    @Test
    void leadingZerosBreakNumericTiesByText() {
        final Catalog catalog = ids("repo#7", "repo#007", "repo#2");

        assertThat(ordered("SELECT id FROM issues ORDER BY id", catalog))
                .as("equal numbers use the full spelling as their tie breaker")
                .containsExactly("repo#2", "repo#007", "repo#7");
        assertThat(ordered("SELECT id FROM issues ORDER BY id DESC", catalog))
                .as("descending reverses the spelling tie breaker too")
                .containsExactly("repo#7", "repo#007", "repo#2");
    }

    /** An incomplete reference must neither crash nor displace references with text. */
    @Test
    void aTrailingHashRemainsTextAfterReferences() {
        final Catalog catalog = ids("x#", "z#2", "waits for review #3", "waits for review #12");

        assertThat(ordered("SELECT id FROM issues ORDER BY id", catalog))
                .as("only references use numeric order; other values retain text order")
                .containsExactly("z#2", "waits for review #12", "waits for review #3", "x#");
    }

    /** A legacy id matching a repository's name must not precede that repository's references. */
    @Test
    void anotherIdFormFollowsTheSameTextWithANumber() {
        assertThat(ordered("SELECT id FROM issues ORDER BY id", ids("repo", "repo#2")))
                .as("the numbered reference precedes the other form")
                .containsExactly("repo#2", "repo");
    }

    /** A second key must apply only to identical ids, including their spelling. */
    @Test
    void aSecondKeyBreaksOnlyIdenticalReferenceTies() {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        rows.add(Fixtures.row("repo#7", "B", null, null, null, null, false, List.of(), null));
        rows.add(Fixtures.row("repo#007", "Z", null, null, null, null, false, List.of(), null));
        rows.add(Fixtures.row("repo#7", "A", null, null, null, null, false, List.of(), null));
        rows.add(Fixtures.row("repo#2", "C", null, null, null, null, false, List.of(), null));

        assertThat(
                        Query.answer(
                                        "SELECT id, state FROM issues ORDER BY id, state",
                                        Fixtures.catalog(rows))
                                .rows())
                .as("the id's numeric and spelling order takes precedence over the second key")
                .containsExactly(
                        List.of("repo#2", "C"),
                        List.of("repo#007", "Z"),
                        List.of("repo#7", "A"),
                        List.of("repo#7", "B"));
    }

    /** NULL must keep its established position when references and text reverse. */
    @Test
    void descendingReferencesKeepNullFirstThenTextThenReferences() {
        assertThat(
                        ordered(
                                "SELECT id FROM issues ORDER BY id DESC",
                                ids("repo#2", null, "A wait", "repo#10")))
                .as("NULL remains largest; text precedes references in descending order")
                .containsExactly(null, "A wait", "repo#10", "repo#2");
    }

    /** A column's meaning must govern ordering even when its name is new. */
    @Test
    void aReferenceFlagAppliesRegardlessOfTheColumnName() {
        final Catalog catalog =
                Catalog.of(
                        List.of(
                                new View(
                                        "custom",
                                        "A custom view.",
                                        List.of(
                                                new Column(
                                                        "target",
                                                        Type.STRING,
                                                        false,
                                                        "An issue reference.",
                                                        true)),
                                        () ->
                                                List.of(
                                                        Fixtures.row("repo#10"),
                                                        Fixtures.row("repo#2")))));

        assertThat(ordered("SELECT target FROM custom ORDER BY target", catalog))
                .as("the reference flag supplies numeric ordering")
                .containsExactly("repo#2", "repo#10");
    }

    /** A familiar column name must not turn ordinary text into an issue reference. */
    @Test
    void unflaggedColumnsKeepTextOrderEvenWithReferenceColumnNames() {
        for (final String name :
                List.of("id", "issue", "story", "parent", "blocker", "openBlocker")) {
            final Catalog catalog =
                    Catalog.of(
                            List.of(
                                    new View(
                                            "custom",
                                            "A custom view.",
                                            List.of(
                                                    new Column(
                                                            name,
                                                            Type.STRING,
                                                            false,
                                                            "Ordinary text.")),
                                            () ->
                                                    List.of(
                                                            Fixtures.row("repo#2"),
                                                            Fixtures.row("repo#10")))));

            assertThat(ordered("SELECT " + name + " FROM custom ORDER BY " + name, catalog))
                    .as("%s has no reference flag", name)
                    .containsExactly("repo#10", "repo#2");
        }
    }

    /** The issue view must order all four scalar references numerically. */
    @Test
    void issuesOrderTheirReferencesAndKeepOtherStringsAsText() {
        assertViewOrdering("issues", List.of("id", "parent", "story", "openBlocker"));
    }

    /** The story's id must keep numeric order independently of its title. */
    @Test
    void storiesOrderTheirIdAndKeepOtherStringsAsText() {
        assertViewOrdering("stories", List.of("id"));
    }

    /** Both sides of a blocker relationship must use the same reference ordering. */
    @Test
    void blockersOrderBothReferencesAndKeepOtherStringsAsText() {
        assertViewOrdering("blockers", List.of("issue", "blocker"));
    }

    /** The story named by a breach must sort as it does in the story view. */
    @Test
    void breachesOrderTheirStoryAndKeepOtherStringsAsText() {
        assertViewOrdering("breaches", List.of("story"));
    }

    /** A run id is ordinary text while its story is a model reference. */
    @Test
    void runsOrderTheirStoryAndKeepTheirOwnIdAsText() {
        assertViewOrdering("runs", List.of("story"));
    }

    /** A run's issue and story must agree with their board views' ordering. */
    @Test
    void runIssuesOrderTheirIssueAndStoryAndKeepOtherStringsAsText() {
        assertViewOrdering("runIssues", List.of("story", "issue"));
    }

    /** An offer's story must agree with the run's reference order. */
    @Test
    void offersOrderTheirStoryAndKeepOtherStringsAsText() {
        assertViewOrdering("offers", List.of("story"));
    }

    /** An unreadable outside wait must follow every reference, even in a later repository. */
    @Test
    void mixedBlockersOrderReferencesBeforeOutsideWaitText() {
        final Issue issue =
                new Issue(
                        "z#1",
                        "z",
                        "An issue",
                        "Backlog",
                        null,
                        List.of("z#10", "z#2"),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        null,
                        null,
                        "High",
                        List.of(),
                        List.of(Wait.unreadable(), new Wait("owner/z#3", null, null)));
        final Catalog catalog = model(List.of(issue));

        assertThat(ordered("SELECT blocker FROM blockers ORDER BY blocker", catalog))
                .as("a reference remains a reference even when it names an outside wait")
                .containsExactly("owner/z#3", "z#2", "z#10", "something not readable");
        assertThat(ordered("SELECT blocker FROM blockers ORDER BY blocker DESC", catalog))
                .as("descending reverses references and outside-wait text together")
                .containsExactly("something not readable", "z#10", "z#2", "owner/z#3");
    }

    /** Supplies the real model's declarations without computing unrelated rows. */
    private static Catalog model(final List<Issue> issues) {
        final Board board =
                new Board(
                        new Revision("r1"),
                        new Workflow(List.of("Backlog"), List.of(), List.of()),
                        List.of(),
                        issues,
                        new Work(Map.of(), List.of()),
                        ProjectRepository.named(List.of("z")),
                        List.of(),
                        null);
        final List<View> views = new ArrayList<>(TrackerViews.of(board).views());
        views.addAll(
                PlanViews.of(
                                board,
                                new Snapshot(1, Map.of()),
                                new Caller("me", true),
                                run -> "me",
                                task -> null,
                                List::of)
                        .views());
        return Catalog.of(views);
    }

    /** Exercises every string column's declared order, including columns that must remain text. */
    private static void assertViewOrdering(final String name, final List<String> references) {
        final View view = model(List.of()).view(name).orElseThrow();
        for (int at = 0; at < view.columns().size(); at++) {
            final Column column = view.columns().get(at);
            if (column.type() != Type.STRING) {
                continue;
            }
            final List<@Nullable Object[]> rows = new ArrayList<>();
            for (final String value : List.of("repo#10", "ST5", "repo#2")) {
                final @Nullable Object[] row = new Object[view.columns().size()];
                row[at] = value;
                rows.add(row);
            }
            final Catalog catalog =
                    Catalog.of(
                            List.of(
                                    new View(
                                            name, view.description(), view.columns(), () -> rows)));
            final List<String> expected =
                    references.contains(column.name())
                            ? List.of("repo#2", "repo#10", "ST5")
                            : List.of("ST5", "repo#10", "repo#2");

            assertThat(
                            ordered(
                                    "SELECT "
                                            + column.name()
                                            + " FROM "
                                            + name
                                            + " ORDER BY "
                                            + column.name(),
                                    catalog))
                    .as("%s.%s orders according to the values it represents", name, column.name())
                    .containsExactlyElementsOf(expected);
        }
    }

    /** A reference column containing the given ids, including NULL when needed. */
    private static Catalog ids(final @Nullable String... ids) {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        for (final @Nullable String id : ids) {
            rows.add(Fixtures.row(id, "Backlog", null, null, null, null, false, List.of(), null));
        }
        return Fixtures.catalog(rows);
    }

    /** Reads the first projected cell without changing the answer's order. */
    private static List<@Nullable Object> ordered(final String text, final Catalog catalog) {
        return Query.answer(text, catalog).rows().stream().map(row -> row.getFirst()).toList();
    }
}
