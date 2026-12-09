package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.WrittenTogether;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The tracker's store as it is opened for a project, its board reached through the adapter. */
class TrackerStoreOverAdapterTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final String FORGE = "https://github.com";

    private static final String OWNER = "example-org";

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final String OWN = FORGE + "/" + OWNER + "/example-project";

    private static final String LIB = FORGE + "/" + OWNER + "/example-lib";

    private static final String STORY = OWN + "#1";

    private static final String ISSUE = LIB + "#3";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished", "Rejected"),
                    List.of(
                            new Workflow.Phase(
                                    "All", List.of("Idea", "Backlog", "Finished", "Rejected"))),
                    List.of("Finished", "Rejected"));

    private final FakeIssues fake = new FakeIssues();

    /** The access the person's vault gives, or null while it holds none for the tracker. */
    private @Nullable StoreException noAccess;

    private final TokenSource tokens =
            origin -> {
                final StoreException refused = noAccess;
                if (refused != null) {
                    throw refused;
                }
                return TOKEN;
            };

    private final IssuesStoreOpener opener =
            new IssuesStoreOpener(
                    tokens,
                    name -> fake,
                    (issues, access, board, states) ->
                            new IssuesBoardReader(issues, access, board, states),
                    (issues, access, board, touched, repositoryScope) ->
                            new IssuesBoardWriter(issues, access, board, touched, repositoryScope),
                    Duration.ofSeconds(2));

    private static TrackedProject project() {
        return new TrackedProject(
                URI.create(FORGE),
                OWNER,
                IssuesStoreOpener.KIND,
                "7",
                ProjectRepository.named(List.of("example-project", "example-lib")),
                WORKFLOW,
                new Work(Map.of(), List.of()),
                "c0ffee0",
                states -> states.isEmpty() ? null : states.get(0),
                "github",
                BOARD);
    }

    /** The board with every field the store uses, one story and one issue under it. */
    private void board() {
        final FakeIssues.BoardBuilder board =
                fake.board(BOARD)
                        .field(
                                FieldNames.STATUS,
                                BoardField.Kind.SELECT,
                                WORKFLOW.states().toArray(String[]::new))
                        .field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                        .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual")
                        .field(
                                FieldNames.PRIORITY,
                                BoardField.Kind.SELECT,
                                "Urgent",
                                "High",
                                "Medium",
                                "Low")
                        .field(
                                FieldNames.SIZE,
                                BoardField.Kind.SELECT,
                                IssueMapping.SIZES.toArray(String[]::new));
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            board.field(number, BoardField.Kind.NUMBER);
        }
        board.issue(STORY)
                .type(IssueMapping.STORY_TYPE)
                .title("The story")
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "M");
        board.issue(ISSUE)
                .title("The issue")
                .field(FieldNames.STATUS, "Idea")
                .field(FieldNames.SIZE, "S")
                .parent(STORY);
    }

    private PlanningStore store() {
        final TrackedProject project = project();
        return opener.open(project, () -> project);
    }

    private static Writes move(final String to) {
        return new Writes(Map.of("example-lib#3", to), Map.of());
    }

    private static String state(final Board board) {
        return board.issue("example-lib#3").map(Issue::state).orElseThrow();
    }

    @Test
    void filesThatNameAnotherOwnerThanTheProjectOpenAreRefusedAsAnotherStore() {
        // Harm: the reader follows the files to another owner's repositories while the writer
        // still writes and checks the repositories of the owner the store was opened with.
        board();
        final TrackedProject opened = project();
        final java.util.concurrent.atomic.AtomicReference<TrackedProject> files =
                new java.util.concurrent.atomic.AtomicReference<>(opened);
        final PlanningStore store = opener.open(opened, files::get);
        store.board();
        files.set(
                new TrackedProject(
                        opened.forge(),
                        "another-org",
                        opened.kind(),
                        opened.project(),
                        opened.repositories(),
                        opened.workflow(),
                        opened.work(),
                        opened.filesCommit(),
                        opened.storyStates(),
                        opened.adapter(),
                        opened.board()));

        assertThatThrownBy(store::poll)
                .as("a poll under files naming another owner")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("another adapter, board or project");
    }

    @Test
    void aMoveIsWrittenOnceAndTheBoardShowsIt() {
        // Harm: a move answered as saved that the tracker never holds, or written twice.
        board();
        final PlanningStore store = store();
        final Board read = store.board();

        store.save(read.revision(), move("Backlog"));

        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE)).as("one board write").isEqualTo(1);
        assertThat(fake.current(ISSUE).fields())
                .as("the tracker holds the move")
                .containsEntry(FieldNames.STATUS, "Backlog");
        assertThat(state(store.board())).as("the board shows the move").isEqualTo("Backlog");
    }

    @Test
    void theLookAfterASaveMovesTheTokenSoTheNextLookAsksFromTheBoardItHolds() {
        // Harm: after each save the next look names a token older than the board held; a tracker
        // that keeps no copy for that token answers the whole board, and every write is followed
        // by a whole read of the person's board.
        board();
        final List<@Nullable String> sent = new ArrayList<>();
        final List<String> answered = new ArrayList<>();
        final org.fuin.porelo.issues.api.IssuesReader deltas =
                (org.fuin.porelo.issues.api.IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                org.fuin.porelo.issues.api.IssuesReader.class.getClassLoader(),
                                new Class<?>[] {org.fuin.porelo.issues.api.IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    final Object answer;
                                    try {
                                        answer = method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                    if (!(answer
                                                    instanceof
                                                    final org.fuin.porelo.issues.api.IssuePage page)
                                            || arguments[2]
                                                    != org.fuin.porelo.issues.api.BoardSide.BOARD
                                            || arguments[4] != null) {
                                        return answer;
                                    }
                                    final String since = (String) arguments[5];
                                    sent.add(since);
                                    if (since == null || page.unchanged()) {
                                        return answer;
                                    }
                                    // The tracker answers a look as a delta of every issue on it.
                                    answered.add(page.changes());
                                    return new org.fuin.porelo.issues.api.IssuePage(
                                            page.issues(),
                                            null,
                                            false,
                                            true,
                                            List.of(),
                                            page.changes(),
                                            null);
                                });
        final TrackedProject project = project();
        final PlanningStore store =
                new IssuesStoreOpener(
                                tokens,
                                name -> deltas,
                                (issues, access, board, states) ->
                                        new IssuesBoardReader(issues, access, board, states),
                                (issues, access, board, touched, repositoryScope) ->
                                        new IssuesBoardWriter(
                                                issues, access, board, touched, repositoryScope),
                                Duration.ofSeconds(2))
                        .open(project, () -> project);
        final Board read = store.board();
        store.save(read.revision(), move("Backlog"));
        assertThat(answered).as("the tokens the tracker answered the save's look with").hasSize(1);

        store.poll();

        assertThat(sent.getLast())
                .as("the token the next look names")
                .isEqualTo(answered.getFirst());
        assertThat(sent.stream().filter(Objects::isNull).count())
                .as("whole reads of the board")
                .isEqualTo(1);
    }

    @Test
    void aDeltaThatLagsBehindASaveShowsTheSaveNotTheOldState() {
        // Harm: right after a save GitHub's list may still show the item as it was; a delta laid
        // on the board then shows the person's move undone although the tracker holds it.
        board();
        final java.util.concurrent.atomic.AtomicReference<
                        org.fuin.porelo.issues.api.@Nullable TrackerIssue>
                before = new java.util.concurrent.atomic.AtomicReference<>();
        final org.fuin.porelo.issues.api.IssuesReader lagging =
                (org.fuin.porelo.issues.api.IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                org.fuin.porelo.issues.api.IssuesReader.class.getClassLoader(),
                                new Class<?>[] {org.fuin.porelo.issues.api.IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    final Object answer;
                                    try {
                                        answer = method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                    if (!method.getName().equals("board")
                                            || arguments[2]
                                                    != org.fuin.porelo.issues.api.BoardSide.BOARD
                                            || arguments[4] != null
                                            || !(answer
                                                    instanceof
                                                    final org.fuin.porelo.issues.api.IssuePage
                                                            page)) {
                                        return answer;
                                    }
                                    if (arguments[5] == null) {
                                        page.issues().stream()
                                                .filter(issue -> issue.reference().equals(ISSUE))
                                                .findFirst()
                                                .ifPresent(
                                                        issue -> before.compareAndSet(null, issue));
                                        return answer;
                                    }
                                    if (page.unchanged()) {
                                        return answer;
                                    }
                                    // GitHub's list still shows the issue as it was before the
                                    // save.
                                    return new org.fuin.porelo.issues.api.IssuePage(
                                            page.issues().stream()
                                                    .map(
                                                            issue ->
                                                                    issue.reference().equals(ISSUE)
                                                                            ? Objects
                                                                                    .requireNonNull(
                                                                                            before
                                                                                                    .get())
                                                                            : issue)
                                                    .toList(),
                                            null,
                                            false,
                                            true,
                                            List.of(),
                                            page.changes(),
                                            null);
                                });
        final TrackedProject project = project();
        final PlanningStore store =
                new IssuesStoreOpener(
                                tokens,
                                name -> lagging,
                                (issues, access, board, states) ->
                                        new IssuesBoardReader(issues, access, board, states),
                                (issues, access, board, touched, repositoryScope) ->
                                        new IssuesBoardWriter(
                                                issues, access, board, touched, repositoryScope),
                                Duration.ofSeconds(2))
                        .open(project, () -> project);
        final Board read = store.board();

        store.save(read.revision(), move("Backlog"));

        assertThat(state(store.board())).as("the issue right after the save").isEqualTo("Backlog");
        assertThat(state(store.poll())).as("the issue after the next look").isEqualTo("Backlog");
    }

    @Test
    void aLookThatASaveOvertakesIsNotFollowedByAWholeRead() {
        // Harm: a poll whose look a save overtakes reads the person's whole board, so on a board
        // written to often nearly every poll is a whole read.
        board();
        final List<@Nullable String> sent = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<@Nullable Runnable> duringLook =
                new java.util.concurrent.atomic.AtomicReference<>();
        final org.fuin.porelo.issues.api.IssuesReader deltas =
                (org.fuin.porelo.issues.api.IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                org.fuin.porelo.issues.api.IssuesReader.class.getClassLoader(),
                                new Class<?>[] {org.fuin.porelo.issues.api.IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    final boolean look =
                                            method.getName().equals("board")
                                                    && arguments[2]
                                                            == org.fuin.porelo.issues.api.BoardSide
                                                                    .BOARD
                                                    && arguments[4] == null;
                                    final Object answer;
                                    try {
                                        answer = method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                    if (!look
                                            || !(answer
                                                    instanceof
                                                    final org.fuin.porelo.issues.api.IssuePage
                                                            page)) {
                                        return answer;
                                    }
                                    final String since = (String) arguments[5];
                                    sent.add(since);
                                    if (since == null || page.unchanged()) {
                                        return answer;
                                    }
                                    // A save lands while the tracker answers this look.
                                    final Runnable save = duringLook.getAndSet(null);
                                    if (save != null) {
                                        save.run();
                                    }
                                    return new org.fuin.porelo.issues.api.IssuePage(
                                            page.issues(),
                                            null,
                                            false,
                                            true,
                                            List.of(),
                                            page.changes(),
                                            null);
                                });
        final TrackedProject project = project();
        final PlanningStore store =
                new IssuesStoreOpener(
                                tokens,
                                name -> deltas,
                                (issues, access, board, states) ->
                                        new IssuesBoardReader(issues, access, board, states),
                                (issues, access, board, touched, repositoryScope) ->
                                        new IssuesBoardWriter(
                                                issues, access, board, touched, repositoryScope),
                                Duration.ofSeconds(2))
                        .open(project, () -> project);
        store.board();
        fake.board(BOARD).issue(STORY).title("Retitled by a person");
        duringLook.set(() -> store.save(store.board().revision(), move("Finished")));

        final Board polled = store.poll();

        assertThat(sent.stream().filter(Objects::isNull).count())
                .as("whole reads of the board")
                .isEqualTo(1);
        assertThat(state(polled)).as("the issue as the poll serves it").isEqualTo("Finished");
    }

    @Test
    void aSaveTheTrackerRefusesBeforeWritingWritesNothingAndIsWrittenWhenSentAgain() {
        // Harm: a save refused before anything was written answered as partly made, so the person
        // cannot send it again, or the refusal leaves the store unable to write it at all.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        fake.failNext(FakeIssues.Fn.BOARD_WRITE, ForgeIssuesRefused.conflict("v-now"));

        assertThatThrownBy(() -> store.save(read.revision(), move("Backlog")))
                .as("the save the tracker refused as changed")
                .isInstanceOf(StoreException.class)
                .isNotInstanceOf(StoreException.PartlySaved.class);
        assertThat(fake.current(ISSUE).fields())
                .as("nothing written")
                .containsEntry(FieldNames.STATUS, "Idea");

        store.save(store.board().revision(), move("Backlog"));

        assertThat(fake.current(ISSUE).fields())
                .as("the save sent again is written")
                .containsEntry(FieldNames.STATUS, "Backlog");
    }

    @Test
    void aFieldTheTrackerWillNotHoldIsNotSavableAndNothingIsWritten() {
        // Harm: a refused field answered as a save partly made, or as a tracker out of reach.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        fake.failNext(
                FakeIssues.Fn.BOARD_WRITE, ForgeIssuesRefused.refused(FieldNames.STATUS, null));

        assertThatThrownBy(() -> store.save(read.revision(), move("Backlog")))
                .as("the save the tracker refused")
                .isInstanceOf(StoreException.NotSavable.class);
        assertThat(fake.current(ISSUE).fields())
                .as("nothing written")
                .containsEntry(FieldNames.STATUS, "Idea");
    }

    @Test
    void aSaveWithoutAKnownOutcomeIsPartlySavedAndNeverSentAgainByTheStore() {
        // Harm: a write the tracker may have made sent a second time by the store on its own, or
        // answered as refused so the person sends it again.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        fake.unknownAfterWrite(FakeIssues.Fn.BOARD_WRITE);

        assertThatThrownBy(() -> store.save(read.revision(), move("Backlog")))
                .as("a save whose outcome the tracker did not tell")
                .isInstanceOf(StoreException.PartlySaved.class);

        assertThat(fake.current(ISSUE).fields())
                .as("the tracker made the write it did not tell")
                .containsEntry(FieldNames.STATUS, "Backlog");
        store.board();
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE))
                .as("the write sent once, never again by the store")
                .isEqualTo(1);
    }

    @Test
    void aProjectWithoutTheCredentialIsRefusedWithItsReason() {
        // Harm: a project the person holds no access for answered as an empty board or a tracker
        // out of reach, so the person never learns to sign in.
        board();
        noAccess = new StoreException.NoForgeAccess(FORGE, null);
        final PlanningStore store = store();

        assertThatThrownBy(store::board)
                .as("the board without access")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThat(fake.calls()).as("the tracker asked nothing").isZero();
    }

    @Test
    void aCredentialTheTrackerRefusesIsNoAccess() {
        // Harm: a refused login answered as a tracker out of reach, so the person retries forever.
        board();
        fake.failNext(
                FakeIssues.Fn.BOARD,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED));
        final PlanningStore store = store();

        assertThatThrownBy(store::board)
                .as("the board read with a refused login")
                .isInstanceOf(StoreException.NoForgeAccess.class);
    }

    private static List<String> offered(final Board board) {
        return board.unlisted().stream().map(UnlistedIssue::id).toList();
    }

    @Test
    void anIssueSaysSinceWhenItsStatusValueWasChangedAndNothingElseDatesIt() {
        // Harm: an issue is dated by the time it was read or by another field's change, so a
        // question of how long it waits in its state is answered from a guess.
        board();
        final Instant since =
                Instant.parse(
                        Objects.requireNonNull(fake.current(ISSUE).fieldsSet().get("Status")));
        fake.board(BOARD).issue(ISSUE).title("Retitled later");

        final Board board = store().board();

        assertThat(board.issue("example-lib#3").map(Issue::stateSince))
                .as("dated by its Status value alone")
                .contains(since);
    }

    @Test
    void theAddedIssueStandsOnTheBoardInTheFirstStateAndIsOfferedNoLonger() {
        // Harm: the add was answered as saved, yet the board read after it still offered the
        // issue, so the person added it twice, or showed it in no list at all.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        assertThat(offered(before)).as("offered before").containsExactly("example-lib#6");

        final Board after = store.addUnlistedIssue(before.revision(), "example-lib#6");

        assertThat(after.issue("example-lib#6"))
                .as("the added issue on the board")
                .get()
                .extracting(Issue::state, Issue::worker)
                .containsExactly("Idea", Worker.MANUAL);
        assertThat(offered(after)).as("offered after").isEmpty();
        assertThat(fake.log().stream().filter(call -> call.fn().write()))
                .as("one board write")
                .extracting(FakeIssues.Call::fn)
                .containsExactly(FakeIssues.Fn.BOARD_WRITE);
    }

    @Test
    void anAddAgainstABoardALookMovedIsRefusedBeforeAnyWrite() {
        // Harm: a look between the caller's check and the save moved the board, and the add went
        // ahead on it, writing over what a person changed at the tracker since.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final TrackerStore store = (TrackerStore) store();
        final Board before = store.board();
        fake.board(BOARD).issue(ISSUE).title("Retitled at the tracker");
        store.refresh();

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("an add against the board before the look")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void anIssueTheTrackerNoLongerGivesLeavesTheOfferAtOnce() {
        // Harm: the add was refused as no longer offered, yet the board kept offering the issue
        // with an Add that is refused at every click until the next whole read.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        // Closed meanwhile: the tracker no longer lists it among the open issues nor reads it.
        fake.repositoryIssue(LIB + "#6").state("closed");
        fake.failNext(
                FakeIssues.Fn.ISSUE,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_ISSUE));

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("an add of an issue the tracker no longer gives")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(offered(store.board())).as("offered after the refusal").isEmpty();
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    /** Reads the board and adds the issue it offers, answering the store. */
    private PlanningStore added(final String id) {
        final PlanningStore store = store();
        store.addUnlistedIssue(store.board().revision(), id);
        return store;
    }

    @Test
    void aStoryTypedOutsideTheOwnRepositoryIsNotOfferedAndItsAddIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added, then the board shows it only as a warned issue no work starts
        // on, as a story outside the own repository, while the window is told it was added.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand").type(IssueMapping.STORY_TYPE);
        final PlanningStore store = store();
        final Board before = store.board();
        assertThat(offered(before)).as("not offered").isEmpty();

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("a story the board cannot hold")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void aStoryTypedInTheOwnRepositoryIsAddedWithoutAStatusSoItFollowsItsIssues() {
        // Harm: a story made by hand is added as an issue held in Idea, never following its
        // issues.
        board();
        fake.repositoryIssue(OWN + "#6").title("Made by hand").type(IssueMapping.STORY_TYPE);

        added("example-project#6");

        assertThat(fake.onBoard(BOARD, OWN + "#6")).as("on the board").isTrue();
        assertThat(fake.current(OWN + "#6").fields())
                .as("a story's state follows its issues")
                .doesNotContainKey(FieldNames.STATUS);
    }

    @Test
    void anIssueAPersonPutOnTheBoardMeanwhileIsRefusedAndItsValuesKept() {
        // Harm: a person put the issue on the board and moved it on since the planner's read; the
        // add wrote Idea, a Priority and a Rank over the person's values.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        fake.board(BOARD).issue(LIB + "#6").field(FieldNames.STATUS, "Backlog");
        final int writes = fake.writeCalls();

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("an issue on the board already")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.current(LIB + "#6").fields())
                .as("the person's values kept")
                .containsEntry(FieldNames.STATUS, "Backlog")
                .doesNotContainKeys(FieldNames.RANK, FieldNames.WORKER);
        assertThat(fake.writeCalls()).as("nothing written").isEqualTo(writes);
    }

    @Test
    void anIssueClosedSinceTheOfferIsRefusedBeforeAnyWrite() {
        // Harm: an offer kept from an earlier list adds a closed issue in an open state.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        fake.repositoryIssue(LIB + "#6").state("closed");

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("a closed issue")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void anAddWithoutAKnownOutcomeIsPartlySaved() {
        // Harm: an add the tracker may have made answered as refused, so the person adds it again.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        fake.unknownWithoutWrite(FakeIssues.Fn.BOARD_WRITE);

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("an add the tracker did not answer")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE)).as("sent once").isEqualTo(1);
    }

    /** A move of the issue to Backlog whose rule walks its blockers, against the board given. */
    private static Board moveJudged(final PlanningStore store, final Board board) {
        return store.save(
                Basis.of(board),
                move("Backlog"),
                new Recheck(
                        Set.of(Recheck.Need.BLOCKERS),
                        Set.of("example-lib#3"),
                        dependencies -> {}));
    }

    @Test
    void aJudgedMoveReadsItsIssueOnceBeforeItWrites() {
        // Harm: every move waits on the tracker twice for the same issue before it writes.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        final int before = fake.log().size();

        moveJudged(store, board);

        final List<FakeIssues.Fn> calls =
                fake.log().subList(before, fake.log().size()).stream()
                        .map(FakeIssues.Call::fn)
                        .toList();
        assertThat(calls.subList(0, calls.indexOf(FakeIssues.Fn.BOARD_WRITE)))
                .as("the tracker's calls before the write")
                .containsOnlyOnce(FakeIssues.Fn.ISSUE);
    }

    @Test
    void aJudgedMoveOfAnIssueChangedSinceItWasSeenIsRefusedByTheRecheckRead() {
        // Harm: a move judged by the rule's read writes over a state another client set since.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        fake.board(BOARD).issue(ISSUE).field(FieldNames.STATUS, "Finished");

        assertThatThrownBy(() -> moveJudged(store, board))
                .as("a move of an issue another client finished since")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void aCreateTheTrackerDoesNotAnswerKeepsTheBoardAndReadsNothingAgain() {
        // Harm: one failed call that makes an issue drops the board, and every call after it
        // waits behind a whole read of the project.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        fake.failNext(
                FakeIssues.Fn.CREATE,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE));
        final int reads = fake.calls(FakeIssues.Fn.BOARD);

        assertThatThrownBy(
                        () ->
                                store.createIssue(
                                        board.revision(),
                                        new NewIssue(
                                                "example-project",
                                                "New",
                                                "A body",
                                                null,
                                                Worker.AGENT,
                                                null,
                                                null,
                                                null,
                                                null)))
                .as("a create the tracker did not take")
                .isInstanceOf(StoreException.class);

        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("the issue asked to be made").isOne();
        assertThat(store.board().revision()).as("the board held").isEqualTo(board.revision());
        assertThat(fake.calls(FakeIssues.Fn.BOARD)).as("no board read again").isEqualTo(reads);
    }

    @Test
    void anItemChangedAtTheTrackerIsReadAnewOnRequest() {
        // Harm: an agent that changed an issue by hand at the tracker waits for the next poll
        // before the board shows it.
        board();
        final PlanningStore store = store();
        final Board before = store.board();
        fake.board(BOARD).issue(ISSUE).title("Changed by hand");

        final Board read = store.refreshItem("example-lib#3");

        assertThat(read.issue("example-lib#3").map(Issue::title))
                .as("the item as the tracker holds it now")
                .contains("Changed by hand");
        assertThat(read.revision()).as("a new revision").isNotEqualTo(before.revision());
        assertThat(store.board().issue("example-lib#3").map(Issue::title))
                .as("the board held")
                .contains("Changed by hand");
    }

    @Test
    void aStoryIsReadAnewWithItsIssues() {
        // Harm: a story read anew alone keeps its issues as they stood, so its derived state and
        // its card disagree with the tracker.
        board();
        final PlanningStore store = store();
        store.board();
        fake.board(BOARD).issue(ISSUE).title("Changed by hand");

        final Board read = store.refreshItem("example-project#1");

        assertThat(read.issue("example-lib#3").map(Issue::title))
                .as("its issue as the tracker holds it now")
                .contains("Changed by hand");
    }

    @Test
    void anItemTheBoardDoesNotHoldAnswersNoSuchIssueWithoutAskingTheTracker() {
        // Harm: an id the board lacks sends a call to the tracker for nothing.
        board();
        final PlanningStore store = store();
        store.board();
        final int calls = fake.calls();

        assertThatThrownBy(() -> store.refreshItem("example-project#9"))
                .as("an id the board lacks")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(fake.calls()).as("the tracker not asked").isEqualTo(calls);
    }

    @Test
    void anItemArchivedAtTheTrackerLeavesTheBoardAtTheNextRead() {
        // Harm: an archived item stays on the board as if it stood.
        board();
        final PlanningStore store = store();
        assertThat(store.board().issue("example-lib#3")).as("on the board").isPresent();
        fake.board(BOARD).issue(ISSUE).archived(true);

        assertThat(store.refresh().issue("example-lib#3")).as("after the read").isEmpty();
    }

    @Test
    void anIssuePutUnderAStoryByHandIsReadAnewInsideTheStory() {
        // Harm: an issue put under a story at the tracker and read anew alone stays outside the
        // story, since the story, which lists it, was not read again with it.
        board();
        fake.board(BOARD).issue(LIB + "#4").title("Another").field(FieldNames.STATUS, "Idea");
        final PlanningStore store = store();
        assertThat(store.board().story("example-project#1").orElseThrow().issues())
                .as("the story holds one issue")
                .containsExactly("example-lib#3");
        fake.board(BOARD).issue(LIB + "#4").parent(STORY);

        final Board read = store.refreshItem("example-lib#4");

        assertThat(read.story("example-project#1").orElseThrow().issues())
                .as("the story now holds the issue")
                .containsExactlyInAnyOrder("example-lib#3", "example-lib#4");
    }

    private static final Writes.Reason BUILT = new Writes.Reason("Finished", "Built as asked.");

    /** A close of the issue with its reason, whose rule walks its blockers. */
    private static Board closeJudged(final PlanningStore store, final Board board) {
        return store.save(
                Basis.of(board),
                new Writes(
                        Map.of("example-lib#3", "Finished"),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of("example-lib#3", BUILT),
                        Map.of()),
                new Recheck(
                        Set.of(Recheck.Need.BLOCKERS),
                        Set.of("example-lib#3"),
                        dependencies -> {}));
    }

    @Test
    void aCloseWithAReasonKeepsTheReasonAsOneComment() {
        // Harm: the person's reason for a close is lost, or kept twice.
        board();
        final PlanningStore store = store();

        closeJudged(store, store.board());

        assertThat(fake.calls(FakeIssues.Fn.COMMENT)).as("the reason kept once").isOne();
        assertThat(fake.current(ISSUE).state()).as("closed").isNotEqualTo("open");
    }

    @Test
    void aCloseWhoseReasonStandsAlreadyWritesNoSecondComment() {
        // Harm: a close tried again after a partial save keeps the person's reason twice.
        board();
        fake.comment(new ForgeAccess(FORGE, TOKEN), ISSUE, ClosingComment.write(BUILT));
        final int comments = fake.calls(FakeIssues.Fn.COMMENT);
        final PlanningStore store = store();

        closeJudged(store, store.board());

        assertThat(fake.calls(FakeIssues.Fn.COMMENT))
                .as("no second comment written")
                .isEqualTo(comments);
        assertThat(fake.current(ISSUE).state()).as("closed").isNotEqualTo("open");
    }

    @Test
    void aSaveWhoseReadAfterItsWritesFailsKeepsTheBoardNamingWhatItWrote() {
        // Harm: a board that lacks what the save wrote is served as current, or a whole read of
        // the project for one lost answer.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        fake.failReadsAfterNextWrite(
                FakeIssues.Fn.BOARD_ISSUES,
                2,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE));

        assertThatThrownBy(() -> store.save(read.revision(), move("Backlog")))
                .as("a save whose read after its writes fails")
                .isInstanceOf(StoreException.class);

        assertThat(fake.current(ISSUE).fields())
                .as("the write made")
                .containsEntry(FieldNames.STATUS, "Backlog");
        assertThat(store.board().faults())
                .as("the board's fault naming the issue written and not read again")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .startsWith(TrackerStore.UNREAD_SAVED)
                                        .contains("example-lib#3"));
    }

    @Test
    void aCreateWhoseReadAfterItFailsKeepsTheBoardAndShowsTheIssueOnceReadAgain() {
        // Harm: a create whose first read after it fails drops the board, and the issue made is
        // missing until a whole read ends, or is made again.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        fake.failReadsAfterNextWrite(
                FakeIssues.Fn.BOARD,
                2,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE));

        assertThatThrownBy(
                        () ->
                                store.createIssue(
                                        board.revision(),
                                        new NewIssue(
                                                "example-project",
                                                "New",
                                                "A body",
                                                null,
                                                Worker.AGENT,
                                                null,
                                                null,
                                                null,
                                                null)))
                .as("a create whose read after it fails")
                .isInstanceOf(StoreException.PartlySaved.class)
                .hasMessageContaining("example-project#");

        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("made once").isOne();
        assertThat(store.board().issues())
                .as("the issue made shows once read again")
                .extracting(Issue::title)
                .contains("New");
    }

    /** Each issue on the board moved into the state given, by a command of its own. */
    private static List<Command.Write> eachInto(final Board board, final String state) {
        final Basis seen = Basis.of(board);
        final List<Command.Write> writes = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            writes.add(
                    new Command.Write(
                            "g1/" + writes.size(),
                            issue.id(),
                            new Writes(Map.of(issue.id(), state), Map.of()),
                            Basis.none()
                                    .with(issue.id(), Objects.requireNonNull(seen.of(issue.id()))),
                            Recheck.none()));
        }
        return writes;
    }

    @Test
    void oneIssueChangedSinceIsRefusedByItselfWithThoseBeforeItWrittenAndNoneAfterSent() {
        // Harm: one moved issue refusing the whole batch though the others stand as judged, or
        // the commands after a conflict written although the owner account decides first.
        board();
        fake.board(BOARD).issue(LIB + "#4").title("Four").field(FieldNames.STATUS, "Idea");
        fake.board(BOARD).issue(LIB + "#5").title("Five").field(FieldNames.STATUS, "Idea");
        final PlanningStore store = store();
        final Board board = store.board();
        final List<Command.Write> writes = eachInto(board, "Backlog");
        assertThat(writes)
                .as("the issues in the board's order")
                .extracting(Command.Write::target)
                .containsExactly("example-lib#3", "example-lib#4", "example-lib#5");
        store.judge(new CommandGroup("g1", List.<Command>copyOf(writes)));
        fake.board(BOARD).issue(LIB + "#4").field(FieldNames.STATUS, "Finished");

        final WrittenTogether result = store.writeTogether(writes);

        assertThat(result.failed()).as("no failure of the whole").isNull();
        assertThat(result.written()).as("the first written, then the conflict").hasSize(2);
        assertThat(result.written().get(0)).isInstanceOf(Written.Done.class);
        assertThat(result.written().get(1)).isInstanceOf(Written.Conflict.class);
        assertThat(
                        List.of(
                                fake.current(ISSUE).fields().get(FieldNames.STATUS),
                                fake.current(LIB + "#4").fields().get(FieldNames.STATUS),
                                fake.current(LIB + "#5").fields().get(FieldNames.STATUS)))
                .as("the first written, the moved one and the one after it not")
                .containsExactly("Backlog", "Finished", "Idea");
    }

    @Test
    void aCloseWithAReasonReadsItsCommentsBeforeTheReadItIsJudgedBy() {
        // Harm: an edit made at the tracker while the save reads the reason's comments lands after
        // the version check and is written over.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        final int before = fake.log().size();

        closeJudged(store, board);

        final List<FakeIssues.Fn> calls =
                fake.log().subList(before, fake.log().size()).stream()
                        .map(FakeIssues.Call::fn)
                        .toList();
        final int firstWrite =
                IntStream.range(0, calls.size())
                        .filter(at -> calls.get(at).write())
                        .findFirst()
                        .orElseThrow();
        final List<FakeIssues.Fn> reads = calls.subList(0, firstWrite);
        assertThat(reads)
                .as("the reason's comments read before the first write")
                .contains(FakeIssues.Fn.COMMENTS);
        assertThat(reads.lastIndexOf(FakeIssues.Fn.ISSUE))
                .as("the target's read after the comments' read")
                .isGreaterThan(reads.indexOf(FakeIssues.Fn.COMMENTS));
    }

    /** The add of the issue offered, against the board read now, refused before any write. */
    private void refusedBeforeAnyWrite(final String id, final String words) {
        final PlanningStore store = store();
        final Board before = store.board();
        assertThat(offered(before)).as("offered").contains(id);

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), id))
                .as("an add the board cannot hold")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(words);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void anUnlistedIssueKeepsThePriorityAPersonChose() {
        // Harm: adding an issue overwrites the priority a person already chose outside the board.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand").field(FieldNames.PRIORITY, "Urgent");

        added("example-lib#6");

        assertThat(fake.current(LIB + "#6").fields())
                .as("its own priority kept, the first state given")
                .containsEntry(FieldNames.PRIORITY, "Urgent")
                .containsEntry(FieldNames.STATUS, "Idea");
    }

    @Test
    void anIssueLabeledStoryWithoutTheTypeIsAddedAsAnIssue() {
        // Harm: a label made an added issue a story without a Status, though the board knows a
        // story by its issue type alone.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand").labels("story");

        added("example-lib#6");

        assertThat(fake.current(LIB + "#6").fields())
                .as("an issue's first state")
                .containsEntry(FieldNames.STATUS, "Idea");
    }

    @Test
    void anAddTheTrackerRefusesSavedNothingAndIsNotPartlySaved() {
        // Harm: an add the tracker refused told as partly made, so the person never sends it again.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand");
        final PlanningStore store = store();
        final Board before = store.board();
        fake.failNext(
                FakeIssues.Fn.BOARD_WRITE, ForgeIssuesRefused.refused(FieldNames.STATUS, null));

        assertThatThrownBy(() -> store.addUnlistedIssue(before.revision(), "example-lib#6"))
                .as("an add the tracker refused")
                .isInstanceOf(StoreException.NotSavable.class);
        assertThat(fake.onBoard(BOARD, LIB + "#6")).as("not on the board").isFalse();
    }

    @Test
    void anIssueUnderAParentTheBoardDoesNotHoldIsRefusedNamingTheParent() {
        // Harm: the issue is added, then shown only as a warned issue no work starts on.
        board();
        fake.repositoryIssue(LIB + "#9").title("Its parent");
        fake.repositoryIssue(LIB + "#6").title("Made by hand").parent(LIB + "#9");

        refusedBeforeAnyWrite("example-lib#6", "example-lib#9");
    }

    @Test
    void anIssueUnderAnIssueOfAnotherRepositoryIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added under a parent the board cannot place it under.
        board();
        fake.board(BOARD).issue(OWN + "#3").title("Own issue").field(FieldNames.STATUS, "Idea");
        fake.repositoryIssue(LIB + "#6").title("Made by hand").parent(OWN + "#3");

        refusedBeforeAnyWrite("example-lib#6", "another repository");
    }

    @Test
    void anIssueUnderASubIssueIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added two levels down, where the board shows it only warned.
        board();
        fake.board(BOARD).issue(LIB + "#1").title("Top").field(FieldNames.STATUS, "Idea");
        fake.board(BOARD).issue(LIB + "#2").title("Under it").field(FieldNames.STATUS, "Idea");
        fake.board(BOARD).issue(LIB + "#2").parent(LIB + "#1");
        fake.repositoryIssue(LIB + "#6").title("Made by hand").parent(LIB + "#2");

        refusedBeforeAnyWrite("example-lib#6", "Its parent example-lib#2 is a sub-issue itself");
    }

    @Test
    void anIssueUnderAnItemArchivedOffTheBoardIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added under an archived item, so the board shows it only warned.
        board();
        fake.board(BOARD).issue(LIB + "#2").title("Archived").archived(true);
        fake.repositoryIssue(LIB + "#6").title("Made by hand").parent(LIB + "#2");

        refusedBeforeAnyWrite("example-lib#6", "Its parent example-lib#2 is not on the board");
    }

    @Test
    void anIssueBlockedByAStoryIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added waiting on a story, which no work finishes as an issue.
        board();
        fake.repositoryIssue(LIB + "#6").title("Made by hand").blockedBy(STORY);

        refusedBeforeAnyWrite("example-lib#6", "blocked by a story");
    }

    @Test
    void anIssueBlockedByAnItemArchivedOffTheBoardIsRefusedBeforeAnyWrite() {
        // Harm: the issue is added waiting on an archived item the board does not show.
        board();
        fake.board(BOARD).issue(LIB + "#2").title("Archived").archived(true);
        fake.repositoryIssue(LIB + "#6").title("Made by hand").blockedBy(LIB + "#2");

        refusedBeforeAnyWrite("example-lib#6", "Its blocker example-lib#2 is not on the board");
    }

    @Test
    void aStoryThatBlocksAnIssueOnTheBoardIsRefusedBeforeAnyWrite() {
        // Harm: a story added as the blocker of an issue, which then waits on it forever.
        board();
        fake.repositoryIssue(OWN + "#6").title("Made by hand").type(IssueMapping.STORY_TYPE);
        fake.board(BOARD).issue(ISSUE).blockedBy(OWN + "#6");

        refusedBeforeAnyWrite("example-project#6", "It blocks example-lib#3");
    }

    @Test
    void anUnlistedIssueWithAPriorityThePlannerDoesNotKnowIsAddedKeepingIt() {
        // Harm: an issue whose Priority an organization set to an option of its own is refused
        // from the board, or that option is replaced by a guess.
        board();
        fake.repositoryIssue(LIB + "#6")
                .title("Made by hand")
                .field(FieldNames.PRIORITY, "Critical");

        added("example-lib#6");

        assertThat(fake.current(LIB + "#6").fields())
                .as("the organization's own option kept, the issue ranked")
                .containsEntry(FieldNames.PRIORITY, "Critical")
                .containsKey(FieldNames.RANK);
    }

    @Test
    void aMoveReadsBackItsIssueByNameAndNeverTheBoardWhole() {
        // Harm: each move a person makes pages the whole board again, so a board of thousands
        // holds the save for minutes.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        final int pages = fake.calls(FakeIssues.Fn.BOARD);

        final Board saved = store.save(read.revision(), move("Backlog"));

        // The change check that follows a read asks the first page alone, and keeps it for the
        // whole read it then finds due.
        assertThat(fake.calls(FakeIssues.Fn.BOARD))
                .as("no board read whole, at most the change check's first page")
                .isLessThanOrEqualTo(pages + 1);
        assertThat(fake.calls(FakeIssues.Fn.BOARD_ISSUES))
                .as("the issue read back by name")
                .isPositive();
        assertThat(state(saved)).as("the board answered shows the move").isEqualTo("Backlog");
    }

    @Test
    void theNextPollAfterASaveFindsTheBoardChangedAndReadsItWhole() {
        // Harm: the read back by name hides the save's write from the change check, so a change
        // the save made beside its items never shows until a person reloads.
        board();
        final PlanningStore store = store();
        final Board read = store.board();
        store.save(read.revision(), move("Backlog"));
        final int pages = fake.calls(FakeIssues.Fn.BOARD);

        final Board polled = store.poll();

        assertThat(fake.calls(FakeIssues.Fn.BOARD))
                .as("the board read whole after the probe")
                .isGreaterThan(pages + 1);
        assertThat(state(polled)).as("the move on the board read").isEqualTo("Backlog");
    }

    @Test
    void aPersonsChangeOfAnotherItemShowsAtTheNextPollAfterASaveNotBefore() {
        // Harm: a person's change of an item the save did not touch is lost from the board, or
        // the save reads the whole board to show it at once.
        board();
        fake.board(BOARD).issue(LIB + "#4").title("Four").field(FieldNames.STATUS, "Idea");
        final PlanningStore store = store();
        final Board read = store.board();
        fake.board(BOARD).issue(LIB + "#4").title("Retitled by a person");

        final Board saved = store.save(read.revision(), move("Backlog"));
        final Board polled = store.poll();

        assertThat(saved.issue("example-lib#4"))
                .as("the other item as the board held it before the save")
                .get()
                .extracting(Issue::title)
                .isEqualTo("Four");
        assertThat(polled.issue("example-lib#4"))
                .as("the other item as the person left it, after the next poll")
                .get()
                .extracting(Issue::title)
                .isEqualTo("Retitled by a person");
    }

    @Test
    void aChangeAPersonMadeAfterASaveShowsAtTheNextRead() {
        // Harm: the planner's own save hides what a person changed at the tracker after it.
        board();
        final PlanningStore store = store();
        store.board();
        store.save(store.board().revision(), move("Backlog"));
        fake.board(BOARD)
                .issue(ISSUE)
                .title("Retitled by a person")
                .field(FieldNames.STATUS, "Idea");

        final Board read = store.refresh();

        assertThat(read.issue("example-lib#3"))
                .as("the issue as the person left it")
                .get()
                .extracting(Issue::title, Issue::state)
                .containsExactly("Retitled by a person", "Idea");
    }

    @Test
    void twoSavesOfDifferentIssuesAreAtTheTrackerAtOnceAndBothStandOnTheBoard() throws Exception {
        // Harm: a save of one issue waits behind another's call at the tracker, so a batch of
        // agents' moves outlasts their calls; or one of two saves at once is lost from the board.
        board();
        fake.board(BOARD).issue(LIB + "#4").title("Four").field(FieldNames.STATUS, "Idea");
        final PlanningStore store = store();
        final Board board = store.board();
        final CountDownLatch both = new CountDownLatch(2);
        final AtomicBoolean together = new AtomicBoolean(true);
        fake.beforeEachBoardWrite(
                () -> {
                    both.countDown();
                    try {
                        together.compareAndSet(true, both.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        together.set(false);
                    }
                });
        final ExecutorService saves = Executors.newFixedThreadPool(2);
        try {
            final Future<Board> one =
                    saves.submit(
                            () -> store.save(Basis.of(board), move("Backlog"), Recheck.none()));
            final Future<Board> two =
                    saves.submit(
                            () ->
                                    store.save(
                                            Basis.of(board),
                                            new Writes(
                                                    Map.of("example-lib#4", "Backlog"), Map.of()),
                                            Recheck.none()));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
        } finally {
            saves.shutdownNow();
        }

        assertThat(together.get()).as("both writes at the tracker at once").isTrue();
        assertThat(store.board().issues())
                .as("both saves on the board")
                .filteredOn(issue -> issue.id().startsWith("example-lib#"))
                .extracting(Issue::state)
                .containsOnly("Backlog");
    }

    @Test
    void aSavesReadBackThatEndsAfterANewerSavesNeverHidesTheNewerSave() throws Exception {
        // Harm: of two saves at once, the one whose read-back began first and ended last lays the
        // board from before the other save over it, so that save seems undone until a poll.
        board();
        fake.board(BOARD).issue(LIB + "#4").title("Four").field(FieldNames.STATUS, "Idea");
        final HookedIssues hooked = new HookedIssues(fake);
        final TrackedProject project = project();
        final PlanningStore store =
                new IssuesStoreOpener(
                                tokens,
                                name -> hooked,
                                (issues, access, board, states) ->
                                        new IssuesBoardReader(issues, access, board, states),
                                (issues, access, board, touched, repositoryScope) ->
                                        new IssuesBoardWriter(
                                                issues, access, board, touched, repositoryScope),
                                Duration.ofSeconds(2))
                        .open(project, () -> project);
        final Board board = store.board();
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<@Nullable Thread> first =
                new java.util.concurrent.atomic.AtomicReference<>();
        final AtomicBoolean once = new AtomicBoolean(true);
        hooked.afterEachPage(
                side -> {
                    // The first save's read-back has its board page and waits before it holds it.
                    if (side != org.fuin.porelo.issues.api.BoardSide.BOARD
                            || Thread.currentThread() != first.get()
                            || fake.calls(FakeIssues.Fn.BOARD_WRITE) == 0
                            || !once.compareAndSet(true, false)) {
                        return;
                    }
                    reached.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        final ExecutorService saves = Executors.newFixedThreadPool(2);
        try {
            final Future<Board> one =
                    saves.submit(
                            () -> {
                                first.set(Thread.currentThread());
                                return store.save(Basis.of(board), move("Backlog"), Recheck.none());
                            });
            assertThat(reached.await(10, TimeUnit.SECONDS))
                    .as("the first save's read-back holds its board page")
                    .isTrue();
            final Future<Board> two =
                    saves.submit(
                            () ->
                                    store.save(
                                            Basis.of(board),
                                            new Writes(
                                                    Map.of("example-lib#4", "Backlog"), Map.of()),
                                            Recheck.none()));
            two.get(10, TimeUnit.SECONDS);
            release.countDown();
            one.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            saves.shutdownNow();
        }

        assertThat(store.board().issues())
                .as("both saves stay on the board held")
                .filteredOn(issue -> issue.id().startsWith("example-lib#"))
                .extracting(Issue::id, Issue::state)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("example-lib#3", "Backlog"),
                        org.assertj.core.groups.Tuple.tuple("example-lib#4", "Backlog"));
    }

    @Test
    void aStageResultWaitsForTheSavesAtTheTrackerAndWritesAlone() throws Exception {
        // Harm: a run's stage result, which reaches the store past the runner's claim on its
        // issue, is written beside a move of that issue and the one written last undoes the other.
        board();
        final PlanningStore store = store();
        final Board board = store.board();
        final CountDownLatch inSave = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        fake.beforeEachBoardWrite(
                () -> {
                    inSave.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        final ExecutorService runs = Executors.newFixedThreadPool(2);
        try {
            final Future<Board> save =
                    runs.submit(() -> store.save(board.revision(), move("Backlog")));
            assertThat(inSave.await(5, TimeUnit.SECONDS)).as("the save at the tracker").isTrue();
            fake.beforeEachBoardWrite(null);
            final Future<?> result =
                    runs.submit(
                            () ->
                                    store.saveResult(
                                            new StageResult(
                                                    WorkRule.Result.ANALYSIS,
                                                    List.of(
                                                            new StageResult.ForIssue(
                                                                    "example-project#9",
                                                                    "Analysis",
                                                                    "Backlog",
                                                                    "- a step",
                                                                    "S",
                                                                    "small",
                                                                    null,
                                                                    List.of(),
                                                                    List.of())))));
            Thread.sleep(500);
            final boolean waited = !result.isDone();
            release.countDown();
            save.get(5, TimeUnit.SECONDS);

            assertThat(waited)
                    .as("the stage result waiting while the save is at the tracker")
                    .isTrue();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                    .as("the stage result for an issue on no board, once it wrote")
                    .hasCauseInstanceOf(StoreException.NoSuchIssue.class);
        } finally {
            release.countDown();
            runs.shutdownNow();
        }
    }

    @Test
    void anItemTheTrackerNoLongerHoldsOnTheBoardAnswersNoSuchIssue() {
        // Harm: an item taken off the board at the tracker stays on the board as if it stood.
        board();
        final PlanningStore store = store();
        store.board();
        fake.board(BOARD).remove(ISSUE);

        assertThatThrownBy(() -> store.refreshItem("example-lib#3"))
                .as("the item gone")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(store.board().issue("example-lib#3"))
                .as("the board no longer holds it")
                .isEmpty();
    }

    @Test
    void anIssueASaveMovesToAnotherStoryShowsOnlyUnderTheNewStory() {
        // Harm: an issue moved to another story shows under both, or under the old one, until a
        // whole read.
        board();
        fake.board(BOARD)
                .issue(OWN + "#2")
                .type(IssueMapping.STORY_TYPE)
                .title("Another story")
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "M");
        final PlanningStore store = store();
        final Board board = store.board();

        final Board after =
                store.setStoryIssues(
                        board.revision(), "example-project#2", List.of("example-lib#3"));

        assertThat(after.story("example-project#2").orElseThrow().issues())
                .as("under the new story")
                .containsExactly("example-lib#3");
        assertThat(after.story("example-project#1").orElseThrow().issues())
                .as("no longer under the old one")
                .isEmpty();
    }
}
