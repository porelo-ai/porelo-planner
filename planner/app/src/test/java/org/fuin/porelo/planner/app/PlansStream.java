package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.mock.web.MockHttpServletResponse;

/** Reads the plans' stream {@code GET /plans/events} as a test's answer grows. */
final class PlansStream {

    private static final Pattern EVENT =
            Pattern.compile("event:plans\\nid:(\\d+)\\ndata:\\{\"number\":(\\d+)\\}\\n\\n");

    private PlansStream() {}

    /**
     * The numbers of the stream's events {@code plans} written whole so far.
     *
     * @param events the stream's answer
     * @return the numbers in the order sent
     */
    static List<Long> numbers(final MockHttpServletResponse events) throws Exception {
        final Matcher each = EVENT.matcher(events.getContentAsString());
        final List<Long> numbers = new ArrayList<>();
        while (each.find()) {
            assertThat(each.group(1)).as("the id is the number").isEqualTo(each.group(2));
            numbers.add(Long.parseLong(each.group(2)));
        }
        return numbers;
    }

    /**
     * Waits up to 10 s for {@code done}.
     *
     * @param done whether it came
     * @param what what is waited for, as a failure names it
     * @param events the stream's answer, shown in a failure
     */
    static void within(
            final Callable<Boolean> done, final String what, final MockHttpServletResponse events)
            throws Exception {
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!done.call()) {
            if (System.nanoTime() > until) {
                throw new AssertionError(what + " never came: " + events.getContentAsString());
            }
            Thread.sleep(20);
        }
    }
}
