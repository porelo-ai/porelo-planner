package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.fuin.porelo.planner.core.deputy.AssistantOrder;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.junit.jupiter.api.Test;

/** What a plan's assistant is started with and told. */
class AssistantOrderTest {

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    private static final PoreloStarts.Offer ORDER =
            AssistantOrder.of(
                    "p",
                    "plan-a",
                    "Round 14",
                    "key-1",
                    ASSISTANT,
                    new AssistantRules(Duration.ofMinutes(45), 7, "claude", "some-model"));

    @Test
    void itWaitsWithTheOneCommandAndReadsTheEventsAlsoWithoutAMessage() {
        // Harm: a wait that prints nothing is taken for a failure and spins, and an assistant that
        // reads the events only after a message misses what happened in the plan.
        final String prompt = ORDER.offered().task().prompt();
        assertThat(prompt)
                .as("the wait")
                .contains(
                        "timeout 570 sh -c 'until find /run/porelo/mail/inbox/new -type f -user"
                                + " root | grep .; do sleep 2; done' || echo \"no message\"")
                .contains("600000 milliseconds");
        assertThat(prompt.lines().filter(line -> line.contains("getPlanEvents")).toList())
                .as("the step that reads the events")
                .anySatisfy(line -> assertThat(line).contains("also after \"no message\""));
    }

    @Test
    void itIsToldWhatItMayChangeInItsPlanAndThatEachChangeNeedsAReason() {
        // Harm: the assistant never uses what it is allowed, or goes for a story the person opened
        // to nobody.
        assertThat(ORDER.offered().task().prompt())
                .as("what it may change")
                .contains("changePlanInputs", "splitStory", "storyBounds", "with your reason")
                .contains("BoundReached");
    }

    @Test
    void itStartsInThePlansChatForNoIssueWithTheProgramTheRulesName() {
        // Harm: the assistant takes a repository or an issue of the plan, answers where the person
        // does not read, or runs with a model nobody chose.
        assertThat(ORDER.certifiedAhead()).as("the plan's stock").isEqualTo("planner/plan-a");
        assertThat(ORDER.conversation()).as("the chat").isEqualTo(PlanChat.name("plan-a"));
        assertThat(ORDER.offered().task().repository()).as("the repository").isEmpty();
        assertThat(ORDER.offered().task().issues()).as("the issues").isEmpty();
        assertThat(ORDER.offered().task().mode()).as("the mode").isEqualTo("UNATTENDED");
        assertThat(ORDER.offered().task().agent()).as("the agent").isEqualTo("claude");
        assertThat(ORDER.offered().task().model()).as("the model").isEqualTo("some-model");
        assertThat(ORDER.offered().task().prompt())
                .as("the times of the work rules")
                .contains("45 minutes", "7 tasks");
    }
}
