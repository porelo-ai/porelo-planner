package org.fuin.porelo.planner.app;

import java.util.function.BiFunction;
import org.fuin.porelo.contracts.daemon.common.GatePush;
import org.fuin.porelo.contracts.daemon.common.Place;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.jspecify.annotations.Nullable;

/**
 * Reads a run's workspace and place as Porelo's answers give them, checking each member, so a
 * reader of Porelo refuses what the contract does not describe instead of guessing it.
 */
final class PoreloPlaces {

    private PoreloPlaces() {}

    /**
     * Reads the kind of a task's workspace as Porelo recorded it, in Porelo's own words; the
     * planner derives none, so a word it does not know makes the record unreadable.
     *
     * @param word the kind, or null when Porelo recorded none
     * @param path the member's path, named in a refusal
     * @param refused makes the refusal from a path and what is wrong
     * @return the kind, or null when Porelo recorded none
     */
    static Role.@Nullable Workspace workspace(
            final @Nullable String word,
            final String path,
            final BiFunction<String, String, RuntimeException> refused) {
        return word == null
                ? null
                : Role.Workspace.of(word)
                        .orElseThrow(
                                () ->
                                        refused.apply(
                                                path,
                                                "is none of [own, foreign, readOnly,"
                                                        + " allRepositories, none]"));
    }

    /**
     * Answers a place, or null when none is given.
     *
     * @param place the place as Porelo gives it
     * @param path its path, named in a refusal
     * @param refused makes the refusal from a path and what is wrong
     * @return the place, or null
     */
    static @Nullable RunPlace place(
            final @Nullable Place place,
            final String path,
            final BiFunction<String, String, RuntimeException> refused) {
        if (place == null) {
            return null;
        }
        final GatePush gate = place.gatePush();
        RunPlace.GatePush push = null;
        if (gate != null) {
            try {
                push = new RunPlace.GatePush(gate.repository(), gate.name());
            } catch (final IllegalArgumentException ex) {
                throw refused.apply(path + ".gatePush", "is no gate push: " + ex.getMessage());
            }
        }
        try {
            return new RunPlace(push, place.pullRequest(), place.ownPullRequest());
        } catch (final IllegalArgumentException ex) {
            throw refused.apply(path, "is no place: " + ex.getMessage());
        }
    }
}
