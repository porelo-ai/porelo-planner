package org.fuin.porelo.planner.app;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * Every type the planner writes or reads by reflection, which a native image keeps only for the
 * types named: one list for the image's hints and for the executable's own check of them.
 */
final class BoundTypes {

    /**
     * The work record, the outbox and the kept keys on disk, as JSON. Each part has its own check
     * line so a field dropped from a nested record changes its count too.
     */
    static final List<Class<?>> OWN =
            List.of(
                    WorkRecord.Document.class,
                    // Named, since the hints do not follow a map within a map.
                    org.fuin.porelo.planner.core.work.MovesRead.Asked.class,
                    CommandOutbox.Document.class,
                    KeptKeys.Kept.class,
                    KeptKeys.Gone.class);

    private BoundTypes() {}

    /** Registers every bound type, and what its properties name, for binding in the image. */
    static final class Hints implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader loader) {
            new BindingReflectionHintsRegistrar()
                    .registerReflectionHints(
                            hints.reflection(), OWN.toArray(java.lang.reflect.Type[]::new));
            // Jackson makes an array of a list's element type, which the image keeps only when
            // named, for each type the binding reached.
            final List<String> bound =
                    hints.reflection()
                            .typeHints()
                            .map(hint -> hint.getType().getName())
                            .filter(name -> name.startsWith("org.fuin.porelo."))
                            .toList();
            for (final String name : bound) {
                hints.reflection()
                        .registerType(
                                org.springframework.util.ClassUtils.resolveClassName(name, loader)
                                        .arrayType());
            }
        }
    }
}
