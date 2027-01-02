package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.junit.jupiter.api.Test;

/** Tests the start of an analysis's agent over Porelo's calls. */
class AnalysisTasksTest {

    private static final Role ROLE =
            new Role(
                    "reader",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    true,
                    true,
                    List.of(Role.Right.REPLY));

    private static AnalysisTasks tasks(final Map<String, Object> reply) {
        return tasks(new FakeCalls(method -> reply), ROLE);
    }

    private static AnalysisTasks tasks(final FakeCalls calls, final Role reader) {
        return tasks(calls, () -> reader);
    }

    private static AnalysisTasks tasks(
            final org.fuin.porelo.planner.app.PoreloCalls calls,
            final java.util.function.Supplier<Role> reader) {
        return new AnalysisTasks(
                calls,
                "project",
                "machine-a",
                role -> reader.get(),
                java.util.Set::of,
                (name, since) -> List.of(),
                () -> RepositoryKeys.SAME,
                story -> "#12");
    }

    private static AgentTasks.Start start() {
        return new AgentTasks.Start(
                "analysis-1",
                List.of("ST1"),
                new Agent(
                        "lane-a",
                        Agent.Kind.LANE,
                        List.of("repo"),
                        false,
                        "reader",
                        "claude",
                        "opus"),
                "plan-1",
                "echo marker",
                Map.of(),
                "result.md",
                "planner/analysis/analysis-1/k1");
    }

    // Harm: a lane reads another repository than the one it analyzes, or Porelo refuses it.
    @Test
    void aLanesStartNamesItsRepositoryByPorelosKey() {
        assertThat(lane("porelo").toDocument()).containsEntry("repository", "core");
        assertThatThrownBy(() -> lane("core"))
                .as("a key is no name of the board's")
                .isInstanceOf(TaskRecords.Unanswered.class)
                .hasMessageContaining("names no repository core");
    }

    private static org.fuin.porelo.contracts.daemon.taskcontrol.StartRequest lane(
            final String repository) {
        final Agent agent =
                new Agent(
                        "lane-a",
                        Agent.Kind.LANE,
                        List.of(repository),
                        false,
                        "reader",
                        "claude",
                        "opus");
        return new AnalysisTasks(
                        new FakeCalls(method -> Map.of()),
                        "porelo",
                        "machine-a",
                        role -> ROLE,
                        java.util.Set::of,
                        (name, since) -> List.of(),
                        () -> org.fuin.porelo.planner.app.RenamedRepositories.KEYS,
                        story -> "#12")
                .request(
                        new AgentTasks.Start(
                                "analysis-1",
                                List.of("ST1"),
                                agent,
                                "plan-1",
                                "echo marker",
                                Map.of(),
                                "result.md",
                                "key"),
                        ROLE,
                        "key");
    }

    // Harm: Porelo's own words of why it refused a start are dropped, so the person sees only an
    // exit code and a word.
    @Test
    void aStartPoreloRefusedSaysPorelosOwnWordsOfTheRefusal() {
        for (final Object output :
                List.<Object>of(
                        List.of(
                                "Checking the agent.",
                                "The model opus is not one claude takes."))) {
            assertThatThrownBy(
                            () ->
                                    tasks(
                                                    Map.of(
                                                            "exitCode",
                                                            64,
                                                            "reason",
                                                            "wrong_use",
                                                            "output",
                                                            output))
                                            .start(start()))
                    .as("%s", output)
                    .isInstanceOfSatisfying(
                            AnalysisStartRefused.class,
                            refused -> {
                                assertThat(refused.refusal().name()).isEqualTo("StartFailed");
                                assertThat(refused.refusal().parameters())
                                        .containsEntry("exitCode", "64")
                                        .containsEntry("reason", "wrong_use");
                                assertThat(refused.refusal().detail())
                                        .contains("The model opus is not one claude takes.");
                            });
        }
    }

    // Harm: an analysis's agent is started as a task that runs nothing until someone attaches, so
    // no agent of the analysis ever works.
    @Test
    void eachAgentsStartOpensItsAttendedSessionAtOnce() {
        final Map<String, Object> asked =
                tasks(Map.of()).request(start(), ROLE, "key").toDocument();

        assertThat(asked)
                .as("an agent's task whose session starts at once")
                .containsEntry("mode", "AGENT")
                .containsEntry("openSession", true);
    }

    // Harm: two analyses a person cannot tell apart in the list, and the wrong one is stopped; or
    // the window asks to certify an analysis's agent for another week, though its time is over.
    @Test
    void anAgentsStartCarriesItsNameAndThatItsCertificateIsMeantToEnd() {
        assertThat(lane("porelo").toDocument())
                .containsEntry("display", "Analysis · #12 · core")
                .containsEntry("certificateMeantToEnd", true);
        final AgentTasks.Start lane = start();
        final AgentTasks.Start whole =
                new AgentTasks.Start(
                        lane.analysis(),
                        lane.stories(),
                        new Agent(
                                "architect",
                                Agent.Kind.REVIEWER,
                                List.of(),
                                true,
                                "reader",
                                "claude",
                                "opus"),
                        lane.chat(),
                        lane.prompt(),
                        lane.given(),
                        lane.result(),
                        lane.key());
        assertThat(tasks(Map.of()).request(whole, ROLE, "key").toDocument())
                .as("a reviewer of the whole project")
                .containsEntry("display", "Analysis · #12 · all repositories");
    }

    // Harm: a reply without lines says something it was never told, or loses what it says today.
    @Test
    void aStartRefusedWithoutLinesHasNoWordsOfPorelo() {
        assertThatThrownBy(
                        () -> tasks(Map.of("exitCode", 64, "reason", "wrong_use")).start(start()))
                .isInstanceOfSatisfying(
                        AnalysisStartRefused.class,
                        refused -> assertThat(refused.refusal().detail()).isEmpty());
    }

    // Harm: an agent that is not signed in is told as a Porelo nobody reaches, so the person looks
    // at the wrong place.
    @Test
    void aStartPoreloRefusedByNameKeepsTheNameAndWhatItNames() {
        final FakeCalls calls =
                new FakeCalls(
                        method -> {
                            throw ScriptedPorelo.refusal(
                                    "Start", "SignInNeeded", Map.of("agent", "claude"));
                        });

        assertThatThrownBy(() -> tasks(calls, ROLE).start(start()))
                .isInstanceOfSatisfying(
                        AnalysisStartRefused.class,
                        refused -> {
                            assertThat(refused.refusal().name()).isEqualTo("SignInNeeded");
                            assertThat(refused.refusal().parameters())
                                    .containsExactly(Map.entry("agent", "claude"));
                            assertThat(refused.refusal().detail())
                                    .as("Porelo sent no words")
                                    .isEmpty();
                        });
    }

    // Harm: a Start whose end nobody told is called refused, though its task may stand.
    @Test
    void aStartThatEndedWithoutSayingHowIsNoRefusal() {
        assertThatThrownBy(() -> tasks(Map.of()).start(start()))
                .isInstanceOf(TaskRecords.Unanswered.class)
                .isNotInstanceOf(AnalysisStartRefused.class);
    }

    // Harm: words Porelo said that turn a line or hide text reach the log and the answer as they
    // are.
    @Test
    void theWordsOfARefusalLoseWhatWouldTurnOrHideALine() {
        assertThatThrownBy(
                        () ->
                                tasks(
                                                Map.of(
                                                        "exitCode",
                                                        64,
                                                        "output",
                                                        List.of("bad\u001b[2Jwords\u202e")))
                                        .start(start()))
                .isInstanceOfSatisfying(
                        AnalysisStartRefused.class,
                        failed ->
                                assertThat(failed.refusal().detail())
                                        .doesNotContain("\u001b", "\u202e")
                                        .contains("bad"));
    }

    // Harm: an analysis's agent gets everything the project releases, since its role names no tools
    // and the start says nothing of them, or other tools than its role names.
    @Test
    void anAgentWhoseRoleNamesNoToolsIsStartedWithAnEmptyListOfThem() {
        assertThat(tasks(Map.of()).request(start(), ROLE, "key").toDocument())
                .containsEntry("toolGrants", List.of());
    }

    // Harm: an analysis's agent gets other tools than its role names.
    @Test
    void anAgentIsStartedWithExactlyItsRolesTools() {
        assertThat(
                        tasks(new FakeCalls(method -> Map.of()), Tools.role(Tools.NAMED))
                                .request(start(), Tools.role(Tools.NAMED), "key")
                                .toDocument())
                .containsEntry("toolGrants", Tools.SENT);
    }

    // Harm: an older Porelo drops the role's tools and gives the agent all the project releases.
    @Test
    void anAgentWithToolsIsStartedOnlyByAPoreloThatJudgesThem() {
        final java.util.concurrent.atomic.AtomicReference<String> version =
                new java.util.concurrent.atomic.AtomicReference<>("1.2");
        final FakeCalls calls =
                new FakeCalls(
                        method ->
                                method.equals("Info")
                                        ? Tools.info(version.get())
                                        : Map.of("container", "box-1"));
        final AnalysisTasks tasks = tasks(calls, Tools.role(Tools.NAMED));

        assertThatThrownBy(() -> tasks.start(start()))
                .isInstanceOf(TaskRecords.Unanswered.class)
                .hasMessageContaining("author")
                .hasMessageContaining("1.3");
        assertThat(calls.asked).noneMatch(asked -> asked.startsWith("Start "));

        version.set("1.3");
        assertThat(tasks.start(start()).name()).isEqualTo("box-1");
    }

    // Harm: the work rules gain tools for the role while its agent is started, so they go to a
    // Porelo
    // that was never asked whether it judges them and that drops them.
    @Test
    void theRoleAskedAboutIsTheOneTheAgentIsStartedWith() {
        final java.util.Deque<Role> now =
                new java.util.ArrayDeque<>(List.of(Tools.role(List.of()), Tools.role(Tools.NAMED)));
        final Map<String, Object> asked = new java.util.concurrent.ConcurrentHashMap<>();
        final AnalysisTasks tasks =
                tasks(
                        new ScriptedPorelo() {
                            @Override
                            public Map<String, Object> call(
                                    final String method,
                                    final Map<String, Object> parameters,
                                    final java.time.Duration limit) {
                                asked.put(method, parameters);
                                return method.equals("Info")
                                        ? Tools.info("1.2")
                                        : Map.of("container", "box-1");
                            }
                        },
                        () -> now.size() > 1 ? now.pop() : now.getFirst());

        tasks.start(start());

        assertThat(asked).doesNotContainKey("Info");
        assertThat(asked.get("Start"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("toolGrants", List.of());
    }

    // Harm: an agent Porelo could not stop yet counts as stopped, and it spends on past its bound.
    @Test
    void aStopThatLeftTheTaskRunningIsNoStop() {
        final Task task = new Task("machine-a", "project", "task-1");
        assertThatThrownBy(() -> stopped("STILL_RUNNING").stop(task))
                .as("still running")
                .isInstanceOf(TaskRecords.Unanswered.class);
        for (final String over : List.of("STOPPED", "NOT_A_TASK", "NOTHING_TO_STOP")) {
            assertThatCode(() -> stopped(over).stop(task)).as(over).doesNotThrowAnyException();
        }
    }

    // Harm: an agent still being started is lost, or a container whose agent never ran counts, and
    // the usage waits for good for a record nobody writes.
    @Test
    void aStartWithoutARecordedAnswerIsUnderWayOrRanOrNeverRan() {
        final String key = "planner/analysis/analysis-1/k1";
        final Task ran = new Task("machine-a", "project", "task-1");
        final TaskRecord record =
                new TaskRecord(
                        "task-1",
                        "task-1",
                        "project",
                        null,
                        List.of(),
                        AT,
                        AT.plusSeconds(1),
                        TaskRecord.End.STOPPED,
                        List.of(),
                        key);
        final Map<String, Object> starting =
                Map.of("project", "project", "callerKey", key, "state", "STARTING");

        assertThat(became(List.of(), List.of(starting), List.of(), key))
                .isEqualTo(new AgentTasks.Became.UnderWay());
        assertThat(became(List.of(row(key, true)), List.of(), List.of(), key))
                .as("up, before its record")
                .isEqualTo(new AgentTasks.Became.Ran(ran));
        assertThat(became(List.of(), List.of(), List.of(record), key))
                .as("removed since")
                .isEqualTo(new AgentTasks.Became.Ran(ran));
        assertThat(became(List.of(row(key, false)), List.of(), List.of(), key))
                .as("a container whose agent never ran")
                .isEqualTo(new AgentTasks.Became.None());
        assertThat(became(List.of(), List.of(), List.of(record), "another"))
                .isEqualTo(new AgentTasks.Became.None());
    }

    // Harm: one form of an agent's end stays unseen, and the person waits for it until the bound.
    @Test
    void aTaskHasEndedWhereItIsGoneRunsNoMoreOrItsAgentEnded() {
        final List<Task> asked =
                java.util.stream.Stream.of("runs", "waits", "stopped", "ended", "gone", "other")
                        .map(name -> new Task("machine-a", "project", name))
                        .toList();
        final List<Map<String, Object>> listed =
                List.of(
                        listed("project", "runs", true, "WORKING"),
                        listed("project", "waits", true, "AT_REST"),
                        listed("project", "stopped", false, "DEAD"),
                        listed("project", "ended", true, "ENDED"),
                        listed("another", "other", true, "WORKING"));

        final AgentTasks.Doing doing = tasks(Map.of("tasks", listed)).doing(asked);
        assertThat(doing.ended())
                .extracting(Task::name)
                .containsExactlyInAnyOrder("stopped", "ended", "gone", "other");
        assertThat(doing.resting())
                .as("the one at its prompt, which alone is asked again")
                .extracting(Task::name)
                .containsExactly("waits");
        assertThatThrownBy(
                        () ->
                                tasks(
                                                new FakeCalls(
                                                        method -> {
                                                            throw new TaskRecords.Unanswered(
                                                                    "away");
                                                        }),
                                                ROLE)
                                        .doing(asked))
                .as("silence says nothing of a task")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }

    private static Map<String, Object> listed(
            final String project, final String name, final boolean running, final String activity) {
        return Map.of("name", name, "project", project, "running", running, "activity", activity);
    }

    private static final java.time.Instant AT = java.time.Instant.parse("2026-12-20T18:15:56Z");

    private static Map<String, Object> row(final String key, final boolean running) {
        return Map.of("name", "task-1", "project", "project", "callerKey", key, "running", running);
    }

    private static AgentTasks.Became became(
            final List<Map<String, Object>> tasks,
            final List<Map<String, Object>> starts,
            final List<TaskRecord> records,
            final String key) {
        return new AnalysisTasks(
                        new FakeCalls(method -> Map.of("tasks", tasks, "starts", starts)),
                        "project",
                        "machine-a",
                        role -> ROLE,
                        java.util.Set::of,
                        (name, since) -> records,
                        () -> RepositoryKeys.SAME,
                        story -> "#12")
                .became(key, AT);
    }

    private static AnalysisTasks stopped(final String outcome) {
        return tasks(Map.of("outcome", outcome));
    }
}
