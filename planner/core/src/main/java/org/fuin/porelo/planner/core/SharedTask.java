package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.jspecify.annotations.Nullable;

/**
 * The one task a plan's release gives an issue together with the issues that block it. One agent
 * works them one after another, each on the work before it, so such a blocker holds nothing back;
 * the task is told which issue comes after which.
 */
final class SharedTask {

    private SharedTask() {}

    /**
     * The issues that start now, each after its blockers: those nothing blocks, and those whose
     * every open blocker goes into the same task, directly or through each other. An issue that
     * also waits for anything else, one in a cycle of blockers and whatever waits for either is
     * left out. The order given stands wherever no blocker changes it.
     *
     * @param board the board
     * @param story the story the issues are worked for
     * @param issues the story's issues that may start but for what blocks them
     * @param again tells the task that built an issue last, where its rework goes
     * @return each issue that starts, with the open blockers worked before it in its task
     */
    static Map<String, List<String>> of(
            final Board board,
            final Story story,
            final List<Issue> issues,
            final WorkProposal.RunningWork again) {
        final Map<String, Issue> starts = new LinkedHashMap<>();
        final Map<String, List<String>> after = new LinkedHashMap<>();
        boolean found = true;
        while (found) {
            found = false;
            for (final Issue issue : issues) {
                final List<String> open = Blockers.openBlockers(board, issue);
                if (!starts.containsKey(issue.id())
                        && issue.waitsOn().stream().noneMatch(Wait::holds)
                        && open.stream()
                                .allMatch(by -> together(story, issue, starts.get(by), again))) {
                    starts.put(issue.id(), issue);
                    after.put(issue.id(), open);
                    found = true;
                    break;
                }
            }
        }
        return after;
    }

    /**
     * Whether a blocker that starts goes into the task of the issue it blocks: not where the two
     * were built in different tasks, or only one was built, as a rework goes to the task that built
     * it.
     */
    private static boolean together(
            final Story story,
            final Issue issue,
            final @Nullable Issue blocker,
            final WorkProposal.RunningWork again) {
        return blocker != null
                && blocker.repository().equals(issue.repository())
                && again.builtIn(issue.id()).equals(again.builtIn(blocker.id()))
                && !helped(story, issue)
                && !helped(story, blocker);
    }

    /** Whether an issue is a sub-issue of the story's, which a helper's own task works. */
    private static boolean helped(final Story story, final Issue issue) {
        return issue.parent() != null && story.issues().contains(issue.parent());
    }

    /**
     * An issue of an offer as its task meets it: without the blockers the run knew of as it was
     * ordered that come before it in the same task. A blocker named since holds it, as the task was
     * not told of it.
     *
     * @param run the offer's run
     * @param task the offer's issues, in their order
     * @param issue the issue, one of them
     * @return the issue without those links
     */
    static Issue within(final Run run, final List<String> task, final Issue issue) {
        final List<String> before = task.subList(0, task.indexOf(issue.id()));
        final List<String> known = run.waitedFor().getOrDefault(issue.id(), List.of());
        return without(issue, before.stream().filter(known::contains).toList());
    }

    /** The issue without some of its blockers. */
    static Issue without(final Issue issue, final List<String> blockers) {
        return issue.withBlockedBy(
                issue.blockedBy().stream().filter(id -> !blockers.contains(id)).toList());
    }

    /**
     * What a task is told of the order of its issues.
     *
     * @param issues the task's issues
     * @param after the blockers worked before an issue in its task, by the issue
     * @return the words, empty where no issue comes after another
     */
    static String told(final List<String> issues, final Map<String, List<String>> after) {
        final List<String> lines =
                issues.stream()
                        .filter(after::containsKey)
                        .map(
                                id ->
                                        "- "
                                                + id
                                                + " comes after "
                                                + WorkProposal.spoken(
                                                        after.getOrDefault(id, List.of()))
                                                + ".\n")
                        .toList();
        return lines.isEmpty()
                ? ""
                : "\n\nThe order of these issues:\n"
                        + String.join("", lines)
                        + "Begin an issue only once each issue it comes after is built, on that"
                        + " work; no sub-agent works it beside one of those.";
    }
}
