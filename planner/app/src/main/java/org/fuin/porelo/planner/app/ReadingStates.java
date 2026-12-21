package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.store.git.DefaultFile;
import org.jspecify.annotations.Nullable;

/**
 * Each project's reading states, as the planner side last read them from the project's work rules
 * and told them here: the tracker side judges a task's move by them and asks the planner nothing.
 * The states are known only for the rules file they were read from; while the file the tracker
 * holds is another, or none was told, they are not known.
 */
public final class ReadingStates {

    /**
     * What was told of one project.
     *
     * @param part the opened part that told it, by its identity
     * @param file the rules file the states were read from, or null for none
     * @param states the reading states, or null while none were read
     */
    private record Known(Object part, @Nullable DefaultFile file, @Nullable Set<String> states) {}

    private final Map<String, Known> known = new ConcurrentHashMap<>();

    /**
     * A part of the project opens: its states are not known until it tells them.
     *
     * @param project the project's name
     * @param part the part, by its identity
     */
    public void opened(final String project, final Object part) {
        known.put(project, new Known(part, null, null));
    }

    /**
     * Takes the states read from a rules file; a part that is no longer the project's is not heard.
     * States not given, as of a file that could not be read or checked, keep the ones told before,
     * now for that file.
     *
     * @param project the project's name
     * @param part the part that read them
     * @param file the rules file they were read from, or null for none
     * @param states the reading states, or null when the file gave none to trust
     */
    public void set(
            final String project,
            final Object part,
            final @Nullable DefaultFile file,
            final @Nullable Set<String> states) {
        known.computeIfPresent(
                project,
                (name, was) ->
                        was.part() != part
                                ? was
                                : new Known(
                                        part,
                                        file,
                                        states == null ? was.states() : Set.copyOf(states)));
    }

    /**
     * The project is left by the part: its states are not known any more.
     *
     * @param project the project's name
     * @param part the part that leaves it
     */
    public void forget(final String project, final Object part) {
        known.computeIfPresent(project, (name, was) -> was.part() == part ? null : was);
    }

    /**
     * The project's reading states, or null while they are not known: none were told, or the rules
     * file is no longer the one they were read from.
     *
     * @param project the project's name
     * @param file the rules file the tracker holds now, or null for none
     * @return the states, or null
     */
    public @Nullable Set<String> of(final String project, final @Nullable DefaultFile file) {
        final @Nullable Known now = known.get(project);
        if (now == null || !Objects.equals(now.file(), file)) {
            return null;
        }
        return now.states();
    }
}
