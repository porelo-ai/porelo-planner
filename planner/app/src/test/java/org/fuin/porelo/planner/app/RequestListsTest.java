package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** The lists of ids a request carries: the planner's own bound, whatever the tracker takes. */
class RequestListsTest {

    private static final String SEEN = "\"seen\":{\"lib#1\":\"" + "a".repeat(64) + "\"}";

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(),
                    List.of());

    /** Ids long enough that a full list is no small body. */
    private static String ids(final int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(
                        number ->
                                "\""
                                        + "a-repository-of-a-long-name-".repeat(3)
                                        + "x#"
                                        + number
                                        + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static MockHttpServletRequest body(final String text) {
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.setContent(text.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    // Harm: a list a tracker takes is refused before anyone looks at the tracker's own limit, or
    // one path takes what another refuses.
    @Test
    void aThousandBlockersAreReadByEveryPathAndOneMoreByNone() {
        final String full = "{\"blockedBy\":" + ids(1_000) + "," + SEEN + "}";
        assertThat(EditRequests.blockedBy(body(full), "lib#1").blockedBy()).hasSize(1_000);
        assertThatThrownBy(
                        () ->
                                EditRequests.blockedBy(
                                        body("{\"blockedBy\":" + ids(1_001) + "," + SEEN + "}"),
                                        "lib#1"))
                .isInstanceOf(Moves.Refused.class)
                .hasMessageContaining("1000");

        assertThat(
                        BoardChangeRequests.change(body(change(1_000)), () -> BOARD)
                                .updates()
                                .getFirst()
                                .blockedBy())
                .hasSize(1_000);
        assertThatThrownBy(() -> BoardChangeRequests.change(body(change(1_001)), () -> BOARD))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("1000");
    }

    private static String change(final int blockers) {
        return "{\"updates\":[{\"issue\":\"lib#1\",\"blockedBy\":" + ids(blockers) + "}]}";
    }

    @Test
    void aThousandIssuesOfAStoryAreRead() {
        assertThat(
                        EditRequests.storyIssues(
                                        body("{\"issues\":" + ids(1_000) + "," + SEEN + "}"),
                                        "lib#2")
                                .issues())
                .hasSize(1_000);
    }
}
