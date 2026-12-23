package org.fuin.porelo.planner.core;

import java.util.Map;
import java.util.Set;

/** What a plan's deputy may answer an issue that asks the person, and which reason takes which. */
public enum DeputyAnswer {
    /** The refused start is tried again. */
    RETRY_START(true),
    /** The rework of the blocking findings is offered again, with one more reading after it. */
    OFFER_REWORK(true),
    /**
     * The issue is worked again in the state its last task worked it in; one whose task left work
     * unpushed goes on in that task.
     */
    RETURN_TO_WORKING(true),
    /** The issue is left to the person and goes on asking. */
    LEAVE(false);

    /** The reason of an issue whose task ended with commits it did not push. */
    static final String UNPUSHED = "UNPUSHED";

    private static final Set<DeputyAnswer> PERSON = Set.of();

    /**
     * The answers by the reason an issue asks for; empty for one only the person answers. {@code
     * NEXT_STEP_UNAVAILABLE} is the person's: the record does not tell a step the run could not
     * take from one that followed somebody's move.
     */
    private static final Map<String, Set<DeputyAnswer>> BY_REASON =
            Map.ofEntries(
                    Map.entry(WorkRun.START_REFUSED, Set.of(RETRY_START, LEAVE)),
                    Map.entry("BLOCKING_FINDINGS", Set.of(OFFER_REWORK, LEAVE)),
                    Map.entry("INVALID_FINDINGS", Set.of(LEAVE)),
                    Map.entry("FAILED", Set.of(RETURN_TO_WORKING, LEAVE)),
                    Map.entry("NEXT_STEP_UNAVAILABLE", PERSON),
                    Map.entry("ROUND_LIMIT", Set.of(OFFER_REWORK, LEAVE)),
                    Map.entry(UNPUSHED, Set.of(RETURN_TO_WORKING, LEAVE)),
                    Map.entry("BLOCKED", PERSON),
                    Map.entry("STOPPED", PERSON),
                    Map.entry("STOPPED_ON_REPORT", PERSON),
                    Map.entry("SAVE_REFUSED", PERSON),
                    Map.entry(WorkRun.PLACE_CHANGED, PERSON),
                    Map.entry(WorkRun.REJECTED_WITHOUT_POINTS, PERSON),
                    Map.entry(WorkRun.REVIEW_ROUNDS_USED, PERSON),
                    Map.entry(WorkRun.PLACE_UNREADABLE, PERSON),
                    Map.entry(WorkRun.PLACE_CLOSED, PERSON),
                    Map.entry(WorkRun.MERGED_OTHER_HEAD, PERSON),
                    Map.entry(WorkRun.STOP_HELD, PERSON),
                    Map.entry(WorkRun.NO_CERTIFIED_KEY, PERSON),
                    Map.entry(WorkRun.NOT_RELEASED, PERSON),
                    Map.entry(WorkRun.RESULT_WAITS, PERSON),
                    Map.entry(StoryAnalyses.WAITS, PERSON));

    private final boolean bounded;

    DeputyAnswer(final boolean bounded) {
        this.bounded = bounded;
    }

    /**
     * Whether the work rules bound how often a deputy gives it for an issue of its plan.
     *
     * @return true for every answer that has work done again
     */
    public boolean bounded() {
        return bounded;
    }

    /**
     * The answers that fit a reason.
     *
     * @param reason the reason an issue asks for
     * @return the answers, none for a reason only the person answers or one not known
     */
    public static Set<DeputyAnswer> to(final String reason) {
        return BY_REASON.getOrDefault(reason, PERSON);
    }

    /**
     * Every reason the table has an entry for.
     *
     * @return the reasons
     */
    public static Set<String> reasons() {
        return BY_REASON.keySet();
    }
}
