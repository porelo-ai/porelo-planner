package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Touched;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * Holds what a save is said to touch against what the store guards. Harm: the order of saves rests
 * on {@link Touched}, so a guard outside its answer means two saves of one issue run side by side
 * and one of them is refused, or writes over the other.
 */
class TouchedGuardsTest {

    private static final int BOARDS = 300;

    /** A comment changes no field, and an idea with its new issues changes nothing that stands. */
    private static final Set<String> UNGUARDED = Set.of("Comment", "CreateIdea");

    private final BatchesRig rig = new BatchesRig();

    @Test
    void everyIssueTheStoreGuardsIsInWhatTheSaveTouches() {
        final long seed = new Random().nextLong();
        final Random random = new Random(seed);
        final Map<String, Integer> guarded = new TreeMap<>();
        for (int board = 0; board < BOARDS; board++) {
            final List<IssueRef> refs = seeded(random);
            final BatchesRig.Plans plans = new BatchesRig.Plans(rig, refs.toArray(IssueRef[]::new));
            for (final Command command : commands(random, plans.board(), refs.getLast().value())) {
                final Batches.Plan plan;
                try {
                    plan = plans.plan(command);
                } catch (final org.fuin.porelo.planner.store.StoreException refused) {
                    // Refused before it is sent: nothing of it is guarded.
                    continue;
                }
                final Set<String> ids = guards(plan, plans.seen);
                assertThat(Touched.by(List.of(command), plans.board()))
                        .as("what %s touches, seed %d, board %d", command, seed, board)
                        .containsAll(ids);
                guarded.merge(
                        command.getClass().getSimpleName(), ids.isEmpty() ? 0 : 1, Integer::sum);
            }
        }
        // An empty draw would prove nothing: each kind that can guard an issue did so.
        assertThat(guarded)
                .as("how often each kind guarded an issue, seed %d", seed)
                .hasSize(11)
                .allSatisfy(
                        (kind, times) -> {
                            if (!UNGUARDED.contains(kind)) {
                                assertThat(times).as(kind).isPositive();
                            }
                        });
    }

    /** The issues a plan's batches guard, by the planner's ids. */
    private static Set<String> guards(final Batches.Plan plan, final Seen seen) {
        final Set<String> ids = new TreeSet<>();
        for (final Batches.Planned planned : plan.batches()) {
            final Set<IssueRef> refs = new java.util.LinkedHashSet<>();
            planned.batch().expectations().stream().map(Expectation::issue).forEach(refs::add);
            refs.addAll(Guards.guarded(planned.batch().commands(), seen).keySet());
            for (final IssueRef ref : refs) {
                final String id = seen.idOf(ref);
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /** Two stories with drawn sub-issues, issues in no story with drawn blockers, and one off. */
    private List<IssueRef> seeded(final Random random) {
        final List<IssueRef> stories = List.of(rig.story("First"), rig.story("Second"));
        final List<IssueRef> issues = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final IssueRef issue =
                    rig.tracker.seed("Issue " + i, random.nextBoolean() ? "Backlog" : "Doing");
            final int story = random.nextInt(3);
            if (story < 2) {
                final IssueRef parent = stories.get(story);
                rig.tracker.asPerson(issue, entry -> entry.parent = parent);
                rig.tracker.asPerson(parent, entry -> entry.children.add(issue));
            }
            if (!issues.isEmpty() && random.nextBoolean()) {
                final IssueRef blocker = issues.get(random.nextInt(issues.size()));
                rig.tracker.asPerson(issue, entry -> entry.blockedBy.add(blocker));
            }
            issues.add(issue);
        }
        final List<IssueRef> all = new ArrayList<>(stories);
        all.addAll(issues);
        all.add(rig.tracker.seed("Off the board", null));
        return all;
    }

    /** One command of each kind that names an item, its items drawn. */
    private static List<Command> commands(
            final Random random, final Board board, final String off) {
        final List<String> issues =
                new ArrayList<>(
                        board.issues().stream()
                                .map(org.fuin.porelo.planner.store.Issue::id)
                                .toList());
        Collections.shuffle(issues, random);
        final String issue = issues.getFirst();
        final String story = board.stories().get(random.nextInt(2)).id();
        final List<String> some = List.copyOf(issues.subList(1, 1 + random.nextInt(4)));
        final List<String> taken = List.copyOf(issues.subList(0, 1 + random.nextInt(3)));
        final Basis none = Basis.none();
        final Recheck free = Recheck.none();
        final List<Command> commands = new ArrayList<>();
        commands.add(BatchesRig.move(issue, "Done"));
        commands.add(
                new Command.SetFields(
                        "fields",
                        issue,
                        new Fields(
                                Set.of(Fields.Field.ESTIMATE),
                                null,
                                1 + random.nextInt(90),
                                null,
                                null),
                        none,
                        free));
        commands.add(
                new Command.SetText(
                        "text",
                        issue,
                        new TextEdit(TextEdit.Kind.ISSUE, "Renamed", Map.of(), Set.of()),
                        none,
                        free));
        commands.add(new Command.SetBlockers("blockers", issue, some, none, free));
        commands.add(new Command.SetStoryIssues("list", story, taken, none, free));
        commands.add(new Command.Comment("comment", issue, "Seen."));
        commands.add(
                new Command.AddFigures(
                        "figures",
                        issue,
                        new org.fuin.porelo.planner.store.RunFigures("t", 1, 5.0, 0, 1, 10L)));
        commands.add(new Command.CreateIssue("new", newIssue("New", story), none, free));
        commands.add(
                new Command.CreateIdea(
                        "idea",
                        new NewIdea(
                                "Idea", "Gain", "Test", "Medium", List.of(newIssue("Of it", null))),
                        none,
                        free));
        commands.add(
                new Command.CreateStory(
                        "story",
                        new StoryFromIssues("Story", "Gain", "Test", "Medium", taken),
                        none,
                        free));
        commands.add(
                new Command.Write(
                        "priority",
                        story,
                        new Writes(Map.of(), Map.of(), Map.of(), Map.of(story, "High")),
                        none,
                        free));
        commands.add(new Command.AddUnlisted("add", off, none, free));
        return commands;
    }

    private static NewIssue newIssue(
            final String title, final @org.jspecify.annotations.Nullable String story) {
        return new NewIssue(
                "memory", title, "It holds.", null, Worker.AGENT, null, "Medium", story, null);
    }
}
