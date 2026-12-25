package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Which roles' tools are judged before work starts, and what each answer of Porelo's does. */
class ToolCheckTest {

    private static final Role AUTHOR = role("author", Role.End.PUSHES_WORK, Role.Right.PUSH);

    private static final Role READER = role("reader", Role.End.REPORTS_FINDINGS, Role.Right.REPORT);

    private static final Role CHECKER =
            role("checker", Role.End.REPORTS_FINDINGS, Role.Right.REPORT);

    /** Each question asked, as the project and the servers of the role. */
    private final List<String> asked = new ArrayList<>();

    /** What Porelo answers of a server; any other is released. */
    private final Map<String, ToolReleases.Answer> answers = new LinkedHashMap<>();

    private final ToolCheck check =
            new ToolCheck(
                    (project, tools) -> {
                        final String server = tools.getFirst().server();
                        asked.add(project + " " + server);
                        return answers.getOrDefault(server, new ToolReleases.Answer.Released());
                    });

    private static Role role(final String name, final Role.End end, final Role.Right right) {
        return new Role(name, end, Role.Workspace.OWN, true, true, List.of(right));
    }

    private static Role with(final Role role, final String server) {
        return new Role(
                role.name(),
                role.end(),
                role.workspace(),
                role.readLanded(),
                role.projectServices(),
                role.rights(),
                List.of(
                        new ServerTools(
                                server,
                                List.of(),
                                List.of(),
                                ServerTools.Access.READ,
                                ServerTools.Names.NONE,
                                ServerTools.Names.NONE,
                                false)));
    }

    private static WorkRule rule(
            final Role role,
            final @Nullable String then,
            final @Nullable String blocked,
            final WorkRule.@Nullable Result result) {
        return new WorkRule(
                List.of("Backlog"),
                "Review",
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("AGENT"),
                "Work {issues}",
                Map.of("codex", "model"),
                Map.of(),
                result,
                role);
    }

    /** Building, then Reading, back over Reworking, and Checking, which no order leads to. */
    private static Work work(
            final Role builder, final Role reader, final Role reworker, final Role checker) {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        rules.put("Checking", rule(checker, null, null, null));
        rules.put("Building", rule(builder, "Reading", null, null));
        rules.put("Reading", rule(reader, null, "Reworking", null));
        rules.put("Reworking", rule(reworker, "Reading", null, null));
        return new Work(rules, List.of());
    }

    private static Board board(final Worker... workers) {
        final List<Issue> issues = new ArrayList<>();
        for (final Worker worker : workers) {
            issues.add(issue("AA" + (issues.size() + 1), worker));
        }
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Backlog", "Building", "Reading", "Reworking", "Review"),
                                List.of(),
                                List.of(),
                                List.of("Building"))
                        .marked(List.of("Building", "Reading", "Reworking"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Backlog",
                                "High",
                                null,
                                issues.stream().map(Issue::id).toList(),
                                "",
                                null)),
                issues,
                ProjectRepository.named(List.of("project", "alpha")));
    }

    private static Issue issue(final String id, final Worker worker) {
        final Issue plain =
                new Issue(id, "alpha", id, "Backlog", null, List.of(), null, null, "Text.");
        return new Issue(
                plain.id(),
                plain.repository(),
                plain.title(),
                plain.state(),
                plain.size(),
                plain.blockedBy(),
                plain.parent(),
                plain.link(),
                plain.text(),
                worker,
                Risk.ORDINARY,
                2.0,
                plain.minutes(),
                plain.priority(),
                plain.warnings(),
                plain.waitsOn(),
                plain.version(),
                plain.labels(),
                plain.stateSince(),
                plain.created());
    }

    private static Scope scope(final Board board) {
        return new Scope(
                board.issues().stream().map(each -> new Scope.Entry(each.id(), "ST1")).toList());
    }

    private static void refused(
            final ThrowingCallable call, final Map<String, Object> parameters, final String said) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name())
                                    .as("the refusal")
                                    .isEqualTo("ToolNotReleased");
                            assertThat(refusal.parameters())
                                    .as("what it names")
                                    .isEqualTo(parameters);
                        })
                .hasMessageContaining(said);
    }

    @Test
    void anOrderJudgesEachRoleOfItsWorkAndOfTheReadingsAndReworksAfterItOnce() {
        // Harm: work starts whose reader Porelo refuses hours later, a role used twice costs two
        // calls, or a role this work never uses stops it.
        final Role author = with(AUTHOR, "planner");

        check.order(
                "project",
                work(author, with(READER, "search"), author, with(CHECKER, "unused")),
                "Building");

        assertThat(asked)
                .as("the builder and the reader, each once")
                .containsExactly("project planner", "project search");
    }

    @Test
    void aRoleThatNamesNoToolsIsNeverAskedAbout() {
        // Harm: a project that lists no service starts nothing while Porelo does not answer.
        check.order("project", work(AUTHOR, READER, AUTHOR, CHECKER), "Building");
        check.release(
                "project", work(AUTHOR, READER, AUTHOR, CHECKER), board(Worker.AGENT), scope());

        assertThat(asked).as("no question").isEmpty();
    }

    private static Scope scope() {
        return scope(board(Worker.AGENT));
    }

    @Test
    void anOrderOfAStorysAnalysisAsksNothingAsItStartsNoTask() {
        // Harm: a story's analysis is refused for a role none of its agents takes; its agents'
        // roles are judged at the start of the analysis.
        final Role analyst =
                with(
                        new Role(
                                "analyst",
                                Role.End.HANDS_BACK_RESULT,
                                Role.Workspace.READ_ONLY,
                                false,
                                true,
                                List.of(Role.Right.REPORT)),
                        "planner");

        check.order(
                "project",
                new Work(
                        Map.of("Checking", rule(analyst, null, null, WorkRule.Result.ANALYSIS)),
                        List.of()),
                "Checking");

        assertThat(asked).as("no question").isEmpty();
    }

    @Test
    void aToolNotReleasedRefusesNamingTheRoleTheServerAndTheEntry() {
        // Harm: the person cannot tell which line of which file to change.
        answers.put(
                "search", new ToolReleases.Answer.NotReleased("search", "tools deleteEverything"));

        refused(
                () ->
                        check.order(
                                "project",
                                work(
                                        with(AUTHOR, "planner"),
                                        with(READER, "search"),
                                        with(AUTHOR, "planner"),
                                        CHECKER),
                                "Building"),
                Map.of("role", "reader", "server", "search", "entry", "tools deleteEverything"),
                "tools deleteEverything");
    }

    @Test
    void aServerTheProjectDoesNotListRefusesByItsNameWithoutAnEntry() {
        answers.put("planner", new ToolReleases.Answer.NotReleased("planner", null));

        refused(
                () -> check.roles("project", List.of(with(READER, "planner"))),
                Map.of("role", "reader", "server", "planner"),
                "planner");
    }

    @Test
    void toolsThatWereNotJudgedAreRefusedSayingWhy() {
        // Harm: a silent Porelo, or one that cannot judge tools, is taken as a yes.
        answers.put("planner", new ToolReleases.Answer.NotJudged("Porelo did not answer."));

        refused(
                () -> check.roles("project", List.of(with(READER, "planner"))),
                Map.of("role", "reader"),
                "Porelo did not answer.");
        refused(
                () -> ToolCheck.UNASKED.roles("project", List.of(with(READER, "planner"))),
                Map.of("role", "reader"),
                "cannot ask Porelo");
    }

    @Test
    void aReleaseJudgesTheDeputysRoleTooAlsoWhereAPersonWorksEveryIssue() {
        // Harm: a plan is released whose deputy may never call, and it waits for it for ever.
        final Role deputy =
                with(
                        new Role(
                                "deputy",
                                Role.End.HANDS_BACK_RESULT,
                                Role.Workspace.NONE,
                                false,
                                true,
                                List.of(Role.Right.REPORT, Role.Right.DECIDE)),
                        "planner");
        final Work plain = work(AUTHOR, READER, AUTHOR, CHECKER);
        final Map<String, Role> roles = new LinkedHashMap<>(plain.roles());
        roles.put("deputy", deputy);
        final Work work = new Work(plain.rules(), List.of(), roles, null);
        final Board manual = board(Worker.MANUAL);
        answers.put("planner", new ToolReleases.Answer.NotReleased("planner", "answerNeedsYou"));

        refused(
                () -> check.release("project", work, manual, scope(manual)),
                Map.of("role", "deputy", "server", "planner", "entry", "answerNeedsYou"),
                "answerNeedsYou");

        answers.put("planner", new ToolReleases.Answer.NotReleased("planner", null));
        refused(
                () -> check.release("project", work, board(Worker.AGENT), scope()),
                Map.of("role", "deputy", "server", "planner"),
                "does not list");
    }

    @Test
    void aReleaseJudgesTheRolesItsOrdersUseAndNoneWhereAPersonWorksEveryIssue() {
        // Harm: a plan is released whose readings can never start, or one no agent works in is
        // refused for a role it never uses.
        final Work work =
                work(
                        with(AUTHOR, "planner"),
                        with(READER, "search"),
                        with(AUTHOR, "planner"),
                        with(CHECKER, "unused"));
        final Board manual = board(Worker.MANUAL);

        check.release("project", work, manual, scope(manual));
        assertThat(asked).as("only a person works").isEmpty();

        final Board mixed = board(Worker.MANUAL, Worker.AGENT);
        check.release("project", work, mixed, scope(mixed));
        assertThat(asked).containsExactly("project planner", "project search");
    }

    @Test
    void aReleaseJudgesTheAssistantsRoleToo() {
        // Harm: a plan is released whose assistant may never call, and is started again and again.
        final Role assistant =
                with(
                        new Role(
                                "assistant",
                                Role.End.HANDS_BACK_RESULT,
                                Role.Workspace.NONE,
                                false,
                                true,
                                List.of(Role.Right.PLAN)),
                        "planner");
        final Work plain = work(AUTHOR, READER, AUTHOR, CHECKER);
        final Map<String, Role> roles = new LinkedHashMap<>(plain.roles());
        roles.put("assistant", assistant);
        final Work work = new Work(plain.rules(), List.of(), roles, null);
        final Board manual = board(Worker.MANUAL);
        answers.put("planner", new ToolReleases.Answer.NotReleased("planner", "getPlan"));

        refused(
                () -> check.release("project", work, manual, scope(manual)),
                Map.of("role", "assistant", "server", "planner", "entry", "getPlan"),
                "getPlan");
    }
}
