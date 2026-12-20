package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** The tasks that stand now are those porelod lists for the project. */
class PoreloLiveTasksTest {

    // Harm: a task is looked for by its container's name and is always gone, or another project's
    // task of the same name is taken for it.
    @Test
    void theProjectsTasksAreNamedAsStartTakesThem() {
        final FakeCalls calls =
                new FakeCalls(
                        method ->
                                Map.of(
                                        "tasks",
                                        List.of(
                                                Map.of(
                                                        "name", "porelo-shop-cart",
                                                        "project", "shop",
                                                        "task", "cart"),
                                                Map.of(
                                                        "name", "porelo-docs-menu",
                                                        "project", "docs",
                                                        "task", "menu"))));

        assertThat(new PoreloLiveTasks(calls).names("shop"))
                .as("the project's own, by their names within it")
                .containsExactly("cart");
    }

    // Harm: a list that could not be read makes every task look gone.
    @Test
    void anUnreadListIsNoAnswer() {
        assertThatThrownBy(() -> new PoreloLiveTasks(FakeCalls.silent()).names("shop"))
                .as("no answer")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }
}
