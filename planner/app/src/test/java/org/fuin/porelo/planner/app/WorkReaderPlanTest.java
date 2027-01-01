package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.fuin.porelo.planner.core.AssistantRules;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.WatchRules;
import org.fuin.porelo.planner.core.Work;
import org.junit.jupiter.api.Test;

/** The work rules' bounds of a new plan, and the faults a wrong one loads with. */
class WorkReaderPlanTest {

    private static final String RULES =
            """
            roles:
              author: {end: push, workspace: own, rights: [push, reply]}
            work:
              Implementing:
                from: [Backlog]
                done: Review
                per: repository
                modes: [UNATTENDED]
                order: "Build {issues} of {story}."
                models: {claude-code: claude-opus-5-5}
                role: author
            """;

    @Test
    void rulesWithoutAPlanNameNoBoundsSoTheBuiltInOnesHold() {
        // Harm: a project that never set a plan's bounds gets none, or a fault it cannot mend.
        final Work work = WorkReader.read(RULES);

        assertThat(work.plan()).as("the plan's bounds").isNull();
        assertThat(work.faults()).as("the faults").isEmpty();
    }

    @Test
    void thePlansHoursAndTokensAreRead() {
        // Harm: the person's own bounds are dropped and the plan runs on the defaults.
        final Work work = WorkReader.read(RULES + "plan: {hours: 8, tokens: 1000}\n");

        assertThat(work.plan()).as("the plan's bounds").isEqualTo(new Work.PlanBounds(8, 1000));
        assertThat(work.faults()).as("the faults").isEmpty();
    }

    @Test
    void aPlanNamingOneBoundTakesTheBuiltInOneForTheOther() {
        // Harm: a plan with hours alone gets no usage bound at all.
        assertThat(WorkReader.read(RULES + "plan: {hours: 3}\n").plan())
                .as("hours alone")
                .isEqualTo(new Work.PlanBounds(3, 600_000_000L));
        assertThat(WorkReader.read(RULES + "plan: {tokens: 5}\n").plan())
                .as("tokens alone")
                .isEqualTo(new Work.PlanBounds(12, 5));
    }

    @Test
    void aWrongBoundIsALoadFaultAndTheRulesStillLoad() {
        // Harm: a wrong bound passes unseen, or hides every rule of the file.
        for (final String wrong :
                java.util.List.of(
                        "plan: {hours: 0}",
                        "plan: {hours: 169}",
                        "plan: {hours: 1.5}",
                        "plan: {tokens: 0}",
                        "plan: {tokens: many}",
                        "plan: {days: 2}",
                        "plan: 12")) {
            final Work work = WorkReader.read(RULES + wrong + "\n");

            assertThat(work.plan()).as("the bounds of %s", wrong).isNull();
            assertThat(work.faults())
                    .as("the faults of %s", wrong)
                    .singleElement()
                    .asString()
                    .startsWith("stories/work.yml: plan");
            assertThat(work.rules()).as("the rules beside %s", wrong).containsKey("Implementing");
        }
    }

    @Test
    void thePlansOwnersNameTheAgentOfEachRepository() {
        // Harm: every repository stays a lane of its own, so one agent is planned twice at once.
        final Work work =
                WorkReader.read(
                        RULES
                                + "plan: {owners: {Planner: [porelo-planner, porelo-mcp], Core:"
                                + " [porelo]}}\n",
                        java.util.List.of("porelo-planner", "porelo-mcp", "porelo"));

        assertThat(work.faults()).as("the faults").isEmpty();
        assertThat(work.plan())
                .as("the plan's bounds")
                .isEqualTo(
                        new Work.PlanBounds(
                                12,
                                600_000_000L,
                                java.util.Map.of(
                                        "porelo-planner", "Planner",
                                        "porelo-mcp", "Planner",
                                        "porelo", "Core")));
    }

    @Test
    void anOwnerOfAnUnknownRepositoryOrARepositoryUnderTwoOwnersIsAFaultNamingBoth() {
        // Harm: a misspelt repository or a doubled owner plans its issues on the wrong lane.
        final java.util.List<String> repositories = java.util.List.of("porelo-planner", "porelo");

        final Work unknown =
                WorkReader.read(
                        RULES + "plan: {owners: {Planner: [porelo-plannr]}}\n", repositories);
        final Work twice =
                WorkReader.read(
                        RULES + "plan: {owners: {Planner: [porelo], Core: [porelo]}}\n",
                        repositories);

        assertThat(unknown.plan()).as("the bounds with an unknown repository").isNull();
        assertThat(unknown.faults())
                .as("the fault of an unknown repository")
                .singleElement()
                .asString()
                .contains("Planner")
                .contains("porelo-plannr");
        assertThat(twice.plan()).as("the bounds with a repository twice").isNull();
        assertThat(twice.faults())
                .as("the fault of a repository under two owners")
                .singleElement()
                .asString()
                .contains("porelo")
                .contains("Planner")
                .contains("Core");
        assertThat(twice.rules()).as("the rules beside it").containsKey("Implementing");
    }

    @Test
    void theStepsBesideABuildAreReadAndAKindTheyNameReplacesTheBuiltInOne() {
        // Harm: a project's own step minutes are dropped, or a kind it does not name loses its
        // built-in minutes, so its plans forecast with times the project never set.
        final Work work =
                WorkReader.read(RULES + "plan: {steps: {PUSH: {'*': 2}, PLAN_READING: {L: 30}}}\n");

        assertThat(work.faults()).as("the faults").isEmpty();
        final org.fuin.porelo.planner.core.plan.Steps steps =
                org.fuin.porelo.planner.core.plan.Steps.of(work.plan());
        assertThat(steps.of(org.fuin.porelo.planner.core.plan.Steps.Kind.PUSH, "M"))
                .as("the project's push")
                .isEqualTo(2.0);
        assertThat(steps.of(org.fuin.porelo.planner.core.plan.Steps.Kind.PLAN_READING, "M"))
                .as("a size the project's kind does not name takes no such step")
                .isNull();
        assertThat(steps.of(org.fuin.porelo.planner.core.plan.Steps.Kind.VM_RUN, "S"))
                .as("a kind the project does not name keeps its built-in minutes")
                .isEqualTo(18.0);
    }

    @Test
    void aStepKindNotKnownIsAFaultNamingIt() {
        // Harm: a misspelled step is dropped unseen and the plan forecasts without it.
        final Work work = WorkReader.read(RULES + "plan: {steps: {CODE_REVIEW: {M: 10}}}\n");

        assertThat(work.faults())
                .as("the fault names the kind")
                .singleElement()
                .asString()
                .contains("unknown step kind 'CODE_REVIEW'");
        assertThat(work.rules()).as("the rules still load").containsKey("Implementing");
    }

    @Test
    void theDeputysRetriesAreReadAndOneHoldsWithoutThem() {
        // Harm: a project that forbids retries gets one all the same.
        assertThat(WorkReader.read(RULES).deputy())
                .as("without the key")
                .isEqualTo(new DeputyRules(1));
        assertThat(WorkReader.read(RULES + "deputy: {}\n").deputy())
                .as("without retries")
                .isEqualTo(new DeputyRules(1));
        for (final int retries : new int[] {0, 3}) {
            final Work work = WorkReader.read(RULES + "deputy: {retries: " + retries + "}\n");
            assertThat(work.deputy()).isEqualTo(new DeputyRules(retries));
            assertThat(work.faults()).as("the faults").isEmpty();
        }
    }

    @Test
    void theDeputysIntervalIsReadInMinutesAndTenHoldWithoutIt() {
        // Harm: a deputy that reads the watch every half hour is stopped as silent after twenty
        // minutes, again and again.
        assertThat(WorkReader.read(RULES).deputy().interval()).isEqualTo(Duration.ofMinutes(10));
        final Work work = WorkReader.read(RULES + "deputy: {interval: 30}\n");
        assertThat(work.deputy()).isEqualTo(new DeputyRules(1, Duration.ofMinutes(30)));
        assertThat(work.faults()).isEmpty();
        assertThat(WorkReader.read(RULES + "deputy: {retries: 2, interval: 5}\n").deputy())
                .isEqualTo(new DeputyRules(2, Duration.ofMinutes(5)));
    }

    @Test
    void theDeputysAgentAndModelAreReadAndNeitherIsNamedWithoutThem() {
        // Harm: where several agents are signed in no deputy starts, though the person named one.
        for (final String none : java.util.List.of("", "deputy: {}\n", "deputy: {agent: null}\n")) {
            final DeputyRules rules = WorkReader.read(RULES + none).deputy();
            assertThat(rules.agent()).as("the agent of '%s'", none).isEmpty();
            assertThat(rules.model()).as("the model of '%s'", none).isEmpty();
        }
        final Work work =
                WorkReader.read(
                        RULES
                                + "deputy: {retries: 2, interval: 5, agent: claude, model:"
                                + " claude-opus-5-5}\n");
        assertThat(work.faults()).as("the faults").isEmpty();
        assertThat(work.deputy())
                .isEqualTo(new DeputyRules(2, Duration.ofMinutes(5), "claude", "claude-opus-5-5"));
    }

    @Test
    void aWrongAgentOrModelOfTheDeputyIsToldAsAnAnalysissLaneIs() {
        // Harm: the person reads that something is wrong and not which word is missing.
        final java.util.Map<String, String> wrong = new java.util.LinkedHashMap<>();
        wrong.put("agent: claude", "model is missing");
        wrong.put("agent: claude, model: null", "model is missing");
        wrong.put("model: claude-opus-5-5", "agent is missing");
        wrong.put("agent: \"\", model: claude-opus-5-5", "agent and model are each a name");
        wrong.put("agent: claude, model: \" \"", "agent and model are each a name");
        wrong.put("agent: 3, model: claude-opus-5-5", "agent is no text");
        wrong.put("agent: claude, model: [claude-opus-5-5]", "model is no text");
        wrong.put("agent: claude, modell: claude-opus-5-5", "unknown key 'modell'");
        wrong.forEach(
                (section, fault) ->
                        assertThat(WorkReader.read(RULES + "deputy: {" + section + "}\n").faults())
                                .as(section)
                                .containsExactly(
                                        "stories/work.yml: deputy: "
                                                + fault
                                                + ", so the built-in 1 retry and 10 minutes hold"
                                                + " and its start names no agent"));
    }

    @Test
    void aWrongDeputySectionIsALoadFaultAndTheBuiltInRetryHolds() {
        // Harm: a bound the person mistyped is dropped unseen, or hides every rule of the file.
        for (final String wrong :
                java.util.List.of(
                        "deputy: {retries: 4}",
                        "deputy: {retries: -1}",
                        "deputy: {retries: 1.5}",
                        "deputy: {retries: many}",
                        "deputy: {retry: 1}",
                        "deputy: {interval: 0}",
                        "deputy: {interval: 61}",
                        "deputy: {interval: 10m}",
                        "deputy: {agent: claude}",
                        "deputy: {model: claude-opus-5-5}",
                        "deputy: {agent: claude, model: null}",
                        "deputy: {agent: \"\", model: claude-opus-5-5}",
                        "deputy: {agent: claude, model: \" \"}",
                        "deputy: {agent: 3, model: claude-opus-5-5}",
                        "deputy: {agent: claude, model: [claude-opus-5-5]}",
                        "deputy: {retries: 3, agent: claude, modell: claude-opus-5-5}",
                        "deputy: often")) {
            final Work work = WorkReader.read(RULES + wrong + "\n");
            assertThat(work.deputy()).as(wrong).isEqualTo(new DeputyRules(1));
            assertThat(work.faults())
                    .as(wrong)
                    .singleElement()
                    .asString()
                    .startsWith("stories/work.yml: deputy: ");
            assertThat(work.rules()).as("the rules beside " + wrong).hasSize(1);
        }
    }

    @Test
    void theWatchsFactorIsReadAndThreeHoldsWithoutIt() {
        // Harm: a project whose tasks work long in silence has them stopped all the same.
        assertThat(WorkReader.read(RULES).watch())
                .as("without the key")
                .isEqualTo(new WatchRules(3, 3));
        assertThat(WorkReader.read(RULES + "watch: {}\n").watch())
                .as("without a factor")
                .isEqualTo(new WatchRules(3, 3));
        for (final int factor : new int[] {1, 10}) {
            final Work work = WorkReader.read(RULES + "watch: {factor: " + factor + "}\n");
            assertThat(work.watch()).isEqualTo(new WatchRules(factor, 3));
            assertThat(work.faults()).as("the faults").isEmpty();
        }
    }

    @Test
    void theStopsOfAnHourAreReadAndThreeHoldWithoutThem() {
        // Harm: the bound the person set on the deputy's stops is dropped, and it stops more.
        for (final int stops : new int[] {1, 20}) {
            final Work work = WorkReader.read(RULES + "watch: {stopsPerHour: " + stops + "}\n");
            assertThat(work.watch()).isEqualTo(new WatchRules(3, stops));
            assertThat(work.faults()).as("the faults").isEmpty();
        }
        assertThat(WorkReader.read(RULES + "watch: {factor: 2, stopsPerHour: 5}\n").watch())
                .as("both")
                .isEqualTo(new WatchRules(2, 5));
    }

    @Test
    void aWrongWatchSectionIsALoadFaultAndTheBuiltInFactorHolds() {
        // Harm: a bound the person mistyped is dropped unseen, or hides every rule of the file.
        for (final String wrong :
                java.util.List.of(
                        "watch: {factor: 0}",
                        "watch: {factor: 11}",
                        "watch: {factor: 2.5}",
                        "watch: {factor: many}",
                        "watch: {stopsPerHour: 0}",
                        "watch: {stopsPerHour: 21}",
                        "watch: {factor: 2, stopsPerHour: many}",
                        "watch: {times: 3}",
                        "watch: often")) {
            final Work work = WorkReader.read(RULES + wrong + "\n");
            assertThat(work.watch()).as(wrong).isEqualTo(new WatchRules(3, 3));
            assertThat(work.faults())
                    .as(wrong)
                    .singleElement()
                    .asString()
                    .startsWith("stories/work.yml: watch: ");
            assertThat(work.rules()).as("the rules beside " + wrong).hasSize(1);
        }
    }

    @Test
    void theAssistantsTimesAgentAndModelAreReadAndTheBuiltInOnesHoldWithoutThem() {
        // Harm: an assistant looks at the plan at other times than the person set.
        final AssistantRules builtIn = new AssistantRules(Duration.ofMinutes(60), 5, "", "");
        for (final String none :
                java.util.List.of("", "assistant: {}\n", "assistant: {agent: null}\n")) {
            final Work work = WorkReader.read(RULES + none);
            assertThat(work.assistant()).as("the rules of '%s'", none).isEqualTo(builtIn);
            assertThat(work.faults()).as("the faults of '%s'", none).isEmpty();
        }
        final Work work =
                WorkReader.read(
                        RULES
                                + "assistant: {every: 30, afterTasks: 2, agent: claude, model:"
                                + " some-model}\n");
        assertThat(work.faults()).as("the faults").isEmpty();
        assertThat(work.assistant())
                .as("the rules")
                .isEqualTo(new AssistantRules(Duration.ofMinutes(30), 2, "claude", "some-model"));
    }

    @Test
    void aWrongAssistantSectionIsALoadFaultThatNamesWhatIsWrong() {
        // Harm: a time the person mistyped is dropped unseen, or hides every rule of the file.
        final java.util.Map<String, String> wrong = new java.util.LinkedHashMap<>();
        wrong.put("{every: 0}", "every is a whole number from 1 to 1440");
        wrong.put("{every: 10m}", "every is a whole number from 1 to 1440");
        wrong.put("{afterTasks: 101}", "afterTasks is a whole number from 1 to 100");
        wrong.put("{agent: claude}", "model is missing");
        wrong.put("{interval: 5}", "unknown key 'interval'");
        wrong.put("often", "is no mapping of every, afterTasks, agent and model");
        wrong.forEach(
                (section, fault) -> {
                    final Work work = WorkReader.read(RULES + "assistant: " + section + "\n");
                    assertThat(work.faults())
                            .as(section)
                            .containsExactly(
                                    "stories/work.yml: assistant: "
                                            + fault
                                            + ", so the built-in 60 minutes and 5 tasks hold and"
                                            + " its start names no agent");
                    assertThat(work.assistant())
                            .as("the rules of %s", section)
                            .isEqualTo(AssistantRules.BUILT_IN);
                    assertThat(work.rules()).as("the other rules").isNotEmpty();
                });
    }

    @Test
    void theWordsOfAPreAnalysisAreReadAsTheyStandAndNoneWithoutThem() {
        // Harm: the assistant is asked something else than the project decided, or a text without
        // the variable is dropped.
        for (final String words :
                java.util.List.of(
                        "Talk about {story}, then {story} again.",
                        "Talk with me.",
                        "\uD83D\uDE00".repeat(4000))) {
            final Work work = WorkReader.read(RULES + "pre-analysis-words: \"" + words + "\"\n");
            assertThat(work.preAnalysisWords()).as("the words").isEqualTo(words);
            assertThat(work.faults()).as("the faults").isEmpty();
        }
        for (final String none : java.util.List.of("", "pre-analysis-words: null\n")) {
            final Work work = WorkReader.read(RULES + none);
            assertThat(work.preAnalysisWords()).as("the words of '%s'", none).isNull();
            assertThat(work.faults()).as("the faults of '%s'", none).isEmpty();
        }
    }

    @Test
    void wrongWordsOfAPreAnalysisAreALoadFaultAndNoneAreGiven() {
        // Harm: the start opens with words the planner refuses, or nobody hears of the mistake.
        for (final String wrong :
                java.util.List.of(
                        "", "\"\"", "\" \"", "x".repeat(4001), "7", "[Talk]", "{story}")) {
            final Work work = WorkReader.read(RULES + "pre-analysis-words: " + wrong + "\n");
            assertThat(work.faults())
                    .as("the faults of %.20s", wrong)
                    .containsExactly(
                            "stories/work.yml: pre-analysis-words is no text of 1 to 4000"
                                    + " characters that says something, so the built-in words"
                                    + " hold");
            assertThat(work.preAnalysisWords()).as("the words of %.20s", wrong).isNull();
            assertThat(work.rules()).as("the other rules").isNotEmpty();
        }
    }
}
