package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** How the functions Porelo describes are read. */
class OfferedFunctionsOverCallsTest {

    @Test
    void theFunctionsAreThosePoreloDescribes() {
        assertThat(
                        new OfferedFunctionsOverCalls(
                                        new FakeCalls(
                                                method ->
                                                        Map.of(
                                                                "functions",
                                                                List.of("TaskControl", "Gate"),
                                                                "protections",
                                                                List.of("userns"))))
                                .read())
                .as("the functions alone, no protection among them")
                .containsExactlyInAnyOrder("TaskControl", "Gate");
    }

    // Harm: a Porelo that is slow, down or older is taken for one that offers nothing, so every
    // plan of the machine stands still.
    @Test
    void noAnswerSaysNothingOfTheFunctions() {
        assertThat(new OfferedFunctionsOverCalls(FakeCalls.silent()).read()).isNull();
    }

    // Harm: the person never learns why no function was judged, or the log fills with one line at
    // each pass.
    @Test
    void whyPoreloDidNotSayItsFunctionsIsLoggedOnceForEachChange() {
        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(OfferedFunctionsOverCalls.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            final java.util.concurrent.atomic.AtomicReference<String> broken =
                    new java.util.concurrent.atomic.AtomicReference<>("first");
            final OfferedFunctionsOverCalls functions =
                    new OfferedFunctionsOverCalls(
                            new FakeCalls(
                                    method -> {
                                        final String why = broken.get();
                                        if (why.isEmpty()) {
                                            return Map.of(
                                                    "functions",
                                                    List.of("Gate"),
                                                    "protections",
                                                    List.of());
                                        }
                                        throw new org.fuin.porelo.planner.core.TaskRecords
                                                .Unanswered(why);
                                    }));
            for (final String why : List.of("first", "first", "second", "", "second")) {
                broken.set(why);
                functions.read();
            }

            assertThat(lines.list)
                    .as("each failure at its change, and again after an answer")
                    .hasSize(3)
                    .allSatisfy(
                            line ->
                                    assertThat(line.getLevel())
                                            .isEqualTo(ch.qos.logback.classic.Level.WARN));
        } finally {
            logger.detachAppender(lines);
        }
    }

    // Harm: a Porelo that never answers this one call holds each pass longer than its list may.
    @Test
    void theCallIsBoundedBelowTheListsLimit() {
        final List<Duration> limits = new ArrayList<>();
        new OfferedFunctionsOverCalls(
                        new org.fuin.porelo.planner.app.ScriptedPorelo() {
                            @Override
                            public Map<String, Object> call(
                                    final String method,
                                    final Map<String, Object> parameters,
                                    final Duration limit) {
                                limits.add(limit);
                                return Map.of();
                            }
                        })
                .read();

        assertThat(limits)
                .singleElement()
                .satisfies(limit -> assertThat(limit).isLessThan(Duration.ofSeconds(30)));
    }
}
