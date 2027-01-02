package org.fuin.porelo.planner.core.plan;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The plan's fixed reasons, each a code with its text; an attention reason keeps its code. */
public final class PlanReasons {

    /** Start work on a story while no plan ran made a plan of it. */
    public static final Reason STARTED_WORK =
            new Reason("STARTED_WORK", "Work started on a story while no plan ran.");

    /** Start work on a story while a plan ran made it join that plan. */
    public static final Reason STORY_JOINED =
            new Reason("STORY_JOINED", "Work started on a story, which joined the running plan.");

    /** A task split an issue of a story the plan works, and the new issues joined the plan. */
    public static final Reason SPLIT_JOINED =
            new Reason("SPLIT_JOINED", "Issues a split made joined the running plan.");

    /** The person changed a plan's draft. */
    public static final Reason DRAFTED =
            new Reason("DRAFTED", "The person changed the plan's draft.");

    /** The code of a draft's change its analysis's agent made to the draft's order. */
    public static final String ORDER_SET = "ORDER_SET";

    /**
     * The reason of a draft's change its analysis's agent made to the draft's order.
     *
     * @param agent the agent's name
     * @return the reason, naming the agent
     */
    public static Reason orderSet(final String agent) {
        return new Reason(
                ORDER_SET, "Agent " + agent + " of the plan's analysis set the plan's order.");
    }

    /** The person released a plan's draft, which started as a plan of its own. */
    public static final Reason RELEASED =
            new Reason("RELEASED", "The person released the plan's draft as a plan of its own.");

    /** The person deleted a plan's draft, which ends it before it ever ran. */
    public static final Reason DRAFT_DELETED =
            new Reason("DRAFT_DELETED", "The person deleted the plan's draft.");

    /** A released plan's story or issue of no story was ordered into the plan. */
    public static final Reason ORDERED =
            new Reason("ORDERED", "The released plan's story or issue was ordered into it.");

    /** The order of a released plan's story or issue of no story was refused. */
    public static final Reason ORDER_REFUSED =
            new Reason(
                    "ORDER_REFUSED",
                    "The order of the released plan's story or issue was refused; the others run.");

    /** The person ended the plan. */
    public static final Reason ENDED_BY_PERSON =
            new Reason("ENDED_BY_PERSON", "The person ended the plan.");

    /** Every issue of the scope stands in review or is closed. */
    public static final Reason ENDED_REVIEWED =
            new Reason("ENDED_REVIEWED", "Every issue of the plan stands in review or is closed.");

    /** The plan's end time passed. */
    public static final Reason ENDED_TIME = new Reason("ENDED_TIME", "The plan's end time passed.");

    /** A task started. */
    public static final Reason TASK_STARTED =
            new Reason("TASK_STARTED", "The task of an offer started.");

    /** A task ended. */
    public static final Reason TASK_ENDED = new Reason("TASK_ENDED", "The task of an offer ended.");

    /** A task was stopped. */
    public static final Reason TASK_STOPPED =
            new Reason("TASK_STOPPED", "The task of an offer was stopped.");

    /** The planner stopped a plan's deputy that made no call for two intervals. */
    public static final Reason DEPUTY_SILENT =
            new Reason(
                    "DEPUTY_SILENT",
                    "The plan's deputy was silent for two intervals, so the planner stopped it.");

    /** The person switched the plan's deputy on. */
    public static final Reason DEPUTY_SWITCHED_ON =
            new Reason("DEPUTY_SWITCHED_ON", "The person switched the plan's deputy on.");

    /** The person switched the plan's deputy off. */
    public static final Reason DEPUTY_SWITCHED_OFF =
            new Reason("DEPUTY_SWITCHED_OFF", "The person switched the plan's deputy off.");

    /** The planner stopped a plan's assistant that made no call for two intervals. */
    public static final Reason ASSISTANT_SILENT =
            new Reason(
                    "ASSISTANT_SILENT",
                    "The plan's assistant was silent for two intervals, so the planner stopped it.");

    /** An issue's work waits at the gate. */
    public static final Reason WORK_AT_GATE =
            new Reason("WORK_AT_GATE", "An issue's work waits at its place.");

    /** An offer's work landed. */
    public static final Reason WORK_LANDED = new Reason("WORK_LANDED", "An offer's work landed.");

    /** Every issue of a story or issue of no story first reached review. */
    public static final Reason REVIEW_REACHED =
            new Reason("REVIEW_REACHED", "Every issue first stood in review or closed.");

    /** A run's save moved its items. */
    public static final Reason SAVED = new Reason("SAVED", "A run's save moved its items.");

    /** A save of the person or a task moved an item of the plan. */
    public static final Reason MOVED =
            new Reason("MOVED", "An item of the plan moved to another state.");

    /** A read of the tracker found an item moved that no save of the planner moved. */
    public static final Reason MOVED_OUTSIDE =
            new Reason(
                    "MOVED_OUTSIDE",
                    "The tracker shows an item of the plan moved by no save of the planner.");

    /** A save made an issue in a story of the plan. */
    public static final Reason ISSUE_CREATED =
            new Reason("ISSUE_CREATED", "An issue was made in a story of the plan.");

    /**
     * The reason of an issue a split of the plan's assistant made.
     *
     * @param text the assistant's words
     * @return the reason
     * @throws IllegalArgumentException when they are no line of words
     */
    public static Reason issueCreated(final String text) {
        return new Reason(ISSUE_CREATED.code(), text);
    }

    /** The planner did not run for a time while the plan did. */
    public static final Reason PLANNER_AWAY =
            new Reason("PLANNER_AWAY", "The planner did not run, so nothing of the plan went on.");

    /** The person answered an issue's question. */
    public static final Reason ANSWERED =
            new Reason("ANSWERED", "The person answered what the issue asked.");

    /** An issue no longer asks, without the person's answer. */
    public static final Reason LEFT = new Reason("LEFT", "The issue no longer asks the person.");

    /** The person set the plan's inputs. */
    public static final Reason INPUTS_SET =
            new Reason("INPUTS_SET", "The person set the plan's inputs.");

    /**
     * The reason of a change of the plan's inputs by its assistant.
     *
     * @param text the assistant's words
     * @return the reason
     * @throws IllegalArgumentException when they are no line of words
     */
    public static Reason inputChanged(final String text) {
        return new Reason("INPUT_CHANGED", text);
    }

    /** The person renamed the plan. */
    public static final Reason RENAMED = new Reason("RENAMED", "The person renamed the plan.");

    /** A story's forecast ends moved. */
    public static final Reason ENDS_MOVED =
            new Reason("ENDS_MOVED", "The story's forecast ends moved against its baseline.");

    /** A group decided by the plan's order of its issues. */
    public static final Reason STORY_ORDER =
            new Reason("STORY_ORDER", "Placed by its issue's place in the plan's order.");

    /** A group decided by its story's priority on the board. */
    public static final Reason PRIORITY =
            new Reason("PRIORITY", "Placed by its story's priority on the board.");

    /** A group decided by the longest chain of work that waits for it. */
    public static final Reason CRITICAL_PATH =
            new Reason("CRITICAL_PATH", "Placed by the longest chain of work that waits for it.");

    /** A group that starts now as nothing else of its lane could. */
    public static final Reason LANE_FREE =
            new Reason("LANE_FREE", "Its lane is free and no other group of it can start now.");

    /** A group placed against another of its lane by the lower issue id alone. */
    public static final Reason ISSUE_ID =
            new Reason(
                    "ISSUE_ID",
                    "Order, priority and critical path are equal; the lower issue id goes first.");

    /** A group whose task is at work. */
    public static final Reason AT_WORK = new Reason("AT_WORK", "Its task is at work.");

    /** A group whose lane works another group. */
    public static final Reason LANE_BUSY =
            new Reason(
                    "LANE_BUSY", "Waits for its agent's lane, which works another issue or task.");

    /** A group held back by a blocker or a wait. */
    public static final Reason BLOCKED_BY =
            new Reason("BLOCKED_BY", "Waits until its blocker or wait is done.");

    /** A group held back by the most groups at work at once. */
    public static final Reason WIP_LIMIT =
            new Reason("WIP_LIMIT", "Waits as the most groups at work at once are at work.");

    /** A group whose issues have no estimate. */
    public static final Reason UNESTIMATED =
            new Reason("UNESTIMATED", "Its issues have no estimate, so it counts zero minutes.");

    /** A group whose work waits at its gate. */
    public static final Reason WAITS_AT_GATE =
            new Reason("WAITS_AT_GATE", "Its work waits at its gate, for no known time.");

    /** A group no run of this planner works. */
    public static final Reason ELSEWHERE =
            new Reason("ELSEWHERE", "No run of this planner works it now.");

    /** The words of the attention reasons the runs give, by their codes. */
    private static final Map<String, String> ATTENTION =
            Map.ofEntries(
                    Map.entry("NEXT_STEP_UNAVAILABLE", "The issue's next step cannot be taken."),
                    Map.entry("SAVE_REFUSED", "The store refused the run's save."),
                    Map.entry("STOPPED", "The run was stopped."),
                    Map.entry("FAILED", "The task failed."),
                    Map.entry("NOTHING_PUSHED", "The task ended without handing in any work."),
                    Map.entry("BLOCKED", "The task said it cannot go on."),
                    Map.entry("PLACE_CHANGED", "What was read names another task or place."),
                    Map.entry(
                            "REJECTED_WITHOUT_POINTS",
                            "The push was rejected with nothing open to rework."),
                    Map.entry("PLACE_CLOSED", "The pull request was closed unmerged."),
                    Map.entry("MERGED_OTHER_HEAD", "The place merged another head than read."),
                    Map.entry("REVIEW_ROUNDS_USED", "The author's rounds at the place are used."),
                    Map.entry("PLACE_UNREADABLE", "What is open at the place cannot be read."),
                    Map.entry("START_REFUSED", "Porelo refused the start of the offer's task."),
                    Map.entry("STOP_HELD", "Porelo would not stop the task, as it holds work."),
                    Map.entry(
                            "STOPPED_ON_REPORT",
                            "The plan's deputy reported the task of the issue."),
                    Map.entry("NO_CERTIFIED_KEY", "The offer found no certified key."),
                    Map.entry(
                            "NOT_RELEASED",
                            "The keys left are not released for the offer's repository."),
                    Map.entry("RESULT_WAITS", "The stage's result waits for access to the forge."));

    private PlanReasons() {}

    /**
     * The reason a write is made for: the one its maker gave, else the fixed one; a deputy or an
     * assistant names its own, since only the person and the planner's own flow need none.
     *
     * @param maker who makes the write
     * @param given the reason the maker gave, or null for none
     * @param fixed the reason the write has when its maker needs to give none
     * @return the reason
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code ReasonMissing} when a deputy or an
     *     assistant gave none
     */
    public static Reason given(
            final Maker maker, final @Nullable Reason given, final Reason fixed) {
        if (given != null) {
            return given;
        }
        if (maker.needsReason()) {
            throw org.fuin.porelo.planner.core.WorkRefusal.reasonMissing(maker.kind().name());
        }
        return fixed;
    }

    /**
     * The reason an issue asks the person, under the code its run gives it.
     *
     * @param code the run's reason
     * @return the reason with its words
     */
    public static Reason attention(final String code) {
        final String text = ATTENTION.get(code);
        try {
            return new Reason(code, text == null ? "The issue asks the person." : text);
        } catch (final IllegalArgumentException notACode) {
            return new Reason("ASKS", "The issue asks the person.");
        }
    }
}
