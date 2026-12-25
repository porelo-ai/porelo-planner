package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A command group written through the store's own calls, one per command, in order. */
class DirectQueueTest {

    private static final Basis SEEN = new Basis(Map.of("AA1", Version.of("v1")));

    private static Board boardAt(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea"), List.of(), List.of()),
                List.of(),
                List.of());
    }

    /** A store that records each call and its arguments, and can refuse one call. */
    private static final class Recording implements PlanningStore {
        final List<String> calls = new ArrayList<>();
        final List<Object> given = new ArrayList<>();
        int refuseAt = -1;
        @Nullable Throwable refusal;
        @Nullable RuntimeException boardFails;

        private Board called(final String call, final Object... arguments) {
            final int index = calls.size();
            calls.add(call);
            given.add(List.of(arguments));
            if (index == refuseAt && refusal != null) {
                if (refusal instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) refusal;
            }
            return boardAt("after-" + index);
        }

        @Override
        public Board board() {
            if (boardFails != null) {
                throw boardFails;
            }
            return boardAt("held");
        }

        @Override
        public Board setText(
                final Basis basis, final String id, final TextEdit edit, final Recheck recheck) {
            return called("setText", basis, id, edit, recheck);
        }

        @Override
        public Board setBlockedBy(
                final Basis basis,
                final String issue,
                final List<String> blockedBy,
                final Recheck recheck) {
            return called("setBlockedBy", basis, issue, blockedBy, recheck);
        }

        @Override
        public Board setStoryIssues(
                final Basis basis,
                final String story,
                final List<String> issues,
                final Recheck recheck) {
            return called("setStoryIssues", basis, story, issues, recheck);
        }

        @Override
        public NewIdea.Added createIdea(
                final Basis basis, final NewIdea idea, final Recheck recheck) {
            final Board board = called("createIdea", basis, idea, recheck);
            return new NewIdea.Added("ST7", List.of("AA7", "AB7"), board);
        }

        @Override
        public NewIdea.Added createStoryFromIssues(
                final Basis basis, final StoryFromIssues story, final Recheck recheck) {
            final Board board = called("createStoryFromIssues", basis, story, recheck);
            return new NewIdea.Added("ST8", story.existing(), board);
        }

        @Override
        public Board addUnlistedIssue(
                final Basis basis, final String issue, final Recheck recheck) {
            return called("addUnlistedIssue", basis, issue, recheck);
        }

        @Override
        public Board refresh() {
            return boardAt("read");
        }

        @Override
        public Board save(final Basis basis, final Writes writes, final Recheck recheck) {
            return called("save", basis, writes, recheck);
        }

        @Override
        public Board setFields(
                final Basis basis, final String issue, final Fields fields, final Recheck recheck) {
            return called("setFields", basis, issue, fields, recheck);
        }

        /** The labels the rule of a correction finds, as a warning or none. */
        private List<RepositoryWarning> labelled = List.of();

        @Override
        public Board rereadLabels(final String repository) {
            final Board held = boardAt("held");
            return new Board(
                            held.revision(),
                            held.workflow(),
                            held.stories(),
                            held.issues(),
                            ProjectRepository.named(List.of("porelo-lib")))
                    .withRepositories(labelled, List.of());
        }

        @Override
        public Board correctLabels(
                final String repository, final List<RepositoryWarning.Call> calls) {
            return called("correctLabels", repository, calls);
        }

        @Override
        public void comment(final String issue, final String text) {
            called("comment", issue, text);
        }

        @Override
        public NewIssue.Added createIssue(
                final Basis basis, final NewIssue issue, final Recheck recheck) {
            final Board board = called("createIssue", basis, issue, recheck);
            return new NewIssue.Added("AA9", board);
        }
    }

    private static void awaited(final java.util.concurrent.CountDownLatch release) {
        try {
            release.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Command.Write move(final String id, final String issue, final String state) {
        return new Command.Write(
                id,
                issue,
                new Writes(Map.of(issue, state), Map.of()),
                SEEN.with(issue, Version.of("v-" + issue)),
                Recheck.none());
    }

    @Test
    void labelsAreWrittenOnlyWhileNoOtherCallIsLeftThanThoseKept() {
        // Harm: a correction kept through a rate limit or a stop writes over a label somebody
        // changed since; or one that stands in part is never finished.
        final RepositoryWarning confirmed =
                new RepositoryWarning(
                        "porelo-lib",
                        RepositoryWarning.TOPIC_LABELS,
                        List.of("security"),
                        List.of("bug"),
                        List.of(),
                        null);
        final CommandGroup kept =
                new CommandGroup(
                        "g1",
                        List.of(new Command.CorrectLabels("c1", "porelo-lib", confirmed.calls())));
        final Recording changed = new Recording();
        changed.labelled =
                List.of(
                        new RepositoryWarning(
                                "porelo-lib",
                                RepositoryWarning.TOPIC_LABELS,
                                List.of("security", "tests"),
                                List.of("bug"),
                                List.of(),
                                null));
        final Recording partly = new Recording();
        partly.labelled =
                List.of(
                        new RepositoryWarning(
                                "porelo-lib",
                                RepositoryWarning.TOPIC_LABELS,
                                List.of("security"),
                                List.of(),
                                List.of(),
                                null));

        assertThat(new DirectQueue(changed).submit(kept))
                .as("a label gone since")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused ->
                                assertThat(refused.cause())
                                        .isInstanceOf(StoreException.Changed.class));
        assertThat(changed.calls).as("nothing written").isEmpty();
        assertThat(new DirectQueue(partly).submit(kept))
                .as("one call made before")
                .isInstanceOf(CommandOutcome.Done.class);
        assertThat(partly.calls).containsExactly("correctLabels");
    }

    @Test
    void aGroupIsWrittenThroughTheStoresOwnCallsInOrderAndDoneWithTheLastBoard() {
        // Harm: a group's commands written out of order, through other calls than today's, or told
        // done with a board from before its last write.
        final Recording store = new Recording();
        final Recheck rule = Recheck.none();
        final Fields size = new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null);
        final NewIssue issue =
                new NewIssue(
                        "porelo-lib",
                        "A new one",
                        "It works.",
                        null,
                        Worker.AGENT,
                        null,
                        null,
                        null,
                        null);
        final List<RepositoryWarning.Call> labels =
                List.of(
                        new RepositoryWarning.Call(
                                RepositoryWarning.Call.Action.DELETE, "bug", null, null));
        final CommandGroup group =
                new CommandGroup(
                        "g1",
                        List.of(
                                move("c1", "AA1", "Building"),
                                new Command.SetFields("c2", "AA1", size, SEEN, rule),
                                new Command.Comment("c3", "AA1", "Why it moved."),
                                new Command.CreateIssue("c4", issue, SEEN, rule),
                                new Command.CorrectLabels("c5", "porelo-lib", labels)));

        final CommandOutcome outcome = new DirectQueue(store).submit(group);

        assertThat(store.calls)
                .as("one call of today's per command, in order")
                .containsExactly("save", "setFields", "comment", "createIssue", "correctLabels");
        assertThat(store.given.get(0))
                .as("the write's own basis, writes and recheck")
                .isEqualTo(
                        List.of(
                                SEEN.with("AA1", Version.of("v-AA1")),
                                new Writes(Map.of("AA1", "Building"), Map.of()),
                                Recheck.none()));
        assertThat(store.given.get(1)).as("the fields").isEqualTo(List.of(SEEN, "AA1", size, rule));
        assertThat(outcome)
                .as("done")
                .isInstanceOfSatisfying(
                        CommandOutcome.Done.class,
                        done -> {
                            assertThat(done.board().revision().value())
                                    .as("the board after the last call")
                                    .isEqualTo("after-4");
                            assertThat(done.created())
                                    .as("what the create made")
                                    .isEqualTo(
                                            Map.of(
                                                    "c4",
                                                    new CommandOutcome.Created("AA9", List.of())));
                        });
    }

    @Test
    void theMovesOfOneSaveThatMayNotLastAreNotNamedAsUnsent() {
        // Harm: an item that stands is told as not saved, so it is written again.
        final Recording store = new Recording();
        store.refuseAt = 0;
        store.refusal =
                StoreException.PartlySaved.unforced(
                        "own", List.of("own"), List.of("AA1", "AB2"), "They may not last.");
        final Command text = new Command.Comment("c3", "AB2", "Why.");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                together("c1", "AA1"),
                                                together("c2", "AB2"),
                                                text)));

        assertThat(outcome)
                .as("refused")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.unsent()).containsExactly(text));
    }

    /** A move judged on the versions the other moves of its save are judged on. */
    private static Command together(final String id, final String issue) {
        return new Command.Write(
                id, issue, new Writes(Map.of(issue, "Building"), Map.of()), SEEN, Recheck.none());
    }

    @Test
    void aRefusalMidwayNamesTheRefusedCommandAndLeavesTheRestUnsent() {
        // Harm: a group written in part without saying which issues stand.
        final Recording store = new Recording();
        final StoreException refusal = new StoreException.Changed(List.of("AB2"));
        store.refuseAt = 1;
        store.refusal = refusal;
        final Command first = move("c1", "AA1", "Building");
        final Command second = new Command.Comment("c2", "AB2", "Why.");
        final Command third = move("c3", "AC3", "Building");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(outcome)
                .as("refused")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).as("the command named").isEqualTo(second);
                            assertThat(refused.cause()).as("the store's refusal").isSameAs(refusal);
                            assertThat(refused.done()).as("written").containsExactly(first);
                            assertThat(refused.unsent()).as("unsent").containsExactly(third);
                        });
        assertThat(store.calls).as("nothing sent after the refusal").hasSize(2);
    }

    @Test
    void twoGroupsSentAtOnceAreWrittenOneAfterTheOther() throws Exception {
        // Harm: two saves of two items meet at the directory, and one is refused though neither
        // touched the other's item.
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger inside =
                new java.util.concurrent.atomic.AtomicInteger();
        final List<String> ended = java.util.Collections.synchronizedList(new ArrayList<>());
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return boardAt("held");
                    }

                    @Override
                    public Board refresh() {
                        return boardAt("read");
                    }

                    @Override
                    public Board save(
                            final Basis basis, final Writes writes, final Recheck recheck) {
                        if (inside.incrementAndGet() > 1) {
                            inside.decrementAndGet();
                            throw new StoreException.Busy("porelo-lib");
                        }
                        writes.issues().keySet().forEach(ended::add);
                        awaited(release);
                        inside.decrementAndGet();
                        return boardAt("after");
                    }
                };
        final DirectQueue queue = new DirectQueue(store);
        final List<CommandOutcome> outcomes =
                java.util.Collections.synchronizedList(new ArrayList<>());
        final Thread first =
                Thread.ofPlatform()
                        .start(
                                () ->
                                        outcomes.add(
                                                queue.submit(
                                                        new CommandGroup(
                                                                "g1",
                                                                List.of(
                                                                        move(
                                                                                "c1",
                                                                                "AA1",
                                                                                "Building"))))));
        while (ended.isEmpty()) {
            Thread.sleep(1);
        }
        final Thread second =
                Thread.ofPlatform()
                        .start(
                                () ->
                                        outcomes.add(
                                                queue.submit(
                                                        new CommandGroup(
                                                                "g2",
                                                                List.of(
                                                                        move(
                                                                                "c2",
                                                                                "AB2",
                                                                                "Building"))))));
        while (second.isAlive() && second.getState() != Thread.State.WAITING) {
            Thread.sleep(1);
        }
        release.countDown();
        first.join(10_000);
        second.join(10_000);

        assertThat(outcomes)
                .as("both saves")
                .hasSize(2)
                .allSatisfy(each -> assertThat(each).isInstanceOf(CommandOutcome.Done.class));
        assertThat(ended).as("in the order they came").containsExactly("AA1", "AB2");
    }

    @Test
    void aRefusalOfTheFirstCommandWritesNothing() {
        // Harm: a group told as written in part when its first command was refused.
        final Recording store = new Recording();
        store.refuseAt = 0;
        store.refusal = new StoreException.NotSavable("AA1", "failed");
        final Command first = move("c1", "AA1", "Building");
        final Command second = new Command.Comment("c2", "AB2", "Why.");

        final CommandOutcome outcome =
                new DirectQueue(store).submit(new CommandGroup("g1", List.of(first, second)));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.done()).as("nothing written").isEmpty();
                            assertThat(refused.unsent()).as("unsent").containsExactly(second);
                        });
        assertThat(store.calls).as("one call").hasSize(1);
    }

    @Test
    void aGroupOfCommentsAloneIsDoneWithTheBoardHeld() {
        // Harm: a group whose calls answer no board told done with none.
        final Recording store = new Recording();

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1", List.of(new Command.Comment("c1", "AA1", "Seen."))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Done.class,
                        done ->
                                assertThat(done.board().revision().value())
                                        .as("the board the store holds")
                                        .isEqualTo("held"));
    }

    @Test
    void aWriteCommandWritesItsTargetAlone() {
        // Harm: one command writing several issues, so a refusal of it hides which issues stand.
        assertThatThrownBy(
                        () ->
                                new Command.Write(
                                        "c1",
                                        "AA1",
                                        new Writes(
                                                Map.of("AA1", "Building", "AB2", "Building"),
                                                Map.of()),
                                        SEEN,
                                        Recheck.none()))
                .as("two issues in one command")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new Command.Write(
                                        "c1",
                                        "AA1",
                                        new Writes(Map.of("AB2", "Building"), Map.of()),
                                        SEEN,
                                        Recheck.none()))
                .as("another issue than its target")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aGroupNamesEachCommandOnce() {
        // Harm: a refusal naming a command id two commands share, so the wrong one is held.
        assertThatThrownBy(
                        () ->
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                move("c1", "AB2", "Building"))))
                .as("one id twice")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CommandGroup("g1", List.of()))
                .as("no command")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOtherCommandsGoThroughTheirOwnCallsWithTheirArgumentsAndTellWhatTheyMade() {
        // Harm: a command written through the wrong call or with another's arguments, or a create
        // whose new items are not told, so the window cannot name them.
        final Recording store = new Recording();
        final Recheck rule = Recheck.none();
        final TextEdit text =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        "A title",
                        Map.of(TextEdit.Part.PLAN, "The plan."),
                        Set.of());
        final NewIdea idea = new NewIdea("An idea", "A gain", "A test", "Medium", List.of());
        final StoryFromIssues story =
                new StoryFromIssues("A story", "A gain", "A test", "High", List.of("AA1", "AB2"));
        final CommandGroup group =
                new CommandGroup(
                        "g1",
                        List.of(
                                new Command.SetText("c1", "AA1", text, SEEN, rule),
                                new Command.SetBlockers("c2", "AA1", List.of("AB2"), SEEN, rule),
                                new Command.SetStoryIssues(
                                        "c3", "ST1", List.of("AA1", "AB2"), SEEN, rule),
                                new Command.CreateIdea("c4", idea, SEEN, rule),
                                new Command.CreateStory("c5", story, SEEN, rule),
                                new Command.AddUnlisted("c6", "AC3", SEEN, rule)));

        final CommandOutcome outcome = new DirectQueue(store).submit(group);

        assertThat(store.calls)
                .as("one own call per command, in order")
                .containsExactly(
                        "setText",
                        "setBlockedBy",
                        "setStoryIssues",
                        "createIdea",
                        "createStoryFromIssues",
                        "addUnlistedIssue");
        assertThat(store.given)
                .as("each call's own arguments")
                .containsExactly(
                        List.of(SEEN, "AA1", text, rule),
                        List.of(SEEN, "AA1", List.of("AB2"), rule),
                        List.of(SEEN, "ST1", List.of("AA1", "AB2"), rule),
                        List.of(SEEN, idea, rule),
                        List.of(SEEN, story, rule),
                        List.of(SEEN, "AC3", rule));
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Done.class,
                        done -> {
                            assertThat(done.board())
                                    .as("the board after the last call")
                                    .isNotNull();
                            assertThat(done.board().revision().value()).isEqualTo("after-5");
                            assertThat(done.created())
                                    .as("what each create made, by its command")
                                    .isEqualTo(
                                            Map.of(
                                                    "c4",
                                                    new CommandOutcome.Created(
                                                            "ST7", List.of("AA7", "AB7")),
                                                    "c5",
                                                    new CommandOutcome.Created(
                                                            "ST8", List.of("AA1", "AB2")),
                                                    "c6",
                                                    new CommandOutcome.Created("AC3", List.of())));
                        });
    }

    @Test
    void blankCommandAndGroupIdsAreRefused() {
        // Harm: a command or a group with no name, which an outcome or a refusal cannot point at.
        assertThatThrownBy(() -> move(" ", "AA1", "Building"))
                .as("a blank command id")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CommandGroup(" ", List.of(move("c1", "AA1", "Building"))))
                .as("a blank group id")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anErrorFromAStoreCallEndsTheGroupRefusedAndMayHaveWritten() {
        // Harm: an Error escaping with earlier commands written and no outcome told, or the
        // command it hit told as having written nothing.
        final Recording store = new Recording();
        final Error error = new StackOverflowError("deep");
        store.refuseAt = 1;
        store.refusal = error;
        final Command first = move("c1", "AA1", "Building");
        final Command second = new Command.Comment("c2", "AB2", "Why.");
        final Command third = move("c3", "AC3", "Building");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).isEqualTo(second);
                            assertThat(refused.cause()).as("the Error kept").isSameAs(error);
                            assertThat(refused.mayHaveWritten()).as("may have written").isTrue();
                            assertThat(refused.done()).containsExactly(first);
                            assertThat(refused.unsent()).containsExactly(third);
                        });
    }

    @Test
    void onlyARefusalBeforeWritingSaysTheCommandWroteNothing() {
        // Harm: a command that wrote in part told as unwritten, so it is sent again and written
        // twice; or one refused before writing held for the owner account without need.
        final List<RuntimeException> before =
                List.of(
                        new StoreException.Changed(List.of("AA1")),
                        new StoreException.BasisIncomplete(List.of("AA1")),
                        new StoreException.StaleRevision("r2"),
                        new StoreException.NotSavable("AA1", "failed"),
                        new StoreException.NoForgeAccess("https://github.com", "issues"),
                        new StoreException.Busy("porelo-lib"));
        final List<RuntimeException> maybe =
                List.of(
                        new StoreException.PartlySaved("porelo-lib", List.of(), "failed"),
                        new StoreException.Unreachable("porelo-lib", "timed out"),
                        new IllegalStateException("failed after the write"));
        for (final RuntimeException cause : before) {
            assertThat(refusedBy(cause).mayHaveWritten()).as(cause.toString()).isFalse();
        }
        for (final RuntimeException cause : maybe) {
            assertThat(refusedBy(cause).mayHaveWritten()).as(cause.toString()).isTrue();
        }
    }

    private static CommandOutcome.Refused refusedBy(final RuntimeException cause) {
        final Recording store = new Recording();
        store.refuseAt = 0;
        store.refusal = cause;
        return (CommandOutcome.Refused)
                new DirectQueue(store)
                        .submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
    }

    @Test
    void aFailedLastReadStillTellsTheGroupDoneWithNoBoard() {
        // Harm: every command written but the caller told of a failure, so the group is sent again
        // and written twice.
        final Recording store = new Recording();
        store.boardFails = new StoreException.Unreachable("porelo-lib", "timed out");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1", List.of(new Command.Comment("c1", "AA1", "Seen."))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Done.class,
                        done -> assertThat(done.board()).as("no board: read again").isNull());
        assertThat(store.calls).as("the comment written once").containsExactly("comment");
    }

    @Test
    void consecutiveWritesMakeOneSaveWithTheFirstRecheck() {
        // Harm: one window move made as several saves, losing today's all or none, or the read set
        // judged by another command's rule than the first's.
        final Recording store = new Recording();
        final Recheck first =
                new Recheck(Set.of(Recheck.Need.BLOCKERS), Set.of("AA1"), dependencies -> {});
        final Command.Write one =
                new Command.Write(
                        "c1",
                        "AA1",
                        new Writes(Map.of("AA1", "Building"), Map.of()),
                        new Basis(Map.of("AA1", Version.of("v1"))),
                        first);
        final Command.Write two =
                new Command.Write(
                        "c2",
                        "AB2",
                        new Writes(Map.of("AB2", "Building"), Map.of()),
                        new Basis(Map.of("AB2", Version.of("v2"))),
                        Recheck.none());
        final Command.Write three =
                new Command.Write(
                        "c3",
                        "ST3",
                        new Writes(Map.of(), Map.of("ST3", "Building")),
                        new Basis(Map.of("ST3", Version.of("v3"))),
                        Recheck.none());

        final CommandOutcome outcome =
                new DirectQueue(store).submit(new CommandGroup("g1", List.of(one, two, three)));

        assertThat(store.calls).as("one save").containsExactly("save");
        assertThat(store.given.getFirst())
                .as("the joined basis, the joined writes and the first recheck")
                .isEqualTo(
                        List.of(
                                new Basis(
                                        Map.of(
                                                "AA1", Version.of("v1"),
                                                "AB2", Version.of("v2"),
                                                "ST3", Version.of("v3"))),
                                new Writes(
                                        Map.of("AA1", "Building", "AB2", "Building"),
                                        Map.of("ST3", "Building")),
                                first));
        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void aCommentBetweenWritesSplitsThemIntoTwoSavesAroundIt() {
        // Harm: a comment told before the move it explains, or after a later one.
        final Recording store = new Recording();
        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                new Command.Comment("c2", "AA1", "Why."),
                                                move("c3", "AB2", "Building"))));

        assertThat(store.calls).as("in order").containsExactly("save", "comment", "save");
        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void aRefusedFoldedSaveNamesItsFirstCommandAndCountsNoneOfItsRunDone() {
        // Harm: a run told written in part when its one save was refused whole, or a partly saved
        // run told as having written nothing.
        final Recording store = new Recording();
        store.refuseAt = 0;
        store.refusal = new StoreException.PartlySaved("porelo-lib", List.of(), "failed");
        final Command first = move("c1", "AA1", "Building");
        final Command second = move("c2", "AB2", "Building");
        final Command third = new Command.Comment("c3", "AB2", "Why.");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).isEqualTo(first);
                            assertThat(refused.mayHaveWritten()).isTrue();
                            assertThat(refused.done()).as("none of the run").isEmpty();
                            assertThat(refused.unsent()).containsExactly(second, third);
                        });
    }

    @Test
    void aWriteOfAnItemAnEarlierCommandOfTheGroupWroteIsJudgedOnTheVersionThatLeft() {
        // Harm: a story raised in the group of the list that raises it refused as changed, because
        // the list moved the version the group was judged on.
        final Story after =
                new Story(
                        "ST1",
                        "A story",
                        "Backlog",
                        "Low",
                        null,
                        List.of("AB1"),
                        "",
                        null,
                        true,
                        null,
                        List.of(),
                        Version.of("after-list"));
        final List<Basis> saved = new ArrayList<>();
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return new Board(
                                new Revision("held"),
                                new Workflow(List.of("Backlog"), List.of(), List.of()),
                                List.of(after),
                                List.of());
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public Board setStoryIssues(
                            final Basis basis,
                            final String story,
                            final List<String> issues,
                            final Recheck recheck) {
                        return board();
                    }

                    @Override
                    public Board save(
                            final Basis basis, final Writes writes, final Recheck recheck) {
                        saved.add(basis);
                        return board();
                    }
                };
        final Basis judged = new Basis(Map.of("ST1", Version.of("before")));

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                new Command.SetStoryIssues(
                                                        "c1",
                                                        "ST1",
                                                        List.of("AB1"),
                                                        judged,
                                                        Recheck.none()),
                                                new Command.Write(
                                                        "c2",
                                                        "ST1",
                                                        new Writes(
                                                                Map.of(),
                                                                Map.of(),
                                                                Map.of(),
                                                                Map.of("ST1", "High")),
                                                        judged,
                                                        Recheck.none()))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(saved)
                .singleElement()
                .satisfies(
                        basis ->
                                assertThat(basis.of("ST1"))
                                        .as("the version the list left")
                                        .isEqualTo(Version.of("after-list")));
    }

    /** A store whose stories' versions move with each write, as a tracker's do. */
    private static final class Moving implements PlanningStore {
        final Map<String, String> versions = new java.util.LinkedHashMap<>();
        int writes;

        /** Answers no board after a list write, as a store that returns none does. */
        boolean answersNothing;

        /** Another writer's change of a story, made right after the next write answered. */
        @Nullable String strangerAfterWrite;

        Moving(final String... stories) {
            for (final String story : stories) {
                versions.put(story, story + "@0");
            }
        }

        @Override
        public Board board() {
            return boardOf(Map.copyOf(versions));
        }

        private static Board boardOf(final Map<String, String> versions) {
            return new Board(
                    new Revision("r" + versions.hashCode()),
                    new Workflow(List.of("Backlog"), List.of(), List.of()),
                    versions.entrySet().stream()
                            .map(
                                    entry ->
                                            new Story(
                                                    entry.getKey(),
                                                    "A story",
                                                    "Backlog",
                                                    "Low",
                                                    null,
                                                    List.of(),
                                                    "",
                                                    null,
                                                    true,
                                                    null,
                                                    List.of(),
                                                    Version.of(entry.getValue())))
                            .toList(),
                    List.of());
        }

        @Override
        public Board refresh() {
            return board();
        }

        private Board wrote(final String... stories) {
            writes++;
            for (final String story : stories) {
                versions.put(story, story + "@" + writes);
            }
            final Board answered = board();
            final @Nullable String stranger = strangerAfterWrite;
            if (stranger != null) {
                strangerAfterWrite = null;
                versions.put(stranger, stranger + "@other");
            }
            return answered;
        }

        @Override
        public Board setStoryIssues(
                final Revision revision, final String story, final List<String> issues) {
            final Board answered = wrote(story);
            return answersNothing ? null : answered;
        }

        @Override
        public Board save(final Revision revision, final Writes writes) {
            return wrote(writes.priorities().keySet().toArray(new String[0]));
        }
    }

    private static Command.SetStoryIssues list(final String id, final String story) {
        return new Command.SetStoryIssues(
                id,
                story,
                List.of(),
                new Basis(Map.of(story, Version.of(story + "@0"))),
                Recheck.none());
    }

    private static Command.Write raise(final String id, final String story) {
        return new Command.Write(
                id,
                story,
                new Writes(Map.of(), Map.of(), Map.of(), Map.of(story, "High")),
                new Basis(Map.of(story, Version.of(story + "@0"))),
                Recheck.none());
    }

    @Test
    void
            everyLaterCommandOfAGroupIsJudgedOnTheVersionTheEarlierWriteAnsweredHoweverManyComeBefore() {
        // Harm: two writes in a row after a list joined into one save on the versions from before
        // the list, so the raise of the story the list changed is refused as changed.
        final Moving store = new Moving("ST2", "ST3");

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                list("c1", "ST2"),
                                                raise("c2", "ST3"),
                                                raise("c3", "ST2"))));

        assertThat(outcome)
                .as("the raise is not refused as changed")
                .isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.versions.get("ST2"))
                .as("the raise was written after the list")
                .isEqualTo("ST2@2");
    }

    @Test
    void aChangeByAnotherWriterBetweenTheTwoWritesIsRefusedAndNeverWrittenOver() {
        // Harm: the raise taking whatever version stands after the list, so a priority another
        // writer just set is lost.
        final Moving store = new Moving("ST2");
        store.strangerAfterWrite = "ST2";

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1", List.of(list("c1", "ST2"), raise("c2", "ST2"))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Refused.class);
        assertThat(((CommandOutcome.Refused) outcome).cause())
                .isInstanceOf(StoreException.Changed.class);
        assertThat(((CommandOutcome.Refused) outcome).done()).hasSize(1);
        assertThat(store.versions.get("ST2"))
                .as("the other writer's change stands")
                .isEqualTo("ST2@other");
    }

    @Test
    void aWriteThatAnsweredNoVersionLeavesTheNextCommandOnItsOwnBasis() {
        // Harm: a version read from the store after a write that answered none, taking a change
        // made meanwhile.
        final Moving store = new Moving("ST2");
        store.answersNothing = true;

        final CommandOutcome outcome =
                new DirectQueue(store)
                        .submit(
                                new CommandGroup(
                                        "g1", List.of(list("c1", "ST2"), raise("c2", "ST2"))));

        assertThat(outcome)
                .as("judged on its own, now stale")
                .isInstanceOf(CommandOutcome.Refused.class);
        final CommandOutcome.Refused refused = (CommandOutcome.Refused) outcome;
        assertThat(refused.done()).as("the list stands").hasSize(1);
        assertThat(refused.cause()).isInstanceOf(StoreException.Changed.class);
    }

    /**
     * A store holding one story and one issue, whose versions move with each write; another writer
     * can hang the issue under a story of its own between a fields write and the read after it,
     * which the board that write answers then shows.
     */
    private static final class Raced implements PlanningStore {
        String issueVersion = "AA1@0";
        String storyVersion = "ST1@0";

        /** The story the issue hangs under, as the tracker holds it. */
        @Nullable String parent;

        /** Whether the next fields write is raced by another writer's change of the issue. */
        boolean raced;

        /** Whether the store confirms a version a write answered as showing that write alone. */
        boolean confirms;

        final List<String> lists = new ArrayList<>();

        @Override
        public Board board() {
            return new Board(
                    new Revision(issueVersion + "/" + storyVersion),
                    new Workflow(List.of("Backlog"), List.of(), List.of()),
                    List.of(
                            new Story(
                                    "ST1",
                                    "A story",
                                    "Backlog",
                                    "Low",
                                    null,
                                    List.of(),
                                    "",
                                    null,
                                    true,
                                    null,
                                    List.of(),
                                    Version.of(storyVersion))),
                    List.of(
                            new Issue(
                                    "AA1",
                                    "porelo-lib",
                                    "An issue",
                                    "Backlog",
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
                                    Version.of(issueVersion),
                                    List.of())));
        }

        @Override
        public Board refresh() {
            return board();
        }

        @Override
        public Board setFields(final Revision revision, final String issue, final Fields fields) {
            issueVersion = "AA1@fields";
            if (raced) {
                parent = "ST9";
                issueVersion = "AA1@fields+ST9";
            }
            return board();
        }

        @Override
        public Board setStoryIssues(
                final Revision revision, final String story, final List<String> issues) {
            lists.add(story + "=" + issues);
            parent = story;
            issueVersion = issueVersion + "+" + story;
            storyVersion = storyVersion + "+list";
            return board();
        }

        @Override
        public boolean showsWriteAlone(final String id, final Version version) {
            return confirms;
        }
    }

    private static CommandGroup sizedThenListed() {
        final Basis seen = new Basis(Map.of("AA1", Version.of("AA1@0")));
        return new CommandGroup(
                "g1",
                List.of(
                        new Command.SetFields(
                                "c1",
                                "AA1",
                                new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null),
                                seen,
                                Recheck.none()),
                        new Command.SetStoryIssues(
                                "c2",
                                "ST1",
                                List.of("AA1"),
                                seen.with("ST1", Version.of("ST1@0")),
                                Recheck.none())));
    }

    @Test
    void aListGainingAnIssueAnotherWriterChangedRightAfterTheGroupsFieldsWriteIsRefused() {
        // Harm: a story list put on a version the store read after the group's fields write, which
        // already carries another writer's change of the issue, so the issue's parent that writer
        // set is written over without a word.
        final Raced store = new Raced();
        store.raced = true;

        final CommandOutcome outcome = new DirectQueue(store).submit(sizedThenListed());

        assertThat(outcome)
                .as("the list is refused")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.cause())
                                    .as("as changed")
                                    .isInstanceOf(StoreException.Changed.class);
                            assertThat(refused.done())
                                    .as("the fields write stands")
                                    .extracting(Command::id)
                                    .containsExactly("c1");
                        });
        assertThat(store.lists).as("no list written").isEmpty();
        assertThat(store.parent).as("the other writer's story stands").isEqualTo("ST9");
    }

    @Test
    void aListGainingAnIssueIsWrittenOnTheVersionAConfirmedFieldsWriteLeft() {
        // Harm: a story list after the group's own fields write of an issue it gains refused as
        // changed, though nobody else changed the issue.
        final Raced store = new Raced();
        store.confirms = true;

        final CommandOutcome outcome = new DirectQueue(store).submit(sizedThenListed());

        assertThat(outcome).as("both written").isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.lists).as("the list written").containsExactly("ST1=[AA1]");
    }
}
