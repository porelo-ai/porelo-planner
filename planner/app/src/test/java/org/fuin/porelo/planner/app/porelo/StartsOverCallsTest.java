package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.RenamedRepositories;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.deputy.DeputyOrder;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** How the planner's offer is handed to Porelo's Start and its answer read. */
class StartsOverCallsTest {

    /** Porelo's records that name no run for any offer. */
    private static final TaskLookup NO_RUN = (project, key) -> new TaskLookup.Found.NotFound();

    /** What Porelo says before it runs the agent. */
    private static final Map<String, Object> AGENT_STARTED =
            Map.of("step", Map.of("step", "AGENT", "state", "STARTED", "container", "repo-1"));

    /** Streams the scripted replies of Start, or fails as scripted. */
    private static final class Stream extends ScriptedPorelo {
        final List<Map<String, Object>> asked = new ArrayList<>();
        List<Map<String, Object>> replies = List.of();

        /** The tasks that answer Start, or null where the replies are scripted. */
        @Nullable StandingTasks tasks;

        /** Opened where the run ends, for a Start read on after its scripted replies. */
        @Nullable CountDownLatch runs;

        RuntimeException failure;

        /** What breaks the answer off after the scripted replies. */
        @Nullable RuntimeException breaks;

        /** The starts Porelo lists, or null where a list must not be asked for. */
        volatile @Nullable List<Map<String, Object>> starts;

        Map<String, Object> agents =
                Map.of("agents", List.of(Map.of("name", "claude", "modelFlag", "--model")));
        RuntimeException agentsFailure;

        @Override
        public Map<String, Object> call(
                final String method, final Map<String, Object> parameters, final Duration limit) {
            if (starts != null) {
                if ("List".equals(method)) {
                    return Map.of("tasks", List.of(), "starts", starts);
                }
            }
            assertThat(method).as("only the agents are asked besides Start").isEqualTo("Agents");
            if (agentsFailure != null) {
                throw agentsFailure;
            }
            return agents;
        }

        @Override
        public void follow(
                final String method,
                final Map<String, Object> parameters,
                final Predicate<Map<String, Object>> reply) {
            assertThat(method).isEqualTo("Start");
            asked.add(parameters);
            if (failure != null) {
                throw failure;
            }
            if (tasks != null) {
                reply.test(tasks.start(parameters));
                return;
            }
            for (final Map<String, Object> each : replies) {
                if (!reply.test(each)) {
                    return;
                }
            }
            if (breaks != null) {
                throw breaks;
            }
            if (runs != null) {
                try {
                    runs.await();
                } catch (final InterruptedException stopped) {
                    throw new TaskRecords.Unanswered("echo marker");
                }
            }
        }
    }

    private static PoreloStarts.Offer offer(final String certified) {
        return offer(certified, "UNATTENDED");
    }

    private static PoreloStarts.Offer offer(final String certified, final String mode) {
        return offer(
                certified,
                mode,
                new Role(
                        "author",
                        Role.End.PUSHES_WORK,
                        Role.Workspace.OWN,
                        true,
                        true,
                        List.of(Role.Right.PUSH, Role.Right.REPLY)));
    }

    private static PoreloStarts.Offer offer(
            final String certified, final String mode, final Role role) {
        return new PoreloStarts.Offer(
                "example",
                new Offered(
                        "5b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b11",
                        new WorkOrder.Task(
                                "repo",
                                List.of("repo#1"),
                                role,
                                "claude",
                                "opus",
                                "high",
                                mode,
                                "build it",
                                role.readLanded() ? List.of("main") : List.of(),
                                "",
                                null,
                                null,
                                List.of(),
                                Map.of(),
                                false,
                                false,
                                null,
                                null)),
                null,
                240,
                true,
                certified,
                null);
    }

    // Harm: a plan's deputy never starts, as Porelo refuses an agent without a name.
    @Test
    void aTaskWithoutAnAgentAModelOrARepositoryNamesNoneAndGetsNoWorkspace() {
        final Stream calls = new Stream();
        calls.replies = List.of(AGENT_STARTED);

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(deputy(DeputyRules.BUILT_IN));

        assertThat(calls.asked.getFirst())
                .doesNotContainKeys("agent", "model", "repository", "allRepositories")
                .containsEntry("noGate", true)
                .containsEntry("certifiedAhead", "planner/a1")
                .containsEntry("mode", "UNATTENDED");
    }

    // Harm: two tasks a person cannot tell apart, and the wrong one stopped; or a task still at
    // work loses its certificate with nobody asked, as its start called that meant.
    @Test
    void aStartCarriesItsNameAndNeverCallsItsCertificateMeantToEnd() {
        final Stream calls = new Stream();
        calls.replies = List.of(AGENT_STARTED);
        final StartsOverCalls starts = new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5));

        starts.start(offer("planner/a1").named("Implementing · #12 · planner"));
        starts.start(deputy(DeputyRules.BUILT_IN));

        assertThat(calls.asked.getFirst()).containsEntry("display", "Implementing · #12 · planner");
        assertThat(calls.asked.getLast()).containsEntry("display", "Deputy · Round 14");
        assertThat(calls.asked).noneMatch(asked -> asked.containsKey("certificateMeantToEnd"));
    }

    // Harm: work for one repository starts in another, which Porelo calls by the first one's name
    // at the forge.
    @Test
    void aStartNamesItsRepositoryByPorelosKey() {
        final Stream calls = new Stream();
        calls.replies = List.of(AGENT_STARTED);

        started(calls, "porelo", project -> RenamedRepositories.KEYS);

        assertThat(calls.asked.getFirst()).containsEntry("repository", "core");
    }

    // Harm: a repository the project does not know is handed to Porelo, which may know another by
    // that word; or a start is refused for good while the project cannot be read for a moment.
    @Test
    void aStartForARepositoryTheProjectDoesNotNameIsNotSent() {
        final Stream calls = new Stream();

        assertThat(started(calls, "core", project -> RenamedRepositories.KEYS))
                .as("the key is no name of the board's")
                .isInstanceOfSatisfying(
                        PoreloStarts.Outcome.Refused.class,
                        refused ->
                                assertThat(refused.refusal().name())
                                        .isEqualTo("UnknownRepository"));
        assertThat(
                        started(
                                calls,
                                "porelo",
                                project -> {
                                    throw new org.fuin.porelo.planner.store.StoreException
                                            .WorkflowMissing("porelo-project");
                                }))
                .as("tried again")
                .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
        assertThat(calls.asked).isEmpty();
    }

    private static PoreloStarts.Outcome started(
            final Stream calls,
            final String repository,
            final java.util.function.Function<String, RepositoryKeys> repositories) {
        final PoreloStarts.Offer plain = offer(null);
        final WorkOrder.Task task = plain.order();
        return new StartsOverCalls(
                        calls,
                        NO_RUN,
                        Duration.ofMillis(5),
                        (project, since) -> List.of(),
                        repositories)
                .start(
                        new PoreloStarts.Offer(
                                "porelo",
                                new Offered(
                                        plain.offered().offer(),
                                        new WorkOrder.Task(
                                                repository,
                                                List.of(repository + "#1"),
                                                task.role(),
                                                task.agent(),
                                                task.model(),
                                                task.effort(),
                                                task.mode(),
                                                task.prompt(),
                                                List.of(),
                                                "",
                                                null,
                                                null,
                                                List.of(),
                                                Map.of(),
                                                false,
                                                false,
                                                null,
                                                null)),
                                null,
                                240,
                                true,
                                null,
                                null));
    }

    // Harm: Porelo refuses the deputy where several agents are signed in, whatever the rules name.
    @Test
    void aDeputysStartNamesTheAgentAndTheModelOfTheWorkRules() {
        final Stream calls = new Stream();
        calls.replies = List.of(AGENT_STARTED);

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(
                        deputy(
                                new DeputyRules(
                                        1, Duration.ofMinutes(10), "claude", "claude-opus-5-5")));

        assertThat(calls.asked.getFirst())
                .containsEntry("agent", "claude")
                .containsEntry("model", "claude-opus-5-5")
                .doesNotContainKeys("repository", "allRepositories")
                .containsEntry("noGate", true);
    }

    private static PoreloStarts.Offer deputy(final DeputyRules rules) {
        return DeputyOrder.of(
                "example",
                "a1",
                "Round 14",
                "5b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b11",
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE)),
                rules);
    }

    /** Refuses a mode outside the wire enum before it reaches Start. */
    // Harm: a project can name a nonblank mode that the daemon's strict reading refuses.
    @ParameterizedTest
    @ValueSource(strings = {"", "unattended", "UNKNOWN"})
    void aModeOutsideTheContractIsNotSent(final String mode) {
        final Stream calls = new Stream();

        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(offer(null, mode)))
                .as("an unknown enum value settles as refused rather than being retried")
                .isInstanceOfSatisfying(
                        PoreloStarts.Outcome.Refused.class,
                        refused ->
                                assertThat(refused.refusal())
                                        .as("the invalid field is named without its value")
                                        .isInstanceOfSatisfying(
                                                PoreloStarts.Refusal.Other.class,
                                                other ->
                                                        assertThat(other.parameters())
                                                                .as("the field that prevents Start")
                                                                .containsExactly(
                                                                        new PoreloStarts.Parameter(
                                                                                "parameter",
                                                                                "mode"))));
        assertThat(calls.asked).as("no malformed Start is sent").isEmpty();
    }

    // Harm: the new task starts on a branch of its own, or Porelo refuses a field beside the
    // address.
    @Test
    void aNewTaskGoesOnInAPullRequestByItsAddressAlone() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));
        final PoreloStarts.Offer plain = offer(null);

        final PoreloStarts.Outcome outcome =
                new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                        .start(
                                new PoreloStarts.Offer(
                                        plain.project(),
                                        plain.offered(),
                                        null,
                                        240,
                                        true,
                                        null,
                                        null,
                                        "https://forge.example/shop/pulls/7",
                                        null));

        assertThat(calls.asked.getFirst())
                .as("the address alone")
                .containsEntry("goesOnIn", "https://forge.example/shop/pulls/7")
                .doesNotContainKeys(
                        "place",
                        "task",
                        "from",
                        "fromLanded",
                        "branch",
                        "upstream",
                        "noGate",
                        "allRepositories",
                        "readOnly",
                        "sources",
                        "checkout");
        assertThat(outcome).as("started").isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
    }

    @Test
    void aNewTaskNamesTheSubAgentsItWasOrderedWithAndOneBroughtBackNamesNone() {
        // Harm: the number the plan shows for a lane holds no task; or a 0 is left out, so the
        // project file's number holds; or Porelo refuses a task brought back for another number.
        for (final int most : List.of(0, 2)) {
            assertThat(asked(null, null, most)).as("new").containsEntry("subagents", (long) most);
            assertThat(asked(null, "https://forge.example/shop/pulls/7", most))
                    .as("new, going on in a pull request")
                    .containsEntry("subagents", (long) most);
            assertThat(asked("repo-1", null, most))
                    .as("brought back")
                    .doesNotContainKey("subagents");
        }
        assertThat(asked(null, null, null)).as("given none").doesNotContainKey("subagents");
    }

    /** What Start is asked for a task ordered with the sub-agents given. */
    private static Map<String, Object> asked(
            final @Nullable String rerun,
            final @Nullable String goesOnIn,
            final @Nullable Integer subAgents) {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));
        final PoreloStarts.Offer plain = offer(null);
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(
                        new PoreloStarts.Offer(
                                plain.project(),
                                new Offered(
                                        plain.offered().offer(),
                                        plain.order().withSubAgents(subAgents)),
                                rerun,
                                240,
                                true,
                                null,
                                null,
                                goesOnIn,
                                null));
        return calls.asked.getFirst();
    }

    /** Sends every declared mode as its enum's string value. */
    @ParameterizedTest
    @ValueSource(strings = {"SHELL", "AGENT", "UNATTENDED"})
    void eachContractModeIsSentUnchanged(final String mode) {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null, mode));

        assertThat(calls.asked)
                .as("the mode remains a valid enum string")
                .singleElement()
                .satisfies(p -> assertThat(p).as("the mode").containsEntry("mode", mode));
    }

    // Harm: a start without its key, its stock or its steps, so it is made twice or never found.
    @Test
    void startIsAskedWithTheOffersKeyItsStockItsMinutesAndItsMembers() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer("planner/r1"));

        assertThat(calls.asked)
                .singleElement()
                .satisfies(
                        p -> {
                            assertThat(p)
                                    .containsEntry(
                                            "callerKey", "5b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b11")
                                    .containsEntry("certifiedAhead", "planner/r1")
                                    .containsEntry("minutes", 240L)
                                    .containsEntry("steps", true)
                                    .containsEntry("project", "example")
                                    .containsEntry("repository", "repo")
                                    .containsEntry("mode", "UNATTENDED")
                                    .containsEntry("prompt", "build it")
                                    .containsEntry("agent", "claude")
                                    .containsEntry("model", "opus")
                                    .containsEntry("effort", "high")
                                    .containsEntry("rights", List.of("push", "reply"))
                                    .containsEntry("readLanded", List.of("main"))
                                    .containsEntry("projectServices", true);
                            assertThat(p).as("no task name of its own").doesNotContainKey("task");
                        });
    }

    // Harm: the start of a project's next task waits until this one's run has ended.
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aNewTaskIsStartedOnceItsAgentStartedThoughItsRunGoesOn() {
        final Stream calls = new Stream();
        calls.runs = new CountDownLatch(1);
        calls.replies =
                List.of(Map.of("step", Map.of("step", "IMAGE", "state", "STARTED")), AGENT_STARTED);

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
    }

    // Harm: the start of a project's next task waits until the rework's run has ended, or the
    // rework is taken for running before Porelo ran it.
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTaskThatStandsIsStartedOnceTheRecordsNameItsRunThoughThatGoesOn() {
        final Stream calls = new Stream();
        calls.runs = new CountDownLatch(1);
        calls.replies = List.of(AGENT_STARTED);
        final Iterator<TaskLookup.Found> found =
                List.<TaskLookup.Found>of(
                                new TaskLookup.Found.NotFound(),
                                new TaskLookup.Found.NotReadable(),
                                new TaskLookup.Found.Task("repo-1", TaskLookup.State.ENDED),
                                new TaskLookup.Found.Task("repo-1", TaskLookup.State.RUNNING))
                        .iterator();

        assertThat(
                        new StartsOverCalls(
                                        calls, (project, key) -> found.next(), Duration.ofMillis(5))
                                .start(rerun()))
                .isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
        assertThat(found.hasNext())
                .as("neither no run, no answer nor an ended run is the new one")
                .isFalse();
    }

    // Harm: a run Porelo refused after it said that the agent started is taken for a running one.
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aRunRefusedAfterItsAgentStartedIsToldForATaskThatStands() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        AGENT_STARTED,
                        Map.of("container", "repo-1", "exitCode", 75, "reason", "starts_held"));

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(rerun()))
                .isInstanceOfSatisfying(
                        PoreloStarts.Outcome.Refused.class,
                        refused ->
                                assertThat(refused.refusal())
                                        .isInstanceOf(PoreloStarts.Refusal.StartsHeld.class));
    }

    // Harm: the planner stops while it waits and takes the run for started or refused.
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aWaitCutOffForATaskThatStandsIsNoAnswer() {
        final Stream calls = new Stream();
        calls.runs = new CountDownLatch(1);
        calls.replies = List.of(AGENT_STARTED);
        Thread.currentThread().interrupt();

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(rerun()))
                .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
        assertThat(Thread.interrupted()).as("the stop is told on").isTrue();
    }

    // Harm: two plans of a project are said to run, but the second waits for the first one's run.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theNextOfferOfAProjectStartsWhileTheRunOfTheFirstGoesOn(final boolean stands) {
        final Stream calls = new Stream();
        calls.runs = new CountDownLatch(1);
        calls.replies = List.of(AGENT_STARTED);
        final TaskLookup lookup =
                (project, key) -> new TaskLookup.Found.Task("repo-1", TaskLookup.State.RUNNING);
        final OfferStarts rule =
                new OfferStarts(
                        new StartsOverCalls(calls, lookup, Duration.ofMillis(5)),
                        lookup,
                        report -> {},
                        "box",
                        new StockEnds(KeyStocks.unavailable()),
                        StartsHolds.Held.None::new,
                        new OfferStarts.KeyAsk(
                                Duration.ofMinutes(3),
                                java.time.Clock.systemUTC(),
                                (project, offer, on) -> {}));
        final WorkOrder.Task order = offer(null).order();

        rule.pass(
                "example",
                List.of(
                        new OfferStarts.Candidate(
                                new Offered("k1", order), stands ? "repo-1" : null, "r1", false),
                        new OfferStarts.Candidate(new Offered("k2", order), null, "r2", false)));

        assertThat(calls.asked)
                .as("each offer's Start went out once")
                .extracting(asked -> asked.get("callerKey"))
                .containsExactly("k1", "k2");
    }

    /** The offer of a rework that goes on in its standing task. */
    private static PoreloStarts.Offer rerun() {
        final PoreloStarts.Offer plain = offer(null);
        return new PoreloStarts.Offer(
                plain.project(),
                plain.offered(),
                "repo-1",
                plain.runMinutes(),
                plain.more(),
                null,
                null);
    }

    @Test
    void anAttendedStartNamesItsTaskInItsFinalReply() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1", "exitCode", 0));

        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(offer(null, "AGENT")))
                .isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
    }

    // Harm: a start refused for a repository its keys are not released for is taken as final, so
    // the offer is given up, or a refusal for the whole project names a repository of no name.
    @Test
    void aStartNotReleasedIsReadWithItsRepositoryOrWithNoneForTheWholeProject() {
        final Stream calls = new Stream();
        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "NotReleased",
                        Map.of(
                                "project",
                                "example",
                                "purpose",
                                "planner/r1",
                                "repository",
                                "porelo-frontend"));
        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(offer("planner/r1")))
                .as("the repository Porelo names")
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NotReleased(
                                        "example", "planner/r1", "porelo-frontend")));

        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "NotReleased",
                        Map.of("project", "example", "purpose", "planner/r1"));
        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(offer("planner/r1")))
                .as("none where the whole project is not released")
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NotReleased(
                                        "example", "planner/r1", null)));
    }

    // Harm: Porelo's own refusals taken for others, so a held start is shown as refused.
    @Test
    void theRefusalsThePlannerActsOnAreReadByTheirNames() {
        final Stream calls = new Stream();
        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "NoCertifiedKey",
                        Map.of("project", "example", "purpose", "planner/r1"));
        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(offer("planner/r1")))
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("example", "planner/r1")));

        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "CallerKeyUsed",
                        Map.of(
                                "task",
                                "repo-1",
                                "startedAt",
                                "2026-12-07T10:00:00Z",
                                "ended",
                                false));
        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .isInstanceOf(PoreloStarts.Outcome.Refused.class)
                .extracting(o -> ((PoreloStarts.Outcome.Refused) o).refusal())
                .isInstanceOf(PoreloStarts.Refusal.CallerKeyUsed.class);

        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "StartsHeld",
                        Map.of(
                                "holds",
                                List.of(
                                        Map.of(
                                                "kind",
                                                "restart",
                                                "id",
                                                "b1",
                                                "since",
                                                "2026-12-07T10:00:00Z"))));
        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .extracting(o -> ((PoreloStarts.Outcome.Refused) o).refusal())
                .isInstanceOf(PoreloStarts.Refusal.StartsHeld.class);
    }

    // Harm: a refusal for holds that names none reads as held by nothing, so nothing names what
    // keeps the start back.
    @Test
    void aStartRefusedForHoldsThatNamesNoneStillShowsOneUnreadableHold() {
        final Stream calls = new Stream();
        calls.failure = ScriptedPorelo.refusal("Start", "StartsHeld", Map.of("holds", List.of()));

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .extracting(
                        o ->
                                ((PoreloStarts.Refusal.StartsHeld)
                                                ((PoreloStarts.Outcome.Refused) o).refusal())
                                        .holds())
                .as("one hold, named as not readable")
                .isEqualTo(
                        List.of(
                                new org.fuin.porelo.planner.core.porelo.StartsHolds.Hold(
                                        org.fuin.porelo.planner.core.porelo.StartsHolds.UNREADABLE,
                                        "",
                                        null,
                                        null)));
    }

    // Harm: a refusal for a host's hold read without its reasons, so the plan offers a lift.
    @Test
    void aStartRefusedForAHostHoldKeepsTheHoldsKindSetterAndReasons() {
        final Stream calls = new Stream();
        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "StartsHeld",
                        Map.of(
                                "holds",
                                List.of(
                                        Map.of(
                                                "kind",
                                                "host",
                                                "id",
                                                "h1",
                                                "since",
                                                "2026-12-07T10:00:00Z",
                                                "by",
                                                "host:porelo-host",
                                                "reasons",
                                                List.of("down")))));

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .extracting(
                        o ->
                                ((PoreloStarts.Refusal.StartsHeld)
                                                ((PoreloStarts.Outcome.Refused) o).refusal())
                                        .holds())
                .as("the host's hold with who set it and why")
                .isEqualTo(
                        List.of(
                                new org.fuin.porelo.planner.core.porelo.StartsHolds.Hold(
                                        "host",
                                        "h1",
                                        java.time.Instant.parse("2026-12-07T10:00:00Z"),
                                        "host:porelo-host",
                                        List.of("down"))));
    }

    // Harm: another refusal lost with its parameters, so the person is told nothing.
    @Test
    void anotherRefusalKeepsItsNameAndItsParametersAsText() {
        final Stream calls = new Stream();
        calls.failure =
                ScriptedPorelo.refusal(
                        "Start",
                        "MadeWithAnother",
                        Map.of("task", "repo-1", "agent", "claude", "model", ""));

        final PoreloStarts.Outcome.Refused refused =
                (PoreloStarts.Outcome.Refused)
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null));

        assertThat(refused.refusal().name()).isEqualTo("MadeWithAnother");
        assertThat(((PoreloStarts.Refusal.Other) refused.refusal()).parameters())
                .contains(new PoreloStarts.Parameter("agent", "claude"));
    }

    // Harm: a start that ended without a task says only its exit code, so nobody can tell why
    // Porelo refused it.
    @Test
    void aFailedStartKeepsPorelosReasonAndItsLastWords() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of(
                                "step",
                                Map.of(
                                        "step",
                                        "CHECKS",
                                        "state",
                                        "FAILED",
                                        "text",
                                        "Checking the project",
                                        "cause",
                                        "'host' is the project's own repository")),
                        Map.of("exitCode", 2, "reason", "project_refused"));

        final PoreloStarts.Refusal.Other refused =
                (PoreloStarts.Refusal.Other)
                        ((PoreloStarts.Outcome.Refused)
                                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                                .start(offer(null)))
                                .refusal();

        assertThat(refused.parameters())
                .as("the reason word is a parameter beside the exit code")
                .contains(
                        new PoreloStarts.Parameter("exitCode", "2"),
                        new PoreloStarts.Parameter("reason", "project_refused"));
        assertThat(refused.detail())
                .as("the person reads Porelo's own words for the failed step")
                .contains("project_refused")
                .contains("Checking the project")
                .contains("'host' is the project's own repository");
    }

    // Harm: a warning before the host's refusal pushes the refusal out of the words the person
    // reads, so nobody can tell why the start ended.
    @Test
    void aFailedStartKeepsTheRefusalThatFollowsALongWarning() {
        final Stream calls = new Stream();
        final String refusal =
                "porelo-host: the certificate's key id is not 'porelo task ahead-1 by someone'";
        calls.replies =
                List.of(
                        Map.of(
                                "step",
                                Map.of(
                                        "step",
                                        "SHELL",
                                        "state",
                                        "FAILED",
                                        "text",
                                        "Starting the shell",
                                        "cause",
                                        "warning: " + "w".repeat(300) + "\n" + refusal)),
                        Map.of("exitCode", 65, "reason", "host_refused"));

        assertThat(refusedBy(calls).detail())
                .as("the host's refusal after the warning is kept, on its own line")
                .contains("\n" + refusal);
    }

    // Harm: Porelo's last line is lost where a start streams lines instead of steps.
    @Test
    void aFailedStartWithLinesKeepsItsLastLine() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of("line", "Checking the project"),
                        Map.of("line", "The agent stub cannot run here"),
                        Map.of("exitCode", 2, "reason", "agent_refused"));

        final PoreloStarts.Refusal.Other refused =
                (PoreloStarts.Refusal.Other)
                        ((PoreloStarts.Outcome.Refused)
                                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                                .start(offer(null)))
                                .refusal();

        assertThat(refused.detail())
                .as("the last line Porelo wrote before it ended")
                .contains("The agent stub cannot run here")
                .doesNotContain("Checking the project");
    }

    // Harm: the person reads that nothing was created and not why.
    @Test
    void aStartThatMadeNothingKeepsTheReasonBeforeThatLine() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of("line", "porelo: --effort is not taken by this agent"),
                        Map.of("line", "porelo: nothing was created"),
                        Map.of("exitCode", 64, "reason", "wrong_use"));

        assertThat(refusedBy(calls).detail())
                .as("the reason Porelo gave")
                .contains("--effort is not taken by this agent");
    }

    // Harm: a connection that broke taken as a refusal, so a started task is started again.
    @Test
    void aBrokenConnectionIsNoAnswer() {
        final Stream calls = new Stream();
        calls.failure = new TaskRecords.Unanswered("porelod does not answer");

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
    }

    private static Map<String, Object> listed(final String state, final String reason) {
        return Map.of(
                "id",
                "s1",
                "project",
                "example",
                "callerKey",
                "5b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b11",
                "state",
                state,
                "reason",
                reason);
    }

    private static Stream brokenAfterAStep() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("step", Map.of("step", "CONVERSATION", "state", "RUNNING")));
        calls.breaks = new TaskRecords.Unanswered("porelod does not answer Start");
        return calls;
    }

    // Harm: the person stops a start before it has an answer, and it goes on by itself and spends
    // the tokens they meant to save.
    @Test
    void aStartStoppedBeforeItsAnswerIsNeverSentAgain() {
        final Stream calls = brokenAfterAStep();
        final StartsOverCalls starts = new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5));
        assertThat(starts.start(offer(null))).isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);

        calls.starts = List.of(listed("STARTING", ""));
        assertThat(starts.start(offer(null)))
                .as("Porelo still takes back what it made")
                .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
        calls.starts = List.of();
        assertThat(starts.start(offer(null)))
                .as("a stopped start leaves the list")
                .isInstanceOfSatisfying(
                        PoreloStarts.Outcome.Refused.class,
                        refused ->
                                assertThat(refused.refusal())
                                        .isInstanceOfSatisfying(
                                                PoreloStarts.Refusal.Other.class,
                                                other ->
                                                        assertThat(other.parameters())
                                                                .containsExactly(
                                                                        new PoreloStarts.Parameter(
                                                                                "reason",
                                                                                "start_stopped"))));
        assertThat(calls.asked).as("the Starts sent").hasSize(1);
    }

    // Harm: a stopped start whose clean-up left something is taken for one that failed and is sent
    // again.
    @Test
    void aStoppedStartThatLeftSomethingIsNotSentAgain() {
        final Stream calls = brokenAfterAStep();
        final StartsOverCalls starts = new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5));
        starts.start(offer(null));

        calls.starts = List.of(listed("FAILED", "start_stopped"));

        assertThat(starts.start(offer(null))).isInstanceOf(PoreloStarts.Outcome.Refused.class);
        assertThat(calls.asked).hasSize(1);
    }

    // Harm: a start lost with Porelo's restart is taken for a stopped one and never made, or it is
    // sent while Porelo cannot say what became of it.
    @Test
    void aStartLostWithPoreloOrNeverTakenIsSentAgain() {
        final Stream calls = brokenAfterAStep();
        final StartsOverCalls starts = new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5));
        starts.start(offer(null));
        calls.starts = List.of(listed("FAILED", "start_failed"));
        calls.breaks = null;
        calls.replies = List.of(AGENT_STARTED);
        assertThat(starts.start(offer(null))).isInstanceOf(PoreloStarts.Outcome.Started.class);
        assertThat(calls.asked).as("lost with Porelo").hasSize(2);

        final Stream unheard = new Stream();
        unheard.failure = new TaskRecords.Unanswered("porelod does not answer Start");
        final StartsOverCalls again = new StartsOverCalls(unheard, NO_RUN, Duration.ofMillis(5));
        again.start(offer(null));
        unheard.failure = null;
        unheard.starts = List.of();
        unheard.replies = List.of(AGENT_STARTED);
        assertThat(again.start(offer(null))).isInstanceOf(PoreloStarts.Outcome.Started.class);
        assertThat(unheard.asked).as("Porelo never took it").hasSize(2);
    }

    // Harm: a start whose task came up as its answer broke off is told as stopped.
    @Test
    void aStartWhoseTaskIsUpAfterItsAnswerBrokeOffIsStarted() {
        final Stream calls = brokenAfterAStep();
        final StartsOverCalls starts =
                new StartsOverCalls(
                        calls,
                        (project, key) ->
                                new TaskLookup.Found.Task("repo-1", TaskLookup.State.RUNNING),
                        Duration.ofMillis(5));
        starts.start(offer(null));
        calls.starts = List.of();

        assertThat(starts.start(offer(null))).isInstanceOf(PoreloStarts.Outcome.Started.class);
        assertThat(calls.asked).hasSize(1);
    }

    // Harm: a stream that ended without a container read as a started task.
    @Test
    void aStreamWithoutAContainerIsNoAnswerWhereNothingSaysItFailed() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("line", "Working"));

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
    }

    // Harm: a locked vault read as any other refusal, so the person is told the start failed for
    // good where unlocking is all it takes.
    @Test
    void aLockedVaultAndAMissingSignInAreReadByTheirNames() {
        final Stream calls = new Stream();
        calls.failure = ScriptedPorelo.refusal("Start", "VaultLocked", Map.of());
        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked()));

        calls.failure = ScriptedPorelo.refusal("Start", "SignInNeeded", Map.of("agent", "claude"));
        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null)))
                .as("the agent to sign in is the one Porelo names")
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.SignInNeeded("claude")));

        calls.failure = ScriptedPorelo.refusal("Start", "SignInNeeded", Map.of("agent", " "));
        assertThat(
                        ((PoreloStarts.Outcome.Refused)
                                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                                .start(offer(null)))
                                .refusal())
                .as("nobody can wait for an agent without a name, so the person is asked")
                .isInstanceOf(PoreloStarts.Refusal.Other.class);
    }

    // Harm: the planner's own sentence around a refusal's name reaches the person as Porelo's
    // words.
    @Test
    void aRefusalPoreloGaveNoWordsForCarriesNone() {
        final Stream calls = new Stream();
        for (final Map<String, Object> given :
                List.<Map<String, Object>>of(
                        Map.of("model", "some-model"),
                        Map.of("model", "some-model", "detail", " "))) {
            calls.failure = ScriptedPorelo.refusal("Start", "UnknownModel", given);
            assertThat(otherRefusal(calls).detail()).as("words for %s", given).isEmpty();
        }

        calls.failure =
                ScriptedPorelo.refusal("Start", "UnknownModel", Map.of("detail", "No such model."));
        assertThat(otherRefusal(calls).detail())
                .as("Porelo's own words")
                .isEqualTo("No such model.");
    }

    private static PoreloStarts.Refusal.Other otherRefusal(final Stream calls) {
        return (PoreloStarts.Refusal.Other)
                ((PoreloStarts.Outcome.Refused)
                                new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                        .start(offer(null)))
                        .refusal();
    }

    // Harm: an assistant started with an empty repository name or with readOnly beside every
    // repository, each of which Start refuses, or without its workspace over every repository.
    @Test
    void theAssistantIsStartedWithNoRepositoryAndEveryRepositoryReadOnly() {
        final Role assisting =
                new Role(
                        "assistant",
                        Role.End.REPORTS_FINDINGS,
                        Role.Workspace.ALL_REPOSITORIES,
                        false,
                        true,
                        List.of(Role.Right.REPORT));
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "talk-1"));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(
                        new PoreloStarts.Offer(
                                "example",
                                new Offered(
                                        "6b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b12",
                                        new WorkOrder.Task(
                                                "", List.of(), assisting, "claude", "opus", null,
                                                "AGENT", "talk", List.of(), "", null, null,
                                                List.of(), Map.of(), false, false, null, null)),
                                null,
                                240,
                                true,
                                "planner/press/6b1c9c5e-6d2f-4a52-9a3e-0d1f4f7a1b12",
                                null));

        assertThat(calls.asked)
                .singleElement()
                .satisfies(
                        p ->
                                assertThat(p)
                                        .doesNotContainKeys("repository", "readOnly")
                                        .containsEntry("allRepositories", true)
                                        .containsEntry("toolGrants", List.of())
                                        .containsEntry("rights", List.of("report")));
    }

    // Harm: Porelo refuses every start of a role whose workspace is named by two members, or a task
    // meant to read alone starts with a gate of its own.
    @ParameterizedTest
    @CsvSource({
        "OWN,",
        "READ_ONLY, readOnly",
        "ALL_REPOSITORIES, allRepositories",
        "NONE, noGate",
    })
    void aRolesWorkspaceIsNamedByItsOneMemberAlone(
            final Role.Workspace workspace, final @Nullable String member) {
        final Role role =
                new Role(
                        "overseer",
                        Role.End.REPORTS_FINDINGS,
                        workspace,
                        false,
                        true,
                        List.of(Role.Right.REPORT));
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(offer(null, "UNATTENDED", role));

        final Map<String, Object> asked = calls.asked.getFirst();
        assertThat(
                        java.util.stream.Stream.of("readOnly", "allRepositories", "noGate")
                                .filter(asked::containsKey))
                .as("the workspace members of " + workspace)
                .isEqualTo(member == null ? List.of() : List.of(member));
        if (member != null) {
            assertThat(asked).containsEntry(member, true);
        }
        assertThat(asked.get("repository"))
                .as("Start refuses a repository beside every repository")
                .isEqualTo(workspace == Role.Workspace.ALL_REPOSITORIES ? null : "repo");
    }

    // Harm: Porelo refuses a start that names a right it does not know, so no deputy ever starts.
    @Test
    void aDeputysStartNamesPorelosRightsWithoutDecide() {
        final Role deputy =
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE));
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(offer(null, "UNATTENDED", deputy));

        assertThat(calls.asked.getFirst()).containsEntry("rights", List.of("report"));
    }

    // Harm: an agent that takes no model is ordered one and Porelo refuses every start of it.
    @Test
    void anAgentPoreloSaysTakesNoModelStartsWithoutTheOrderedModel() {
        final Stream calls = new Stream();
        calls.agents = Map.of("agents", List.of(Map.of("name", "claude", "label", "Claude")));
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null));
        assertThat(calls.asked.get(0))
                .as("an agent whose definition declares no model flag starts with none")
                .doesNotContainKey("model")
                .containsEntry("agent", "claude");
    }

    // Harm: the model the person chose is dropped for an agent that takes one.
    @Test
    void anAgentWithAModelFlagStartsWithTheOrderedModel() {
        final Stream calls = new Stream();
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null));
        assertThat(calls.asked.get(0))
                .as("an agent that takes a model gets the one ordered")
                .containsEntry("model", "opus");
    }

    // Harm: a list Porelo could not give drops the model silently; Start then says itself what it
    // refuses.
    @Test
    void agentsPoreloCannotListKeepTheOrderedModel() {
        final Stream calls = new Stream();
        calls.agentsFailure = new IllegalStateException("porelod gone");
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null));
        assertThat(calls.asked.get(0))
                .as("without Porelo's list the ordered model goes to Start")
                .containsEntry("model", "opus");
    }

    private static PoreloStarts.Refusal.Other refusedBy(final Stream calls) {
        return (PoreloStarts.Refusal.Other)
                ((PoreloStarts.Outcome.Refused)
                                new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                        .start(offer(null)))
                        .refusal();
    }

    // Harm: a later step's words hide why the start failed.
    @Test
    void theFailedStepsWordsStandEvenWhenALaterStepFollows() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of(
                                "step",
                                Map.of(
                                        "step",
                                        "CHECKS",
                                        "state",
                                        "FAILED",
                                        "text",
                                        "Checking the project",
                                        "cause",
                                        "no model flag")),
                        Map.of(
                                "step",
                                Map.of("step", "CLEANUP", "state", "DONE", "text", "Cleaning up")),
                        Map.of("exitCode", 2, "reason", "agent_refused"));
        assertThat(refusedBy(calls).detail())
                .as("the failed step says why, not the one after it")
                .contains("no model flag")
                .doesNotContain("Cleaning up");
    }

    // Harm: Porelo's words turn the window's text around or pass the bound the contract holds.
    @Test
    void porelosWordsReachTheRefusalBoundedAndWithoutTurningCharacters() {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of("line", "first\u2028second\u202Eturned " + "x".repeat(1000)),
                        Map.of("exitCode", 2, "reason", "agent\u2029refused" + "y".repeat(500)));
        final PoreloStarts.Refusal.Other refused = refusedBy(calls);
        assertThat(refused.detail())
                .as("no line or direction character of Porelo's reaches the window")
                .doesNotContain("\u2028", "\u2029", "\u202E")
                .hasSizeLessThanOrEqualTo(StartRefusal.MOST_DETAIL);
        assertThat(refused.parameters())
                .as("the reason word is cleaned and bounded too")
                .allSatisfy(
                        each ->
                                assertThat(each.value())
                                        .doesNotContain("\u2029")
                                        .hasSizeLessThan(260));
    }

    // Harm: an answer of another form than Porelo's drops a model the agent takes.
    @Test
    void aModelFlagOfAnotherFormThanTextKeepsTheModel() {
        final Stream calls = new Stream();
        calls.agents = Map.of("agents", List.of(Map.of("name", "claude", "modelFlag", 7)));
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer(null));
        assertThat(calls.asked.get(0))
                .as("only an absent or blank flag says the agent takes no model")
                .containsEntry("model", "opus");
    }

    private static PoreloStarts.Offer inChat(final String conversation) {
        final PoreloStarts.Offer plain = offer("planner/a1");
        return new PoreloStarts.Offer(
                plain.project(),
                plain.offered(),
                plain.rerun(),
                plain.runMinutes(),
                plain.more(),
                plain.certifiedAhead(),
                conversation);
    }

    // Harm: a task of a plan is started beside the plan's chat, or one in no plan is refused for a
    // chat it never named.
    @Test
    void aStartNamesTheChatExactlyWhenTheOfferDoes() {
        final Stream calls = new Stream();
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(inChat("plan-a1"));
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(offer("planner/r1"));

        assertThat(calls.asked.get(0)).containsEntry("conversation", "plan-a1");
        assertThat(calls.asked.get(1)).doesNotContainKey("conversation");
    }

    private static PoreloStarts.Offer withFileAndValue(final @Nullable String rerun) {
        final PoreloStarts.Offer plain = offer(null);
        final WorkOrder.Task task = plain.order();
        return new PoreloStarts.Offer(
                plain.project(),
                new Offered(
                        plain.callerKey(),
                        new WorkOrder.Task(
                                task.repository(),
                                task.issues(),
                                task.role(),
                                task.agent(),
                                task.model(),
                                task.effort(),
                                task.mode(),
                                task.prompt(),
                                task.readLanded(),
                                task.basis(),
                                null,
                                null,
                                List.of(new WorkOrder.Given("repo-1.md", "the design")),
                                Map.of(
                                        "ISSUE",
                                        List.of("example-org/repo#1"),
                                        "PHASE",
                                        List.of("Rework")),
                                false,
                                false,
                                null,
                                null)),
                rerun,
                plain.runMinutes(),
                plain.more(),
                null,
                null);
    }

    // Harm: Porelo refuses a rework in a task that stands, since a start of it names a model, an
    // effort, files, values or work to read, which it keeps as they were made.
    @Test
    void aStartOfATaskThatStandsNamesNothingItKeeps() {
        final Stream calls = new Stream();
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(withFileAndValue("repo-1"));
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(withFileAndValue(null));

        assertThat(calls.asked.get(0))
                .containsEntry("task", "repo-1")
                .containsEntry("prompt", "build it")
                .as("rights changed in the rules are refused, not passed over")
                .containsKey("rights")
                .doesNotContainKeys("model", "effort", "given", "parameters", "readLanded");
        assertThat(calls.asked.get(1))
                .as("a new task gets them all")
                .containsKeys("model", "effort", "given", "parameters", "readLanded");
    }

    private static PoreloStarts.Outcome again(final int exitCode, final @Nullable String reason) {
        final Stream calls = new Stream();
        final Map<String, Object> last = new java.util.LinkedHashMap<>();
        last.put("container", "repo-1");
        last.put("exitCode", exitCode);
        if (reason != null) {
            last.put("reason", reason);
        }
        calls.replies = List.of(last);
        return new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(withFileAndValue("repo-1"));
    }

    // Harm: a refused rework is shown as started, so its issue waits for a run that never began.
    @Test
    void aRefusedStartOfATaskThatStandsIsNoStartThoughItNamesItsContainer() {
        assertThat(again(64, "task_kept_as_made"))
                .isInstanceOf(PoreloStarts.Outcome.Refused.class)
                .extracting(o -> ((PoreloStarts.Outcome.Refused) o).refusal())
                .isInstanceOf(PoreloStarts.Refusal.Other.class);
        assertThat(again(69, "vault_locked"))
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked()));
        assertThat(List.of(again(65, "task_running"), again(75, "last_run_just_ended")))
                .as("these pass by themselves")
                .containsOnly(new PoreloStarts.Outcome.NoAnswer());
        assertThat(again(65, "starts_held"))
                .as("a hold waits as one of a new task does")
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.StartsHeld(List.of())));
        assertThat(again(1, null))
                .as("its agent ran and failed")
                .isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
    }

    // Harm: Porelo refuses every rework in a task that stands, since a start of it names files or
    // values, which it keeps as they were made.
    @Test
    void aStartOfATaskThatStandsNamesNoFilesAndNoValues() {
        final Stream calls = new Stream();
        final StandingTasks tasks = new StandingTasks("repo-1", () -> null);
        calls.tasks = tasks;
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(withFileAndValue(null));
        tasks.ends("repo-1", "Built");

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(withFileAndValue("repo-1"));

        assertThat(calls.asked.get(0))
                .as("a new task gets both")
                .containsKeys("given", "parameters");
        assertThat(calls.asked.get(1))
                .containsEntry("task", "repo-1")
                .containsEntry("prompt", "build it");
        assertThat(tasks.runs("repo-1")).as("Porelo runs the task again").isEqualTo(2);
    }

    // Harm: an issue is shown at work and waits for ever for a run Porelo refused to begin.
    @Test
    void aStartPoreloRefusesOfATaskThatStandsIsNotReadAsStartedThoughItNamesTheContainer() {
        final Stream calls = new Stream();
        final StandingTasks tasks = new StandingTasks("repo-1", () -> null);
        calls.tasks = tasks;
        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(withFileAndValue(null));

        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(withFileAndValue("repo-1")))
                .as("while its run goes on")
                .isNotInstanceOf(PoreloStarts.Outcome.Started.class);

        tasks.ends("repo-1", "Built");
        tasks.stopsAndItsCertificateEnds("repo-1");
        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(withFileAndValue("repo-1")))
                .as("once its certificate ended")
                .isInstanceOfSatisfying(
                        PoreloStarts.Outcome.Refused.class,
                        refused ->
                                assertThat(refused.refusal())
                                        .isInstanceOfSatisfying(
                                                PoreloStarts.Refusal.Other.class,
                                                other ->
                                                        assertThat(other.parameters())
                                                                .contains(
                                                                        new PoreloStarts.Parameter(
                                                                                "reason",
                                                                                "certification_refused"))));
    }

    private static PoreloStarts.Refusal unreachable(final int exitCode, final String reason) {
        final Stream calls = new Stream();
        calls.replies =
                List.of(
                        Map.of(
                                "step",
                                Map.of(
                                        "step",
                                        "CHECKS",
                                        "state",
                                        "FAILED",
                                        "text",
                                        "Putting the task into its chat",
                                        "cause",
                                        "the homeserver does not answer")),
                        Map.of("exitCode", exitCode, "reason", reason));
        return ((PoreloStarts.Outcome.Refused)
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(inChat("plan-a1")))
                .refusal();
    }

    // Harm: a chat that passes by itself asks the person, who can do nothing about it.
    @Test
    void aChatOutOfReachForNowIsWaitedForWithPorelosWords() {
        assertThat(unreachable(75, "conversation_being_taken_out"))
                .isInstanceOfSatisfying(
                        PoreloStarts.Refusal.ConversationUnreachable.class,
                        refusal ->
                                assertThat(refusal.detail())
                                        .contains("the homeserver does not answer"));
    }

    // Harm: a plan stops for good and asks the person for a shortage that passes by itself.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tooLittleMemoryIsWaitedForWithPorelosWords(final boolean stands) {
        final Stream calls = new Stream();
        final Map<String, Object> last = new java.util.LinkedHashMap<>();
        last.put("exitCode", 75);
        last.put("reason", "memory_short");
        if (stands) {
            last.put("container", "repo-1");
        }
        calls.replies =
                List.of(
                        Map.of(
                                "step",
                                Map.of(
                                        "step",
                                        "CHECKS",
                                        "state",
                                        "FAILED",
                                        "text",
                                        "2 GB of your 32 GB are free")),
                        last);
        assertThat(
                        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                                .start(withFileAndValue(stands ? "repo-1" : null)))
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.MemoryShort(
                                        "2 GB of your 32 GB are free")));
    }

    // Harm: a locked vault is shown as a broken chat.
    @ParameterizedTest
    @CsvSource({"77, vault_needed", "69, vault_locked"})
    void aStartThatNeedsTheLockedVaultWaitsForTheVault(final int exitCode, final String reason) {
        assertThat(unreachable(exitCode, reason)).isEqualTo(new PoreloStarts.Refusal.VaultLocked());
    }

    // Harm: a start that ends for the missing sign-in asks the person and never starts by itself.
    @Test
    void aStartThatEndsForAMissingSignInWaitsForTheAgentItNames() {
        final PoreloStarts.Offer named = offer(null);
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("exitCode", 69, "reason", "sign_in_needed"));

        assertThat(new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)).start(named))
                .isEqualTo(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.SignInNeeded(named.agent())));
    }

    // Harm: a chat that stays out of reach, or a start Porelo refuses, waits for ever unseen.
    @ParameterizedTest
    @CsvSource({"69, conversations_unreachable", "64, task_kept_as_made"})
    void aChatOnlyThePersonSettlesAsksThePersonWithPorelosWords(
            final int exitCode, final String reason) {
        assertThat(unreachable(exitCode, reason))
                .isInstanceOfSatisfying(
                        PoreloStarts.Refusal.Other.class,
                        refusal ->
                                assertThat(refusal.detail())
                                        .contains("the homeserver does not answer"));
    }

    // Harm: another failure with the same exit code is taken for the chat's and never shown.
    @Test
    void theSameExitCodeForAnotherReasonAsksThePerson() {
        assertThat(unreachable(75, "agent_refused")).isInstanceOf(PoreloStarts.Refusal.Other.class);
    }

    // Harm: a task gets everything the project releases, since its role names no tools and the
    // start
    // says nothing of them, or other tools than its role names, brought back as well as new.
    @ParameterizedTest
    @CsvSource({"false,", "true,", "false, repo-1", "true, repo-1"})
    void eachStartNamesExactlyItsRolesToolsAndNoneAsAnEmptyList(
            final boolean named, final @Nullable String rerun) {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));
        final PoreloStarts.Offer plain =
                offer(null, "UNATTENDED", Tools.role(named ? Tools.NAMED : List.of()));

        new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5))
                .start(
                        new PoreloStarts.Offer(
                                plain.project(), plain.offered(), rerun, 240, true, null, null));

        assertThat(calls.asked)
                .singleElement()
                .satisfies(
                        p ->
                                assertThat(p)
                                        .containsEntry(
                                                "toolGrants", named ? Tools.SENT : List.of()));
    }

    // Harm: an older Porelo drops a role's tools and gives its task all the project releases, or
    // work without tools no longer starts there.
    @ParameterizedTest
    @CsvSource({"1.2, true, false", "1.3, true, true", "1.2, false, true"})
    void aStartWithToolsGoesOnlyToAPoreloThatJudgesThem(
            final String version, final boolean named, final boolean started) {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        final PoreloStarts.Outcome outcome =
                new ToolStarts(
                                new StartsOverCalls(calls, NO_RUN, Duration.ofMillis(5)),
                                new ToolSupport(new FakeCalls(method -> Tools.info(version))))
                        .start(
                                offer(
                                        null,
                                        "UNATTENDED",
                                        Tools.role(named ? Tools.NAMED : List.of())));

        assertThat(calls.asked).as("the starts sent").hasSize(started ? 1 : 0);
        if (started) {
            assertThat(outcome).isEqualTo(new PoreloStarts.Outcome.Started("repo-1"));
            return;
        }
        assertThat(((PoreloStarts.Outcome.Refused) outcome).refusal())
                .isInstanceOfSatisfying(
                        PoreloStarts.Refusal.Other.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("ToolNotReleased");
                            assertThat(refusal.detail()).contains("author", "1.3");
                        });
    }

    // Harm: a Porelo that is down for a moment turns work into a refusal the person must answer.
    @Test
    void aPoreloThatDoesNotSayWhetherItJudgesToolsGetsNoStartAndNoRefusalIsMade() {
        final Stream calls = new Stream();
        calls.replies = List.of(Map.of("container", "repo-1"));

        for (final FakeCalls unsaid :
                List.of(
                        FakeCalls.silent(),
                        new FakeCalls(
                                method -> {
                                    throw ScriptedPorelo.refusal(method, "Unavailable", Map.of());
                                }))) {
            assertThat(
                            new ToolStarts(
                                            new StartsOverCalls(
                                                    calls, NO_RUN, Duration.ofMillis(5)),
                                            new ToolSupport(unsaid))
                                    .start(offer(null, "UNATTENDED", Tools.role(Tools.NAMED))))
                    .isInstanceOf(PoreloStarts.Outcome.NoAnswer.class);
        }
        assertThat(calls.asked).isEmpty();
    }
}
