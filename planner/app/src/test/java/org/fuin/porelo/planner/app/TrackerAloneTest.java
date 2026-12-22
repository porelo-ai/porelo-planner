package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The tracker's side works whole without one class of the planner's: its store, its queue, its
 * saves, its changes and its controllers are put together by {@link TrackerAlone} in a class loader
 * that refuses every class {@code sides.txt} gives the planner, and each operation the description
 * tags {@code tracker} is driven there.
 */
class TrackerAloneTest {

    private static final String ROOT = "org.fuin.porelo.planner.";

    @TempDir private Path temp;

    // Harm: a tracker function that needs a run, a plan or a task to be loaded answers nobody once
    // the planner is gone, which no test that has both on its class path shows.
    @Test
    void everyOperationOfTheTrackerAnswersWithoutAClassOfThePlanner() throws Exception {
        final Map<String, String> driven = driven(new Alone(planners()));

        final Map<String, String> unanswered = new TreeMap<>(driven);
        unanswered.values().removeIf(""::equals);
        assertThat(unanswered).as("what does not work without the planner, and why").isEmpty();
        assertThat(driven.keySet())
                .as("the operations driven, against those the description tags tracker")
                .containsExactlyInAnyOrderElementsOf(operations());
    }

    // Harm: a loader that lets the planner's classes through passes everything above.
    @Test
    void theLoaderRefusesThePlannersClassesAndHoldsTheTrackersItself() throws Exception {
        final ClassLoader alone = new Alone(planners());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> alone.loadClass(ROOT + "core.work.Run"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThat(alone.loadClass(ROOT + "core.Moves").getClassLoader()).isSameAs(alone);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> driven(final ClassLoader alone) throws Exception {
        final Thread current = Thread.currentThread();
        final ClassLoader before = current.getContextClassLoader();
        current.setContextClassLoader(alone);
        try {
            final var drive =
                    alone.loadClass(TrackerAlone.class.getName())
                            .getDeclaredMethod("drive", Path.class);
            drive.setAccessible(true);
            return (Map<String, String>) drive.invoke(null, temp);
        } finally {
            current.setContextClassLoader(before);
        }
    }

    /** The lines of the assignment that give a class or a package to the planner, and the rest. */
    private static Map<String, Boolean> planners() throws IOException {
        final Map<String, Boolean> planners = new TreeMap<>();
        for (final String line : Files.readAllLines(Path.of("src/test/resources/sides.txt"))) {
            if (!line.isBlank() && !line.startsWith("#")) {
                final String[] words = line.split(" ");
                planners.put(words[0], words[1].equals("planner"));
            }
        }
        return planners;
    }

    private static List<String> operations() throws IOException {
        final var tagged = new TreeSet<String>();
        try (var described =
                TrackerAloneTest.class.getResourceAsStream("/" + DescriptionController.RESOURCE)) {
            for (final var path : new ObjectMapper().readTree(described).path("paths")) {
                for (final var operation : path) {
                    for (final var tag : operation.path("tags")) {
                        if (tag.asText().equals("tracker")) {
                            tagged.add(operation.path("operationId").asText());
                        }
                    }
                }
            }
        }
        assertThat(tagged).as("the operations tagged tracker").isNotEmpty();
        return List.copyOf(tagged);
    }

    /** Defines the application's own classes anew and refuses those of the planner's side. */
    private static final class Alone extends ClassLoader {

        private final Map<String, Boolean> planners;

        Alone(final Map<String, Boolean> planners) {
            super(TrackerAloneTest.class.getClassLoader());
            this.planners = planners;
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve)
                throws ClassNotFoundException {
            if (!name.startsWith(ROOT)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                final @Nullable Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    return loaded;
                }
                final String relative = name.substring(ROOT.length()).replaceFirst("\\$.*", "");
                final String whole =
                        relative.substring(0, Math.max(0, relative.lastIndexOf('.'))) + ".*";
                final Boolean planner = planners.getOrDefault(relative, planners.get(whole));
                if (Boolean.TRUE.equals(planner)) {
                    throw new ClassNotFoundException(name + " is the planner's");
                }
                try (var file = getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (file == null) {
                        throw new ClassNotFoundException(name);
                    }
                    final byte[] code = file.readAllBytes();
                    return defineClass(name, code, 0, code.length);
                } catch (final IOException unread) {
                    throw new ClassNotFoundException(name, unread);
                }
            }
        }
    }
}
