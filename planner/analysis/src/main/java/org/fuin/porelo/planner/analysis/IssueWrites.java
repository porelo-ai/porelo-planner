package org.fuin.porelo.planner.analysis;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** The port through which an analysis writes what the person accepted, implemented outside it. */
public interface IssueWrites {

    /**
     * What an acceptance writes into one issue: its analysis, where the person accepted one, and
     * the person's decisions, in the order they are written; and what it takes out.
     *
     * @param analysis the issue's accepted analysis, or null for none
     * @param decisions the decisions written under its Operator decisions
     * @param answered the entries the decisions settle, taken out of its Open questions
     */
    record Accepted(
            Result.@Nullable IssueAnalysis analysis,
            List<String> decisions,
            List<String> answered) {

        /** Keeps copies. */
        public Accepted {
            decisions = List.copyOf(decisions);
            answered = List.copyOf(answered);
        }
    }

    /**
     * A proposal the acceptance applies.
     *
     * @param point the point, as a refusal names it
     * @param proposal the proposal
     */
    record Change(String point, Result.Proposal proposal) {}

    /**
     * Everything one acceptance writes.
     *
     * @param issues what it writes into each issue, by issue
     * @param changes the proposals it applies, the blockers taken out before those added
     * @param blockers the blockers held beside the board's, by the issue that waits
     */
    record Whole(
            Map<String, Accepted> issues,
            List<Change> changes,
            Map<String, List<String>> blockers) {

        /** Keeps the issues in their order, and copies. */
        public Whole {
            issues = Collections.unmodifiableMap(new LinkedHashMap<>(issues));
            changes = List.copyOf(changes);
            blockers = Map.copyOf(blockers);
        }
    }

    /**
     * Checks, before the acceptance writes anything, that the board takes all of it together, so
     * everything the board is known to refuse refuses the acceptance with nothing written.
     *
     * @param whole what the acceptance writes
     * @return for each point the board refuses, its issue, why it cannot be taken over and what the
     *     person does; empty where it takes all
     */
    List<String> check(Whole whole);

    /** One write of a save: one part of one issue, or a new issue. */
    sealed interface Write {

        /**
         * The write's own id, journaled before the save goes out.
         *
         * @return the id
         */
        String id();

        /**
         * An issue's analysis and the decisions under its Operator decisions, as one text.
         *
         * @param id the write's own id
         * @param issue the issue
         * @param analysis its analysis, or null for the decisions alone
         * @param decisions the decisions, one line each; one that stands there already stays once
         * @param answered the entries of its Open questions the decisions settle, by their words;
         *     each is taken out only where it stands there word for word, once
         */
        record Text(
                String id,
                String issue,
                Result.@Nullable IssueAnalysis analysis,
                List<String> decisions,
                List<String> answered)
                implements Write {

            /** Keeps copies. */
            public Text {
                decisions = List.copyOf(decisions);
                answered = List.copyOf(answered);
            }
        }

        /**
         * An issue's size and estimate.
         *
         * @param id the write's own id
         * @param issue the issue
         * @param size the size, or null to leave it
         * @param estimate the estimate in minutes, or null to leave it
         */
        record Sizes(String id, String issue, @Nullable String size, @Nullable Integer estimate)
                implements Write {}

        /**
         * An issue's blockers.
         *
         * @param id the write's own id
         * @param issue the issue that waits
         * @param removed the blockers taken out
         * @param added the blockers added
         */
        record Blockers(String id, String issue, List<String> removed, List<String> added)
                implements Write {

            /** Keeps copies. */
            public Blockers {
                removed = List.copyOf(removed);
                added = List.copyOf(added);
            }
        }

        /**
         * A new issue in a story.
         *
         * @param id the write's own id
         * @param point the point that proposes it
         * @param proposal the proposal
         */
        record NewIssue(String id, String point, Result.Proposal proposal) implements Write {}
    }

    /** What became of one write. */
    enum Fate {
        /** It stands. */
        SAVED,
        /** Surely nothing of it is written, and nothing sends it later. */
        REFUSED,
        /** It is not written yet, and may still be sent. */
        HELD,
        /** Nobody can tell yet whether it stands. */
        UNKNOWN
    }

    /**
     * What became of one write of a save.
     *
     * @param write the write's id
     * @param fate what became of it
     * @param filed the id of the issue it made, else null
     * @param words why it does not stand, else null
     */
    record Outcome(String write, Fate fate, @Nullable String filed, @Nullable String words) {}

    /**
     * What became of a whole save.
     *
     * @param outcomes one for each write
     * @param refusal the board's own refusal of the first write refused, or null for none
     */
    record Saved(List<Outcome> outcomes, @Nullable RuntimeException refusal) {

        /** Keeps a copy of the outcomes. */
        public Saved {
            outcomes = List.copyOf(outcomes);
        }
    }

    /**
     * Writes everything given as one save. A write the board refuses keeps back only the writes
     * that need it: an issue's size and estimate need its text, and a blocker that is added needs
     * those taken out before it. What the board holds already is not written again.
     *
     * @param save the save's id
     * @param writes the writes, the blockers taken out before those added
     * @return what became of each
     */
    Saved save(String save, List<Write> writes);

    /**
     * Tells what became of writes of an earlier save whose end was not told, as after a stop. A
     * write told as refused is surely sent by nobody later.
     *
     * @param save the save's id
     * @param writes the ids of the writes asked about, each with the new issue it makes, or empty
     * @param others the issues that stood before the save, none of which it made
     * @return what became of each
     */
    List<Outcome> settled(
            String save, Map<String, Optional<Result.Proposal>> writes, Set<String> others);

    /**
     * An accepted analysis, as its moves are judged.
     *
     * @param analysis its id
     * @param stories its stories
     * @param issues the issues of its stories
     * @param extension the key of its extension, or null for none
     * @param kept the issues that stay in their states
     */
    record Moving(
            String analysis,
            List<String> stories,
            List<String> issues,
            @Nullable String extension,
            Set<String> kept) {

        /** Keeps copies. */
        public Moving {
            stories = List.copyOf(stories);
            issues = List.copyOf(issues);
            kept = Set.copyOf(kept);
        }
    }

    /**
     * The moves the acceptance makes once it stands, writing nothing.
     *
     * @param moving the analysis
     * @return the state each issue it moves goes to, by issue; none where they cannot be told
     */
    Map<String, String> moves(Moving moving);

    /**
     * Moves the issues on. Moves that fail are told and tried again later, and fail nothing here.
     *
     * @param moving the analysis
     */
    void move(Moving moving);
}
