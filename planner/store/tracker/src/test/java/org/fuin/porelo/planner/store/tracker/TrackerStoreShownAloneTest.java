package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The version the read after a write gives of its target is confirmed to show that write alone only
 * when the target differs from it as the write was checked on it where the write wrote alone: the
 * fields it names, the topic labels it sets or removes, the one sub-issue a create adds; a later
 * command of the group is put on no other.
 */
class TrackerStoreShownAloneTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Ready", "Building", "Done"),
                    List.of(new Workflow.Phase("All", List.of("Ready", "Building", "Done"))),
                    List.of("Done"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    private static final Fields SIZE_M =
            new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null);

    /** The issue as one read gives it, with its values, labels and parent, read whole or not. */
    private static ItemView item(
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parent,
            final int unseenValues) {
        return new ItemView(
                "PVTI_one",
                "I_one",
                "example-project",
                1,
                "One",
                "# one",
                true,
                null,
                fields,
                labels,
                parent,
                List.of(),
                List.of(),
                URI.create("https://github.com/example-org/example-project/issues/1"),
                Instant.EPOCH,
                false,
                List.of(),
                0,
                null,
                null,
                0,
                0,
                unseenValues > 0,
                0,
                unseenValues,
                null);
    }

    private static Map<String, String> fields(final String... pairs) {
        final Map<String, String> fields = new LinkedHashMap<>();
        for (int at = 0; at < pairs.length; at += 2) {
            fields.put(pairs[at], pairs[at + 1]);
        }
        return fields;
    }

    /** The issue before the write: Ready, size S, a topic label, under one story. */
    private static ItemView before(final int unseenValues) {
        return item(
                fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "S"),
                List.of("bug"),
                "I_story1",
                unseenValues);
    }

    private static Snapshot snapshot(final String revision, final ItemView one) {
        return new Snapshot(
                new Board(
                        new Revision(revision),
                        WORKFLOW,
                        List.of(),
                        List.of(issue("PL1", one)),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                Map.of("PL1", one),
                CONFIG);
    }

    private static Issue issue(final String id, final ItemView view) {
        return new Issue(
                id,
                "example-project",
                view.title(),
                view.fields().get(FieldNames.STATUS),
                view.fields().get(FieldNames.SIZE),
                List.of(),
                null,
                null,
                view.body(),
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of(),
                ItemVersions.of(view),
                List.of());
    }

    /** The story ST1 as one read gives it, listing the sub-issues given by node id. */
    private static ItemView story(final List<String> subIssues) {
        return new ItemView(
                "PVTI_story1",
                "I_story1",
                "example-project",
                5,
                "Story one",
                "A story.",
                true,
                null,
                Map.of(),
                List.of(),
                null,
                subIssues,
                List.of(),
                URI.create("https://github.com/example-org/example-project/issues/5"),
                Instant.EPOCH,
                false,
                List.of(),
                0,
                IssueMapping.STORY_TYPE,
                null,
                subIssues.size(),
                0,
                false,
                0,
                0,
                null);
    }

    /** The issue PL2 a create makes under the story ST1. */
    private static ItemView made() {
        return new ItemView(
                "PVTI_two",
                "I_two",
                "example-project",
                2,
                "Two",
                "# two",
                true,
                null,
                fields(FieldNames.STATUS, "Ready"),
                List.of(),
                "I_story1",
                List.of(),
                List.of(),
                URI.create("https://github.com/example-org/example-project/issues/2"),
                Instant.EPOCH,
                false,
                List.of(),
                0,
                null,
                null,
                0,
                0,
                false,
                0,
                0,
                null);
    }

    /** A board of the story ST1 and the issues given, PL1 first, each under it. */
    private static Snapshot withStory(
            final String revision, final ItemView story, final List<ItemView> issues) {
        final Map<String, ItemView> items = new LinkedHashMap<>();
        items.put("ST1", story);
        final List<Issue> listed = new ArrayList<>();
        for (int at = 0; at < issues.size(); at++) {
            final String id = "PL" + (at + 1);
            items.put(id, issues.get(at));
            listed.add(issue(id, issues.get(at)));
        }
        return new Snapshot(
                new Board(
                        new Revision(revision),
                        WORKFLOW,
                        List.of(
                                new Story(
                                        "ST1",
                                        story.title(),
                                        "Ready",
                                        "Medium",
                                        null,
                                        listed.stream().map(Issue::id).toList(),
                                        story.body(),
                                        null,
                                        true,
                                        null,
                                        List.of(),
                                        ItemVersions.of(story),
                                        List.of())),
                        listed,
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                items,
                CONFIG);
    }

    /**
     * GitHub as read: the whole read gives the board before the write; a read after gives after.
     */
    private static final class Reads implements BoardReader {
        final Snapshot before;
        Snapshot after;

        Reads(final Snapshot before) {
            this.before = before;
            this.after = before;
        }

        @Override
        public Snapshot read(final ProjectConfig config) {
            return before;
        }

        @Override
        public Snapshot reread(
                final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
            return after;
        }
    }

    /** A writer whose every write writes; a create makes PL2. */
    private static final class Saves implements BoardWriter {
        @Override
        public boolean setFields(
                final Snapshot current,
                final Basis basis,
                final String issue,
                final Fields fields) {
            return true;
        }

        @Override
        public boolean setText(
                final Snapshot current, final Basis basis, final String id, final TextEdit edit) {
            return true;
        }

        @Override
        public String createIssue(final Snapshot current, final Basis basis, final NewIssue issue) {
            return "PL2";
        }
    }

    private static TrackerStore store(final Reads reads) {
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(reads, states -> null).writer(new Saves()),
                        origin -> TOKEN,
                        Duration.ofMillis(200));
        store.board();
        return store;
    }

    /**
     * Writes the size of the issue as it stood before, with GitHub giving the issue after it as
     * given, and answers whether the store confirms the version the write answered.
     */
    private static boolean confirmed(final ItemView before, final ItemView after) {
        final Reads reads = new Reads(snapshot("r1", before));
        final TrackerStore store = store(reads);
        reads.after = snapshot("r2", after);

        final Board answered =
                store.setFields(
                        Basis.none().with("PL1", ItemVersions.of(before)),
                        "PL1",
                        SIZE_M,
                        Recheck.none());

        final Version version = answered.issue("PL1").orElseThrow().version();
        assertThat(version)
                .as("the board after the write gives the issue as read after it")
                .isEqualTo(ItemVersions.of(after));
        return store.showsWriteAlone("PL1", version);
    }

    @Test
    void aFieldsWriteWhoseReadAfterShowsTheParentChangedIsNotConfirmed() {
        // Harm: a story list put on a version that already carries another writer's new parent of
        // the issue, so that parent is written over without a word.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "M"),
                        List.of("bug"),
                        "I_story9",
                        0);

        assertThat(confirmed(before(0), after)).as("another parent shows").isFalse();
    }

    @Test
    void aFieldsWriteWhoseReadAfterShowsOnlyTheWrittenFieldIsConfirmed() {
        // Harm: a later command of the group on the issue refused as changed after the group's own
        // fields write, though nobody else changed it.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "M"),
                        List.of("bug"),
                        "I_story1",
                        0);

        assertThat(confirmed(before(0), after)).as("the size alone changed").isTrue();
    }

    @Test
    void aForeignChangeOfALabelThatIsNoTopicLabelIsNotConfirmed() {
        // Harm: a label another writer added taken for part of the group's own write, so a later
        // command is put on a version the group never saw.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "M"),
                        List.of("bug", "customer"),
                        "I_story1",
                        0);

        assertThat(confirmed(before(0), after)).as("a label was added").isFalse();
    }

    @Test
    void aForeignChangeOfAFieldTheWriteDoesNotNameIsNotConfirmed() {
        // Harm: a value another writer set in a field the write does not name taken for part of
        // the group's own write.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "M", "Team", "Core"),
                        List.of("bug"),
                        "I_story1",
                        0);

        assertThat(confirmed(before(0), after)).as("another field was set").isFalse();
    }

    @Test
    void anItemWhoseValuesLiePastThePageReadIsNotConfirmed() {
        // Harm: a change past the page GitHub gave, which no comparison sees, taken for none.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "M"),
                        List.of("bug"),
                        "I_story1",
                        1);

        assertThat(confirmed(before(1), after)).as("its values are not read whole").isFalse();
    }

    /**
     * Sets the topic label tests on the issue as it stood before, with GitHub giving the issue
     * after it as given, and answers whether the store confirms the version the write answered.
     */
    private static boolean textConfirmed(final ItemView after) {
        final ItemView before = before(0);
        final Reads reads = new Reads(snapshot("r1", before));
        final TrackerStore store = store(reads);
        reads.after = snapshot("r2", after);

        final Board answered =
                store.setText(
                        Basis.none().with("PL1", ItemVersions.of(before)),
                        "PL1",
                        new TextEdit(
                                TextEdit.Kind.ISSUE, null, Map.of(), Set.of(), List.of("tests")),
                        Recheck.none());

        final Version version = answered.issue("PL1").orElseThrow().version();
        assertThat(version)
                .as("the board after the write gives the issue as read after it")
                .isEqualTo(ItemVersions.of(after));
        return store.showsWriteAlone("PL1", version);
    }

    /**
     * Creates PL2 under the story ST1, which lists PL1 alone before, with GitHub giving the story
     * after it with the sub-issues given, and answers whether the store confirms the story's
     * version the create answered.
     */
    private static boolean createConfirmed(final List<String> subIssuesAfter) {
        final ItemView story = story(List.of("I_one"));
        final Reads reads = new Reads(withStory("r1", story, List.of(before(0))));
        final TrackerStore store = store(reads);
        final ItemView after = story(subIssuesAfter);
        reads.after = withStory("r2", after, List.of(before(0), made()));

        final NewIssue.Added added =
                store.createIssue(
                        Basis.none().with("ST1", ItemVersions.of(story)),
                        new NewIssue(
                                "example-project",
                                "Two",
                                "It is there.",
                                null,
                                Worker.AGENT,
                                null,
                                null,
                                "ST1"),
                        Recheck.none());

        assertThat(added.id()).as("the create made PL2").isEqualTo("PL2");
        final Version version = added.board().story("ST1").orElseThrow().version();
        assertThat(version)
                .as("the board after the create gives the story as read after it")
                .isEqualTo(ItemVersions.of(after));
        return store.showsWriteAlone("ST1", version);
    }

    @Test
    void aTextEditWhoseReadAfterShowsAnotherTopicLabelChangedIsNotConfirmed() {
        // Harm: another writer's topic label taken for part of the group's own label write, so a
        // later command of the group writes the item's labels over it.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "S"),
                        List.of("bug", "security", "tests"),
                        "I_story1",
                        0);

        assertThat(textConfirmed(after)).as("security was added too").isFalse();
    }

    @Test
    void aTextEditWhoseReadAfterShowsOnlyItsOwnTopicLabelIsConfirmed() {
        // Harm: a later command of the group on the issue refused as changed after the group's own
        // label write, though nobody else changed it.
        final ItemView after =
                item(
                        fields(FieldNames.STATUS, "Ready", FieldNames.SIZE, "S"),
                        List.of("bug", "tests"),
                        "I_story1",
                        0);

        assertThat(textConfirmed(after)).as("tests alone was added").isTrue();
    }

    @Test
    void aCreateWhoseReadAfterShowsAnotherSubIssueAddedToTheStoryIsNotConfirmed() {
        // Harm: another writer's sub-issue of the story taken for part of the group's own create,
        // so a later command of the group writes the story's list over it.
        assertThat(createConfirmed(List.of("I_one", "I_two", "I_three")))
                .as("I_three was added too")
                .isFalse();
    }

    @Test
    void aCreateWhoseReadAfterShowsAnotherSubIssueRemovedFromTheStoryIsNotConfirmed() {
        // Harm: another writer's removal of a sub-issue of the story taken for part of the group's
        // own create, so a later command of the group puts it back.
        assertThat(createConfirmed(List.of("I_two"))).as("I_one was removed").isFalse();
    }

    @Test
    void aCreateWhoseReadAfterShowsOnlyTheCreatedIssueUnderTheStoryIsConfirmed() {
        // Harm: a later command of the group on the story, as a raise after its create, refused
        // as changed though nobody else changed it.
        assertThat(createConfirmed(List.of("I_one", "I_two"))).as("I_two alone was added").isTrue();
    }
}
