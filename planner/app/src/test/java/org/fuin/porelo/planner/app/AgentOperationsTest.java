package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The operations a task may call, read from the description the planner was built with. */
class AgentOperationsTest {

    private final AgentOperations operations = AgentOperations.described();

    @Test
    void theOperationsMarkedForAgentsAndTheDescriptionAreOpen() {
        // Harm: a task refused an operation its tools offer cannot do its work.
        assertThat(operations.open("POST", "/projects/walk357/states")).as("moveIssues").isTrue();
        assertThat(operations.open("POST", "/projects/walk357/changes")).isTrue();
        assertThat(operations.open("POST", "/projects/walk357/issues")).as("createIssue").isTrue();
        assertThat(operations.open("GET", "/projects/walk357/issues/porelo-planner%231"))
                .as("getIssue, its id encoded")
                .isTrue();
        assertThat(operations.open("POST", "/projects/walk357/issues/porelo-planner%231/comments"))
                .isTrue();
        assertThat(operations.open("GET", "/openapi")).as("the description").isTrue();
    }

    @Test
    void everyOtherOperationIsClosed() {
        // Harm: a task that may name a repository, save the window's moves or reach the mock could
        // act as the person, or as the planner's own flow.
        assertThat(operations.open("GET", "/projects")).as("getProjects").isFalse();
        assertThat(operations.open("GET", "/plans"))
                .as("listPlans, which names no project to hold a task's certificate to")
                .isFalse();
        assertThat(operations.open("POST", "/projects/walk357/moves")).as("saveMoves").isFalse();
        assertThat(operations.open("GET", "/projects/walk357/events")).isFalse();
        assertThat(operations.open("GET", "/health")).isFalse();
        assertThat(operations.open("PUT", "/log/level")).isFalse();
        assertThat(operations.open("POST", "/mock/reset")).isFalse();
        assertThat(operations.open("DELETE", "/projects/walk357/states"))
                .as("another method")
                .isFalse();
        assertThat(operations.open("POST", "/projects/walk357/states/x"))
                .as("a longer path")
                .isFalse();
        assertThat(operations.open("POST", "/projects//states")).as("an empty segment").isFalse();
        assertThat(operations.open("POST", "/projects/a/b/states")).as("two segments").isFalse();
        assertThat(operations.open("GET", "/nothing")).as("no operation").isFalse();
    }
}
