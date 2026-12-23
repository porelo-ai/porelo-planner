package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** A task's key is the one porelod lists for the project's task of that name. */
class ListedKeysTest {

    private static Map<String, Object> row(
            final String project, final String task, final String key) {
        return Map.of(
                "name", "porelo-" + project + "-" + task,
                "project", project,
                "task", task,
                "callerKey", key);
    }

    private static ListedKeys listing(final List<Map<String, Object>> rows) {
        return new ListedKeys(new FakeCalls(method -> Map.of("tasks", rows)));
    }

    // Harm: another project's task of the same name lends its key, and so its plan and right.
    @Test
    void theKeyIsTheProjectsOwnTasks() {
        final ListedKeys keys =
                listing(List.of(row("docs", "cart", "key-docs"), row("shop", "cart", "key-shop")));
        assertThat(keys.of("shop", "cart")).isEqualTo("key-shop");
        assertThat(keys.of("shop", "porelo-shop-cart")).as("a container's name").isNull();
    }

    @Test
    void aTaskStartedWithoutAKeyHasNone() {
        assertThat(listing(List.of(row("shop", "cart", ""))).of("shop", "cart")).isNull();
    }

    // Harm: an unread list counts as "no key" or as a key, where nothing is known.
    @Test
    void anUnreadListOrTwoTasksOfOneNameIsNoAnswer() {
        assertThatThrownBy(() -> new ListedKeys(FakeCalls.silent()).of("shop", "cart"))
                .isInstanceOf(TaskRecords.Unanswered.class);
        assertThatThrownBy(
                        () ->
                                listing(List.of(row("shop", "cart", "a"), row("shop", "cart", "b")))
                                        .of("shop", "cart"))
                .isInstanceOf(TaskRecords.Unanswered.class);
    }
}
