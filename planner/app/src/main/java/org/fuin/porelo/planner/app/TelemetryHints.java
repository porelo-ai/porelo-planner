package org.fuin.porelo.planner.app;

import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

/** What the native image keeps so that the exporters find how to send. */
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
    }
}
