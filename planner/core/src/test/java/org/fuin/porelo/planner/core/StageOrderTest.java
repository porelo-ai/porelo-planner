package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The names of the files a task is given its issues' texts in. */
class StageOrderTest {

    private static List<String> names(final String... issues) {
        final Set<String> names = new LinkedHashSet<>();
        for (final String issue : issues) {
            final String name = StageOrder.given(issue, names);
            assertThat(names.add(name))
                    .as("%s has a file of its own, not %s", issue, name)
                    .isTrue();
            assertThat(StageOrder.names(name, issue)).as("%s names %s", name, issue).isTrue();
        }
        return List.copyOf(names);
    }

    // Harm: one issue's text stands in the file of another, so an agent judges an issue by
    // another one's text.
    @Test
    void twoIssuesWhoseIdsDifferOnlyInAReplacedCharacterGetTwoFiles() {
        assertThat(names("example-app#1", "example-app-1"))
                .containsExactly("example-app-1.md", "example-app-1-2.md");
        assertThat(names("a#1", "a-1", "a-1-2", "a#1-2"))
                .containsExactly("a-1.md", "a-1-2.md", "a-1-2-2.md", "a-1-2-3.md");
    }

    // Harm: a file's name that leaves the folder, ends the name early or is an option.
    @Test
    void anIdOfAnyTrackerMakesOneSafeName() {
        assertThat(names("NOMBA-123456")).containsExactly("NOMBA-123456.md");
        assertThat(names("ends-in-a-dot.")).containsExactly("ends-in-a-dot-.md");
    }
}
