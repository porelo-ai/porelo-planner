package org.fuin.porelo.planner.app;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.ExecutableMode;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

/** What the native image keeps so that the telemetry's libraries make and send their messages. */
final class TelemetryHints implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader classLoader) {
        // Found by the library through its service file, by a class it is handed at run time.
        hints.resources()
                .registerPattern(
                        "META-INF/services/io.opentelemetry.sdk.common.export.HttpSenderProvider");
        hints.reflection()
                .registerType(
                        TypeReference.of(
                                "io.opentelemetry.exporter.sender.jdk.internal"
                                        + ".JdkHttpSenderProvider"),
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        // Protobuf calls this method by its name for the first message of the measures and
        // catches no error of an image that lacks it, so the planner would not start.
        hints.reflection()
                .registerType(
                        TypeReference.of("com.google.protobuf.ExtensionRegistry"),
                        type ->
                                type.withMethod(
                                        "getEmptyRegistry", List.of(), ExecutableMode.INVOKE));
        // Micrometer makes the array of a duration's buckets from the class alone.
        hints.reflection()
                .registerType(
                        TypeReference.of(
                                "io.micrometer.core.instrument.distribution"
                                        + ".FixedBoundaryHistogram[]"));
    }
}
