package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What a run of git tells whoever traces it, and what it is given to go on with the trace. */
class GitTraceTest {

    private static final GitRunner RUNNER = new GitRunner(Duration.ofSeconds(10), 1024);

    private final List<String> told = new ArrayList<>();

    private final Traces.Tracer tracer =
            new Traces.Tracer() {
                @Override
                public Traces.Step begin(
                        final Traces.Kind kind, final String name, final boolean alone) {
                    told.add(kind + " " + name);
                    return new Traces.Step() {
                        @Override
                        public void says(final Traces.Fact fact, final String value) {
                            told.add(fact + "=" + value);
                        }

                        @Override
                        public void says(final Traces.Fact fact, final long value) {
                            told.add(fact + "=" + value);
                        }

                        @Override
                        public void failed(final String name) {
                            told.add("failed " + name);
                        }

                        @Override
                        public void linked(final @Nullable Object place) {}

                        @Override
                        public void close() {
                            told.add("ended");
                        }
                    };
                }

                @Override
                public void took(final String name, final long nanos) {}

                @Override
                public @Nullable Object here() {
                    return null;
                }

                @Override
                public void waitedFor(final Object place) {}

                @Override
                public Runnable carrying(final Runnable task) {
                    return task;
                }

                @Override
                public Map<String, String> environment() {
                    return Map.of("TRACEPARENT", "the-trace");
                }
            };

    @BeforeEach
    void trace() {
        Traces.tracedBy(tracer);
    }

    @AfterEach
    void traceNoMore() {
        Traces.untraced(tracer);
    }

    @Test
    void aRunIsGivenTheTraceInItsEnvironmentAlone() {
        // Harm: what git's helper of Porelo's does stands in a trace nobody finds from the call.
        final byte[] out =
                RUNNER.run(
                        new GitCall(
                                List.of("/bin/sh", "-c", "echo \"$TRACEPARENT\""),
                                Map.of("PATH", "/usr/bin:/bin")),
                        null);
        assertThat(new String(out, StandardCharsets.UTF_8)).isEqualTo("the-trace\n");
    }

    @Test
    void aFailedRunTellsItsOperationItsHostAndItsKindAndNeverTheAddress() {
        // Harm: an address, which may name a private repository, lies in the collector.
        final GitCall call =
                new GitCall(
                        List.of("/bin/false", "fetch", "https://host.example:8443/MARK/repo", "x"),
                        Map.of());
        assertThatThrownBy(() -> RUNNER.run(call, null)).isInstanceOf(GitFailure.class);
        assertThat(told)
                .containsSubsequence("GIT git fetch", "HOST=host.example", "failed FAILED", "ended")
                .noneMatch(line -> line.contains("MARK"));
    }

    @Test
    void theHostIsReadFromEachFormOfACloneUrlAndFromNothingElse() {
        // Harm: a commit's author or a file's path is told as the forge's host.
        assertThat(CloneHost.named(List.of("fetch", "ssh://git@forge.example/a/b")))
                .isEqualTo("forge.example");
        assertThat(CloneHost.named(List.of("fetch", "git@forge.example:a/b")))
                .isEqualTo("forge.example");
        assertThat(CloneHost.named(List.of("commit", "--author", "a@mail.example", "x/y@z")))
                .isNull();
    }

    @Test
    void aRunNeverGoesOnWithTheTraceThePlannerItselfWasStartedIn() {
        // Harm: with the telemetry off, or beside the call's own trace, git's helper hangs its work
        // in the trace of whoever started the planner.
        final GitCall inherited =
                GitCall.of(
                        Map.of(
                                "PATH", "/usr/bin:/bin",
                                "TRACEPARENT", "inherited",
                                "TRACESTATE", "inherited"),
                        Duration.ofSeconds(1),
                        List.of("version"));
        final GitCall call =
                new GitCall(
                        List.of("/bin/sh", "-c", "echo \"$TRACEPARENT,$TRACESTATE\""),
                        inherited.environment());
        assertThat(new String(RUNNER.run(call, null), StandardCharsets.UTF_8))
                .as("while the telemetry is sent")
                .isEqualTo("the-trace,\n");
        Traces.untraced(tracer);
        assertThat(new String(RUNNER.run(call, null), StandardCharsets.UTF_8))
                .as("while it is not")
                .isEqualTo(",\n");
    }
}
