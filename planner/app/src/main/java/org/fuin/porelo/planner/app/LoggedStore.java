package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * A project's store whose every board read is logged, through whichever path - a call, a poll or a
 * work step - it was read.
 */
final class LoggedStore implements PlanningStore {

    private final String project;

    private final PlanningStore store;

    /**
     * Wraps a store.
     *
     * @param project the project's checked name
     * @param store the store
     */
    LoggedStore(final String project, final PlanningStore store) {
        this.project = project;
        this.store = store;
    }

    @Override
    public Board board() {
        return BoardLog.read(project, store.board());
    }

    @Override
    public org.fuin.porelo.planner.store.Tracker tracker() {
        return store.tracker();
    }

    @Override
    public Story story(final String id) {
        return store.story(id);
    }

    /** Preserves the underlying store's release coverage and its unsupported-history refusal. */
    @Override
    public List<org.fuin.porelo.planner.store.FinishedStory> finishedStories(
            final java.time.LocalDate after) {
        return store.finishedStories(after);
    }

    @Override
    public java.util.Map<String, java.util.List<org.fuin.porelo.planner.store.Wait>> waitsNow(
            final java.util.Collection<String> issues) {
        return store.waitsNow(issues);
    }

    @Override
    public Issue issue(final String id) {
        return store.issue(id);
    }

    @Override
    public Board refresh() {
        return BoardLog.read(project, store.refresh());
    }

    @Override
    public Board refreshItem(final String id) {
        return BoardLog.read(project, store.refreshItem(id));
    }

    @Override
    public Board poll() {
        return BoardLog.read(project, store.poll());
    }

    @Override
    public void force(final java.util.Collection<String> items) {
        store.force(items);
    }

    @Override
    public boolean reloadsAlone() {
        return store.reloadsAlone();
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.Revision> held() {
        return store.held();
    }

    @Override
    public java.util.Optional<java.time.Instant> boardReadAt(
            final org.fuin.porelo.planner.store.Board board) {
        return store.boardReadAt(board);
    }

    @Override
    public java.util.Optional<java.time.Instant> confirmedAt(
            final org.fuin.porelo.planner.store.Board board) {
        return store.confirmedAt(board);
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.LookFailure> lookFailure() {
        return store.lookFailure();
    }

    @Override
    public java.time.Duration pollDelay(
            final java.time.Duration fetched, final java.time.Duration probed) {
        return store.pollDelay(fetched, probed);
    }

    @Override
    public Board save(final Revision revision, final Writes writes) {
        return store.save(revision, writes);
    }

    /** Whether an issue's requested state is written during its creation. */
    @Override
    public boolean createsInState() {
        return store.createsInState();
    }

    @Override
    public boolean setsLabels() {
        return store.setsLabels();
    }

    @Override
    public boolean keepsReasons() {
        return store.keepsReasons();
    }

    @Override
    public boolean keepsPlanMarks() {
        return store.keepsPlanMarks();
    }

    @Override
    public boolean keepsRepositoryLabels() {
        return store.keepsRepositoryLabels();
    }

    @Override
    public Board rereadLabels(final String repository) {
        return store.rereadLabels(repository);
    }

    @Override
    public Board correctLabels(
            final String repository,
            final java.util.List<org.fuin.porelo.planner.store.RepositoryWarning.Call> calls) {
        return store.correctLabels(repository, calls);
    }

    @Override
    public NewIssue.Added createIssue(final Revision revision, final NewIssue issue) {
        return store.createIssue(revision, issue);
    }

    @Override
    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
        return store.createIdea(revision, idea);
    }

    @Override
    public boolean addsUnlistedIssues() {
        return store.addsUnlistedIssues();
    }

    @Override
    public Board addUnlistedIssue(final Revision revision, final String issue) {
        return store.addUnlistedIssue(revision, issue);
    }

    @Override
    public boolean makesStoriesFromIssues() {
        return store.makesStoriesFromIssues();
    }

    @Override
    public NewIdea.Added createStoryFromIssues(
            final Revision revision, final StoryFromIssues story) {
        return store.createStoryFromIssues(revision, story);
    }

    @Override
    public Board setFields(final Revision revision, final String issue, final Fields fields) {
        return store.setFields(revision, issue, fields);
    }

    @Override
    public Board setStoryIssues(
            final Revision revision, final String story, final List<String> issues) {
        return store.setStoryIssues(revision, story, issues);
    }

    @Override
    public Board setBlockedBy(
            final Revision revision, final String issue, final List<String> blockedBy) {
        return store.setBlockedBy(revision, issue, blockedBy);
    }

    @Override
    public Board setText(final Revision revision, final String id, final TextEdit edit) {
        return store.setText(revision, id, edit);
    }

    @Override
    public Board save(final Basis basis, final Writes writes, final Recheck recheck) {
        return store.save(basis, writes, recheck);
    }

    @Override
    public NewIssue.Added createIssue(
            final Basis basis, final NewIssue issue, final Recheck recheck) {
        return store.createIssue(basis, issue, recheck);
    }

    @Override
    public NewIdea.Added createIdea(final Basis basis, final NewIdea idea, final Recheck recheck) {
        return store.createIdea(basis, idea, recheck);
    }

    @Override
    public Board addUnlistedIssue(final Basis basis, final String issue, final Recheck recheck) {
        return store.addUnlistedIssue(basis, issue, recheck);
    }

    @Override
    public NewIdea.Added createStoryFromIssues(
            final Basis basis, final StoryFromIssues story, final Recheck recheck) {
        return store.createStoryFromIssues(basis, story, recheck);
    }

    @Override
    public Board setFields(
            final Basis basis, final String issue, final Fields fields, final Recheck recheck) {
        return store.setFields(basis, issue, fields, recheck);
    }

    @Override
    public Board setStoryIssues(
            final Basis basis,
            final String story,
            final List<String> issues,
            final Recheck recheck) {
        return store.setStoryIssues(basis, story, issues, recheck);
    }

    @Override
    public Board setBlockedBy(
            final Basis basis,
            final String issue,
            final List<String> blockedBy,
            final Recheck recheck) {
        return store.setBlockedBy(basis, issue, blockedBy, recheck);
    }

    @Override
    public Board setText(
            final Basis basis, final String id, final TextEdit edit, final Recheck recheck) {
        return store.setText(basis, id, edit, recheck);
    }

    @Override
    public void comment(final String issue, final String text) {
        store.comment(issue, text);
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.AttachmentLimits> attachmentLimits() {
        return store.attachmentLimits();
    }

    @Override
    public String upload(
            final String item,
            final java.nio.file.Path file,
            final String name,
            final String contentType) {
        return store.upload(item, file, name, contentType);
    }

    @Override
    public org.fuin.porelo.planner.store.@Nullable FetchedAttachment fetch(
            final String item, final String address, final java.nio.file.Path into) {
        return store.fetch(item, address, into);
    }

    /** The store's own note of a Reload, so its whole read is told from that moment. */
    @Override
    public void reloadAsked() {
        store.reloadAsked();
    }

    /** Ends the Reload the store noted. */
    @Override
    public void reloadEnded() {
        store.reloadEnded();
    }

    /** The store's own judgment, so a group is refused as that store refuses it. */
    @Override
    public void judge(final org.fuin.porelo.planner.store.CommandGroup group) {
        store.judge(group);
    }

    /** The store's own judgment, carrying its one read to its own write. */
    @Override
    public org.fuin.porelo.planner.store.Judgment judgment(
            final org.fuin.porelo.planner.store.CommandGroup group) {
        return store.judgment(group);
    }

    /** The store's own write of a judged group, each command answered on its own. */
    @Override
    public org.fuin.porelo.planner.store.GroupWritten write(
            final org.fuin.porelo.planner.store.Judgment judged,
            final List<org.fuin.porelo.planner.store.Command> commands) {
        final org.fuin.porelo.planner.store.GroupWritten written = store.write(judged, commands);
        final @Nullable Board after = written.board();
        return after == null
                ? written
                : new org.fuin.porelo.planner.store.GroupWritten(
                        written.commands(), BoardLog.read(project, after), written.storyLeft());
    }

    /** The store's own write of one command, with its own conflict check. */
    @Override
    public org.fuin.porelo.planner.store.Written writeAlone(
            final org.fuin.porelo.planner.store.Command command) {
        return store.writeAlone(command);
    }

    /** The store's own write of several commands, in as few calls as that store takes. */
    @Override
    public org.fuin.porelo.planner.store.WrittenTogether writeTogether(
            final List<org.fuin.porelo.planner.store.Command.Write> commands) {
        return store.writeTogether(commands);
    }

    /** The store's own write of the blockers of several issues. */
    @Override
    public org.fuin.porelo.planner.store.WrittenTogether blockTogether(
            final List<org.fuin.porelo.planner.store.Command.SetBlockers> commands) {
        return store.blockTogether(commands);
    }

    /** The store's own call of several saves, which reads its items once. */
    @Override
    public <T extends @org.jspecify.annotations.Nullable Object> T together(
            final java.util.function.Function<Reads, T> call) {
        return store.together(call);
    }

    @Override
    public boolean textChanges(final String id, final TextEdit edit) {
        return store.textChanges(id, edit);
    }

    @Override
    public boolean showsWriteAlone(
            final String id, final org.fuin.porelo.planner.store.Version version) {
        return store.showsWriteAlone(id, version);
    }

    @Override
    public org.fuin.porelo.planner.store.Basis followed(
            final org.fuin.porelo.planner.store.Basis seen) {
        return store.followed(seen);
    }

    /** The store's own read after a group, logged as every board read is. */
    @Override
    public Board readAfter(final java.util.Set<String> written) {
        return BoardLog.read(project, store.readAfter(written));
    }

    /** The store's own lookup of a save in doubt, logged as every board read is. */
    @Override
    public Board lookUp(final java.util.Set<String> items) {
        return BoardLog.read(project, store.lookUp(items));
    }

    /** The store's own look for a command in doubt; it answers no board. */
    @Override
    public org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable Sought sought(
            final org.fuin.porelo.planner.store.Command command) {
        return store.sought(command);
    }

    /** The store's own record of a task's save, kept beside its items. */
    @Override
    public java.util.Map<String, String> callerComments(
            final String caller,
            final java.util.Map<String, String> from,
            final List<org.fuin.porelo.planner.store.Command> written,
            final java.util.Map<String, org.fuin.porelo.planner.store.CommandOutcome.Created>
                    created) {
        return store.callerComments(caller, from, written, created);
    }

    @Override
    public Board saveResult(
            final Basis basis,
            final StageResult result,
            final @Nullable StageEntry stage,
            final Recheck recheck) {
        return store.saveResult(basis, result, stage, recheck);
    }

    @Override
    public Board saveResult(
            final Revision revision, final StageResult result, final @Nullable StageEntry stage) {
        return store.saveResult(revision, result, stage);
    }

    @Override
    public Board addFigures(final String issue, final RunFigures figures) {
        return store.addFigures(issue, figures);
    }

    @Override
    public Board addFigures(final Revision revision, final String issue, final RunFigures figures) {
        return store.addFigures(revision, issue, figures);
    }

    @Override
    public java.util.Map<String, String> stood(final org.fuin.porelo.planner.store.Issue issue) {
        return store.stood(issue);
    }

    @Override
    public List<String> taken(
            final org.fuin.porelo.planner.store.Issue now,
            final StageResult result,
            final java.util.Map<String, String> stood) {
        return store.taken(now, result, stood);
    }

    @Override
    public @Nullable String storyState(final List<String> issueStates) {
        return store.storyState(issueStates);
    }

    @Override
    public TextFormat textFormat() {
        return store.textFormat();
    }

    @Override
    public void retire() {
        store.retire();
    }

    @Override
    public void whenChanged(final Runnable told) {
        store.whenChanged(told);
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.ReadProgress> reading() {
        return store.reading();
    }
}
