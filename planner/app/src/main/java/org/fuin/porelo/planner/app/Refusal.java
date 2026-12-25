package org.fuin.porelo.planner.app;

import java.util.Map;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.springframework.http.HttpStatus;

/** A call the planner refuses, with the name the window shows and what it names. */
public final class Refusal extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String name;

    private final HttpStatus status;

    private final Map<String, Object> parameters;

    /**
     * Makes a refusal.
     *
     * @param name its name, such as {@code NoSuchProject}
     * @param status its HTTP status
     * @param detail its words, free of any credential or absolute local path
     * @param parameters what it names: a project, story, issue or repository
     */
    public Refusal(
            final String name,
            final HttpStatus status,
            final String detail,
            final Map<String, ?> parameters) {
        super(detail);
        this.name = name;
        this.status = status;
        this.parameters = Map.copyOf(parameters);
    }

    /**
     * Answers the refusal's name.
     *
     * @return its name
     */
    public String name() {
        return name;
    }

    /**
     * Answers its HTTP status.
     *
     * @return the status
     */
    public HttpStatus status() {
        return status;
    }

    /**
     * Answers what it names.
     *
     * @return the parameters
     */
    public Map<String, Object> parameters() {
        return parameters;
    }

    /** Maps core work refusals to their documented HTTP status and typed parameters. */
    public static Refusal work(final WorkRefusal refusal) {
        final HttpStatus status =
                switch (refusal.name()) {
                    case "NoSuchStory",
                            "NoSuchIssue",
                            "NoSuchSave",
                            "NeverTaken",
                            "SaveNotTold",
                            "TaskNotAnswered",
                            "NoPlan",
                            "NotThisPlan",
                            "NoSuchNeed",
                            "NoSuchTask",
                            "NoVariant" ->
                            HttpStatus.NOT_FOUND;
                    case "WorkRunning",
                            "IssueInStory",
                            "ReadingNotStopped",
                            "ReadingRoundChanged",
                            "ReworkNeedsFindings",
                            "TaskEventConflict",
                            "RunChanged",
                            "PlanNotRunning",
                            "ItemMoved",
                            "DeputyLimit",
                            "PreviewChanged",
                            "PageChanged",
                            "SaveFromElsewhere",
                            "SaveOfRun",
                            "SaveSettledByMaker",
                            "SaveNotHeld",
                            "PlanChanged",
                            "NotInPlan",
                            "BoundReached",
                            "PlanRunning",
                            "ReportNotConfirmed",
                            "VariantLimit",
                            "DraftNotReady",
                            "DraftAnalysisNotAccepted",
                            "DraftEmpty",
                            "HomeserverBeingRemoved",
                            "FunctionsNotOffered",
                            "ToolNotReleased" ->
                            HttpStatus.CONFLICT;
                    case "RevisionGone", "NoLongerKept" -> HttpStatus.GONE;
                    case "WorkRecordUnavailable",
                            "SavesUnavailable",
                            "InstallationUnreadable",
                            "TasksUnreadable" ->
                            HttpStatus.SERVICE_UNAVAILABLE;
                    case "PlansNeedHomeserver", "NeedsRight", "NotTheDeputys", "PersonOnly" ->
                            HttpStatus.FORBIDDEN;
                    case "IdeaRefused", "ResultRefused", "PageTooLarge", "MoveNotAllowed" ->
                            HttpStatus.UNPROCESSABLE_CONTENT;
                    case "NotOffered" -> HttpStatus.NOT_IMPLEMENTED;
                    default -> HttpStatus.BAD_REQUEST;
                };
        return new Refusal(
                refusal.name(), status, String.valueOf(refusal.getMessage()), refusal.parameters());
    }

    /** Maps a refused question to its documented HTTP status and typed parameters. */
    public static Refusal query(final QueryRefusal refusal) {
        final HttpStatus status =
                refusal.name().equals("ViewUnavailable")
                        ? HttpStatus.SERVICE_UNAVAILABLE
                        : HttpStatus.BAD_REQUEST;
        return new Refusal(
                refusal.name(), status, String.valueOf(refusal.getMessage()), refusal.parameters());
    }

    /**
     * A name, id or branch the planner does not take.
     *
     * @param text why
     * @param parameters what it names: the project, unless its own name is the one refused
     * @return the refusal
     */
    public static Refusal invalidName(final String text, final Map<String, String> parameters) {
        return new Refusal("InvalidName", HttpStatus.BAD_REQUEST, text, parameters);
    }
}
