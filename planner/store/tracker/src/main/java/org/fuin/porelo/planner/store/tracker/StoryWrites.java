package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;

/**
 * Tells of which stories a save gave their Status the tracker's answer shows that save alone. The
 * write of a Status expects nothing of the story, so its answer may carry a person's change too,
 * which a later write judged on that version would take for the save's own and write over.
 */
final class StoryWrites {

    private StoryWrites() {}

    /**
     * Answers the stories whose version after the save is the save's own, each with its version
     * before and after it.
     *
     * @param written the stories the save gave their Status
     * @param seen the issues as held before the save
     * @param plan what the save wrote
     * @param answered the issues as they stand after it
     * @return the writes
     */
    static List<StoryFollows.Write> alone(
            final Set<IssueRef> written,
            final Seen seen,
            final Batches.Plan plan,
            final List<Issue> answered) {
        final List<StoryFollows.Write> alone = new ArrayList<>();
        for (final Issue now : answered) {
            final String id = written.contains(now.ref()) ? seen.idOf(now.ref()) : null;
            if (id != null && same(seen.issue(id), now, parts(plan, now.ref(), seen))) {
                alone.add(
                        new StoryFollows.Write(
                                id,
                                TrackerBoardReader.shown(seen.issue(id).version()),
                                TrackerBoardReader.shown(now.version())));
            }
        }
        return alone;
    }

    /** The parts of an issue the save wrote. */
    private static Set<Part> parts(final Batches.Plan plan, final IssueRef ref, final Seen seen) {
        final Set<Part> parts = new LinkedHashSet<>();
        for (final Batches.Planned each : plan.batches()) {
            final List<Command> commands = each.batch().commands();
            parts.addAll(Guards.written(commands, seen).getOrDefault(ref, Set.of()));
        }
        return parts;
    }

    /** Whether an issue holds what it held before but for the parts written. */
    private static boolean same(final Issue before, final Issue now, final Set<Part> written) {
        return (written.contains(Part.Own.TITLE) || before.title().equals(now.title()))
                && (written.contains(Part.Own.BODY) || before.body().equals(now.body()))
                && Objects.equals(before.type(), now.type())
                && (written.contains(Part.Own.OPEN) || before.open() == now.open())
                && before.assignees().equals(now.assignees())
                && (written.contains(Part.Own.LABELS) || before.labels().equals(now.labels()))
                && (written.contains(Part.Own.PARENT)
                        || Objects.equals(before.parent(), now.parent()))
                && (written.contains(Part.Own.CHILDREN) || before.children().equals(now.children()))
                && (written.contains(Part.Own.BLOCKED_BY)
                        || before.blockedBy().equals(now.blockedBy()))
                && before.onBoard() == now.onBoard()
                && fields(before, written).equals(fields(now, written));
    }

    private static Map<FieldName, FieldValue> fields(final Issue issue, final Set<Part> written) {
        final Map<FieldName, FieldValue> fields = new HashMap<>(issue.fields());
        fields.keySet().removeIf(name -> written.contains(new Part.BoardField(name)));
        return fields;
    }
}
