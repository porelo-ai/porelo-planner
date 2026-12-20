package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.core.RunPlace;
import org.junit.jupiter.api.Test;

/** Which tasks of a plan are in its chat, and by what name. */
class PlanChatTest {

    @Test
    void aNewTaskOfAPlanIsInTheChatNamedAfterThePlan() {
        // Harm: the tasks of a plan cannot agree on what they deliver to each other. A builder and
        // a reader of landed work are both new tasks at no other task's place.
        assertThat(PlanChat.of("2026-a1", null)).isEqualTo("plan-2026-a1");
    }

    @Test
    void aReaderAtAnotherTasksWaitingPushIsInNoChat() {
        // Harm: what nobody has reviewed reaches a room and the other agents through its reader.
        assertThat(PlanChat.of("a1", RunPlace.gate("alpha", "task-1"))).isNull();
    }

    @Test
    void aReaderAtAPullRequestIsInNoChat() {
        // Harm: what a stranger wrote into a pull request reaches a room through its reader.
        assertThat(
                        PlanChat.of(
                                "a1",
                                new RunPlace(null, "https://github.com/owner/shop/pull/7", null)))
                .isNull();
    }

    @Test
    void aTaskStartedAgainNamesNoChat() {
        // Harm: Porelo refuses every rework, since a task started again takes no chat.
        assertThat(PlanChat.of("a1", RunPlace.own())).as("at its own pull request").isNull();
        assertThat(PlanChat.of("a1", RunPlace.gate(null, "task-1")))
                .as("at its own waiting push")
                .isNull();
    }

    @Test
    void aTaskOfARunInNoPlanIsInNoChat() {
        // Harm: a start from the board names a chat nobody made.
        assertThat(PlanChat.of(null, null)).isNull();
    }

    @Test
    void aPlanWhoseIdIsTooLongForAChatsNameHasNoneAndIsNeverCut() {
        // Harm: a cut name is the chat of another plan.
        assertThat(PlanChat.name("a".repeat(43))).isEqualTo("plan-" + "a".repeat(43));
        assertThat(PlanChat.name("a".repeat(44))).isNull();
    }

    @Test
    void anEmptyIdNamesNoChat() {
        // Harm: a plan without an id shares a chat with every other such plan.
        assertThat(PlanChat.name("")).isNull();
    }

    @Test
    void anOrderSpeaksOfTheChatOnlyWhereTheTaskIsInOne() {
        // Harm: an agent looks for a chat it is not in.
        assertThat(PlanChat.words(null)).isEmpty();
        assertThat(PlanChat.words("plan-a1")).startsWith("\n\n").contains("chat plan-a1");
    }
}
