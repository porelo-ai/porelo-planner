package org.fuin.porelo.planner.store.tracker;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.Command.AddComment;
import org.fuin.porelo.issues.api.command.Command.Close;
import org.fuin.porelo.issues.api.command.Command.CreateIssue;
import org.fuin.porelo.issues.api.command.Command.CreateLabel;
import org.fuin.porelo.issues.api.command.Command.DeleteLabel;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.command.Command.PutOnBoard;
import org.fuin.porelo.issues.api.command.Command.Reopen;
import org.fuin.porelo.issues.api.command.Command.SetBlockers;
import org.fuin.porelo.issues.api.command.Command.SetBody;
import org.fuin.porelo.issues.api.command.Command.SetChildren;
import org.fuin.porelo.issues.api.command.Command.SetField;
import org.fuin.porelo.issues.api.command.Command.SetLabels;
import org.fuin.porelo.issues.api.command.Command.SetTitle;
import org.fuin.porelo.issues.api.command.Command.UpdateLabel;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Comment;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.LabelEdit;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.CommentView;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.IssuePriority;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.StageComment;
import org.jspecify.annotations.Nullable;

/**
 * Turns the planner's commands into the batches of the issues interface, with no store and no call
 * to a tracker: what each command writes, and what must still stand for it, both read off the
 * issues the window saw.
 *
 * <p>The commands of one item share a batch, and so do commands whose rules read what another
 * writes, since one rule's judgment stands or falls whole. Every other command is a batch of its
 * own, so one stale item never stops another.
 */
final class Batches {

    private static final String STORY_TYPE = IssueMapping.STORY_TYPE;

    /** Gives the rank a new item takes after the last one of its kind and priority. */
    interface Ranker {

        /**
         * Gives the next rank.
         *
         * @param story whether the item is a story
         * @param priority the item's priority
         * @return the rank after the last given to that kind and priority
         */
        int next(boolean story, String priority);
    }

    /**
     * A batch with the planner's commands it carries.
     *
     * @param batch the batch
     * @param commands the planner's ids of its commands, in their order; for a stage result the id
     *     of the issue
     */
    record Planned(Batch batch, List<String> commands) {}

    /**
     * What the commands become.
     *
     * @param batches the batches, in the order of their first command
     * @param unchanged the planner's ids of the commands that write nothing, since the issue holds
     *     what they would write already
     * @param stale the planner's ids of the commands that stand on an issue the board holds in
     *     another version than the window saw: none of them is sent, each is a conflict
     */
    record Plan(List<Planned> batches, List<String> unchanged, List<String> stale) {

        /**
         * What the commands become when none of them stands on an issue changed since it was seen.
         *
         * @param batches the batches, in the order of their first command
         * @param unchanged the planner's ids of the commands that write nothing
         */
        Plan(final List<Planned> batches, final List<String> unchanged) {
            this(batches, unchanged, List.of());
        }
    }

    /** What one planner command comes to before it is joined with others. */
    private record Translated(
            String id,
            String primary,
            List<org.fuin.porelo.issues.api.command.Command> commands,
            Map<IssueRef, Set<Part>> extra,
            org.fuin.porelo.planner.store.Recheck recheck) {}

    /** Why a plan's mark is refused on a board without the field {@code Plan}. */
    static final String NO_PLAN_FIELD =
            "the project's board has no text field Plan, which a released plan marks its issues in";

    private final Seen seen;

    private final Workflow workflow;

    private final Function<String, ScopeRef> scopes;

    private final ScopeRef own;

    private final Ranker ranker;

    /** Whether the project's board holds the field {@code Plan}. */
    private final boolean planField;

    /** The comments read for the plan under way, by issue. */
    private Map<IssueRef, List<Comment>> comments = Map.of();

    /**
     * Makes the mapping for what the window saw.
     *
     * @param seen the issues the window saw, by the planner's id
     * @param workflow the project's workflow, whose states are the board's columns
     * @param scopes the scope of a repository's issues, by the repository's name
     * @param own the scope of the project's own repository, which a story is made in
     * @param ranker gives the rank of a new item
     * @param planField whether the project's board holds the field {@code Plan}; without it a
     *     plan's mark is refused, never sent
     */
    Batches(
            final Seen seen,
            final Workflow workflow,
            final Function<String, ScopeRef> scopes,
            final ScopeRef own,
            final Ranker ranker,
            final boolean planField) {
        this.seen = seen;
        this.workflow = workflow;
        this.scopes = scopes;
        this.own = own;
        this.ranker = ranker;
        this.planField = planField;
    }

    /**
     * Makes the mapping for what the window saw, on a board that holds the field {@code Plan}.
     *
     * @param seen the issues the window saw, by the planner's id
     * @param workflow the project's workflow, whose states are the board's columns
     * @param scopes the scope of a repository's issues, by the repository's name
     * @param own the scope of the project's own repository, which a story is made in
     * @param ranker gives the rank of a new item
     */
    Batches(
            final Seen seen,
            final Workflow workflow,
            final Function<String, ScopeRef> scopes,
            final ScopeRef own,
            final Ranker ranker) {
        this(seen, workflow, scopes, own, ranker, true);
    }

    /**
     * Names the issues whose comments the commands need read before they are planned: each issue a
     * reason is written for, so a reason a comment keeps already is never posted again, and one a
     * try before left out is posted now.
     *
     * @param commands the planner's commands
     * @return the issues, each read with {@code View.Comments}
     */
    Set<IssueRef> commentsNeeded(final List<Command> commands) {
        final Set<IssueRef> needed = new LinkedHashSet<>();
        for (final Command command : commands) {
            if (command instanceof Command.Write write
                    && (write.writes().issueReasons().containsKey(write.target())
                            || write.writes().storyReasons().containsKey(write.target()))) {
                needed.add(seen.ref(write.target()));
            }
        }
        return needed;
    }

    /**
     * Names the issues whose comments a stage's result needs read before it is planned: each issue
     * with a readiness reason, and the one issue a measured stage comments on, so a comment that
     * stands already is never posted again and the sums it was written with are resumed.
     *
     * @param result what the stage found
     * @param entry the stage's entry, or null when none is kept
     * @return the issues, each read with {@code View.Comments}
     */
    Set<IssueRef> commentsNeeded(final StageResult result, final @Nullable StageEntry entry) {
        final Set<IssueRef> needed = new LinkedHashSet<>();
        for (final StageResult.Verdict verdict : result.verdicts()) {
            if (verdict.reason() != null) {
                needed.add(seen.ref(verdict.id()));
            }
        }
        if (entry != null && result.ids().size() == 1) {
            needed.add(seen.ref(result.ids().getFirst()));
        }
        return needed;
    }

    /** The bodies of an issue's comments as read for this plan. */
    private List<String> bodies(final Issue held) {
        final List<Comment> read = comments.get(held.ref());
        if (read == null) {
            throw new IllegalArgumentException("The comments of " + held.ref() + " were not read");
        }
        return read.stream().map(Comment::text).toList();
    }

    /**
     * The local id the story of a command is made under.
     *
     * @param commandId the planner's command id
     * @return the story's local id, which the tracker's answer names to the story made
     */
    static LocalId storyLocal(final String commandId) {
        return new LocalId(commandId + "/story");
    }

    /**
     * The local id an issue of a command is made under.
     *
     * @param commandId the planner's command id
     * @param index the issue's place in the command, 0 for a command that makes one issue
     * @return the issue's local id
     */
    static LocalId issueLocal(final String commandId, final int index) {
        return new LocalId(commandId + "/issue" + index);
    }

    /**
     * Turns commands into batches.
     *
     * @param commands the planner's commands
     * @param board the board the store holds, which the refusals made before any write read
     * @param comments the comments of each issue {@link #commentsNeeded(List)} names, as read now
     * @return the batches, and the commands that write nothing
     * @throws StoreException.NoSuchIssue if a command names an issue the window did not see
     * @throws StoreException.NotSavable if a command asks for what a board never holds
     * @throws IllegalArgumentException if the comments of an issue needed are not given
     */
    Plan plan(
            final List<Command> commands,
            final Board board,
            final Map<IssueRef, List<Comment>> comments) {
        this.comments = Map.copyOf(comments);
        final List<Translated> translated = new ArrayList<>();
        final List<String> unchanged = new ArrayList<>();
        final List<String> stale = new ArrayList<>();
        final List<Map<IssueRef, Set<Part>>> written = new ArrayList<>();
        final List<Map<IssueRef, Set<Part>>> guarded = new ArrayList<>();
        final List<Set<String>> asks = new ArrayList<>();
        final List<@Nullable String> raises = new ArrayList<>();
        final Set<String> staleAsks = new LinkedHashSet<>();
        for (final Command command : commands) {
            final Translated each = translate(command, board);
            if (each.commands().isEmpty()) {
                unchanged.add(command.id());
                continue;
            }
            final String raised = raised(command, board);
            if (raised != null && staleAsks.contains(raised)) {
                // A raise asked for by a write that is not sent has no cause to stand.
                stale.add(command.id());
                continue;
            }
            final Map<IssueRef, Set<Part>> writes = Guards.written(each.commands(), seen);
            final Map<IssueRef, Set<Part>> guard = Guards.guarded(each.commands(), seen);
            each.extra().forEach((ref, parts) -> parts.forEach(p -> Guards.add(guard, ref, p)));
            if (Guards.moved(guard.keySet(), command.basis(), seen)) {
                stale.add(command.id());
                staleAsks.addAll(asked(command, board));
                continue;
            }
            translated.add(each);
            written.add(writes);
            guarded.add(guard);
            asks.add(asked(command, board));
            raises.add(raised);
        }
        final int count = translated.size();
        final int[] group = new int[count];
        for (int i = 0; i < count; i++) {
            group[i] = i;
        }
        for (int i = 0; i < count; i++) {
            for (int j = i + 1; j < count; j++) {
                final String raise = raises.get(j);
                if (translated.get(i).primary().equals(translated.get(j).primary())
                        || raise != null && asks.get(i).contains(raise)
                        || Guards.meet(guarded.get(i), written.get(j))
                        || Guards.meet(guarded.get(j), written.get(i))) {
                    // The lower group takes the higher, so a group's first command names it.
                    final int from = Math.max(group[i], group[j]);
                    final int to = Math.min(group[i], group[j]);
                    for (int k = 0; k < count; k++) {
                        if (group[k] == from) {
                            group[k] = to;
                        }
                    }
                }
            }
        }
        final List<Planned> batches = new ArrayList<>();
        for (int first = 0; first < count; first++) {
            if (group[first] != first) {
                continue;
            }
            final List<String> ids = new ArrayList<>();
            final List<org.fuin.porelo.issues.api.command.Command> joined = new ArrayList<>();
            final List<Map<IssueRef, Set<Part>>> parts = new ArrayList<>();
            for (int each = first; each < count; each++) {
                if (group[each] == first) {
                    ids.add(translated.get(each).id());
                    joined.addAll(translated.get(each).commands());
                    parts.add(guarded.get(each));
                }
            }
            batches.add(
                    new Planned(
                            new Batch(
                                    new BatchId(String.join("+", ids)),
                                    Guards.expectations(parts, seen),
                                    joined),
                            List.copyOf(ids)));
        }
        return new Plan(List.copyOf(batches), List.copyOf(unchanged), List.copyOf(stale));
    }

    /**
     * The story a command raises: a write of a story's priority alone, which an issue's write of
     * the same save asks for; null for any other command.
     */
    private static @Nullable String raised(final Command command, final Board board) {
        if (command instanceof Command.Write write
                && board.story(write.target()).isPresent()
                && write.writes().priorities().containsKey(write.target())
                && write.writes().issues().isEmpty()
                && write.writes().stories().isEmpty()
                && write.writes().workers().isEmpty()
                && write.writes().issueReasons().isEmpty()
                && write.writes().storyReasons().isEmpty()
                && write.writes().plans().isEmpty()) {
            return write.target();
        }
        return null;
    }

    /**
     * The stories a command's issue stands in or joins, whose raise in the same save stands or
     * falls with it: a raise the issue's write did not reach would set the story above its issues
     * for no reason.
     */
    private static Set<String> asked(final Command command, final Board board) {
        final String issue =
                switch (command) {
                    case Command.Write write -> write.target();
                    case Command.SetFields set -> set.issue();
                    case Command.SetBlockers set -> set.issue();
                    case Command.SetText set -> set.item();
                    default -> null;
                };
        final Set<String> stories = new LinkedHashSet<>();
        if (command instanceof Command.CreateIssue create && create.issue().story() != null) {
            stories.add(Objects.requireNonNull(create.issue().story()));
        }
        if (command instanceof Command.SetStoryIssues set) {
            stories.add(set.story());
        }
        if (issue != null && board.story(issue).isEmpty()) {
            for (final Story story : BoardIndex.of(board).stories(issue)) {
                stories.add(story.id());
            }
        }
        return stories;
    }

    /**
     * Turns a stage's result into one batch for each issue it names: its move, its size and
     * estimate, the sections of its body the result fills and, for the one issue of a measured
     * stage, the stage's comment and the sums of its figures.
     *
     * @param result what the stage found
     * @param entry the stage's entry, or null when none is kept
     * @param board the board the store holds, which names the state each issue stands in
     * @param comments the comments of each issue {@link #commentsNeeded(StageResult, StageEntry)}
     *     names, as read now
     * @return one batch for each issue, in the verdicts' then the issues' order
     * @throws StoreException.NoSuchIssue if the result names an issue the window did not see
     * @throws StoreException.NotSavable if the result moves an issue that stands elsewhere
     */
    Plan plan(
            final StageResult result,
            final @Nullable StageEntry entry,
            final Board board,
            final Map<IssueRef, List<Comment>> comments) {
        this.comments = Map.copyOf(comments);
        final List<Planned> batches = new ArrayList<>();
        final List<String> unchanged = new ArrayList<>();
        // The stage's comment and sums go with the one issue of a stage that names one alone.
        final boolean measured = entry != null && result.ids().size() == 1;
        for (final StageResult.Verdict verdict : result.verdicts()) {
            final Issue held = seen.issue(verdict.id());
            completes(verdict.id(), held, verdict.from(), verdict.to(), board);
            final String command = "stage-" + verdict.id();
            final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
            final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
            state(out, command, held, verdict.to(), false, board);
            final String reason = verdict.reason();
            if (reason != null && !told(held, new Writes.Reason(verdict.to(), reason))) {
                final Writes.Reason kept = new Writes.Reason(verdict.to(), reason);
                out.add(
                        new AddComment(
                                id(command, "readiness"),
                                held.ref(),
                                comment(verdict.id(), () -> ReadinessComment.write(kept))));
                // A comment is never sent twice unseen: a resend finds the issue changed.
                Guards.add(extra, held.ref(), Guards.WHOLE);
            }
            if (measured) {
                sums(out, command, held, Objects.requireNonNull(entry));
                Guards.add(extra, held.ref(), Guards.WHOLE);
            }
            stage(batches, unchanged, command, verdict.id(), out, extra);
        }
        for (final StageResult.ForIssue given : result.issues()) {
            final Issue held = seen.issue(given.id());
            completes(given.id(), held, given.from(), given.to(), board);
            final String command = "stage-" + given.id();
            final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
            final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
            state(out, command, held, given.to(), false, board);
            field(out, command, held, FieldNames.SIZE, new FieldValue.Option(given.size()));
            final Integer minutes = given.estimateMinutes();
            if (minutes != null) {
                field(out, command, held, FieldNames.ESTIMATE, number(minutes));
            }
            final @Nullable String body = resultBody(given, held, result);
            if (body != null && !body.equals(held.body())) {
                out.add(new SetBody(id(command, "body"), held.ref(), body));
            }
            if (measured) {
                sums(out, command, held, Objects.requireNonNull(entry));
                Guards.add(extra, held.ref(), Guards.WHOLE);
            }
            stage(batches, unchanged, command, given.id(), out, extra);
        }
        return new Plan(List.copyOf(batches), List.copyOf(unchanged));
    }

    private void stage(
            final List<Planned> batches,
            final List<String> unchanged,
            final String command,
            final String issue,
            final List<org.fuin.porelo.issues.api.command.Command> commands,
            final Map<IssueRef, Set<Part>> extra) {
        if (commands.isEmpty()) {
            unchanged.add(issue);
            return;
        }
        final Map<IssueRef, Set<Part>> parts = Guards.guarded(commands, seen);
        extra.forEach((ref, each) -> each.forEach(p -> Guards.add(parts, ref, p)));
        batches.add(
                new Planned(
                        new Batch(
                                new BatchId(command),
                                Guards.expectations(List.of(parts), seen),
                                commands),
                        List.of(issue)));
    }

    private void completes(
            final String id,
            final Issue held,
            final String from,
            final String to,
            final Board board) {
        // The board's state is the one the stage saw: the first state for an issue without one.
        final String column =
                board.issue(id)
                        .map(org.fuin.porelo.planner.store.Issue::state)
                        .orElse(held.column());
        // A try before that moved it already is resumed: what it left out is written now.
        if (!from.equals(column) && !to.equals(column)) {
            throw new StoreException.NotSavable(
                    id,
                    "it stands in "
                            + (column == null ? "no state" : column)
                            + ", not in the state the stage completes");
        }
        if (!workflow.states().contains(to) || workflow.closed().contains(to)) {
            throw new StoreException.NotSavable(
                    id, "a result moves it to an open state of the workflow only");
        }
    }

    private @Nullable String resultBody(
            final StageResult.ForIssue given, final Issue held, final StageResult result) {
        try {
            return BodySections.read(held.body()).withResult(result.kind(), given).text();
        } catch (final BodySections.Ambiguous e) {
            // Never written over a guess; the board names the body for a person to repair.
            return null;
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    given.id(), "its body cannot hold the result: " + e.getMessage());
        }
    }

    /** The comment of a measured stage and the sums of its figures with those the issue holds. */
    private void sums(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final Issue held,
            final StageEntry entry) {
        final String id = Objects.requireNonNull(seen.idOf(held.ref()));
        final StageComment.Stage standing = stageWritten(held, entry);
        StageComment.@Nullable Base base = standing == null ? null : standing.base();
        if (standing == null) {
            if (StageComment.summed(entry)) {
                base =
                        new StageComment.Base(
                                base(id, held, FieldNames.MINUTES),
                                base(id, held, FieldNames.VM_MINUTES),
                                base(id, held, FieldNames.TOKENS),
                                base(id, held, FieldNames.STAGES));
            }
            final StageComment.Base shown = base;
            // The comment first: the sums are never written without the base they were added to.
            out.add(
                    new AddComment(
                            id(command, "stage"),
                            held.ref(),
                            comment(id, () -> StageComment.write(entry, shown))));
        }
        if (base != null && StageComment.summed(entry)) {
            // Each sum is the base the comment keeps with the stage's figure, so a try before
            // that wrote some of them leaves those as they are.
            summed(out, command, held, FieldNames.MINUTES, base.minutes(), entry.minutes());
            summed(out, command, held, FieldNames.VM_MINUTES, base.vmMinutes(), entry.vmMinutes());
            summed(
                    out,
                    command,
                    held,
                    FieldNames.TOKENS,
                    base.tokens(),
                    StageComment.newTokens(entry));
            summed(out, command, held, FieldNames.STAGES, base.stages(), 1);
        }
    }

    /** Whether a comment keeping a closing reason stands on the issue already. */
    private boolean kept(final Issue held, final Writes.Reason reason) {
        return bodies(held).stream().anyMatch(b -> ClosingComment.keeps(b, reason));
    }

    /** Whether a comment keeping a readiness reason stands on the issue already. */
    private boolean told(final Issue held, final Writes.Reason reason) {
        return bodies(held).stream().anyMatch(b -> ReadinessComment.keeps(b, reason));
    }

    /** The comment of the same stage, found by its key among the issue's comments, or null. */
    private StageComment.@Nullable Stage stageWritten(final Issue held, final StageEntry entry) {
        for (final String body : bodies(held)) {
            if (StageComment.read(new CommentView("comment", body, Instant.EPOCH)).orElse(null)
                            instanceof final StageComment.Stage stage
                    && stage.entry().key().equals(entry.key())) {
                return stage;
            }
        }
        return null;
    }

    /** Writes a field's sum with a stage's figure; a stage that spent none leaves it as it is. */
    private void summed(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final Issue held,
            final String field,
            final double base,
            final double figure) {
        if (figure == 0) {
            return;
        }
        final double sum = base + figure;
        if (!IssueMapping.inBounds(field, sum)) {
            throw new StoreException.NotSavable(
                    Objects.requireNonNull(seen.idOf(held.ref())),
                    "its field " + field + " would pass its bound with this stage");
        }
        field(out, command, held, field, new FieldValue.Number(BigDecimal.valueOf(sum)));
    }

    private static double base(final String id, final Issue held, final String field) {
        final FieldValue value = held.fields().get(new FieldName(field));
        if (value == null) {
            return 0;
        }
        final String given =
                switch (value) {
                    case FieldValue.Number number -> number.value().toPlainString();
                    case FieldValue.Text text -> text.value().strip();
                    default -> "";
                };
        if (given.isEmpty()) {
            return 0;
        }
        // A value the board reads as none is never added to nor written over: fail closed.
        final Double bounded = IssueMapping.bounded(field, given);
        if (bounded == null) {
            throw new StoreException.NotSavable(
                    id, "its field " + field + " holds no number in range");
        }
        return bounded;
    }

    // ------------------------------------------------------------------ one command

    private Translated translate(final Command command, final Board board) {
        return switch (command) {
            case Command.Write write -> write(write, board);
            case Command.SetFields set -> fields(set);
            case Command.SetText set -> text(set);
            case Command.SetBlockers set -> blockers(set);
            case Command.SetStoryIssues set -> storyIssues(set, board);
            case Command.CorrectLabels correct -> labels(correct);
            case Command.Comment comment ->
                    one(
                            command,
                            comment.issue(),
                            new AddComment(
                                    id(comment.id(), "comment"),
                                    seen.ref(comment.issue()),
                                    comment.text()));
            case Command.CreateIssue create -> createIssue(create, board);
            case Command.CreateIdea create -> createIdea(create, board);
            case Command.CreateStory create -> createStory(create, board);
            case Command.AddUnlisted add -> addUnlisted(add, board);
        };
    }

    private static Translated one(
            final Command command,
            final String primary,
            final org.fuin.porelo.issues.api.command.Command made) {
        return new Translated(command.id(), primary, List.of(made), Map.of(), command.recheck());
    }

    private Translated write(final Command.Write command, final Board board) {
        final String id = command.target();
        final Issue held = seen.issue(id);
        final Writes writes = command.writes();
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
        final String issueState = writes.issues().get(id);
        if (issueState != null) {
            state(out, command.id(), held, issueState, false, board);
        }
        final String storyState = writes.stories().get(id);
        if (storyState != null) {
            state(out, command.id(), held, storyState, true, board);
        }
        if (issueState != null || storyState != null) {
            // What a move reads of its item beyond what it writes: a blocker, a parent or a
            // sub-issue a person added since the window saw it makes the move stale.
            for (final Part part :
                    List.of(Part.Own.BLOCKED_BY, Part.Own.PARENT, Part.Own.CHILDREN)) {
                Guards.add(extra, held.ref(), part);
            }
        }
        final Worker worker = writes.workers().get(id);
        if (worker != null) {
            field(
                    out,
                    command.id(),
                    held,
                    FieldNames.WORKER,
                    new FieldValue.Option(worker == Worker.MANUAL ? "Manual" : "Agent"));
        }
        final String priority = writes.priorities().get(id);
        if (priority != null) {
            field(
                    out,
                    command.id(),
                    held,
                    FieldNames.PRIORITY,
                    new FieldValue.Option(IssuePriority.option(id, priority)));
        }
        final String plan = writes.plans().get(id);
        if (plan != null) {
            if (!planField) {
                // Fail closed: no plan holds an issue its board cannot mark.
                throw new StoreException.NotSavable(id, NO_PLAN_FIELD, FieldNames.PLAN);
            }
            // An empty text clears the field: the issue is free.
            field(
                    out,
                    command.id(),
                    held,
                    FieldNames.PLAN,
                    plan.isEmpty() ? null : new FieldValue.Text(plan));
        }
        // The reason stands with whichever change names the item, so one given alone, for an item
        // closed already, is written too.
        final Writes.Reason ofIssue = writes.issueReasons().get(id);
        final Writes.Reason reason = ofIssue != null ? ofIssue : writes.storyReasons().get(id);
        // A reason is written unless a comment keeps it already, so one a try before left out
        // is written now, and none is written twice.
        if (reason != null && !kept(held, reason)) {
            out.add(
                    new AddComment(
                            id(command.id(), "reason"),
                            held.ref(),
                            comment(id, () -> ClosingComment.write(reason))));
            // A comment is never sent twice unseen: a resend finds the issue changed.
            Guards.add(extra, held.ref(), Guards.WHOLE);
        }
        return new Translated(command.id(), id, out, extra, command.recheck());
    }

    /**
     * Plans an item's move into a state: an issue's state is its column, with a close as done or
     * not planned for a closed state, and a reopen for a move out of a closed one, judged from the
     * state the board shows, the first state for an issue without a column. A story's issues give
     * its state, so it is only closed or reopened, unless no issue is left to give it one.
     */
    private void state(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final Issue held,
            final String state,
            final boolean story,
            final Board board) {
        final String id = Objects.requireNonNull(seen.idOf(held.ref()));
        if (!workflow.states().contains(state)) {
            throw new StoreException.NotSavable(id, "its state is none of the workflow");
        }
        final boolean closed = workflow.closed().contains(state);
        // The first closed state is done; any later one, such as Rejected, is not planned.
        final boolean notPlanned = closed && workflow.closed().indexOf(state) > 0;
        final boolean ownState = !story || (!closed && board.noIssueLeft(id));
        final boolean moves = ownState && !state.equals(held.column());
        if (closed) {
            if (moves) {
                out.add(new MoveTo(id(command, "move"), held.ref(), state));
            }
            final boolean rejected = !held.open() && held.closeReason() == CloseReason.NOT_PLANNED;
            if (held.open() || rejected != notPlanned) {
                out.add(
                        new Close(
                                id(command, "close"),
                                held.ref(),
                                notPlanned ? CloseReason.NOT_PLANNED : CloseReason.COMPLETED));
            }
            return;
        }
        final String from =
                story
                        ? board.story(id).map(Story::state).orElse("")
                        : board.issue(id)
                                .map(org.fuin.porelo.planner.store.Issue::state)
                                .orElse(Objects.requireNonNullElse(held.column(), ""));
        if (!held.open() && workflow.reopens(from, state)) {
            out.add(new Reopen(id(command, "reopen"), held.ref()));
        }
        if (moves) {
            out.add(new MoveTo(id(command, "move"), held.ref(), state));
        }
    }

    /** Sets a board field unless the issue holds that value already. */
    private static void field(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final Issue held,
            final String name,
            final @Nullable FieldValue value) {
        final FieldName field = new FieldName(name);
        if (FieldValues.same(held.fields().get(field), value)) {
            return;
        }
        out.add(new SetField(id(command, "field-" + name), held.ref(), field, value));
    }

    private static FieldValue number(final long value) {
        return new FieldValue.Number(BigDecimal.valueOf(value));
    }

    private Translated fields(final Command.SetFields command) {
        final Issue held = seen.issue(command.issue());
        final Fields fields = command.fields();
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        for (final Fields.Field named : Fields.Field.values()) {
            if (!fields.named().contains(named)) {
                continue;
            }
            switch (named) {
                case SIZE -> {
                    final String size = fields.size();
                    field(
                            out,
                            command.id(),
                            held,
                            FieldNames.SIZE,
                            size == null ? null : new FieldValue.Option(size));
                }
                case ESTIMATE -> {
                    final Integer minutes = fields.estimateMinutes();
                    field(
                            out,
                            command.id(),
                            held,
                            FieldNames.ESTIMATE,
                            minutes == null ? null : number(minutes));
                }
                case PRIORITY ->
                        field(
                                out,
                                command.id(),
                                held,
                                FieldNames.PRIORITY,
                                new FieldValue.Option(
                                        IssuePriority.option(command.issue(), fields.priority())));
                case RANK -> {
                    final Integer rank = fields.rank();
                    field(
                            out,
                            command.id(),
                            held,
                            FieldNames.RANK,
                            rank == null ? null : number(rank));
                }
            }
        }
        return new Translated(command.id(), command.issue(), out, Map.of(), command.recheck());
    }

    private Translated text(final Command.SetText command) {
        final Issue held = seen.issue(command.item());
        final TextEdit edit = command.edit();
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        final String title = edit.title();
        if (title != null && !title.equals(held.title())) {
            out.add(new SetTitle(id(command.id(), "title"), held.ref(), title));
        }
        final String body = BodySections.edited(command.item(), held.body(), edit);
        if (!body.equals(held.body())) {
            out.add(new SetBody(id(command.id(), "body"), held.ref(), body));
        }
        final List<String> topic = edit.labels();
        if (topic != null) {
            final List<String> current = TopicLabels.topicOf(held.labels());
            final List<String> added = topic.stream().filter(l -> !current.contains(l)).toList();
            final List<String> removed = current.stream().filter(l -> !topic.contains(l)).toList();
            if (!added.isEmpty() || !removed.isEmpty()) {
                out.add(
                        new SetLabels(
                                id(command.id(), "labels"),
                                held.ref(),
                                new Members.Changed<>(added, removed)));
            }
        }
        return new Translated(command.id(), command.item(), out, Map.of(), command.recheck());
    }

    private Translated blockers(final Command.SetBlockers command) {
        final Issue held = seen.issue(command.issue());
        final List<IssueRef> wanted = new ArrayList<>();
        for (final String id : command.blockedBy()) {
            wanted.add(seen.ref(id));
        }
        final List<IssueId> added =
                wanted.stream()
                        .filter(ref -> !held.blockedBy().contains(ref))
                        .map(IssueId.class::cast)
                        .toList();
        // A blocker the board does not show is kept: it was set at the tracker, not through the
        // board.
        final List<IssueId> removed =
                held.blockedBy().stream()
                        .filter(ref -> seen.idOf(ref) != null && !wanted.contains(ref))
                        .map(IssueId.class::cast)
                        .toList();
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        if (!added.isEmpty() || !removed.isEmpty()) {
            out.add(
                    new SetBlockers(
                            id(command.id(), "blockers"),
                            held.ref(),
                            new Members.Changed<>(added, removed)));
        }
        return new Translated(command.id(), command.issue(), out, Map.of(), command.recheck());
    }

    private Translated storyIssues(final Command.SetStoryIssues command, final Board board) {
        final String story = command.story();
        final Issue held = seen.issue(story);
        final Story found =
                board.story(story).orElseThrow(() -> new StoreException.NoSuchStory(story));
        final List<String> issues = command.issues();
        final List<String> subs = new ArrayList<>();
        for (final IssueRef ref : held.children()) {
            final String id = seen.idOf(ref);
            if (id != null && found.issues().contains(id)) {
                subs.add(id);
            }
        }
        for (final String id : found.issues()) {
            if (!subs.contains(id) && !issues.contains(id)) {
                throw new StoreException.NotSavable(
                        story,
                        "the issue "
                                + id
                                + " stands under Also needs in the story's body, which this"
                                + " write does not change");
            }
        }
        final List<String> also = found.issues().stream().filter(id -> !subs.contains(id)).toList();
        if (issues.size() < also.size()
                || !issues.subList(issues.size() - also.size(), issues.size()).equals(also)) {
            // The tracker orders sub-issues only; the board puts the body's issues after them.
            throw new StoreException.NotSavable(
                    story,
                    "the issues under Also needs in the story's body stand after its sub-issues,"
                            + " in their order, which this write does not change");
        }
        final List<IssueId> wanted = new ArrayList<>();
        for (final String id : issues) {
            if (also.contains(id)) {
                continue;
            }
            final Issue child = seen.issue(id);
            if (!subs.contains(id)) {
                takeable(board, story, id, child, "", "issues[" + issues.indexOf(id) + "]");
            }
            wanted.add(child.ref());
        }
        // A sub-issue the board does not show stays, after those it shows.
        held.children().stream()
                .filter(ref -> seen.idOf(ref) == null && !wanted.contains(ref))
                .forEach(wanted::add);
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        if (!wanted.equals(List.copyOf(held.children()))) {
            // An issue taken from another story leaves it by a command of its own, so the
            // tracker answers that story as it stands after: a later write of the same call
            // judged on its old version would take this write for a person's change.
            final Map<IssueRef, List<IssueId>> leaving = new LinkedHashMap<>();
            for (final IssueId child : wanted) {
                if (child instanceof IssueRef ref && !held.children().contains(ref)) {
                    final String childId = seen.idOf(ref);
                    final IssueRef parent = childId == null ? null : seen.issue(childId).parent();
                    if (parent != null && !parent.equals(held.ref())) {
                        leaving.computeIfAbsent(parent, p -> new ArrayList<>()).add(ref);
                    }
                }
            }
            int left = 0;
            for (final Map.Entry<IssueRef, List<IssueId>> each : leaving.entrySet()) {
                out.add(
                        new SetChildren(
                                id(command.id(), "leave" + left++),
                                each.getKey(),
                                new Members.Changed<>(List.of(), each.getValue())));
            }
            out.add(
                    new SetChildren(
                            id(command.id(), "children"),
                            held.ref(),
                            new Members.Exactly<>(wanted)));
        }
        return new Translated(command.id(), story, out, Map.of(), command.recheck());
    }

    /**
     * Refuses to hang an issue under a story where the board would no longer show it as a person
     * put it: under the Also needs of another story's body, or under a parent on the tracker that
     * is no other story of the board. An issue another story holds as its sub-issue leaves it in
     * the same write, which guards that story's sub-issues too.
     *
     * @param board the board the store holds
     * @param story the story it is to hang under, or empty for one not made yet
     * @param id the issue's planner id
     * @param child the issue as the window saw it
     * @param taken the story an earlier try made, whose sub-issue the issue may be already, or
     *     empty
     * @param field the place of the issue in the command, which a refusal names
     */
    private void takeable(
            final Board board,
            final String story,
            final String id,
            final Issue child,
            final String taken,
            final String field) {
        final IssueRef parent = child.parent();
        if (holderOf(board, id, parent, story.isEmpty() ? taken : story) != null) {
            return;
        }
        final String lister = alsoNeedsHolder(board, id, story.isEmpty() ? taken : story);
        if (lister != null) {
            throw new StoreException.NotSavable(
                    story,
                    "the issue "
                            + id
                            + " stands under Also needs in the body of "
                            + lister
                            + ", which this write does not change",
                    "",
                    id);
        }
        if (parent == null || (!taken.isEmpty() && parent.equals(seen.ref(taken)))) {
            return;
        }
        if (!story.isEmpty()) {
            throw new StoreException.NotSavable(
                    story, "the issue " + id + " has a parent on the tracker already", "", id);
        }
        final String named = seen.idOf(parent);
        throw new StoreException.InStory(id, named == null ? parent.value() : named, field);
    }

    /**
     * The other story of the board whose sub-issue on the tracker an issue is, or null when it is
     * no story's or the given story's own.
     */
    private @Nullable String holderOf(
            final Board board,
            final String issue,
            final @Nullable IssueRef parent,
            final String story) {
        if (parent == null) {
            return null;
        }
        for (final Story other : BoardIndex.of(board).stories(issue)) {
            final Issue item = seen.find(other.id());
            if (!other.id().equals(story) && item != null && parent.equals(item.ref())) {
                return other.id();
            }
        }
        return null;
    }

    /**
     * The other story of the board that lists an issue, which no parent link of it ties to that
     * story, so only its Also needs body section holds it; null when there is none.
     */
    private static @Nullable String alsoNeedsHolder(
            final Board board, final String issue, final String story) {
        for (final Story other : BoardIndex.of(board).stories(issue)) {
            if (!other.id().equals(story)) {
                return other.id();
            }
        }
        return null;
    }

    private Translated labels(final Command.CorrectLabels command) {
        final ScopeRef scope = scopes.apply(command.repository());
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        int index = 0;
        for (final RepositoryWarning.Call call : command.calls()) {
            final CommandId id = id(command.id(), "label" + index++);
            out.add(
                    switch (call.action()) {
                        case DELETE -> new DeleteLabel(id, scope, call.label());
                        case CREATE ->
                                new CreateLabel(
                                        id,
                                        scope,
                                        new Label(call.label(), call.color(), call.description()));
                        case UPDATE ->
                                new UpdateLabel(
                                        id,
                                        scope,
                                        call.label(),
                                        new LabelEdit(null, call.color(), call.description()));
                    });
        }
        return new Translated(
                command.id(), "labels:" + command.id(), out, Map.of(), command.recheck());
    }

    // ------------------------------------------------------------------ creations

    private Translated createIssue(final Command.CreateIssue command, final Board board) {
        final NewIssue issue = command.issue();
        final String storyId = issue.story();
        final Issue story = storyId == null ? null : seen.issue(storyId);
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
        final IssueId made =
                newIssue(
                        out,
                        command.id(),
                        "",
                        issueLocal(command.id(), 0),
                        issue,
                        Objects.requireNonNullElse(issue.priority(), "Medium"),
                        story == null ? null : story.ref(),
                        board,
                        new HashSet<>());
        if (story != null) {
            hang(out, id(command.id(), "story"), story, made);
            // A story closed since the window saw it takes no new issue.
            Guards.add(extra, story.ref(), Part.Own.OPEN);
        }
        return new Translated(command.id(), "new:" + command.id(), out, extra, command.recheck());
    }

    /** Hangs an issue under a story, unless it hangs there already. */
    private static void hang(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final CommandId id,
            final Issue story,
            final IssueId child) {
        if (child instanceof IssueRef ref && story.children().contains(ref)) {
            return;
        }
        out.add(new SetChildren(id, story.ref(), Members.<IssueId>add(child)));
    }

    /**
     * One issue to make: the issue, its labels, its place on the board and its fields; or the issue
     * an earlier try of the same command left, finished with what it lacks.
     *
     * @return the issue the later commands name: its local id, or the reference of the one left
     */
    private IssueId newIssue(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final String prefix,
            final LocalId local,
            final NewIssue issue,
            final String priority,
            final @Nullable IssueRef parent,
            final Board board,
            final Set<IssueRef> taken) {
        final String repository = issue.repository();
        if (board.repositories().stream().noneMatch(named -> named.name().equals(repository))) {
            throw new StoreException.NotSavable(
                    "", repository + " is no repository of the project");
        }
        final String state = issue.state() == null ? workflow.states().getFirst() : issue.state();
        if (!workflow.states().contains(state) || workflow.closed().contains(state)) {
            throw new StoreException.NotSavable(
                    "", "a new issue starts in an open state of the workflow");
        }
        final String title = issue.title().strip();
        final String body = longest(NewItemTexts.issueBody(issue));
        final ScopeRef scope = scopes.apply(repository);
        final Issue left =
                madeBefore(
                        scope,
                        repository,
                        title,
                        body,
                        false,
                        parent,
                        taken,
                        item -> !complete(item, issue, priority));
        final IssueId target;
        if (left == null) {
            out.add(
                    new CreateIssue(
                            id(command, prefix + "create"), local, scope, title, body, null));
            if (!issue.labels().isEmpty()) {
                out.add(
                        new SetLabels(
                                id(command, prefix + "labels"),
                                local,
                                new Members.Exactly<>(issue.labels())));
            }
            target = local;
        } else {
            taken.add(left.ref());
            final List<String> missing =
                    issue.labels().stream().filter(l -> !left.labels().contains(l)).toList();
            if (!missing.isEmpty()) {
                out.add(
                        new SetLabels(
                                id(command, prefix + "labels"),
                                left.ref(),
                                new Members.Changed<>(missing, List.of())));
            }
            target = left.ref();
        }
        if (left == null || !left.onBoard()) {
            out.add(new PutOnBoard(id(command, prefix + "board"), target));
        }
        if (left == null || !state.equals(left.column())) {
            out.add(new MoveTo(id(command, prefix + "move"), target, state));
        }
        final String size = issue.size();
        if (size != null) {
            value(out, command, prefix, target, left, FieldNames.SIZE, new FieldValue.Option(size));
        }
        final Integer estimate = issue.estimateMinutes();
        if (estimate != null) {
            value(out, command, prefix, target, left, FieldNames.ESTIMATE, number(estimate));
        }
        value(
                out,
                command,
                prefix,
                target,
                left,
                FieldNames.WORKER,
                new FieldValue.Option(issue.worker() == Worker.MANUAL ? "Manual" : "Agent"));
        value(
                out,
                command,
                prefix,
                target,
                left,
                FieldNames.PRIORITY,
                new FieldValue.Option(IssuePriority.option("", priority)));
        value(
                out,
                command,
                prefix,
                target,
                left,
                FieldNames.RANK,
                number(ranker.next(false, priority)));
        return target;
    }

    /** The values a new issue is given on the board, but its rank. */
    private static Map<FieldName, FieldValue> values(final NewIssue issue, final String priority) {
        final Map<FieldName, FieldValue> values = new LinkedHashMap<>();
        final String size = issue.size();
        if (size != null) {
            values.put(new FieldName(FieldNames.SIZE), new FieldValue.Option(size));
        }
        final Integer estimate = issue.estimateMinutes();
        if (estimate != null) {
            values.put(new FieldName(FieldNames.ESTIMATE), number(estimate));
        }
        values.put(
                new FieldName(FieldNames.WORKER),
                new FieldValue.Option(issue.worker() == Worker.MANUAL ? "Manual" : "Agent"));
        values.put(
                new FieldName(FieldNames.PRIORITY),
                new FieldValue.Option(IssuePriority.option("", priority)));
        return values;
    }

    /**
     * Whether an issue holds all a creation writes: on the board in the state planned, with every
     * value planned and a rank. One that does is a person's own, never an earlier try's leftover.
     */
    private boolean complete(final Issue item, final NewIssue issue, final String priority) {
        final String state = issue.state() == null ? workflow.states().getFirst() : issue.state();
        return item.onBoard()
                && state.equals(item.column())
                && item.fields().get(new FieldName(FieldNames.RANK)) != null
                && values(issue, priority).entrySet().stream()
                        .allMatch(
                                e -> FieldValues.same(e.getValue(), item.fields().get(e.getKey())));
    }

    /**
     * Sets a field of an issue made or taken: always on one made, on one taken unless it holds the
     * value already, or for the rank, any rank.
     */
    private static void value(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final String prefix,
            final IssueId issue,
            final @Nullable Issue left,
            final String name,
            final FieldValue value) {
        final FieldName field = new FieldName(name);
        if (left != null
                && (FieldValues.same(left.fields().get(field), value)
                        || (FieldNames.RANK.equals(name) && left.fields().get(field) != null))) {
            return;
        }
        out.add(new SetField(id(command, prefix + "field-" + name), issue, field, value));
    }

    /** Refuses a body the tracker does not take. */
    private static String longest(final String body) {
        if (body.length() > BodySections.LONGEST) {
            throw new StoreException.NotSavable(
                    "", "the body of a new issue is longer than the tracker takes");
        }
        return body;
    }

    /**
     * The issue an earlier try of a creation left, which a resend after an unknown outcome takes
     * rather than make it again: an open issue the window saw of the repository, title, plain body
     * and kind planned, that stands as such a try leaves one - for an issue under a parent, under
     * that parent or none; for one under none, under none and short of what the creation writes;
     * for a story, short of it. Null when there is none.
     *
     * @throws StoreException.NotSavable when several stand so, since none of them is surely the
     *     try's
     */
    private @Nullable Issue madeBefore(
            final ScopeRef scope,
            final String repository,
            final String title,
            final String body,
            final boolean story,
            final @Nullable IssueRef parent,
            final Set<IssueRef> taken,
            final Predicate<Issue> incomplete) {
        final List<Issue> same = new ArrayList<>();
        for (final String id : new TreeSet<>(seen.ids())) {
            final Issue item = seen.issue(id);
            if (item.open()
                    && scope.equals(item.scope())
                    && title.equals(item.title())
                    && plain(body).equals(plain(item.body()))
                    && STORY_TYPE.equals(item.type()) == story
                    && !taken.contains(item.ref())
                    && left(item, story, parent, incomplete)) {
                same.add(item);
            }
        }
        if (same.size() > 1) {
            throw new StoreException.NotSavable(
                    "",
                    "the person holds "
                            + same.size()
                            + " open issues with the title and body of a new one in "
                            + repository
                            + ", so none of them is taken as an earlier try's");
        }
        return same.isEmpty() ? null : same.getFirst();
    }

    private static boolean left(
            final Issue item,
            final boolean story,
            final @Nullable IssueRef parent,
            final Predicate<Issue> incomplete) {
        if (story) {
            return incomplete.test(item);
        }
        final IssueRef held = item.parent();
        if (parent != null) {
            return parent.equals(held) || held == null;
        }
        return held == null && incomplete.test(item);
    }

    private static String plain(final String body) {
        return body.replace("\r\n", "\n").replace('\r', '\n').strip();
    }

    /**
     * A story to make, of the issue type Story and with its priority and rank, on the board; or,
     * where {@code under} is given, the story an earlier try of the same command left.
     *
     * @param under the issues planned under it, by which a story left is known; null to make one
     *     whatever stands
     * @return the story the later commands name: its local id, or the reference of the one left
     */
    private IssueId newStory(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final NewIdea idea,
            final String marker,
            final @Nullable List<NewIssue> under,
            final Set<IssueRef> taken) {
        final LocalId local = storyLocal(command);
        final String title = idea.title().strip();
        final String body = longest(NewItemTexts.storyBody(idea, marker));
        final Issue left =
                under == null
                        ? null
                        : madeBefore(
                                own,
                                "the project's own repository",
                                title,
                                body,
                                true,
                                null,
                                taken,
                                item -> !storyComplete(item, idea, under));
        final IssueId target;
        if (left == null) {
            out.add(
                    new CreateIssue(
                            id(command, "story-create"), local, own, title, body, STORY_TYPE));
            target = local;
        } else {
            taken.add(left.ref());
            target = left.ref();
        }
        if (left == null || !left.onBoard()) {
            out.add(new PutOnBoard(id(command, "story-board"), target));
        }
        value(
                out,
                command,
                "story-",
                target,
                left,
                FieldNames.PRIORITY,
                new FieldValue.Option(IssuePriority.option("", idea.priority())));
        value(
                out,
                command,
                "story-",
                target,
                left,
                FieldNames.RANK,
                number(ranker.next(true, idea.priority())));
        return target;
    }

    /**
     * Whether a story holds all an idea's creation writes: on the board with its priority and a
     * rank, and a complete issue alike under it for each planned.
     */
    private boolean storyComplete(
            final Issue item, final NewIdea idea, final List<NewIssue> under) {
        return item.onBoard()
                && item.fields().get(new FieldName(FieldNames.RANK)) != null
                && FieldValues.same(
                        new FieldValue.Option(IssuePriority.option("", idea.priority())),
                        item.fields().get(new FieldName(FieldNames.PRIORITY)))
                && !cutOff(item, under, idea.priority());
    }

    /** Whether an issue planned under a story has no complete issue alike under it. */
    private boolean cutOff(final Issue story, final List<NewIssue> under, final String priority) {
        for (final NewIssue planned : under) {
            final String title = planned.title().strip();
            final String body = plain(NewItemTexts.issueBody(planned));
            boolean there = false;
            for (final String id : seen.ids()) {
                final Issue item = seen.issue(id);
                if (story.ref().equals(item.parent())
                        && complete(item, planned, priority)
                        && title.equals(item.title())
                        && body.equals(plain(item.body()))) {
                    there = true;
                    break;
                }
            }
            if (!there) {
                return true;
            }
        }
        return false;
    }

    private Translated createIdea(final Command.CreateIdea command, final Board board) {
        final NewIdea idea = command.idea();
        final Set<String> named = new HashSet<>();
        for (final NewIssue issue : idea.issues()) {
            if (!named.add(issue.repository())) {
                throw new StoreException.NotSavable(
                        "", "the idea names " + issue.repository() + " twice");
            }
        }
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        final Set<IssueRef> taken = new HashSet<>();
        final IssueId story = newStory(out, command.id(), idea, "", idea.issues(), taken);
        final IssueRef storyRef = story instanceof IssueRef ref ? ref : null;
        final List<IssueId> children = new ArrayList<>();
        int index = 0;
        for (final NewIssue issue : idea.issues()) {
            children.add(
                    newIssue(
                            out,
                            command.id(),
                            "issue" + index + "-",
                            issueLocal(command.id(), index),
                            issue,
                            idea.priority(),
                            storyRef,
                            board,
                            taken));
            index++;
        }
        if (storyRef == null) {
            if (!children.isEmpty()) {
                out.add(
                        new SetChildren(
                                id(command.id(), "children"),
                                story,
                                new Members.Exactly<>(children)));
            }
        } else {
            final Issue left = seen.issue(Objects.requireNonNull(seen.idOf(storyRef)));
            final List<IssueId> added =
                    children.stream()
                            .filter(
                                    c ->
                                            !(c instanceof IssueRef ref
                                                    && left.children().contains(ref)))
                            .toList();
            if (!added.isEmpty()) {
                out.add(
                        new SetChildren(
                                id(command.id(), "children"),
                                storyRef,
                                new Members.Changed<>(added, List.of())));
            }
        }
        return new Translated(
                command.id(), "new:" + command.id(), out, Map.of(), command.recheck());
    }

    /** The open story the window saw whose body carries the request's marker, or null. */
    private @Nullable Issue markedStory(final String marker) {
        if (marker.isBlank()) {
            return null;
        }
        for (final String id : new TreeSet<>(seen.ids())) {
            final Issue item = seen.issue(id);
            if (STORY_TYPE.equals(item.type()) && item.open() && item.body().contains(marker)) {
                return item;
            }
        }
        return null;
    }

    private Translated createStory(final Command.CreateStory command, final Board board) {
        final var story = command.story();
        final Issue marked = markedStory(story.marker());
        final String taken = marked == null ? "" : Objects.requireNonNull(seen.idOf(marked.ref()));
        final List<IssueId> children = new ArrayList<>();
        final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
        for (int index = 0; index < story.existing().size(); index++) {
            final String id = story.existing().get(index);
            final Issue held = seen.issue(id);
            final String state =
                    board.issue(id)
                            .map(org.fuin.porelo.planner.store.Issue::state)
                            .orElse(
                                    Objects.requireNonNullElse(
                                            held.column(), workflow.states().getFirst()));
            if (!held.open() || workflow.closed().contains(state)) {
                throw new StoreException.NotSavable(
                        id, "the issue " + id + " is closed; a new story takes open issues only");
            }
            if (!workflow.states().contains(state)) {
                throw new StoreException.NotSavable(
                        id,
                        "the issue "
                                + id
                                + " stands outside the workflow; a new story takes issues of the"
                                + " workflow only");
            }
            takeable(board, "", id, held, taken, "existing[" + index + "]");
            children.add(held.ref());
            for (final Part part :
                    List.of(Part.Own.PARENT, Part.Own.OPEN, Part.Own.COLUMN, Part.Own.ON_BOARD)) {
                Guards.add(extra, held.ref(), part);
            }
        }
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        if (marked == null) {
            newStory(
                    out,
                    command.id(),
                    new NewIdea(
                            story.title(), story.gain(), story.test(), story.priority(), List.of()),
                    story.marker(),
                    null,
                    new HashSet<>());
            out.add(
                    new SetChildren(
                            id(command.id(), "children"),
                            storyLocal(command.id()),
                            new Members.Exactly<>(children)));
        } else {
            // The story an earlier try made is taken and given what that try left out; what
            // hangs under it since stays after.
            if (!marked.onBoard()) {
                out.add(new PutOnBoard(id(command.id(), "story-board"), marked.ref()));
            }
            value(
                    out,
                    command.id(),
                    "story-",
                    marked.ref(),
                    marked,
                    FieldNames.PRIORITY,
                    new FieldValue.Option(IssuePriority.option("", story.priority())));
            value(
                    out,
                    command.id(),
                    "story-",
                    marked.ref(),
                    marked,
                    FieldNames.RANK,
                    number(ranker.next(true, story.priority())));
            final List<IssueId> wanted = new ArrayList<>(children);
            marked.children().stream().filter(c -> !wanted.contains(c)).forEach(wanted::add);
            if (!wanted.equals(List.copyOf(marked.children()))) {
                out.add(
                        new SetChildren(
                                id(command.id(), "children"),
                                marked.ref(),
                                new Members.Exactly<>(wanted)));
            }
        }
        return new Translated(command.id(), "new:" + command.id(), out, extra, command.recheck());
    }

    private Translated addUnlisted(final Command.AddUnlisted command, final Board board) {
        final String issue = command.issue();
        final Issue held = seen.issue(issue);
        final boolean story = STORY_TYPE.equals(held.type());
        if (!held.open() || held.onBoard()) {
            // A person closed it or put it on the board since the window offered it.
            throw new StoreException.Changed(List.of(issue));
        }
        if (story && !own.equals(held.scope())) {
            throw new StoreException.NotSavable(
                    issue,
                    "It is of the issue type Story outside the project's own repository,"
                            + warned(Warning.STORY_OUTSIDE_OWN_REPOSITORY));
        }
        checkParent(board, issue, held, story);
        checkBlockers(board, issue, held);
        if (story) {
            checkBlocksNoIssue(issue, held);
        }
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        out.add(new PutOnBoard(id(command.id(), "board"), held.ref()));
        if (!story) {
            out.add(new MoveTo(id(command.id(), "move"), held.ref(), workflow.states().getFirst()));
            field(out, command.id(), held, FieldNames.WORKER, new FieldValue.Option("Manual"));
        }
        // A Priority the planner does not know is kept as it is and ranked with Medium.
        final FieldValue heldPriority = held.fields().get(new FieldName(FieldNames.PRIORITY));
        final String words = FieldValues.words(heldPriority);
        final String priority =
                Objects.requireNonNullElse(
                        words == null ? null : IssuePriority.read(words), "Medium");
        if (heldPriority == null) {
            field(
                    out,
                    command.id(),
                    held,
                    FieldNames.PRIORITY,
                    new FieldValue.Option(IssuePriority.option(command.issue(), priority)));
        }
        field(out, command.id(), held, FieldNames.RANK, number(ranker.next(story, priority)));
        final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
        for (final Part part :
                List.of(
                        Part.Own.ON_BOARD,
                        Part.Own.OPEN,
                        Part.Own.TITLE,
                        Part.Own.TYPE,
                        Part.Own.PARENT,
                        Part.Own.BLOCKED_BY)) {
            Guards.add(extra, held.ref(), part);
        }
        return new Translated(command.id(), command.issue(), out, extra, command.recheck());
    }

    /**
     * The end of a refusal for an add the board would show only as a warned issue: what it would
     * then show, naming the warning.
     */
    private static String warned(final String warning) {
        return " so the board would show the issue only as a warned issue no work starts on ("
                + warning
                + ").";
    }

    /** An item of the project the window saw, on the board or archived; null for any other. */
    private @Nullable Issue item(final @Nullable String id) {
        final Issue found = id == null ? null : seen.find(id);
        return found != null && (found.onBoard() || found.archived()) ? found : null;
    }

    /**
     * Refuses an issue the board would show only as a warned issue for its parent: one under an
     * issue that is no item of the project, under a story or issue the board does not place, under
     * a sub-issue, or an issue under an issue of another repository.
     */
    private void checkParent(
            final Board board, final String issue, final Issue held, final boolean story) {
        final IssueRef reference = held.parent();
        if (reference == null) {
            return;
        }
        final String named = seen.idOf(reference);
        final Issue parent = item(named);
        if (named == null || parent == null) {
            throw new StoreException.NotSavable(
                    issue,
                    "Add its parent "
                            + (named == null ? reference.value() : named)
                            + " to the project first; it is no item of it,"
                            + warned(Warning.PARENT_OUTSIDE_PROJECT));
        }
        final boolean parentStory = STORY_TYPE.equals(parent.type());
        final boolean placed =
                parentStory ? board.story(named).isPresent() : board.issue(named).isPresent();
        if (!placed) {
            throw new StoreException.NotSavable(
                    issue,
                    "Its parent "
                            + named
                            + " is not on the board, as one archived, listed apart outside the"
                            + " workflow or left out,"
                            + warned(Warning.DEPENDS_ON_UNPLACED)
                            + " Repair the parent first.");
        }
        if (!parentStory && board.issue(named).orElseThrow().parent() != null) {
            throw new StoreException.NotSavable(
                    issue,
                    "Its parent "
                            + named
                            + " is a sub-issue itself,"
                            + warned(Warning.SUB_ISSUE_OF_SUB_ISSUE));
        }
        if (!story && !parentStory && !parent.scope().equals(held.scope())) {
            throw new StoreException.NotSavable(
                    issue,
                    "It stands under an issue of another repository,"
                            + warned(Warning.PARENT_IN_OTHER_REPOSITORY));
        }
    }

    /**
     * Refuses an issue the board would show only as a warned issue for what blocks it: a story, or
     * an item the board does not place. A blocker that is no item leaves the issue waiting on it,
     * so it is taken.
     */
    private void checkBlockers(final Board board, final String issue, final Issue held) {
        for (final IssueRef blocker : held.blockedBy()) {
            final String id = seen.idOf(blocker);
            final Issue found = item(id);
            if (id == null || found == null) {
                continue;
            }
            if (STORY_TYPE.equals(found.type())) {
                throw new StoreException.NotSavable(
                        issue, "It is blocked by a story," + warned(Warning.BLOCKED_BY_STORY));
            }
            if (board.issue(id).isEmpty()) {
                throw new StoreException.NotSavable(
                        issue,
                        "Its blocker "
                                + id
                                + " is not on the board, as one archived, listed apart outside the"
                                + " workflow or left out,"
                                + warned(Warning.DEPENDS_ON_UNPLACED)
                                + " Repair the blocker first.");
            }
        }
    }

    /** Refuses a story that blocks an item of the project. */
    private void checkBlocksNoIssue(final String issue, final Issue held) {
        for (final String id : new TreeSet<>(seen.ids())) {
            final Issue each = item(id);
            if (each != null && each.blockedBy().contains(held.ref())) {
                throw new StoreException.NotSavable(
                        issue,
                        "It blocks "
                                + id
                                + ", and once a story blocks it, the board would show that issue"
                                + " only as a warned issue no work starts on ("
                                + Warning.BLOCKED_BY_STORY
                                + ").");
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static CommandId id(final String command, final String suffix) {
        return new CommandId(command + "/" + suffix);
    }

    /** A comment's text, a refusal made the item's own. */
    private static String comment(
            final String item, final java.util.function.Supplier<String> text) {
        try {
            return text.get();
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(item, "its reason " + e.getMessage());
        }
    }
}
