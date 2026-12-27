package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.contracts.planner.HeldChange;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a held command would change, field by field, beside the value read last. */
class HeldChangesTest {

    private static final Instant READ = Instant.parse("2026-05-06T07:08:09Z");

    private static final Optional<Instant> AT = Optional.of(READ);

    @TempDir Path directory;

    private static Issue issue(
            final String id, final @org.jspecify.annotations.Nullable String size) {
        return new Issue(
                id,
                "porelo-lib",
                "Title of " + id,
                "Ready",
                size,
                List.of("AB2"),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of());
    }

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Ready", "Building", "Done"), List.of(), List.of())
                            .marked(List.of("Building"), null),
                    List.of(
                            new Story(
                                    "ST1",
                                    "A story",
                                    "Ready",
                                    "High",
                                    null,
                                    List.of("AA1"),
                                    "",
                                    null)),
                    List.of(issue("AA1", null), issue("AB2", "S")));

    /** The command as the outbox tells it after keeping it, its changes as data. */
    private CommandOutbox.Told told(final Command command) {
        final Path own = directory.resolve(java.util.UUID.randomUUID().toString());
        try {
            java.nio.file.Files.createDirectory(own);
        } catch (final java.io.IOException failed) {
            throw new java.io.UncheckedIOException(failed);
        }
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", own.toString());
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment,
                        own,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        outbox.open(ids -> BOARD);
        outbox.enqueue(new CommandGroup("g1", List.of(command)));
        final CommandOutbox.Told told = outbox.told("g1").getFirst();
        outbox.close();
        return told;
    }

    private static HeldChange change(
            final String target,
            final String field,
            final @org.jspecify.annotations.Nullable String now,
            final @org.jspecify.annotations.Nullable Boolean unset,
            final @org.jspecify.annotations.Nullable String at,
            final @org.jspecify.annotations.Nullable String saved) {
        return new HeldChange(target, field, now, unset, at, saved, null);
    }

    /** A board whose issue AA1 stands in a state of its own and has an estimate. */
    private static Board withAa1(final String state) {
        final Issue held = issue("AA1", "M");
        return new Board(
                BOARD.revision(),
                BOARD.workflow(),
                List.of(
                        new Story(
                                "ST1", "A story", "Done", "High", null, List.of("AA1"), "", null)),
                List.of(
                        new Issue(
                                held.id(),
                                held.repository(),
                                held.title(),
                                state,
                                held.size(),
                                held.blockedBy(),
                                held.parent(),
                                held.link(),
                                held.text(),
                                held.worker(),
                                held.risk(),
                                30.0,
                                held.minutes(),
                                "High",
                                held.warnings(),
                                held.waitsOn())));
    }

    private static Command.Write move(final String target, final Writes writes) {
        return new Command.Write("c1", target, writes, Basis.of(BOARD), Recheck.none());
    }

    @Test
    void anIssueStateTheIssueHasPassedIsToldAsAMoveBack() {
        // Harm: the person resends a save that sets an issue the work carried on back, unwarned.
        final Board passed = withAa1("Done");
        final Writes issue =
                new Writes(
                        Map.of("AA1", "Building"),
                        Map.of(),
                        Map.of("AA1", Worker.MANUAL),
                        Map.of(),
                        Map.of(),
                        Map.of());
        final Writes story =
                new Writes(
                        Map.of(),
                        Map.of("ST1", "Building"),
                        Map.of(),
                        Map.of("ST1", "Low"),
                        Map.of(),
                        Map.of());

        assertThat(HeldChanges.of(told(move("AA1", issue)), passed, AT))
                .containsExactly(
                        new HeldChange(
                                "AA1", "state", "Done", null, READ.toString(), "Building", true),
                        change("AA1", "worker", "AGENT", null, READ.toString(), "MANUAL"));
        assertThat(HeldChanges.of(told(move("ST1", story)), passed, AT))
                .as("a story's state is never told as a move back, nor a priority")
                .containsExactly(
                        change("ST1", "state", "Done", null, READ.toString(), "Building"),
                        change("ST1", "priority", "High", null, READ.toString(), "Low"));
        assertThat(
                        HeldChanges.of(
                                told(
                                        move(
                                                "AA1",
                                                new Writes(
                                                        Map.of("AA1", "Done"),
                                                        Map.of(),
                                                        Map.of(),
                                                        Map.of(),
                                                        Map.of(),
                                                        Map.of()))),
                                withAa1("Building"),
                                AT))
                .as("a state still ahead of the issue")
                .containsExactly(change("AA1", "state", "Building", null, READ.toString(), "Done"));
    }

    @Test
    void aHeldPlanMarkIsToldBesideThePlanRead() {
        // Harm: a release's claim or an ended plan's clear held for the owner account shows as a
        // save that changes nothing, so the person drops it and the issue stays unclaimed or held.
        final String mark = "host-1/plan-2";
        final Board marked =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        BOARD.stories(),
                        List.of(issue("AA1", null).withPlan(mark), issue("AB2", "S")));

        assertThat(HeldChanges.of(told(move("AA1", Writes.plans(Map.of("AA1", mark)))), BOARD, AT))
                .as("a mark beside a field read empty")
                .containsExactly(change("AA1", "plan", null, true, READ.toString(), mark));
        assertThat(HeldChanges.of(told(move("AA1", Writes.plans(Map.of("AA1", "")))), marked, AT))
                .as("a clear beside the mark read")
                .containsExactly(change("AA1", "plan", mark, null, READ.toString(), null));
        assertThat(
                        HeldChanges.settled(
                                told(move("AA1", Writes.plans(Map.of("AA1", mark)))), marked, AT))
                .as("a mark the board shows already leaves nothing to write")
                .isTrue();
    }

    @Test
    void anEstimateIsToldWithTheValueRead() {
        // Harm: a size and estimate the tracker holds already left in Needs you as unknown.
        final Command.SetFields fields =
                new Command.SetFields(
                        "c1",
                        "AA1",
                        new Fields(
                                EnumSet.of(Fields.Field.SIZE, Fields.Field.ESTIMATE),
                                "M",
                                30,
                                null,
                                null),
                        Basis.of(BOARD),
                        Recheck.none());

        assertThat(HeldChanges.of(told(fields), withAa1("Ready"), AT))
                .containsExactlyInAnyOrder(
                        change("AA1", "size", "M", null, READ.toString(), "M"),
                        change("AA1", "estimateMinutes", "30", null, READ.toString(), "30"));
    }

    @Test
    void aMoveTellsEachFieldWithTheValueReadAndWhenItWasRead() {
        // Harm: the person resends a move without seeing what it overwrites on GitHub.
        final Command.Write issue =
                new Command.Write(
                        "c1",
                        "AA1",
                        new Writes(
                                Map.of("AA1", "Building"),
                                Map.of(),
                                Map.of("AA1", Worker.MANUAL),
                                Map.of(),
                                Map.of("AA1", new Writes.Reason("Building", "Started by hand.")),
                                Map.of()),
                        Basis.of(BOARD),
                        Recheck.none());
        final Command.Write story =
                new Command.Write(
                        "c2",
                        "ST1",
                        new Writes(
                                Map.of(),
                                Map.of("ST1", "Building"),
                                Map.of(),
                                Map.of("ST1", "Low"),
                                Map.of(),
                                Map.of()),
                        Basis.of(BOARD),
                        Recheck.none());

        assertThat(HeldChanges.of(told(issue), BOARD, AT))
                .containsExactly(
                        change("AA1", "state", "Ready", null, READ.toString(), "Building"),
                        change("AA1", "worker", "AGENT", null, READ.toString(), "MANUAL"),
                        change("AA1", "reason", null, null, null, "Started by hand."));
        assertThat(HeldChanges.of(told(story), BOARD, AT))
                .containsExactly(
                        change("ST1", "state", "Ready", null, READ.toString(), "Building"),
                        change("ST1", "priority", "High", null, READ.toString(), "Low"));
    }

    @Test
    void aValueIsReadSetReadEmptyOrNeverRead() {
        // Harm: a value never read shown as GitHub's, or as read and empty.
        final Command.SetFields sizes =
                new Command.SetFields(
                        "c1",
                        "AA1",
                        new Fields(EnumSet.of(Fields.Field.SIZE), "M", null, null, null),
                        Basis.of(BOARD),
                        Recheck.none());
        final Command.SetFields other =
                new Command.SetFields(
                        "c1",
                        "AZ9",
                        new Fields(EnumSet.of(Fields.Field.SIZE), "M", null, null, null),
                        Basis.of(BOARD),
                        Recheck.none());
        final Board withSize =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        BOARD.stories(),
                        List.of(issue("AA1", "S")));

        assertThat(HeldChanges.of(told(sizes), withSize, AT))
                .as("read")
                .containsExactly(change("AA1", "size", "S", null, READ.toString(), "M"));
        assertThat(HeldChanges.of(told(sizes), BOARD, AT))
                .as("read empty")
                .containsExactly(change("AA1", "size", null, true, READ.toString(), "M"));
        assertThat(HeldChanges.of(told(other), BOARD, AT))
                .as("an item the board does not hold")
                .containsExactly(change("AZ9", "size", null, null, null, "M"));
        assertThat(HeldChanges.of(told(sizes), withSize, Optional.empty()))
                .as("a board whose read has no time")
                .containsExactly(change("AA1", "size", null, null, null, "M"));
    }

    @Test
    void aValueTheBoardDoesNotHoldIsToldSavedOnlyAndARemovalWithoutIt() {
        // Harm: an item's text told with a value now the planner never read.
        final Command.SetText text =
                new Command.SetText(
                        "c1",
                        "AA1",
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                "New title",
                                Map.of(TextEdit.Part.WHAT_MUST_BE_TRUE, "It holds."),
                                Set.of(TextEdit.Part.PLAN)),
                        Basis.of(BOARD),
                        Recheck.none());

        assertThat(HeldChanges.of(told(text), BOARD, AT))
                .containsExactly(
                        change("AA1", "title", "Title of AA1", null, READ.toString(), "New title"),
                        change("AA1", "whatMustBeTrue", null, null, null, "It holds."),
                        change("AA1", "plan", null, null, null, null));
    }

    private static Command.SetText attachment(final String target, final AttachmentEdit edit) {
        return new Command.SetText(
                "c1",
                target,
                TextEdit.of(TextEdit.Kind.ISSUE, edit),
                Basis.of(BOARD),
                Recheck.none());
    }

    private static AttachmentEdit.Remove removal(final String name) {
        return new AttachmentEdit.Remove(
                "https://files.example.org/a/1",
                "- ![" + name + "](https://files.example.org/a/1)",
                0);
    }

    @Test
    void aHeldAttachOrRemovalNamesItsFile() {
        // Harm: the person drops or resends a held save without seeing which file it is about.
        final AttachmentEdit add =
                new AttachmentEdit.Add(
                        "https://files.example.org/a/2",
                        "- a/b.mp4 (1.2 MB)\n\n  [a/b.mp4](https://files.example.org/a/2)");

        assertThat(HeldChanges.of(told(attachment("AA1", removal("plan.png"))), BOARD, AT))
                .as("a removal by what the board held")
                .containsExactly(
                        change("AA1", "attachment", "plan.png", null, READ.toString(), null));
        assertThat(HeldChanges.of(told(attachment("AA1", add)), BOARD, AT))
                .as("a file added by its cleaned name")
                .containsExactly(change("AA1", "attachment", null, null, null, "a_b.mp4"));
        assertThat(HeldChanges.of(told(attachment("AA1", removal("plan.png")))))
                .as("a removal where no board was read")
                .containsExactly(change("AA1", "attachment", null, null, null, null));
    }

    @Test
    void heldRemovalsOfTwoFilesStayTwoLines() {
        // Harm: a removal is folded into another file's, so a resend leaves the file standing.
        assertThat(
                        HeldSaveLines.answers(
                                "alpha",
                                saves(
                                        removing("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", "a.png"),
                                        removing("2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e", "b.png")),
                                BOARD,
                                AT))
                .extracting(save -> save.changes().getFirst().now())
                .containsExactly("a.png", "b.png");
    }

    private CommandOutbox.Group removing(final String save, final String name) {
        return new CommandOutbox.Group(
                new CommandOutbox.Source("porelo-lib", ""),
                save,
                List.of(
                        new CommandOutbox.Told(
                                save + "/0",
                                "text",
                                "AA1",
                                CommandOutbox.State.REFUSED,
                                new org.fuin.porelo.planner.core.work.SaveFailure(
                                        "Changed", "AA1", List.of()),
                                List.of(),
                                told(attachment("AA1", removal(name))).changes())),
                false,
                false);
    }

    @Test
    void aStorysSectionsAreToldByTheirHeadingInTheOrderSentAndARemovalWithoutAValue() {
        // Harm: a held section edit told under another name, or its removal told as a rewrite.
        final Command.SetText text =
                new Command.SetText(
                        "c1",
                        "ST1",
                        new TextEdit(
                                TextEdit.Kind.STORY,
                                null,
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(
                                        new TextEdit.Section("The shape", "One window."),
                                        new TextEdit.Section("Why", null))),
                        Basis.of(BOARD),
                        Recheck.none());

        final List<HeldChange> told = HeldChanges.of(told(text), BOARD, AT);

        assertThat(told)
                .as("each section by its heading, the removal without a saved value")
                .containsExactly(
                        change("ST1", "section:The shape", null, null, null, "One window."),
                        change("ST1", "section:Why", null, null, null, null));
        assertThat(told)
                .extracting(HeldChange::field)
                .allSatisfy(
                        field ->
                                assertThat(field)
                                        .as("the pattern the description gives the field")
                                        .matches(ApiMatchesDescriptionTest.HELD_FIELD));
    }

    @Test
    void aHeldCleanupNamesTheExactParagraphAndBothHeadingsOfARename() {
        // Harm: the owner cannot judge a held cleanup because its target or new heading is hidden.
        final String paragraph = "Filed_For_Later.\r\nStill waiting.";
        final Command.SetText command =
                new Command.SetText(
                        "c1",
                        "AA1",
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                null,
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(
                                        new TextEdit.Section(
                                                "Decided by the operator", "Chosen.", "Decided")),
                                List.of(new TextEdit.Paragraph(paragraph, null))),
                        Basis.of(BOARD),
                        Recheck.none());
        final List<HeldChange> changes = HeldChanges.of(told(command), BOARD, AT);
        assertThat(changes)
                .as("the held save describes every requested change")
                .containsExactly(
                        change(
                                "AA1",
                                "heading:Decided by the operator",
                                null,
                                null,
                                null,
                                "Decided"),
                        change(
                                "AA1",
                                "section:Decided by the operator",
                                null,
                                null,
                                null,
                                "Chosen."),
                        change("AA1", "paragraph:" + paragraph, null, null, null, null));
        assertThat(changes)
                .extracting(HeldChange::field)
                .allSatisfy(
                        field ->
                                assertThat(field)
                                        .as("every held field follows the served contract")
                                        .matches(ApiMatchesDescriptionTest.HELD_FIELD));
    }

    @Test
    void aListIsJoinedAndACommentChangesNoField() {
        // Harm: a blocker list told unreadably, or a comment told as a field it never changes.
        final Command.SetBlockers blockers =
                new Command.SetBlockers(
                        "c1", "AA1", List.of("AB2", "AC3"), Basis.of(BOARD), Recheck.none());

        assertThat(HeldChanges.of(told(blockers), BOARD, AT))
                .containsExactly(
                        change("AA1", "blockedBy", "AB2", null, READ.toString(), "AB2, AC3"));
        assertThat(HeldChanges.of(told(new Command.Comment("c1", "AA1", "Hello")), BOARD, AT))
                .isEmpty();
    }

    @Test
    void labelsAreToldAsTheTopicLabelsTheWriteSetsAndKeepsTheOthers() {
        // Harm: a person's own label, which a write of topic labels keeps, looks removed, so the
        // person drops a save that would have harmed nothing.
        final Board labelled =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        BOARD.stories(),
                        List.of(
                                new Issue(
                                        "AA1",
                                        "porelo-lib",
                                        "Title of AA1",
                                        "Ready",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        Worker.AGENT,
                                        Risk.ORDINARY,
                                        null,
                                        null,
                                        null,
                                        List.of(),
                                        List.of(),
                                        List.of("team-blue", "security"))));
        final Command.SetText unlabel =
                new Command.SetText(
                        "c1",
                        "AA1",
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                null,
                                Map.of(TextEdit.Part.WHAT_MUST_BE_TRUE, "It holds."),
                                Set.of(),
                                List.of()),
                        Basis.of(labelled),
                        Recheck.none());

        assertThat(HeldChanges.of(told(unlabel), labelled, AT))
                .containsExactly(
                        change("AA1", "whatMustBeTrue", null, null, null, "It holds."),
                        change("AA1", "labels", "security", null, READ.toString(), null));
    }

    @Test
    void aStorysIssuesReadInPartHaveNoValueNow() {
        // Harm: a story's issues read in part shown as the whole list GitHub held, so an issue
        // the store left out looks as if the save added it.
        final Board part =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "A story",
                                        "Ready",
                                        "High",
                                        null,
                                        List.of("AA1"),
                                        "",
                                        null,
                                        false)),
                        BOARD.issues());
        final Command.SetStoryIssues issues =
                new Command.SetStoryIssues(
                        "c1", "ST1", List.of("AA1", "AB2"), Basis.of(part), Recheck.none());

        assertThat(HeldChanges.of(told(issues), part, AT))
                .containsExactly(change("ST1", "issues", null, null, null, "AA1, AB2"));
    }

    private static final String SAVE = "5a0c2d1e-3b4f-4a6e-8c7d-9e0f1a2b3c4d";

    private static List<org.fuin.porelo.contracts.planner.HeldSave> answers(
            final CommandOutbox.Group group) {
        return HeldSaveLines.answers("alpha", saves(group), BOARD, AT);
    }

    /** Held saves that give the groups and take no call. */
    private static HeldSaves saves(final CommandOutbox.Group... groups) {
        return new HeldSaves() {
            @Override
            public List<CommandOutbox.Group> groups() {
                return List.of(groups);
            }

            @Override
            public org.fuin.porelo.planner.store.CommandOutcome resend(final String id) {
                throw new IllegalStateException(id);
            }

            @Override
            public void drop(final String id) {
                throw new IllegalStateException(id);
            }
        };
    }

    /** A save the store refused, its one command moving the issue to the state given. */
    private CommandOutbox.Group moved(final String save, final String issue, final String to) {
        return new CommandOutbox.Group(
                new CommandOutbox.Source("porelo-lib", ""),
                save,
                List.of(refused(save, 0, issue, to)),
                false,
                false);
    }

    private CommandOutbox.Told refused(
            final String save, final int at, final String issue, final String to) {
        final Command.Write move =
                new Command.Write(
                        "c" + at,
                        issue,
                        new Writes(
                                Map.of(issue, to),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of()),
                        Basis.of(BOARD),
                        Recheck.none());
        return new CommandOutbox.Told(
                save + "/" + at,
                "write",
                issue,
                CommandOutbox.State.REFUSED,
                new org.fuin.porelo.planner.core.work.SaveFailure("Changed", issue, List.of()),
                List.of(),
                told(move).changes());
    }

    @Test
    void aHeldSaveThatCannotBeToldIsWarnedOfOncePerRunNotOncePerAnswer() {
        // Harm: every board frame answers the held-save list again, so a save the list cannot
        // tell fills the planner's log with the same warning, thousands of times a day.
        final String save = "6b1d2e3f-4a5b-4c6d-8e7f-9a0b1c2d3e4f";
        final CommandOutbox.Told told = refused(save, 0, "AA1", "Building");
        final CommandOutbox.Group untold =
                new CommandOutbox.Group(
                        new CommandOutbox.Source("porelo-lib", ""),
                        save,
                        List.of(
                                new CommandOutbox.Told(
                                        "not-a-command-id",
                                        told.kind(),
                                        told.target(),
                                        told.state(),
                                        told.why(),
                                        told.places(),
                                        told.changes(),
                                        told.judged())),
                        false,
                        false);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(HeldSaveLines.class);
        log.addAppender(lines);
        try {
            for (int answer = 0; answer < 50; answer++) {
                assertThat(answers(untold)).as("left out of the list").isEmpty();
            }
        } finally {
            log.detachAppender(lines);
        }

        assertThat(lines.list)
                .filteredOn(line -> line.getFormattedMessage().contains(save))
                .as("one warning for fifty answers")
                .hasSize(1);
    }

    @Test
    void theBoardFreeCountOfHeldSaveLinesIsTheNumberOfLinesAnswered() {
        // Harm: the list of projects counts each held save where the held-save list folds saves
        // of one change into one line, so the number beside a project is not the number of lines
        // the person finds there.
        final String both = "8d3f5a4b-6e7c-4d9b-bf0a-2b3c4d5e6f70";
        final HeldSaves saves =
                saves(
                        moved("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", "AA1", "Building"),
                        moved("2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e", "AA1", "Building"),
                        moved("3c4d5e6f-7a8b-4c9d-8e1f-2a3b4c5d6e7f", "AB2", "Building"),
                        new CommandOutbox.Group(
                                new CommandOutbox.Source("porelo-lib", ""),
                                both,
                                List.of(
                                        refused(both, 0, "AA1", "Building"),
                                        refused(both, 1, "AB2", "Done")),
                                false,
                                false));

        final int answered = HeldSaveLines.answers("alpha", saves, BOARD, AT).size();

        assertThat(answered)
                .as("two saves of one change folded, one of another, one of two commands")
                .isEqualTo(3);
        assertThat(HeldSaveLines.count("alpha", saves))
                .as("the lines counted without a board")
                .isEqualTo(answered);
    }

    private CommandOutbox.Told refused(final String subject) {
        final Command.Write move =
                new Command.Write(
                        "c1",
                        "AA1",
                        new Writes(
                                Map.of("AA1", "Building"),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of()),
                        Basis.of(BOARD),
                        Recheck.none());
        return new CommandOutbox.Told(
                SAVE + "/0",
                "write",
                "AA1",
                CommandOutbox.State.REFUSED,
                new org.fuin.porelo.planner.core.work.SaveFailure("Changed", subject, List.of()),
                List.of(),
                told(move).changes());
    }

    @Test
    void aSaveKeptFromAnotherSourceIsToldWithoutTheShownBoardsValues() {
        // Harm: a save meant for another repository or branch shows this board's value of an item
        // of the same id as the value it would overwrite, which it never would.
        final CommandOutbox.Source elsewhere =
                new CommandOutbox.Source("https://example.org/other.git", "");

        assertThat(
                        answers(
                                        new CommandOutbox.Group(
                                                elsewhere,
                                                SAVE,
                                                List.of(refused("AA1")),
                                                true,
                                                false))
                                .getFirst()
                                .changes())
                .containsExactly(change("AA1", "state", null, null, null, "Building"));
    }

    @Test
    void aReasonAndItsSubjectStayWithinTheirBoundsInUtf16() {
        // Harm: a reason within 512 characters as code points but past 512 as UTF-16 units, which
        // a reader counting those refuses, and with it the whole board.
        final String wide = "\uD835\uDC00".repeat(256);
        final org.fuin.porelo.contracts.planner.HeldSave save =
                answers(
                                new CommandOutbox.Group(
                                        new CommandOutbox.Source("porelo-lib", ""),
                                        SAVE,
                                        List.of(refused(wide)),
                                        false,
                                        false))
                        .getFirst();

        assertThat(save.reason().length())
                .as("the reason's UTF-16 length")
                .isLessThanOrEqualTo(512);
        assertThat(save.commands().getFirst().subject().length())
                .as("the subject's UTF-16 length")
                .isLessThanOrEqualTo(256);
    }
}
