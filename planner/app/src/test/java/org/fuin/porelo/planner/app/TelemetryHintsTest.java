package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ExtensionRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class TelemetryHintsTest {

    @Test
    void theNativeImageKeepsWhatTheMeasuresLibrariesReachByName() throws Exception {
        // Harm: the native planner does not start, or drops every measure, while every test on the
        // JVM passes. The names are looked up, so a version that renames one is seen here.
        final Class<?> buckets =
                Class.forName("io.micrometer.core.instrument.distribution.FixedBoundaryHistogram")
                        .arrayType();
        final RuntimeHints hints = new RuntimeHints();
        new TelemetryHints().registerHints(hints, getClass().getClassLoader());

        assertThat(
                        RuntimeHintsPredicates.reflection()
                                .onMethodInvocation(
                                        ExtensionRegistry.class.getMethod("getEmptyRegistry"))
                                .test(hints))
                .as("protobuf's empty registry can be called")
                .isTrue();
        assertThat(
                        RuntimeHintsPredicates.reflection()
                                .onType(TypeReference.of(buckets))
                                .test(hints))
                .as("the buckets' array can be made")
                .isTrue();
    }
}
