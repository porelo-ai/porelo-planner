package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;

/** A Spring-free refusal whose parameters contain only checked subjects and fixed reasons. */
public final class WorkRefusal extends RuntimeException {

    private static final String PLANS_NEED_HOMESERVER =
            "Plans need the Matrix homeserver on this computer.";

    private static final String TOOL_NOT_RELEASED = "ToolNotReleased";

    private static final long serialVersionUID = 1L;
    private final String name;
    private final Map<String, Object> parameters;

    WorkRefusal(final String name, final String detail, final Map<String, Object> parameters) {
        super(detail);
        this.name = name;
        this.parameters = Map.copyOf(parameters);
    }

    /** Answers the refusal name used by the window. */
    public String name() {
        return name;
    }

    /** Answers the typed subjects of the refusal. */
    public Map<String, Object> parameters() {
        return parameters;
    }

    /** Refuses an invalid limit, continuation or changed page selection without echoing input. */
    public static WorkRefusal invalidPage() {
        return new WorkRefusal(
                "InvalidName",
                "The page limit or continuation is invalid for this selection.",
                Map.of());
    }

    /**
     * Refuses a continuation that belongs to another selection, naming the continuation: the part
     * {@code next}.
     */
    public static WorkRefusal otherSelection() {
        return new WorkRefusal(
                "InvalidName",
                "The continuation belongs to another selection; read the selection again from its"
                        + " start.",
                Map.of("part", "next"));
    }

    /** Refuses mandatory metadata that cannot fit even without any listed items. */
    public static WorkRefusal pageTooLarge() {
        return new WorkRefusal(
                "PageTooLarge",
                "The page metadata exceeds the answer bound; read the board outline instead.",
                Map.of());
    }

    /** Refuses a continuation from another store revision. */
    public static WorkRefusal pageChanged() {
        return new WorkRefusal(
                "PageChanged",
                "The board changed since the first page; read again from its start.",
                Map.of());
    }

    /** Refuses a story absent from the board. */
    public static WorkRefusal noSuchStory(final String story) {
        return new WorkRefusal(
                "NoSuchStory", "The board has no such story.", Map.of("story", story));
    }

    /** Refuses duplicate work only from explicit active task records. */
    public static WorkRefusal workRunning(final String story, final List<String> tasks) {
        return new WorkRefusal(
                "WorkRunning",
                "The story already has active work.",
                Map.of("story", story, "tasks", List.copyOf(tasks)));
    }

    /**
     * Refuses a write of the board beside a run's started task, naming only the story whose work it
     * is.
     *
     * @param story the run's story
     * @return the refusal
     */
    public static WorkRefusal workRunning(final String story) {
        return new WorkRefusal(
                "WorkRunning", "The story already has active work.", Map.of("story", story));
    }

    /**
     * Refuses a batch of moves whose preview, computed again before the save, answers another
     * digest than the one the person confirmed; it names nothing the window could send back.
     *
     * @return the refusal
     */
    public static WorkRefusal previewChanged() {
        return new WorkRefusal(
                "PreviewChanged",
                "What the moves would do changed since their preview; preview them again.",
                Map.of());
    }

    /**
     * Refuses a correction whose preview, computed again before the save, answers another digest
     * than the one the person confirmed.
     *
     * @return the refusal
     */
    public static WorkRefusal correctionChanged() {
        return new WorkRefusal(
                "PreviewChanged",
                "What the correction would do changed since its preview; preview it again.",
                Map.of());
    }

    /**
     * Refuses a Start or a Stop naming a run, or a reason of it, that is not the one standing.
     *
     * @param story the checked story
     * @param reason fixed words saying what changed
     * @return the refusal
     */
    public static WorkRefusal runChanged(final String story, final String reason) {
        return new WorkRefusal("RunChanged", reason, Map.of("story", story, "reason", reason));
    }

    /** Refuses a discussion of an idea the project's rules offer no agent for. */
    public static WorkRefusal noDiscussion(final String reason) {
        return new WorkRefusal("NoDiscussion", reason, Map.of("reason", reason));
    }

    /**
     * Refuses a write of the board that its rules or its store do not allow.
     *
     * @param item the item refused, or empty
     * @param from the state the item stands in, or empty
     * @param to the state it was to move to, or empty
     * @param reason why
     * @return the refusal
     */
    public static WorkRefusal moveNotAllowed(
            final String item, final String from, final String to, final String reason) {
        return new WorkRefusal(
                "MoveNotAllowed",
                reason,
                Map.of("item", item, "from", from, "to", to, "reason", reason));
    }

    /**
     * Refuses a write the project's store does not offer.
     *
     * @param project the project's name
     * @param detail what is not offered
     * @return the refusal
     */
    public static WorkRefusal notOffered(final String project, final String detail) {
        return new WorkRefusal("NotOffered", detail, Map.of("project", project));
    }

    /**
     * Refuses a resend of a held save kept from another repository or branch than the project's.
     *
     * @param save the held save's id
     * @param repository the repository the save was kept from
     * @param branch the branch the save was kept from, or empty for the repository's default
     * @return the refusal
     */
    public static WorkRefusal saveFromElsewhere(
            final String save, final String repository, final String branch) {
        final Map<String, Object> parameters = new java.util.LinkedHashMap<>();
        parameters.put("save", save);
        parameters.put("repository", repository);
        if (!branch.isEmpty()) {
            parameters.put("branch", branch);
        }
        return new WorkRefusal(
                "SaveFromElsewhere",
                "The save was kept from another repository or branch.",
                parameters);
    }

    /**
     * Refuses to send a held save again that whoever made it settles.
     *
     * @param save the held save's id
     * @return the refusal
     */
    public static WorkRefusal saveSettledByMaker(final String save) {
        return new WorkRefusal(
                "SaveSettledByMaker",
                "Whoever made the save settles it; it is not sent again from here.",
                Map.of("save", save));
    }

    /**
     * Refuses to save a task's end again that the run does not keep: a halted run's, which its Stop
     * or Start decides, or a save that is none of its.
     *
     * @param save the held save's id
     * @return the refusal
     */
    public static WorkRefusal saveOfRun(final String save) {
        return new WorkRefusal(
                "SaveOfRun",
                "The run keeps no such save to save again; a halted run's Stop or Start decides it.",
                Map.of("save", save));
    }

    /**
     * Refuses to tell a save that surely never came, so it may be sent.
     *
     * @param save the id or key asked for
     * @return the refusal
     */
    public static WorkRefusal neverTaken(final String save) {
        return new WorkRefusal(
                "NeverTaken", "No save came under this id or key.", Map.of("save", save));
    }

    /**
     * Refuses to tell a save that was taken and is kept no more.
     *
     * @param save the id or key asked for
     * @return the refusal
     */
    public static WorkRefusal noLongerKept(final String save) {
        return new WorkRefusal("NoLongerKept", "The save is no longer kept.", Map.of("save", save));
    }

    /**
     * Refuses to tell a save of which the planner knows neither that it came nor that it did not.
     *
     * @param save the id or key asked for
     * @return the refusal
     */
    public static WorkRefusal saveNotTold(final String save) {
        return new WorkRefusal(
                "SaveNotTold",
                "The planner holds no such save and cannot tell whether it came.",
                Map.of("save", save));
    }

    /**
     * Refuses a held save the project's outbox does not hold.
     *
     * @param project the project's name
     * @param save the save's id
     * @return the refusal
     */
    public static WorkRefusal noSuchSave(final String project, final String save) {
        return new WorkRefusal(
                "NoSuchSave",
                "The project holds no such save.",
                Map.of("project", project, "save", save));
    }

    /**
     * Refuses a save that is not held: it runs or was sent again.
     *
     * @param save the save's id
     * @return the refusal
     */
    public static WorkRefusal saveNotHeld(final String save) {
        return new WorkRefusal(
                "SaveNotHeld",
                "The save is not held; it runs or was sent again.",
                Map.of("save", save));
    }

    /** Refuses a choice against checked workflow states. */
    public static WorkRefusal notAllowed(final String from, final String to, final String reason) {
        return new WorkRefusal(
                "WorkNotAllowed", reason, Map.of("from", from, "to", to, "reason", reason));
    }

    /** Refuses an offer not issued by this project's current run. */
    public static WorkRefusal taskNotAnswered(final String task, final String offer) {
        return new WorkRefusal(
                "TaskNotAnswered",
                "No current offer answers this task.",
                Map.of("task", task, "offer", offer));
    }

    /** Refuses a report contradicting its established task binding. */
    public static WorkRefusal eventConflict(
            final String task, final String event, final String reason) {
        return new WorkRefusal(
                "TaskEventConflict",
                reason,
                Map.of("task", task, "event", event, "reason", reason));
    }

    /** Refuses a reading choice whose stop has already been cleared. */
    public static WorkRefusal readingNotStopped(final String issue) {
        return new WorkRefusal(
                "ReadingNotStopped", "The reading is not stopped.", Map.of("issue", issue));
    }

    /** Refuses a rework of a reading whose findings could not be read, so none can guide it. */
    public static WorkRefusal reworkNeedsFindings(final String issue) {
        return new WorkRefusal(
                "ReworkNeedsFindings",
                "The reading's findings could not be read, so a rework has nothing to work from.",
                Map.of("issue", issue));
    }

    /**
     * Refuses a rework from outside its reading, such as of work sent back from Review, that
     * carries no findings of the person's, so nothing says what to fix.
     */
    public static WorkRefusal reworkFromReviewNeedsFindings(final String issue) {
        return new WorkRefusal(
                "ReworkNeedsFindings",
                "A rework from outside a reading needs the person's findings to work from.",
                Map.of("issue", issue));
    }

    /** Refuses a choice based on another completed round. */
    public static WorkRefusal readingRoundChanged(final String issue, final int rounds) {
        return new WorkRefusal(
                "ReadingRoundChanged",
                "The completed reading changed.",
                Map.of("issue", issue, "rounds", rounds));
    }

    /**
     * Refuses a call whose save the tracker's own files cannot take or tell, saying why without an
     * absolute path.
     *
     * @param project the project
     * @param reason why
     * @param nothingSaved true only where nothing of the call was written to the tracker nor will
     *     be; false where it may stand or still be written
     * @return the refusal
     */
    public static WorkRefusal savesUnavailable(
            final String project, final String reason, final boolean nothingSaved) {
        return new WorkRefusal(
                "SavesUnavailable",
                reason,
                Map.of("project", project, "reason", reason, "nothingSaved", nothingSaved));
    }

    /**
     * Refuses an unavailable record, saying why without an absolute path or the record's content.
     */
    public static WorkRefusal recordUnavailable(final String project, final String reason) {
        return new WorkRefusal(
                "WorkRecordUnavailable", reason, Map.of("project", project, "reason", reason));
    }

    /**
     * Refuses an idea, listing its faults in fixed words and, for an offer saved before, the
     * repositories already pushed.
     *
     * @param detail the refusal's words
     * @param faults the faults, each by its field
     * @param pushed the repositories already pushed, or null when no save of the offer began
     * @return the refusal
     */
    public static WorkRefusal ideaRefused(
            final String detail,
            final List<String> faults,
            final @org.jspecify.annotations.Nullable List<String> pushed) {
        return new WorkRefusal(
                NewIdeas.REFUSED,
                detail,
                pushed == null
                        ? Map.of("faults", List.copyOf(faults))
                        : Map.of(
                                "faults", List.copyOf(faults), "pushed", String.join(",", pushed)));
    }

    /**
     * Refuses a stage's result, listing its faults in fixed words, each by its field.
     *
     * @param detail the refusal's words
     * @param faults the faults, each starting with the field it names
     * @return the refusal
     */
    public static WorkRefusal resultRefused(final String detail, final List<String> faults) {
        return new WorkRefusal(
                HandedResults.REFUSED_NAME, detail, Map.of("faults", List.copyOf(faults)));
    }

    /** Refuses unreadable input without echoing its contents. */
    public static WorkRefusal invalidSettings() {
        return invalidSettings("The work request is invalid.");
    }

    /**
     * Refuses a malformed request, saying in fixed words which part is malformed.
     *
     * @param detail the fixed words, never the refused value
     * @return the refusal
     */
    public static WorkRefusal invalidSettings(final String detail) {
        return new WorkRefusal("InvalidSettings", detail, Map.of("detail", detail));
    }

    /**
     * Refuses a read or a change of a plan the project does not have: none ever, or none running.
     *
     * @param project the project's name
     * @param detail the fixed words
     * @return the refusal
     */
    public static WorkRefusal noPlan(final String project, final String detail) {
        return new WorkRefusal("NoPlan", detail, Map.of("project", project));
    }

    /**
     * Refuses a task's call on a plan it was not started for.
     *
     * @param plan the plan the call names
     * @return the refusal
     */
    public static WorkRefusal notThisPlan(final String plan) {
        return new WorkRefusal(
                "NotThisPlan",
                "The calling task works for no part of this plan.",
                Map.of("plan", plan));
    }

    /**
     * Refuses a task's call on a plan while Porelo's list of tasks cannot be read, so what the task
     * was started for is not known.
     *
     * @return the refusal
     */
    public static WorkRefusal tasksUnreadable() {
        return new WorkRefusal(
                "TasksUnreadable",
                "Porelo's list of tasks cannot be read, so the calling task cannot be judged; try"
                        + " again.",
                Map.of());
    }

    /**
     * Refuses a task's call its role lacks the right for.
     *
     * @param right the word of the right the operation needs
     * @return the refusal
     */
    public static WorkRefusal needsRight(final String right) {
        return new WorkRefusal(
                "NeedsRight",
                "The role of the calling task does not hold the right this operation needs.",
                Map.of("right", right));
    }

    /**
     * Refuses an answer that does not fit what the issue asks.
     *
     * @param issue the issue
     * @param reason what it asks for
     * @param answer the answer
     * @return the refusal
     */
    public static WorkRefusal notTheDeputys(
            final String issue, final String reason, final String answer) {
        return new WorkRefusal(
                "NotTheDeputys",
                "This answer does not fit what the issue asks.",
                Map.of("issue", issue, "reason", reason, "answer", answer));
    }

    /**
     * Refuses a deputy's answer to an issue only the person answers.
     *
     * @param issue the issue
     * @param reason what it asks for
     * @return the refusal
     */
    public static WorkRefusal personOnly(final String issue, final String reason) {
        return new WorkRefusal(
                "PersonOnly",
                "Only the person answers what this issue asks.",
                Map.of("issue", issue, "reason", reason));
    }

    /**
     * Refuses an answer to an issue that is none of the plan's or asks nothing.
     *
     * @param issue the issue
     * @return the refusal
     */
    public static WorkRefusal noSuchNeed(final String issue) {
        return new WorkRefusal(
                "NoSuchNeed",
                "The issue is none of this plan's or asks nothing.",
                Map.of("issue", issue));
    }

    /**
     * Refuses a call that acts in a plan that starts nothing now.
     *
     * @param plan the plan
     * @param state {@code HELD} or {@code ENDED}
     * @return the refusal
     */
    public static WorkRefusal planNotRunning(final String plan, final String state) {
        return new WorkRefusal(
                "PlanNotRunning",
                "The plan is " + state.toLowerCase(java.util.Locale.ROOT) + ".",
                Map.of("plan", plan, "state", state));
    }

    /**
     * Refuses an answer given on versions that no longer stand.
     *
     * @param issue the issue
     * @param state where it stands now
     * @param maker who made the last change of it the plan knows
     * @param revision the plan's revision
     * @return the refusal
     */
    public static WorkRefusal itemMoved(
            final String issue, final String state, final String maker, final long revision) {
        return new WorkRefusal(
                "ItemMoved",
                "The issue no longer stands as it was seen; read it again.",
                Map.of("issue", issue, "state", state, "maker", maker, "revision", revision));
    }

    /**
     * Refuses an answer the deputy gave for the issue as often as the work rules allow.
     *
     * @param issue the issue
     * @param answer the answer
     * @param most how often it may be given
     * @return the refusal
     */
    public static WorkRefusal deputyLimit(final String issue, final String answer, final int most) {
        return new WorkRefusal(
                "DeputyLimit",
                "The deputy gave this answer for the issue as often as it may.",
                Map.of("issue", issue, "answer", answer, "most", most));
    }

    /**
     * Refuses a plan operation on a computer without the Matrix homeserver.
     *
     * @param project the project's name
     * @return the refusal
     */
    public static WorkRefusal plansNeedHomeserver(final String project) {
        return new WorkRefusal(
                "PlansNeedHomeserver", PLANS_NEED_HOMESERVER, Map.of("project", project));
    }

    /**
     * Refuses a plan read over every project on a computer without the Matrix homeserver, naming no
     * project.
     *
     * @return the refusal
     */
    public static WorkRefusal plansNeedHomeserver() {
        return new WorkRefusal("PlansNeedHomeserver", PLANS_NEED_HOMESERVER, Map.of());
    }

    /**
     * Refuses the release of a drafted plan while the Matrix homeserver is being taken out, since
     * the plan's agents could not write to each other.
     *
     * @param project the project's name
     * @return the refusal
     */
    public static WorkRefusal homeserverBeingRemoved(final String project) {
        return new WorkRefusal(
                "HomeserverBeingRemoved",
                "The Matrix homeserver is being removed from this computer, so no plan is released."
                        + " The draft stays as it is.",
                Map.of("project", project));
    }

    /**
     * Refuses a plan write when its installation fact cannot be read.
     *
     * @param reason the provider's reason, free of secrets
     * @return the refusal
     */
    public static WorkRefusal installationUnreadable(final String reason) {
        return new WorkRefusal(
                "InstallationUnreadable",
                "The installation cannot be read: " + reason,
                Map.of("reason", reason));
    }

    /**
     * Refuses work this machine's Porelo cannot carry, before anything of it is written.
     *
     * @param project the project's name
     * @param missing each function the work needs and Porelo does not offer, by the contract's name
     * @param words the sentence that names them to the person
     * @return the refusal
     */
    public static WorkRefusal functionsNotOffered(
            final String project, final List<String> missing, final String words) {
        return new WorkRefusal(
                "FunctionsNotOffered",
                words,
                Map.of("project", project, "functions", List.copyOf(missing)));
    }

    /**
     * Refuses work of a role that names a tool the project does not release, before anything of it
     * is written or started.
     *
     * @param role the role's name
     * @param server the service or outside MCP server the role names
     * @param entry the first entry not released, as Porelo names it, or null where the project does
     *     not list the server
     * @return the refusal
     */
    public static WorkRefusal toolNotReleased(
            final String role,
            final String server,
            final @org.jspecify.annotations.Nullable String entry) {
        return entry == null
                ? new WorkRefusal(
                        TOOL_NOT_RELEASED,
                        "The role "
                                + role
                                + " names tools of "
                                + server
                                + ", which the project does not list.",
                        Map.of("role", role, "server", server))
                : new WorkRefusal(
                        TOOL_NOT_RELEASED,
                        "The role "
                                + role
                                + " names of "
                                + server
                                + " what the project does not release: "
                                + entry
                                + ".",
                        Map.of("role", role, "server", server, "entry", entry));
    }

    /**
     * Refuses work of a role whose tools Porelo did not judge, naming no server.
     *
     * @param role the role's name
     * @param reason why they were not judged
     * @return the refusal
     */
    public static WorkRefusal toolsNotJudged(final String role, final String reason) {
        return new WorkRefusal(
                TOOL_NOT_RELEASED,
                "Whether the project releases the tools of the role "
                        + role
                        + " was not judged: "
                        + reason,
                Map.of("role", role));
    }

    /**
     * Refuses a change of a plan whose revision is not the one the person saw.
     *
     * @param project the project's name
     * @return the refusal
     */
    public static WorkRefusal planChanged(final String project) {
        return new WorkRefusal(
                "PlanChanged",
                "The plan changed since the revision seen.",
                Map.of("project", project));
    }

    /**
     * Refuses the order of an issue of no story a released plan holds whose id cannot stand as a
     * story's, as a local directory's issue id cannot: such an issue is worked as a story of its
     * own, under its id, so the plan holds the issue and no run works it.
     *
     * @param issue the issue
     * @return the refusal
     */
    public static WorkRefusal issueOfNoStory(final String issue) {
        return new WorkRefusal(
                "IssueOfNoStory",
                "An issue of no story is worked under its own id, which this issue's id cannot"
                        + " stand as; the plan holds it, and no run works it.",
                Map.of("issue", issue));
    }

    /**
     * Refuses the release of a draft that holds no issue.
     *
     * @param project the project's name
     * @return the refusal
     */
    public static WorkRefusal draftEmpty(final String project) {
        return new WorkRefusal(
                "DraftEmpty",
                "The draft holds no issue; put issues in before the release.",
                Map.of("project", project));
    }

    /**
     * Refuses an order of a story into a plan while another running plan holds that story.
     *
     * @param story the story
     * @param plan the running plan that holds it
     * @return the refusal
     */
    public static WorkRefusal planRunning(final String story, final String plan) {
        return new WorkRefusal(
                "PlanRunning",
                story + " is held by the running plan " + plan + ".",
                Map.of("story", story, "plan", plan));
    }

    /**
     * Refuses a read of plan events from a revision no longer kept.
     *
     * @param project the project's name
     * @param oldest the oldest revision kept
     * @return the refusal
     */
    public static WorkRefusal revisionGone(final String project, final long oldest) {
        return new WorkRefusal(
                "RevisionGone",
                "The revision is no longer kept.",
                Map.of("project", project, "oldest", oldest));
    }

    /**
     * Refuses to remove or take over a variant the plan does not keep.
     *
     * @param project the project's name
     * @return the refusal
     */
    public static WorkRefusal noVariant(final String project) {
        return new WorkRefusal(
                "NoVariant", "The plan keeps no variant of this name.", Map.of("project", project));
    }

    /**
     * Refuses a variant of a further name beside the most a plan keeps.
     *
     * @param project the project's name
     * @param most how many variants a plan keeps at most
     * @return the refusal
     */
    public static WorkRefusal variantLimit(final String project, final int most) {
        return new WorkRefusal(
                "VariantLimit",
                "The plan keeps " + most + " variants, the most; remove one first.",
                Map.of("project", project, "most", most));
    }

    /**
     * Refuses a variant longer than the plan's file takes for one.
     *
     * @param project the project's name
     * @param most the most bytes a variant takes
     * @return the refusal
     */
    public static WorkRefusal variantTooLarge(final String project, final int most) {
        return new WorkRefusal(
                "VariantTooLarge",
                "The variant takes more than the " + most + " bytes one may take.",
                Map.of("project", project, "most", most));
    }

    /**
     * Refuses a write of a deputy or an assistant that names no reason code.
     *
     * @param maker the maker's kind
     * @return the refusal
     */
    public static WorkRefusal reasonMissing(final String maker) {
        return new WorkRefusal(
                "ReasonMissing",
                "A deputy's or an assistant's write names its reason code.",
                Map.of("maker", maker));
    }

    /**
     * Refuses a plan's input that names a story the plan does not hold or holds twice, or a bound
     * beyond the work rules.
     *
     * @param project the project's name
     * @param detail the fixed words
     * @param story the story named, or null when none is
     * @return the refusal
     */
    public static WorkRefusal invalidInput(
            final String project,
            final String detail,
            final @org.jspecify.annotations.Nullable String story) {
        return new WorkRefusal(
                "InvalidInput",
                detail,
                story == null
                        ? Map.of("project", project, "detail", detail)
                        : Map.of("project", project, "detail", detail, "story", story));
    }

    /**
     * Refuses a change of a plan's input that names an issue or a lane that cannot take it.
     *
     * @param project the project's name
     * @param detail the fixed words
     * @param member what is named: {@code issue} or {@code lane}
     * @param named the issue or the lane
     * @return the refusal
     */
    static WorkRefusal invalidInput(
            final String project, final String detail, final String member, final String named) {
        return new WorkRefusal(
                "InvalidInput",
                detail,
                Map.of("project", project, "detail", detail, member, named));
    }

    /**
     * Refuses a change of a plan over an issue the plan does not hold.
     *
     * @param plan the plan
     * @param issue the issue
     * @return the refusal
     */
    public static WorkRefusal notInPlan(final String plan, final String issue) {
        return new WorkRefusal(
                "NotInPlan",
                "The plan does not hold the issue; name one of its scope.",
                Map.of("plan", plan, "issue", issue));
    }

    /**
     * Refuses a story that is none of the plan's, or an issue of no story, which is not split.
     *
     * @param plan the plan's id
     * @param story the story as named
     * @return the refusal
     */
    public static WorkRefusal storyNotInPlan(final String plan, final String story) {
        return new WorkRefusal(
                "NotInPlan",
                "The plan works no such story; name a story of its scope.",
                Map.of("plan", plan, "story", story));
    }

    /**
     * Refuses issues for a story the person set no bound for.
     *
     * @param story the story's id
     * @return the refusal
     */
    public static WorkRefusal boundReached(final String story) {
        return new WorkRefusal(
                "BoundReached",
                "The person set no bound for the story, so nothing may be added to it; ask them"
                        + " for one.",
                Map.of("story", story));
    }

    /**
     * Refuses issues past the bound the person set for the story.
     *
     * @param story the story's id
     * @param issues the issues allowed
     * @param minutes the minutes allowed
     * @param usedIssues the issues used of them
     * @param usedMinutes the minutes used of them
     * @return the refusal
     */
    public static WorkRefusal boundReached(
            final String story,
            final long issues,
            final long minutes,
            final long usedIssues,
            final long usedMinutes) {
        return new WorkRefusal(
                "BoundReached",
                "The person allows the story "
                        + issues
                        + " more issues and "
                        + minutes
                        + " minutes, of which "
                        + usedIssues
                        + " and "
                        + usedMinutes
                        + " are used; ask for less, or ask them for more.",
                Map.of(
                        "story",
                        story,
                        "bound",
                        Map.of("issues", issues, "minutes", minutes),
                        "used",
                        Map.of("issues", usedIssues, "minutes", usedMinutes)));
    }

    /**
     * Refuses new issues in a story the plan holds but works no more, or not as building work.
     *
     * @param plan the plan
     * @param story the story
     * @return the refusal
     */
    static WorkRefusal storyNotWorked(final String plan, final String story) {
        return new WorkRefusal(
                "NotInPlan",
                "The plan builds nothing of the story any more, so no issue can join it there; name"
                        + " a story whose work goes on in the plan.",
                Map.of("plan", plan, "story", story));
    }

    /**
     * Refuses more sub-agents of a lane than the person set for it.
     *
     * @param lane the lane
     * @param most the most the person allows
     * @return the refusal
     */
    public static WorkRefusal boundReached(final String lane, final int most) {
        return new WorkRefusal(
                "BoundReached",
                "The person allows the lane at most " + most + " sub-agents.",
                Map.of("lane", lane, "most", most));
    }

    /**
     * Refuses a WIP limit above the one the person set.
     *
     * @param most the most the person allows
     * @return the refusal
     */
    public static WorkRefusal boundReached(final int most) {
        return new WorkRefusal(
                "BoundReached",
                "The person allows at most " + most + " tasks at work at once.",
                Map.of("most", most));
    }

    /**
     * Refuses a report of a task that is none of the plan's at work.
     *
     * @param task the task's name
     * @return the refusal
     */
    public static WorkRefusal noSuchTask(final String task) {
        return new WorkRefusal(
                "NoSuchTask", "No task of this plan at work has this name.", Map.of("task", task));
    }

    /**
     * Refuses a report of a task that no longer stands as the deputy saw it.
     *
     * @param task the task's name
     * @param state where it stands now
     * @param maker who made the last change of it the plan knows
     * @param revision the plan's revision
     * @return the refusal
     */
    public static WorkRefusal taskMoved(
            final String task, final String state, final String maker, final long revision) {
        return new WorkRefusal(
                "ItemMoved",
                "The task no longer stands as it was seen; read the watch again.",
                Map.of("task", task, "state", state, "maker", maker, "revision", revision));
    }

    /**
     * Refuses a report of a finding the plan's own watch does not see.
     *
     * @param task the task's name
     * @param finding what was reported
     * @return the refusal
     */
    public static WorkRefusal reportNotConfirmed(final String task, final String finding) {
        return new WorkRefusal(
                "ReportNotConfirmed",
                "The plan's watch does not see this finding, so the task works on.",
                Map.of("task", task, "finding", finding));
    }
}
