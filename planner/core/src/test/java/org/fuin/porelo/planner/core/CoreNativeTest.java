package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.store.Takes;
import org.junit.jupiter.api.Test;

/**
 * The planner's core in a native image that holds no metadata but the jars' own, run by {@code
 * -Pnative}.
 */
class CoreNativeTest {

    // Prevents a native planner from failing to offer an idea discussion because the idea format
    // it reads from the class path was left out of the image.
    @Test
    void readsTheIdeaFormatFromItsResource() {
        assertThat(IdeaDiscussion.format(List.of("project"), Takes.ALL))
                .as("the idea format read from idea-1.json")
                .contains("\"$id\": \"idea-1.json\"", "\"worker\"");
    }
}
