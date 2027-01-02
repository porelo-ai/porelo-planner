package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * A plan's draft and its release: a draft is a plan in {@link PlanState#DRAFT} in its own journal,
 * whose events of {@link EventKind#DRAFT_CHANGED} each name its whole scope; its release is one
 * {@link EventKind#PLAN_STARTED} under the draft's own id that names the scope whole, so it starts
 * a plan of its own and never joins another.
 */
public final class PlanDrafts {

    private PlanDrafts() {}

    /** The fewest tokens a release may bound a plan to: about one whole job of an agent. */
    public static final long TOKENS_LEAST = 1_000_000L;

    /** The most tokens a release may bound a plan to: 1000 tasks of 100 million tokens each. */
    public static final long TOKENS_MOST = 100_000_000_000L;

    /**
     * Why no plan can be given this end, or null when one can: it is at most {@link
     * PlanRules#MOST_HOURS} hours after now. An end that has passed is each caller's to judge.
     *
     * @param end the end to give
     * @param now the time
     * @return the reason in words, or null
     */
    public static @Nullable String tooLate(final Instant end, final Instant now) {
        return end.isAfter(now.plus(Duration.ofHours(PlanRules.MOST_HOURS)))
                ? "A plan's end must be at most " + PlanRules.MOST_HOURS + " hours after now."
                : null;
    }

    /**
     * What the person released a plan with: its end and its bound on tokens, which its start writes
     * in place of the work rules' values, and whether it has a deputy.
     *
     * @param end when the plan ends
     * @param tokens the most tokens its tasks may use before it starts nothing more
     * @param deputy whether the plan's deputy is switched on
     */
    public record Given(Instant end, long tokens, boolean deputy) {

        /**
         * A release whose plan has no deputy.
         *
         * @param end when the plan ends
         * @param tokens the most tokens its tasks may use before it starts nothing more
         */
        public Given(final Instant end, final long tokens) {
            this(end, tokens, false);
        }

        /**
         * The end and tokens the work rules give a plan started now, as a draft proposes them.
         *
         * @param rules the work rules' bounds
         * @param now the time
         * @return the rules' values
         */
        public static Given of(final PlanRules rules, final Instant now) {
            return new Given(now.plus(rules.duration()), rules.tokens());
        }

        /**
         * Why a release cannot take this end, or null when it can: it must be later than now and
         * not {@link #tooLate}.
         *
         * @param now the time
         * @return the reason in words, or null
         */
        public @Nullable String endProblem(final Instant now) {
            return end.isAfter(now) ? tooLate(end, now) : "A plan's end must be later than now.";
        }

        /**
         * Why a release cannot take these values, or null when it can: the end as {@link
         * #endProblem}, and the tokens from {@link #TOKENS_LEAST} to {@link #TOKENS_MOST}.
         *
         * @param now the time
         * @return the reason in words, or null
         */
        public @Nullable String problem(final Instant now) {
            final @Nullable String wrongEnd = endProblem(now);
            if (wrongEnd != null) {
                return wrongEnd;
            }
            if (tokens < TOKENS_LEAST || tokens > TOKENS_MOST) {
                return "A plan's tokens must be a whole number from 1,000,000 to 100,000,000,000.";
            }
            return null;
        }
    }

    /** What a release comes to. */
    public sealed interface Release permits Started, DraftNotReady, NotADraft, EmptyDraft {}

    /**
     * The release goes: the event that starts the draft as a running plan.
     *
     * @param event the start
     */
    public record Started(PlanEvent event) implements Release {}

    /**
     * The release is refused while a check is open; nothing changes.
     *
     * @param checks the open checks, in the draft's order
     */
    public record DraftNotReady(List<DraftCheck.Check> checks) implements Release {

        /** Copies the checks. */
        public DraftNotReady {
            checks = List.copyOf(checks);
        }
    }

    /**
     * The release is refused as the plan is no draft: it was released already, or ended.
     *
     * @param state the plan's state
     */
    public record NotADraft(PlanState state) implements Release {}

    /**
     * The release is refused as the draft holds no issue: a plan of nothing would run, built by
     * nothing, until its end.
     */
    public record EmptyDraft() implements Release {}

    /**
     * The event that sets a draft's scope, and makes the draft when it is the first: its bounds are
     * those the work rules give now, set anew at its release.
     *
     * @param id the draft's plan id
     * @param scope its issues, each with its story
     * @param rules the work rules' bounds
     * @param maker who drafts
     * @param reason the reason the maker gave, or null for none
     * @param now the time
     * @return the event, not yet numbered
     */
    public static PlanEvent drafted(
            final String id,
            final Scope scope,
            final PlanRules rules,
            final Maker maker,
            final @Nullable Reason reason,
            final Instant now) {
        return drafted(id, scope, Map.of(), Map.of(), Map.of(), rules, maker, reason, now);
    }

    /**
     * The event that sets a draft's scope and the work modes chosen, with no blockers, as {@link
     * #drafted(String, Scope, Map, Map, Map, PlanRules, Maker, Reason, Instant)}.
     *
     * @param id the draft's plan id
     * @param scope its issues, each with its story
     * @param modes the mode chosen for each story and issue of no story, by its id
     * @param rules the work rules' bounds
     * @param maker who drafts
     * @param reason the reason the maker gave, or null for none
     * @param now the time
     * @return the event, not yet numbered
     */
    public static PlanEvent drafted(
            final String id,
            final Scope scope,
            final Map<String, String> modes,
            final PlanRules rules,
            final Maker maker,
            final @Nullable Reason reason,
            final Instant now) {
        return drafted(id, scope, modes, Map.of(), Map.of(), rules, maker, reason, now);
    }

    /**
     * The event that sets a draft's scope, the work modes chosen and the blockers its analysis set
     * between its issues, and makes the draft when it is the first: its bounds are those the work
     * rules give now, set anew at its release. The modes are kept as given; which a run may take is
     * judged before, where its work rule is read. A blocker of an issue the scope no longer holds,
     * or by one, is left out.
     *
     * @param id the draft's plan id
     * @param scope its issues, each with its story
     * @param modes the mode chosen for each story and issue of no story, by its id
     * @param blockers the blockers its analysis set, by the issue's id
     * @param most the most sub-agents each lane's agent found sensible, by the lane's name
     * @param rules the work rules' bounds
     * @param maker who drafts
     * @param reason the reason the maker gave, or null for none
     * @param now the time
     * @return the event, not yet numbered
     */
    public static PlanEvent drafted(
            final String id,
            final Scope scope,
            final Map<String, String> modes,
            final Map<String, List<String>> blockers,
            final Map<String, Integer> most,
            final PlanRules rules,
            final Maker maker,
            final @Nullable Reason reason,
            final Instant now) {
        final Map<String, String> change = bounds(rules, Given.of(rules, now));
        change.put(PlanFold.SCOPE, PlanFold.scope(scope));
        if (!modes.isEmpty()) {
            change.put(PlanFold.MODES, PlanFold.pairs(modes));
        }
        final String kept = PlanFold.blockers(within(blockers, scope));
        if (!kept.isEmpty()) {
            change.put(PlanFold.BLOCKERS, kept);
        }
        if (!most.isEmpty()) {
            change.put(PlanFold.SUB_AGENTS_MOST, PlanFold.subAgentsMost(most));
        }
        return new PlanEvent(
                0,
                now,
                EventKind.DRAFT_CHANGED,
                maker,
                PlanReasons.given(maker, reason, PlanReasons.DRAFTED),
                null,
                id,
                change);
    }

    /**
     * Releases a draft: refused while a check over the board is open, else one start under the
     * draft's own id that names its issues and their stories, with the end and tokens the person
     * gave and the owners the work rules give now. Which plan holds an issue is read from its Plan
     * field on the board.
     *
     * @param draft the draft
     * @param rules the work rules' bounds, whose owners it takes
     * @param given the end and tokens the person released it with
     * @param board the board read now
     * @param host this planner's host id, which with the draft's id names the draft's own mark
     * @param maker who releases
     * @param reason the reason the maker gave, or null for none
     * @param now the time
     * @param held the running plan that holds each story, or issue of no story, as it stands where
     *     the release is recorded
     * @return the start, or why the release is refused
     */
    public static Release release(
            final Plan draft,
            final PlanRules rules,
            final Given given,
            final Board board,
            final String host,
            final Maker maker,
            final @Nullable Reason reason,
            final Instant now,
            final Map<String, String> held) {
        if (draft.state() != PlanState.DRAFT) {
            return new NotADraft(draft.state());
        }
        if (draft.scope().issues().isEmpty()) {
            return new EmptyDraft();
        }
        // The release runs only once its marks stand on every issue, so the board keeps the field.
        final List<DraftCheck.Check> checks = DraftCheck.check(draft, board, host, true, held);
        if (!checks.isEmpty()) {
            return new DraftNotReady(checks);
        }
        return new Started(start(draft, rules, given, maker, reason, now));
    }

    /**
     * The start a release of a draft writes, its checks not judged: for the release once they are
     * settled, and for a draft's picture, which an open check does not stop.
     *
     * @param draft the draft
     * @param rules the work rules' bounds, whose owners it takes
     * @param given the plan's end and tokens
     * @param maker who releases
     * @param reason the reason the maker gave, or null for none
     * @param now the time
     * @return the start, not yet numbered
     */
    public static PlanEvent start(
            final Plan draft,
            final PlanRules rules,
            final Given given,
            final Maker maker,
            final @Nullable Reason reason,
            final Instant now) {
        final Map<String, String> change = bounds(rules, given);
        change.put(PlanFold.SCOPE, PlanFold.scope(draft.scope()));
        final String blockers = PlanFold.blockers(draft.inputs().blockers());
        if (!blockers.isEmpty()) {
            change.put(PlanFold.BLOCKERS, blockers);
        }
        if (!draft.inputs().subAgentsMost().isEmpty()) {
            change.put(
                    PlanFold.SUB_AGENTS_MOST,
                    PlanFold.subAgentsMost(draft.inputs().subAgentsMost()));
        }
        draft.calibration().write(change);
        if (!draft.modes().isEmpty()) {
            change.put(PlanFold.MODES, PlanFold.pairs(draft.modes()));
        }
        final @Nullable String analysis = draft.analysisOf();
        if (analysis != null) {
            change.put(PlanFold.ANALYSIS_OF, analysis);
        }
        return new PlanEvent(
                0,
                now,
                EventKind.PLAN_STARTED,
                maker,
                PlanReasons.given(maker, reason, PlanReasons.RELEASED),
                null,
                draft.id(),
                change);
    }

    /**
     * The change of a draft's order by its analysis's agent: the draft's scope in the agent's
     * order, with the blockers and the most sub-agents it set, by the planner, the reason naming
     * the agent, and the analysis and its revision whose result it applies.
     *
     * @param id the draft's plan id
     * @param scope its issues in the agent's order
     * @param modes the work modes the draft holds, kept as they stand
     * @param blockers the blockers between them
     * @param most the most sub-agents each lane's agent found sensible, by the lane's name
     * @param rules the work rules' bounds
     * @param agent the agent's name
     * @param analysis the analysis's id
     * @param revision the analysis's revision whose result it applies
     * @param now the time
     * @return the event, not yet numbered
     */
    public static PlanEvent ordered(
            final String id,
            final Scope scope,
            final Map<String, String> modes,
            final Map<String, List<String>> blockers,
            final Map<String, Integer> most,
            final PlanRules rules,
            final String agent,
            final String analysis,
            final int revision,
            final Instant now) {
        final PlanEvent drafted =
                drafted(
                        id,
                        scope,
                        modes,
                        blockers,
                        most,
                        rules,
                        Maker.PLANNER,
                        PlanReasons.orderSet(agent),
                        now);
        final Map<String, String> change = new LinkedHashMap<>(drafted.change());
        change.put(PlanFold.ANALYSIS, analysis);
        change.put(PlanFold.ANALYSIS_REVISION, Integer.toString(revision));
        return new PlanEvent(
                0, now, EventKind.DRAFT_CHANGED, Maker.PLANNER, drafted.reason(), null, id, change);
    }

    /** The blockers between issues the scope holds, each blocker once. */
    private static Map<String, List<String>> within(
            final Map<String, List<String>> blockers, final Scope scope) {
        final java.util.Set<String> ids = new java.util.HashSet<>(scope.ids());
        final Map<String, List<String>> kept = new LinkedHashMap<>();
        blockers.forEach(
                (issue, by) -> {
                    if (ids.contains(issue)) {
                        final List<String> held =
                                by.stream().filter(ids::contains).distinct().toList();
                        if (!held.isEmpty()) {
                            kept.put(issue, held);
                        }
                    }
                });
        return kept;
    }

    /** The end and usage bound given, and the owners the work rules give a plan now. */
    private static Map<String, String> bounds(final PlanRules rules, final Given given) {
        final Map<String, String> change = new LinkedHashMap<>();
        change.put("end", given.end().toString());
        change.put("tokens", Long.toString(given.tokens()));
        if (!rules.owners().isEmpty()) {
            change.put(PlanFold.OWNERS, PlanFold.pairs(rules.owners()));
        }
        return change;
    }
}
