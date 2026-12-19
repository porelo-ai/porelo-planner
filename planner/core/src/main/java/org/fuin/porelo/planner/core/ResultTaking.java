package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Objects;
import org.fuin.porelo.planner.core.porelo.TaskResults;

/**
 * Takes the result a stage's task handed back from Porelo at its end, on the path a result handed
 * in is taken, so each offer gets one outcome: a result Porelo handed is read and taken, and one it
 * kept missing, too large, unreadable or never named is a missing result with that word. What
 * Porelo did not answer is asked again, and is a missing result only once the caller gives up.
 */
public final class ResultTaking {

    /** Why a result is missing, as the offer keeps it. */
    public static final String MISSING = "The task handed no result.";

    /** Why a result is missing when it was too large. */
    public static final String TOO_LARGE = "The result is larger than Porelo hands.";

    /** Why a result is missing when it could not be read. */
    public static final String UNREADABLE = "The result cannot be read.";

    /** Why a result is missing when the task was started with none named. */
    public static final String NO_RESULT_NAMED = "The task was started with no result named.";

    /** Why a result is missing when its texts were refused. */
    public static final String TEXTS_REFUSED = "The result's texts were refused.";

    /** Why a result is missing when Porelo gave no answer however often it was asked. */
    public static final String NO_ANSWER = "Porelo gave no answer for the task's result.";

    private final TaskResults results;

    private final Reader reader;

    private final Hands hands;

    /**
     * Takes results through Porelo.
     *
     * @param results reads a task's result
     * @param reader reads a result file's bytes
     * @param hands takes a hand-in for an offer
     */
    public ResultTaking(final TaskResults results, final Reader reader, final Hands hands) {
        this.results = Objects.requireNonNull(results, "results");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.hands = Objects.requireNonNull(hands, "hands");
    }

    /** Reads a result file's bytes as a hand-in. */
    @FunctionalInterface
    public interface Reader {

        /**
         * Reads the bytes of a handed file.
         *
         * @param bytes the file's bytes
         * @return the hand-in; a file that is no result file is a hand-in with its faults
         */
        HandedResults.HandIn read(byte[] bytes);
    }

    /** Takes a hand-in for an offer, as a result handed in is taken. */
    @FunctionalInterface
    public interface Hands {

        /**
         * Takes one hand-in.
         *
         * @param project the project's name
         * @param task the task's name
         * @param offer the offer
         * @param handIn the hand-in
         * @return what became of it
         */
        Taken hand(String project, String task, String offer, HandedResults.HandIn handIn);
    }

    /** What became of a hand-in. */
    public enum Taken {
        /** The offer has its outcome, a saved or missing result or a recorded refusal. */
        TAKEN,
        /** The result's texts are refused and nothing was recorded. */
        TEXTS_REFUSED,
        /** Nothing could be recorded now; it is asked again. */
        UNAVAILABLE
    }

    /** Where it stands. */
    public enum Outcome {
        /** The offer has its outcome. */
        TAKEN,
        /** Nothing is taken yet; ask again. */
        AGAIN,
        /** Porelo gave no answer, so nothing is taken yet; ask again, though not for ever. */
        NO_ANSWER
    }

    /**
     * Reads the result of a task that ended and takes it for its offer.
     *
     * @param project the project's name
     * @param container the task's container, whose result Porelo is asked for
     * @param task the task's own name, which the offer is bound to
     * @param offer the offer
     * @param giveUp whether no answer of Porelo is taken as a missing result now, for a task whose
     *     result was asked for often enough
     * @return whether the offer has its outcome
     */
    public Outcome take(
            final String project,
            final String container,
            final String task,
            final String offer,
            final boolean giveUp) {
        final HandedResults.HandIn handIn =
                switch (results.of(project, container)) {
                    case TaskResults.Result.Handed handed -> reader.read(handed.bytes());
                    case TaskResults.Result.Missing missing -> missing(MISSING);
                    case TaskResults.Result.TooLarge large -> missing(TOO_LARGE);
                    case TaskResults.Result.Unreadable unreadable -> missing(UNREADABLE);
                    case TaskResults.Result.NoResultNamed none -> missing(NO_RESULT_NAMED);
                    case TaskResults.Result.NoAnswer unknown -> giveUp ? missing(NO_ANSWER) : null;
                };
        if (handIn == null) {
            return Outcome.NO_ANSWER;
        }
        return switch (hands.hand(project, task, offer, handIn)) {
            case TAKEN -> Outcome.TAKEN;
            case UNAVAILABLE -> Outcome.AGAIN;
            case TEXTS_REFUSED ->
                    // A result a person has not confirmed is never saved on a guess.
                    hands.hand(project, task, offer, missing(TEXTS_REFUSED)) == Taken.TAKEN
                            ? Outcome.TAKEN
                            : Outcome.AGAIN;
        };
    }

    private static HandedResults.HandIn missing(final String why) {
        return new HandedResults.HandIn(null, why, List.of());
    }
}
