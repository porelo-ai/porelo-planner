package org.fuin.porelo.planner.analysis;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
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

    /** A part of an issue whose change since the analysis began is named before it is lost. */
    enum Part {
        /** The estimate. */
        ESTIMATE,
        /** The size. */
        SIZE,
        /** The section Plan. */
        PLAN,
        /** The section Acceptance. */
        ACCEPTANCE,
        /** The section To be checked. */
        TO_BE_CHECKED
    }

    /**
     * What an analysis writes into its issue, by part; a section it does not write is left out.
     *
     * @param analysis the analysis
     * @return the texts of its sections, and its size and its estimate in digits where it gives
     *     them
     */
    static Map<Part, String> parts(final Result.IssueAnalysis analysis) {
        final Map<Part, String> parts = new EnumMap<>(sections(analysis));
        parts.putAll(sizes(analysis.size(), analysis.estimate()));
        return parts;
    }

    /**
     * The sections an analysis writes into its issue. What an estimation names as uncertain is
     * added to the section To be checked and writes over nothing, so it is none of them.
     *
     * @param analysis the analysis
     * @return their texts
     */
    static Map<Part, String> sections(final Result.IssueAnalysis analysis) {
        final Map<Part, String> parts = new EnumMap<>(Part.class);
        final String plan = analysis.plan();
        if (plan != null) {
            parts.put(Part.PLAN, plan);
        }
        if (plan != null && !analysis.toCheck().isEmpty()) {
            parts.put(
                    Part.TO_BE_CHECKED,
                    analysis.toCheck().stream()
                            .map(line -> "- " + line)
                            .collect(Collectors.joining("\n")));
        }
        final String acceptance = analysis.acceptance();
        if (acceptance != null) {
            parts.put(Part.ACCEPTANCE, acceptance);
        }
        return parts;
    }

    /**
     * The size and the estimate a write sets.
     *
     * @param size the size, or null to leave it
     * @param estimate the estimate in minutes, or null to leave it
     * @return them, by part
     */
    static Map<Part, String> sizes(final @Nullable String size, final @Nullable Integer estimate) {
        final Map<Part, String> parts = new EnumMap<>(Part.class);
        if (size != null) {
            parts.put(Part.SIZE, size);
        }
        if (estimate != null) {
            parts.put(Part.ESTIMATE, String.valueOf(estimate));
        }
        return parts;
    }

    /**
     * What an issue may hold that is nobody's change since the analysis began.
     *
     * @param began the issue as the analysis began with it, or null where that is not known
     * @param own what the analysis's own last save wrote, by part
     */
    record Known(Story.@Nullable Issue began, Map<Part, String> own) {

        /** Keeps a copy. */
        public Known {
            own = Map.copyOf(own);
        }
    }

    /**
     * What an acceptance may write over.
     *
     * @param known what is known of each issue, by issue
     * @param named the keys of the differences the person said yes to
     */
    record Shown(Map<String, Known> known, Set<String> named) {

        /** Keeps copies. */
        public Shown {
            known = Map.copyOf(known);
            named = Set.copyOf(named);
        }

        /**
         * The differences the person did not say yes to.
         *
         * @param all the differences
         * @return those of them
         */
        public List<Difference> unnamed(final List<Difference> all) {
            return all.stream().filter(each -> !named.contains(each.key())).toList();
        }
    }

    /**
     * A part of an issue that changed since the analysis began and that a write would write over.
     *
     * @param issue the issue
     * @param part the part
     * @param now what the board holds, exactly; for a section its text; null where it has none
     * @param writes what is written, in the same form
     */
    record Difference(String issue, Part part, @Nullable String now, String writes) {

        /**
         * Its key: another one where the issue, the part or one of the values differs.
         *
         * @return the key
         */
        public String key() {
            return Analyses.marked(
                    issue + "/" + part, (now == null ? "-" : now.length() + ":" + now) + writes);
        }

        /**
         * The value on the board as the person is shown it: an estimate in whole minutes, but
         * exactly where rounding would show both values alike.
         *
         * @return the value, or null for a section and where the issue has none
         */
        public @Nullable String nowShown() {
            if (now == null || (part != Part.SIZE && part != Part.ESTIMATE)) {
                return null;
            }
            if (part == Part.SIZE) {
                return now;
            }
            final String rounded = String.valueOf(Math.round(Double.parseDouble(now)));
            return rounded.equals(writes) ? now : rounded;
        }

        /**
         * The value written as the person is shown it.
         *
         * @return the value, or null for a section
         */
        public @Nullable String writesShown() {
            return part == Part.SIZE || part == Part.ESTIMATE ? writes : null;
        }

        /**
         * The difference in words.
         *
         * @return the issue, the part, and for a size or an estimate both values
         */
        public String words() {
            final String shown = nowShown();
            return issue
                    + ": "
                    + switch (part) {
                        case ESTIMATE ->
                                (shown == null ? "no estimate" : "estimate " + shown + " min")
                                        + ", the analysis writes "
                                        + writes
                                        + " min";
                        case SIZE ->
                                (shown == null ? "no size" : "size " + shown)
                                        + ", the analysis writes "
                                        + writes;
                        case PLAN -> "its plan";
                        case ACCEPTANCE -> "its acceptance";
                        case TO_BE_CHECKED -> "its points to be checked";
                    };
        }
    }

    /**
     * What writes would write over: each part whose value on the board is neither the one the
     * analysis began with, nor the one its own last save wrote, nor the one to write. It asks the
     * board the planner holds and costs no read of the tracker.
     *
     * @param writes what is written into each issue, by part
     * @param known what is known of each issue, by issue; without it an issue differs wherever the
     *     board does not hold what is written
     * @return the differences, by issue and part in their order
     */
    List<Difference> differences(Map<String, Map<Part, String>> writes, Map<String, Known> known);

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
     * @param differences what it would have written over without the person's yes; where there is
     *     any, nothing was sent
     */
    record Saved(
            List<Outcome> outcomes,
            @Nullable RuntimeException refusal,
            List<Difference> differences) {

        /** Keeps copies. */
        public Saved {
            outcomes = List.copyOf(outcomes);
            differences = List.copyOf(differences);
        }

        /**
         * A save that would have written over nothing.
         *
         * @param outcomes one for each write
         * @param refusal the board's own refusal of the first write refused, or null for none
         */
        public Saved(final List<Outcome> outcomes, final @Nullable RuntimeException refusal) {
            this(outcomes, refusal, List.of());
        }
    }

    /**
     * Writes everything given as one save. A write the board refuses keeps back only the writes
     * that need it: an issue's size and estimate need its text, and a blocker that is added needs
     * those taken out before it. What the board holds already is not written again.
     *
     * <p>What the writes would write over is asked in the save's own turn, of the very board they
     * are built on. Where that is anything the person did not say yes to, nothing is sent.
     *
     * @param save the save's id
     * @param writes the writes, the blockers taken out before those added
     * @param shown what the save may write over, or null to ask nothing
     * @return what became of each
     */
    Saved save(String save, List<Write> writes, @Nullable Shown shown);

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
