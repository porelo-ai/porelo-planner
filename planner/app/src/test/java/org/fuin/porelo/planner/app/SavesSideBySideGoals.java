package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.SaveKind.CORRECTION;
import static org.fuin.porelo.planner.app.SaveKind.CREATE;
import static org.fuin.porelo.planner.app.SaveKind.EDIT;
import static org.fuin.porelo.planner.app.SaveKind.MOVE;
import static org.fuin.porelo.planner.app.SaveKind.STAGE_RESULT;
import static org.fuin.porelo.planner.app.StandingSave.CALL;
import static org.fuin.porelo.planner.app.StandingSave.GOES_ON;
import static org.fuin.porelo.planner.app.StandingSave.RECORD;
import static org.fuin.porelo.planner.app.StandingSave.STORE;
import static org.fuin.porelo.planner.app.StandingSave.TURN;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What saves wait for today and what they are to wait for. Today's values are compared for
 * equality, so a change that moves a save nearer to its goal turns its test red until the value
 * here is changed with it; the goals stay. Nothing but this file changes then.
 */
final class SavesSideBySideGoals {

    private SavesSideBySideGoals() {}

    /** What a save of one story does beside a held save of another, whatever their kinds. */
    static final Map<StandingSave.Hold, String> GOAL =
            Map.of(StandingSave.Hold.BEFORE_ITS_CALL, GOES_ON, StandingSave.Hold.AT_ITS_CALL, CALL);

    /**
     * What each does today: a row for each kind held, and in it what an edit, a create, a move, a
     * stage result and a correction do beside it.
     */
    static final Map<StandingSave.Hold, Map<String, String>> TODAY =
            Map.of(
                    StandingSave.Hold.BEFORE_ITS_CALL,
                    table(
                            besides(EDIT, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(CREATE, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(MOVE, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(STAGE_RESULT, GOES_ON, GOES_ON, GOES_ON, GOES_ON, GOES_ON),
                            besides(CORRECTION, RECORD, RECORD, RECORD, RECORD, RECORD)),
                    StandingSave.Hold.AT_ITS_CALL,
                    table(
                            besides(EDIT, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(CREATE, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(MOVE, RECORD, RECORD, RECORD, RECORD, RECORD),
                            besides(STAGE_RESULT, STORE, STORE, STORE, STORE, STORE),
                            besides(CORRECTION, RECORD, RECORD, RECORD, RECORD, RECORD)));

    /**
     * What is written of a queued move and an edit of its issue sent after it, in that order, and
     * how the move ends. Today the edit passes the move, whose issue is then no longer as it was
     * seen, so the move waits for a person.
     */
    static final String ORDER_GOAL = "the move, then the edit; the move ends SAVED";

    static final String ORDER_TODAY = "the edit; the move ends HELD";

    /** What that edit does while the move waits in the queue. */
    static final String BEHIND_QUEUED_GOAL = TURN;

    static final String BEHIND_QUEUED_TODAY = GOES_ON;

    /**
     * What an edit of a story does beside a held save that takes an issue out of that story into
     * another's list: the two share the issue's old parent alone.
     */
    static final String OLD_PARENT_GOAL = TURN;

    static final String OLD_PARENT_TODAY = RECORD;

    /**
     * The paths that ask the tracker while the work record is locked, for one item and for four, in
     * the order of the counts. The goal is none: a path leaves this list when its rows say so, and
     * none is added.
     */
    static final List<String> ASK_IN_THE_LOCK =
            List.of(
                    "saveMoves",
                    "saveMoves, as many closed beside them",
                    "saveMoves, queued behind another of the same window",
                    "moveIssues",
                    "moveIssues, one the store cannot hold",
                    "applyBoardChange, creates",
                    "applyBoardChange, creates of every part in a story, each blocked by the first",
                    "applyBoardChange, sizes",
                    "applyBoardChange, sizes of issues that join a story",
                    "applyBoardChange, size and state",
                    "applyBoardChange, title, worker, blockers, story and state",
                    "setFieldsOfMany",
                    "createIssue (four: 4 calls)",
                    "createStory, with new issues",
                    "createStory, from issues",
                    "createIssue, its issue left out of the answer (four: 4 calls)",
                    "createStory, with new issues left out of the answer",
                    "setStoryIssues",
                    "setStoryText (four: 4 calls)",
                    "setIssueText (four: 4 calls)",
                    "setIssueFields (four: 4 calls)",
                    "setPriority (four: 4 calls)",
                    "setWorker (four: 4 calls)",
                    "setBlockedBy",
                    "comment (four: 4 calls)",
                    "addUnlistedIssue (four: 4 calls)",
                    "saveCorrection, a priority (four: 4 calls)",
                    "saveCorrection, labels (four: 4 calls)",
                    "resendSave, of a call",
                    "orderStoryWork",
                    "orderStoryWork, a rework from Review with findings",
                    "previewCorrection, labels (four: 4 calls)",
                    "opening, a group waits",
                    "the report reader, an idea",
                    "setIssueFields, of an issue read off the project right after it was made (four: 4 calls)",
                    "setIssueFields, its look runs inside the save");

    /** A cell as it is compared and told: what is so, and the goal beside it when that differs. */
    static String besideGoal(final String what, final String goal) {
        return what.equals(goal) ? what : what + " [the goal: " + goal + "]";
    }

    /** The name of a cell. */
    static String cell(final SaveKind other, final SaveKind held) {
        return other + " beside " + held + " held";
    }

    private static Map<String, String> besides(final SaveKind held, final String... does) {
        final Map<String, String> row = new LinkedHashMap<>();
        for (final SaveKind other : SaveKind.values()) {
            row.put(cell(other, held), does[other.ordinal()]);
        }
        return row;
    }

    @SafeVarargs
    private static Map<String, String> table(final Map<String, String>... rows) {
        final Map<String, String> table = new LinkedHashMap<>();
        for (final Map<String, String> row : rows) {
            table.putAll(row);
        }
        return table;
    }
}
