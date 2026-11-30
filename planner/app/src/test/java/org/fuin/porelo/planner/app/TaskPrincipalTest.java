package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** A task's principal read and written. */
class TaskPrincipalTest {

    @Test
    void aTasksPrincipalIsReadAndWrittenAlike() {
        // Harm: a caller named otherwise than Porelo certifies it is no proof of who wrote.
        final TaskPrincipal caller = TaskPrincipal.of("task:walk357:coord");
        assertThat(caller).isEqualTo(new TaskPrincipal("walk357", "coord"));
        assertThat(caller.name()).isEqualTo("task:walk357:coord");
    }

    @Test
    void anythingElseIsNoCaller() {
        // Harm: a name with a line break or Markdown would stand in a comment or a log line as it
        // is, and a person's principal would read as a task's.
        for (final String text :
                new String[] {
                    "task:walk357",
                    "task:walk357:coord:x",
                    "person:walk357:coord",
                    "task:Walk357:coord",
                    "task:walk357:co rd",
                    "task:walk357:coord\n",
                    "task::coord",
                    "task:a..b:coord"
                }) {
            assertThat(TaskPrincipal.of(text)).as("%s", text).isNull();
        }
        assertThatThrownBy(() -> new TaskPrincipal("walk357", "co*rd"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
