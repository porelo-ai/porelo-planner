package org.fuin.porelo.planner.core.plan;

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
     * The end and the bound on tokens the person released a plan with, which its start writes in
     * place of the work rules' values.
     *
     * @param end when the plan ends
     * @param tokens the most tokens its tasks may use before it starts nothing more
     */
    public record Given(Instant end, long tokens) {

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
         * Why a release cannot take these values, or null when it can: the end must be later than
         * now, and the tokens from {@link #TOKENS_LEAST} to {@link #TOKENS_MOST}.
         *
         * @param now the time
         * @return the reason in words, or null
         */
        public @Nullable String problem(final Instant now) {
            if (!end.isAfter(now)) {
                return "A plan's end must be later than now.";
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
        return drafted(id, scope, Map.of(), rules, maker, reason, now);
    }

    /**
     * The event that sets a draft's scope and the work modes chosen, and makes the draft when it is
     * the first: its bounds are those the work rules give now, set anew at its release. The modes
     * are kept as given; which a run may take is judged before, where its work rule is read.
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
        final Map<String, String> change = bounds(rules, Given.of(rules, now));
        change.put(PlanFold.SCOPE, PlanFold.scope(scope));
        if (!modes.isEmpty()) {
            change.put(PlanFold.MODES, PlanFold.pairs(modes));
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
