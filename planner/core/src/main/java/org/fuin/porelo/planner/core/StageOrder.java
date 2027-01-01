package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Workflow;

/**
 * What a task of a stage that hands back its result is given and told besides its order: each
 * issue's text as the store holds it, the file to write, and that it pushes nothing. Every path
 * that builds a task passes through here, so none forgets them.
 */
public final class StageOrder {

    /** The most files one task is given. */
    public static final int MOST_FILES = 16;

    /** The most UTF-8 bytes of one given issue's text. */
    public static final int MOST_TEXT = 65536;

    /** The most UTF-8 bytes of all files one task is given. */
    public static final int MOST_ALL = 1 << 20;

    /**
     * Whether the message filter screens the files a task is given, asked on every start so the
     * planner never leaves it to Start's default.
     */
    public static final boolean SCREEN_GIVEN = true;

    /** The name of the result format agreed with Porelo and the window. */
    public static final String FORMAT = "porelo-stage-result-1";

    private StageOrder() {}

    private static final String FILE = ".md";

    /**
     * Answers the plain name of the file an issue's text is given in: its id with {@code .md}, each
     * character that is not safe in a file's name written as {@code -}. Where that name is taken by
     * an earlier issue of the order, a number follows, so no text stands in another's place.
     *
     * @param issue the issue's id
     * @param taken the names the order's earlier issues have
     * @return the file's name
     */
    public static String given(final String issue, final Set<String> taken) {
        final String plain = plain(issue);
        String name = plain + FILE;
        for (int next = 2; taken.contains(name); next++) {
            name = plain + "-" + next + FILE;
        }
        return name;
    }

    /**
     * Whether a file's name is one {@link #given(String, Set)} can answer for an issue.
     *
     * @param name the file's name
     * @param issue the issue's id
     * @return whether it is
     */
    public static boolean names(final String name, final String issue) {
        final String plain = plain(issue);
        return name.startsWith(plain)
                && name.substring(plain.length()).matches("(-[1-9][0-9]{0,2})?\\.md");
    }

    private static String plain(final String issue) {
        // A dot at the end would meet the one of the file's ending.
        return issue.replaceAll("[^A-Za-z0-9._-]|\\.$", "-");
    }

    /**
     * Whether an order by a rule gives its tasks files to read.
     *
     * @param rule the rule of the working state, or null for none
     * @return true for a readiness check
     */
    static boolean givesFiles(final @org.jspecify.annotations.Nullable WorkRule rule) {
        return rule != null
                && rule.result() != null
                && rule.result().stage() == StageResult.Kind.READINESS;
    }

    /**
     * Answers the task as its stage starts it: naming the tracker's issues and the stage's phase as
     * parameters for a project a tracker keeps; else unchanged for work that pushes and for a
     * reader, and with the rule's result file, each owned issue's text as a given file and the
     * stage's instructions closing its prompt for a stage that hands back its result.
     *
     * @param board the board the order was read at
     * @param rule the rule of the working state the task works in
     * @param to the working state
     * @param task the task as its order built it
     * @return the task the window is handed
     * @throws WorkRefusal if an issue's text or all of them exceed what a task is given
     */
    public static WorkOrder.Task staged(
            final Board board, final WorkRule rule, final String to, final WorkOrder.Task task) {
        return staged(board, rule, to, task, task.issues());
    }

    /**
     * Answers the task as its stage starts it, given the texts of the issues it owns alone, all of
     * which it names to Start as the tracker's issues.
     *
     * @param board the board the order was read at
     * @param rule the rule of the working state the task works in
     * @param to the working state
     * @param task the task as its order built it
     * @param owned the task's issues it owns, whose texts it is given
     * @return the task the window is handed
     * @throws WorkRefusal if an issue's text or all of them exceed what a task is given, or the
     *     task owns more issues than Start takes of one parameter
     */
    public static WorkOrder.Task staged(
            final Board board,
            final WorkRule rule,
            final String to,
            final WorkOrder.Task task,
            final List<String> owned) {
        final WorkOrder.Task working = task.working(parameters(board, to, task, owned));
        final StageResult.Kind result = rule.result() == null ? null : rule.result().stage();
        if (result == null || !givesFiles(rule) || task.reading()) {
            return working;
        }
        final List<WorkOrder.Given> given = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        int all = 0;
        for (final String id : owned) {
            BoardHolds.unlessFree(board, id, "", to);
            final Issue issue = board.issue(id).orElseThrow();
            final String text = fields(issue) + issue.text();
            final int bytes = text.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MOST_TEXT) {
                throw WorkRefusal.notAllowed(
                        issue.state(),
                        to,
                        id
                                + "'s text exceeds "
                                + MOST_TEXT
                                + " UTF-8 bytes, more than a task is given.");
            }
            all += bytes;
            final String name = given(id, names);
            names.add(name);
            given.add(new WorkOrder.Given(name, text));
        }
        if (given.size() > MOST_FILES || all > MOST_ALL) {
            throw WorkRefusal.notAllowed(
                    "",
                    to,
                    "The issues' texts exceed "
                            + MOST_FILES
                            + " files or "
                            + MOST_ALL
                            + " UTF-8 bytes, more than one task is given.");
        }
        final String prompt = task.prompt() + instructions(result, given);
        if (prompt.getBytes(StandardCharsets.UTF_8).length > WorkEnds.MOST_ANSWER) {
            throw WorkRefusal.notAllowed("", to, "A task prompt exceeds 65536 UTF-8 bytes.");
        }
        return new WorkOrder.Task(
                task.repository(),
                task.issues(),
                task.role(),
                task.agent(),
                task.model(),
                task.effort(),
                task.mode(),
                prompt,
                task.readLanded(),
                task.basis(),
                task.used(),
                result.file(),
                given,
                working.parameters(),
                task.lead(),
                task.again(),
                task.place(),
                task.subAgents());
    }

    /**
     * The parameters a task names to Start: every issue it owns by the name a commit uses, and the
     * phase its working state stands in, the state itself where no phase names it; empty for a
     * project no tracker keeps, for a task without a role and for one that owns no issue.
     */
    private static Map<String, List<String>> parameters(
            final Board board,
            final String to,
            final WorkOrder.Task task,
            final List<String> owned) {
        if (!board.tracked() || task.withoutRole() || owned.isEmpty()) {
            return Map.of();
        }
        // Never cut: a task naming fewer issues than it owns would work some unnamed.
        if (owned.size() > StartParameters.MOST_ISSUES) {
            throw WorkRefusal.notAllowed(
                    "",
                    to,
                    "The task owns "
                            + owned.size()
                            + " issues, more than the "
                            + StartParameters.MOST_ISSUES
                            + " Start takes.");
        }
        final String phase =
                board.workflow().phases().stream()
                        .filter(candidate -> candidate.states().contains(to))
                        .map(Workflow.Phase::name)
                        .findFirst()
                        .orElse(to);
        if (!StartParameters.phase(phase)) {
            throw WorkRefusal.notAllowed(
                    "", to, "The stage's phase name is not one line of at most 64 characters.");
        }
        final Map<String, List<String>> named = new LinkedHashMap<>();
        final List<String> mentions = new ArrayList<>();
        for (final String id : owned) {
            // The one place a task's names are made, so none names an issue it does not work.
            final Issue issue = task.issues().contains(id) ? board.issue(id).orElse(null) : null;
            if (issue == null || issue.mention() == null) {
                throw WorkRefusal.notAllowed(
                        "", to, id + " is no issue of the board the task works.");
            }
            mentions.add(issue.mention());
        }
        named.put(StartParameters.ISSUE, mentions);
        named.put(StartParameters.PHASE, List.of(phase));
        try {
            return StartParameters.checked(named);
        } catch (final IllegalArgumentException e) {
            throw WorkRefusal.notAllowed(
                    "", to, "The task's issues are not ones Start takes: " + e.getMessage());
        }
    }

    /**
     * The board's fields a readiness check needs beside an issue's text, which a tracker keeps
     * apart from it: its size, what it is blocked by and what it waits on outside the project.
     *
     * @param issue the issue
     * @return the lines, ending in an empty line
     */
    static String fields(final Issue issue) {
        final String size = issue.size();
        final List<String> waits = new ArrayList<>();
        for (final org.fuin.porelo.planner.store.Wait wait : issue.waitsOn()) {
            final String reference = wait.reference();
            waits.add(
                    (reference == null ? "an issue outside the project" : reference)
                            + (Boolean.TRUE.equals(wait.done()) ? " (done)" : ""));
        }
        return "The board's fields of "
                + issue.id()
                + ", beside its text below:\n"
                + "- Size: "
                + (size == null ? "none" : size)
                + "\n- Blocked by: "
                + (issue.blockedBy().isEmpty() ? "none" : String.join(", ", issue.blockedBy()))
                + "\n- Waits on: "
                + (waits.isEmpty() ? "none" : String.join(", ", waits))
                + "\n\n";
    }

    /** Closes the prompt, after every quoted text, so no issue's text can reword it. */
    private static String instructions(
            final StageResult.Kind result, final List<WorkOrder.Given> given) {
        // A story's analysis and estimate run in the analysis module, so a stage task is a
        // readiness check.
        final String fields =
                "ready (true or false: whether the issue names a plan, a size and its blockers, or"
                        + " that it has none), and for an issue not ready lacks (a list of "
                        + String.join(", ", HandedResults.LACKS)
                        + ", each once) and why (one line why)";
        final String bounds =
                ". Each given file opens with the board's fields of its issue: its size, what blocks"
                        + " it and what it waits on, which count as named. A ready issue names no"
                        + " lacks and no why. why is one line of at most "
                        + HandedResults.MOST_WHY
                        + " characters. No other member is named, and no text holds a control or"
                        + " direction character";
        return "\n\nThis stage hands back its result; the planner saves it and moves the issues."
                + " Read each issue as the planner holds it now from its given file, read only,"
                + " in Porelo's given directory: "
                + String.join(", ", given.stream().map(WorkOrder.Given::name).toList())
                + ". Do not read the issues from the repository's copy, which may be older."
                + " Write the result to "
                + result.file()
                + " in Porelo's result directory, one JSON object: format \""
                + FORMAT
                + "\", kind \""
                + result.name()
                + "\", and issues, one object per issue the order names with its id, "
                + fields
                + bounds
                + ". In the result, name an issue of this repository by its id as the order"
                + " names it, and name no other repository's issue."
                + " Edit nothing under issues/, commit nothing and push nothing.";
    }
}
