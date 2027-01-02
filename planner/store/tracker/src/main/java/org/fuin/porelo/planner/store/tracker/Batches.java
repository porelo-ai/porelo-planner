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
import org.fuin.porelo.issues.api.model.Author;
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
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.CommentView;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.FiguresChange;
import org.fuin.porelo.planner.store.issues.FiguresComment;
import org.fuin.porelo.planner.store.issues.FiguresEntry;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.PriorityOptions;
import org.fuin.porelo.planner.store.issues.ResultParts;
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
     * @param commands the planner's ids of its commands, in their order
     * @param stories the commands of the batch that write a story's Status after its issues, which
     *     none of the planner's commands owns: one refused takes none of them back
     */
    record Planned(Batch batch, List<String> commands, Set<CommandId> stories) {

        /** A batch that writes no story's Status beside its commands. */
        Planned(final Batch batch, final List<String> commands) {
            this(batch, commands, Set.of());
        }
    }

    /**
     * What a planner's command writes only once the rest of it stands. Commands of one request each
     * stand on their own, so what may never stand without an earlier one goes in a call after it.
     *
     * @param command the planner's id of the command
     * @param issue the issue it writes
     * @param steps what is written then, each step in a call of its own once the one before stands
     */
    record After(
            String command,
            IssueRef issue,
            List<List<org.fuin.porelo.issues.api.command.Command>> steps) {}

    /**
     * What the commands become.
     *
     * @param batches the batches, in the order of their first command
     * @param unchanged the planner's ids of the commands that write nothing, since the issue holds
     *     what they would write already
     * @param stale the planner's ids of the commands that stand on an issue the board holds in
     *     another version than the window saw: none of them is sent, each is a conflict
     * @param taken the parts a person wrote since a result was judged, by the planner's id of the
     *     command that would write over them: it is not sent, and is a conflict at them
     * @param named what a create that takes an item of an earlier try comes to, by its id: the item
     *     first, then its issues, each by its reference or the local id it is made under
     * @param after what the commands write in a call of its own, once their batches stand
     */
    record Plan(
            List<Planned> batches,
            List<String> unchanged,
            List<String> stale,
            Map<String, List<String>> taken,
            Map<String, List<IssueId>> named,
            List<After> after) {

        /**
         * What the commands become when none of them stands on an issue changed since it was seen.
         *
         * @param batches the batches, in the order of their first command
         * @param unchanged the planner's ids of the commands that write nothing
         */
        Plan(final List<Planned> batches, final List<String> unchanged) {
            this(batches, unchanged, List.of(), Map.of(), Map.of(), List.of());
        }
    }

    /**
     * What one planner command comes to before it is joined with others, with what it names of an
     * item it takes from an earlier try, as {@link Plan#named} tells it, and what it writes only
     * once the rest stands.
     */
    private record Translated(
            String id,
            String primary,
            List<org.fuin.porelo.issues.api.command.Command> commands,
            Map<IssueRef, Set<Part>> extra,
            org.fuin.porelo.planner.store.Recheck recheck,
            List<IssueId> named,
            List<List<org.fuin.porelo.issues.api.command.Command>> after) {

        /** A command that is written in one call. */
        Translated(
                final String id,
                final String primary,
                final List<org.fuin.porelo.issues.api.command.Command> commands,
                final Map<IssueRef, Set<Part>> extra,
                final org.fuin.porelo.planner.store.Recheck recheck,
                final List<IssueId> named) {
            this(id, primary, commands, extra, recheck, named, List.of());
        }

        /** A command that takes nothing an earlier try left. */
        Translated(
                final String id,
                final String primary,
                final List<org.fuin.porelo.issues.api.command.Command> commands,
                final Map<IssueRef, Set<Part>> extra,
                final org.fuin.porelo.planner.store.Recheck recheck) {
            this(id, primary, commands, extra, recheck, List.of());
        }
    }

    /** Why a plan's mark is refused on a board without the field {@code Plan}. */
    static final String NO_PLAN_FIELD =
            "the project's board has no text field Plan, which a released plan marks its issues in";

    /** What the raise of a new issue's story is called among the steps of its command. */
    private static final String RAISE = "raise";

    private final Seen seen;

    private final Workflow workflow;

    private final Function<String, ScopeRef> scopes;

    private final ScopeRef own;

    private final Ranker ranker;

    private final PriorityOptions options;

    private final Takes takes;

    /** Whether the project's board holds the field {@code Plan}. */
    private final boolean planField;

    private final StoryColumns columns;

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
     * @param options the tracker's options for the planner's priorities
     * @param planField whether the project's board holds the field {@code Plan}; without it a
     *     plan's mark is refused, never sent
     * @param takes what the tracker takes, whose limit of a text each body is held to
     * @param columns the Status a story takes after its issues
     */
    Batches(
            final Seen seen,
            final Workflow workflow,
            final Function<String, ScopeRef> scopes,
            final ScopeRef own,
            final Ranker ranker,
            final PriorityOptions options,
            final boolean planField,
            final Takes takes,
            final StoryColumns columns) {
        this.takes = takes;
        this.columns = columns;
        this.seen = seen;
        this.workflow = workflow;
        this.scopes = scopes;
        this.own = own;
        this.ranker = ranker;
        this.options = options;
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
     * @param options the tracker's options for the planner's priorities
     */
    Batches(
            final Seen seen,
            final Workflow workflow,
            final Function<String, ScopeRef> scopes,
            final ScopeRef own,
            final Ranker ranker,
            final PriorityOptions options) {
        this(
                seen,
                workflow,
                scopes,
                own,
                ranker,
                options,
                true,
                Takes.ALL.withPriorities(options.words()),
                StoryColumns.NONE);
    }

    /**
     * Names the issues whose comments the commands need read before they are planned: each issue a
     * reason is written for, so a reason a comment keeps already is never posted again, and one a
     * try before left out is posted now, each issue a stage comments on, and each a run's figures
     * are added to, whose comments are the memory of what was added.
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
            if (command instanceof Command.SaveResult save
                    && (save.stage() != null
                            || save.result().verdicts().stream()
                                    .anyMatch(verdict -> verdict.reason() != null))) {
                needed.add(seen.ref(save.issue()));
            }
            if (command instanceof Command.AddFigures add) {
                needed.add(seen.ref(add.issue()));
            }
        }
        return needed;
    }

    /** The bodies of the comments the project's own accounts wrote on an issue. */
    private List<String> bodies(final Issue held) {
        return commentsOf(held).stream().map(Comment::text).toList();
    }

    /**
     * The comments the project's own accounts wrote on an issue, as read for this plan, oldest
     * first: anyone who may comment can write the planner's marks.
     */
    private List<Comment> commentsOf(final Issue held) {
        final List<Comment> read = comments.get(held.ref());
        if (read == null) {
            throw new IllegalArgumentException("The comments of " + held.ref() + " were not read");
        }
        return read.stream().filter(Batches::ofTheProject).toList();
    }

    private static boolean ofTheProject(final Comment comment) {
        final Author author = comment.author();
        // On a tracker that names no author, leaving these out would add every run sent again.
        return author == null
                || switch (author.standing()) {
                    case OWNER, MEMBER, COLLABORATOR -> true;
                    case CONTRIBUTOR, NONE -> false;
                };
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
        final List<Command> sent = new ArrayList<>();
        final List<String> unchanged = new ArrayList<>();
        final List<String> stale = new ArrayList<>();
        final List<Map<IssueRef, Set<Part>>> written = new ArrayList<>();
        final List<Map<IssueRef, Set<Part>>> guarded = new ArrayList<>();
        final List<Set<String>> asks = new ArrayList<>();
        final List<@Nullable String> raises = new ArrayList<>();
        final Set<String> staleAsks = new LinkedHashSet<>();
        final Map<String, List<String>> taken = new LinkedHashMap<>();
        final Map<String, List<IssueId>> named = new LinkedHashMap<>();
        final Set<String> figured = new HashSet<>();
        final List<After> after = new ArrayList<>();
        for (final Command command : commands) {
            if (command instanceof Command.AddFigures add && !figured.add(add.issue())) {
                // Worked out on the same fields, it would take back what the first one adds.
                stale.add(command.id());
                continue;
            }
            final List<String> theirs = taken(command, board);
            if (!theirs.isEmpty()) {
                taken.put(command.id(), theirs);
                staleAsks.addAll(asked(command, board));
                continue;
            }
            final Translated each = translate(command, board);
            if (!each.named().isEmpty()) {
                named.put(command.id(), each.named());
            }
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
            if (!each.after().isEmpty()) {
                after.add(new After(each.id(), seen.ref(each.primary()), each.after()));
            }
            translated.add(each);
            sent.add(command);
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
        final StoryStatuses stories = new StoryStatuses(seen, workflow, columns, board);
        for (int i = 0; i < count; i++) {
            stories.sent(group[i], sent.get(i), translated.get(i).commands());
        }
        final Map<Integer, List<MoveTo>> follow = stories.moves();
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
                    for (final org.fuin.porelo.issues.api.command.Command one :
                            translated.get(each).commands()) {
                        if (!raisedBefore(joined, one, translated.get(each))) {
                            joined.add(one);
                        }
                    }
                    parts.add(guarded.get(each));
                }
            }
            // Last, since a batch stops at its first failure: the story never moves without its
            // issue.
            final List<MoveTo> last = follow.getOrDefault(first, List.of());
            joined.addAll(last);
            batches.add(
                    new Planned(
                            new Batch(
                                    new BatchId(String.join("+", ids)),
                                    Guards.expectations(parts, seen),
                                    joined),
                            List.copyOf(ids),
                            last.stream()
                                    .map(MoveTo::id)
                                    .collect(java.util.stream.Collectors.toUnmodifiableSet())));
        }
        return new Plan(
                List.copyOf(batches),
                List.copyOf(unchanged),
                List.copyOf(stale),
                Map.copyOf(taken),
                Map.copyOf(named),
                List.copyOf(after));
    }

    /**
     * The parts a result would write over a person's, judged on the text its body is built from.
     */
    private List<String> taken(final Command command, final Board board) {
        if (!(command instanceof Command.SaveResult save) || save.stood().isEmpty()) {
            return List.of();
        }
        return board.issue(save.issue())
                .map(issue -> ResultParts.taken(issue, save.result(), save.stood()))
                .orElse(List.of());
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
                    case Command.SaveResult save -> save.issue();
                    case Command.AddFigures add -> add.issue();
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
     * Turns a stage's result for an issue into its move, its size and estimate, the sections of its
     * body the result fills or a verdict's reason, and the stage's comment.
     */
    private Translated result(final Command.SaveResult command, final Board board) {
        final String id = command.issue();
        final Issue held = seen.issue(id);
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        final Map<IssueRef, Set<Part>> extra = new LinkedHashMap<>();
        for (final StageResult.Verdict verdict : command.result().verdicts()) {
            completes(id, held, verdict.from(), verdict.to(), board);
            state(out, command.id(), held, verdict.to(), false, board);
            final String reason = verdict.reason();
            if (reason != null && !told(held, new Writes.Reason(verdict.to(), reason))) {
                final Writes.Reason kept = new Writes.Reason(verdict.to(), reason);
                out.add(
                        new AddComment(
                                id(command.id(), "readiness"),
                                held.ref(),
                                comment(id, () -> ReadinessComment.write(kept))));
                // No version tells a comment, so only the comments read above keep it from standing
                // twice; a try whose end is not known is not sent again before they show it.
                Guards.add(extra, held.ref(), Guards.WHOLE);
            }
        }
        for (final StageResult.ForIssue given : command.result().issues()) {
            completes(id, held, given.from(), given.to(), board);
            state(out, command.id(), held, given.to(), false, board);
            field(out, command.id(), held, FieldNames.SIZE, new FieldValue.Option(given.size()));
            final Integer minutes = given.estimateMinutes();
            if (minutes != null) {
                field(out, command.id(), held, FieldNames.ESTIMATE, number(minutes));
            }
            final @Nullable String body = resultBody(given, held, command.result());
            if (body != null && !body.equals(held.body())) {
                out.add(new SetBody(id(command.id(), "body"), held.ref(), body));
            }
        }
        final StageEntry stage = command.stage();
        if (stage != null) {
            stage(out, command.id(), held, stage);
            Guards.add(extra, held.ref(), Guards.WHOLE);
        }
        return new Translated(command.id(), id, out, extra, command.recheck());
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
            final String text =
                    BodySections.read(held.body()).withResult(result.kind(), given).text();
            if (!text.equals(held.body()) && !takes.mostText().holds(text)) {
                throw new StoreException.NotSavable(
                        given.id(), "with the result its text is " + takes.mostText().longer());
            }
            return text;
        } catch (final BodySections.Ambiguous e) {
            // Never written over a guess; the board names the body for a person to repair.
            return null;
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    given.id(), "its body cannot hold the result: " + e.getMessage());
        }
    }

    /** The comment of a stage, unless one of its key stands. */
    private void stage(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final Issue held,
            final StageEntry entry) {
        if (!stageWritten(held, entry)) {
            final String id = Objects.requireNonNull(seen.idOf(held.ref()));
            out.add(
                    new AddComment(
                            id(command, "stage"),
                            held.ref(),
                            comment(id, () -> StageComment.write(entry))));
        }
    }

    /**
     * Turns a run's figures into the comment that keeps them and the sums of the issue's fields. A
     * field an earlier run's write left out is set first, so the new comment's base is what stands
     * and a try that stops anywhere is finished by the next.
     */
    private Translated figures(final Command.AddFigures command) {
        final String id = command.issue();
        final Issue held = seen.issue(id);
        final List<FiguresEntry> earlier = new ArrayList<>();
        for (final Comment comment : commentsOf(held)) {
            switch (FiguresComment.read(
                            new CommentView(
                                    comment.ref().value(), comment.text(), comment.written()))
                    .orElse(null)) {
                case null -> {
                    // A person's comment, or one of another kind.
                }
                case FiguresComment.Kept kept -> earlier.add(kept.entry());
                case FiguresComment.Broken broken ->
                        throw new StoreException.NotSavable(
                                id, broken.fault() + "; no figures are added beside it");
            }
        }
        final Map<String, String> fields = new LinkedHashMap<>();
        for (final String field :
                List.of(FieldNames.MINUTES, FieldNames.TOKENS, FieldNames.STAGES)) {
            final FieldValue value = held.fields().get(new FieldName(field));
            if (value != null) {
                fields.put(
                        field,
                        value instanceof FieldValue.Number number
                                ? number.value().toPlainString()
                                : Objects.requireNonNullElse(FieldValues.words(value), "?"));
            }
        }
        final FiguresChange change = FiguresChange.of(id, earlier, fields, command.figures());
        // A tracker may refuse one command of a request and take the others, so each step is sent
        // once the one before stands: a comment whose base never stood hides both runs, and sums
        // without their comment are added again by the next try.
        final List<List<org.fuin.porelo.issues.api.command.Command>> steps = new ArrayList<>();
        steps.add(sums(command.id() + "/left", held, change.settled()));
        final FiguresEntry entry = change.entry();
        if (entry != null) {
            steps.add(
                    List.of(
                            new AddComment(
                                    id(command.id(), "figures"),
                                    held.ref(),
                                    comment(id, () -> FiguresComment.write(entry)))));
        }
        steps.add(sums(command.id(), held, change.sums()));
        steps.removeIf(List::isEmpty);
        final List<org.fuin.porelo.issues.api.command.Command> out =
                steps.isEmpty() ? List.of() : steps.removeFirst();
        // The whole issue is guarded, so sums another save wrote meanwhile are never lost. No
        // version tells a comment, so a save cut off right after its comment meanwhile is not seen.
        return new Translated(
                command.id(),
                id,
                out,
                out.isEmpty() ? Map.of() : Map.of(held.ref(), Set.of(Guards.WHOLE)),
                command.recheck(),
                List.of(),
                steps);
    }

    private static List<org.fuin.porelo.issues.api.command.Command> sums(
            final String command, final Issue held, final Map<String, Double> sums) {
        final List<org.fuin.porelo.issues.api.command.Command> out = new ArrayList<>();
        sums.forEach(
                (name, sum) ->
                        out.add(
                                new SetField(
                                        id(command, "field-" + name),
                                        held.ref(),
                                        new FieldName(name),
                                        new FieldValue.Number(BigDecimal.valueOf(sum)))));
        return out;
    }

    /** Whether a comment keeping a closing reason stands on the issue already. */
    private boolean kept(final Issue held, final Writes.Reason reason) {
        return bodies(held).stream().anyMatch(b -> ClosingComment.keeps(b, reason));
    }

    /** Whether a comment keeping a readiness reason stands on the issue already. */
    private boolean told(final Issue held, final Writes.Reason reason) {
        return bodies(held).stream().anyMatch(b -> ReadinessComment.keeps(b, reason));
    }

    /** Whether the comment of the same stage, found by its key, stands on the issue already. */
    private boolean stageWritten(final Issue held, final StageEntry entry) {
        return bodies(held).stream()
                .map(body -> StageComment.read(new CommentView("comment", body, Instant.EPOCH)))
                .anyMatch(
                        read ->
                                read.orElse(null) instanceof final StageComment.Stage stage
                                        && stage.entry().key().equals(entry.key()));
    }

    // ------------------------------------------------------------------ one command

    private Translated translate(final Command command, final Board board) {
        return switch (command) {
            case Command.Write write -> write(write, board);
            case Command.SetFields set -> fields(set);
            case Command.SetText set -> text(set);
            case Command.SetBlockers set -> blockers(set);
            case Command.SetStoryIssues set -> storyIssues(set, board);
            case Command.SaveResult save -> result(save, board);
            case Command.AddFigures add -> figures(add);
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
                    options.field(),
                    new FieldValue.Option(option(id, priority)));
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
            // No version tells a comment, so only the comments read above keep it from standing
            // twice; a try whose end is not known is not sent again before they show it.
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
                                options.field(),
                                new FieldValue.Option(option(command.issue(), fields.priority())));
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
        final String body =
                BodySections.edited(command.item(), held.body(), edit, takes.mostText());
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
                        Objects.requireNonNullElse(issue.priority(), FILLED_IN),
                        issue.priority() != null,
                        story == null ? null : story.ref(),
                        board,
                        new HashSet<>(),
                        command.since());
        if (story != null && !closed(made)) {
            // Before the link, which changes the story: a raise refused is then sent again with it.
            final String standing = board.story(story(issue)).map(Story::priority).orElse(null);
            if (issue.raises(standing)) {
                out.add(
                        new SetField(
                                id(command.id(), RAISE),
                                story.ref(),
                                new FieldName(options.field()),
                                new FieldValue.Option(
                                        option(story(issue), issue.storyPriority()))));
            }
            hang(out, id(command.id(), "story"), story, made);
            // A story closed since the window saw it takes no new issue.
            Guards.add(extra, story.ref(), Part.Own.OPEN);
        }
        return new Translated(
                command.id(),
                "new:" + command.id(),
                out,
                extra,
                command.recheck(),
                made instanceof IssueRef ? List.of(made) : List.of());
    }

    private static String story(final NewIssue issue) {
        return Objects.requireNonNull(issue.story());
    }

    /**
     * Whether another new issue of the same batch raises the story before this one does: a batch
     * stops at its first failure, so that raise stands wherever this one would be reached.
     */
    private static boolean raisedBefore(
            final List<org.fuin.porelo.issues.api.command.Command> joined,
            final org.fuin.porelo.issues.api.command.Command command,
            final Translated of) {
        return command instanceof SetField raise
                && raise.id().equals(id(of.id(), RAISE))
                && of.commands().size() > 1
                && joined.stream()
                        .anyMatch(
                                other ->
                                        other instanceof SetField set
                                                && set.issue().equals(raise.issue())
                                                && set.field().equals(raise.field())
                                                && Objects.equals(set.value(), raise.value()));
    }

    /** Whether an issue is one that stands and that a person closed. */
    private boolean closed(final IssueId issue) {
        return issue instanceof IssueRef ref
                && !seen.issue(Objects.requireNonNull(seen.idOf(ref))).open();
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
     * an earlier try of the same command left, finished with what it lacks; a value that stands on
     * it is never changed, and one closed since gets nothing.
     *
     * @param chosen whether a person chose the priority, or the planner filled it in
     * @param since when the earliest such try began, or null when there was none
     * @return the issue the later commands name: its local id, or the reference of the one left
     */
    private IssueId newIssue(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final String prefix,
            final LocalId local,
            final NewIssue issue,
            final String priority,
            final boolean chosen,
            final @Nullable IssueRef parent,
            final Board board,
            final Set<IssueRef> taken,
            final @Nullable Instant since) {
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
        final Issue left = madeBefore(scope, repository, title, body, false, parent, taken, since);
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
            if (!left.open()) {
                return left.ref();
            }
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
        if (left == null
                || !left.onBoard()
                || left.column() == null
                || workflow.states().getFirst().equals(left.column())
                        && !state.equals(left.column())) {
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
        newPriority(out, command, prefix, target, left, priority, chosen);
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

    /** The priority the planner gives an item whose person named none. */
    private static final String FILLED_IN = Takes.FILLED_IN;

    /**
     * Whether a new idea's or story's priority was chosen by a person. Neither says whether it was
     * named, so the one the planner fills in counts as filled in.
     */
    private static boolean chosen(final String priority) {
        return !FILLED_IN.equals(priority);
    }

    /**
     * Sets the priority of an item made or taken; one the planner filled in is left unwritten where
     * the tracker has no option for it, and one a person chose is refused there.
     */
    private void newPriority(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final String prefix,
            final IssueId issue,
            final @Nullable Issue left,
            final String priority,
            final boolean chosen) {
        if (chosen || options.holds(priority)) {
            value(
                    out,
                    command,
                    prefix,
                    issue,
                    left,
                    options.field(),
                    new FieldValue.Option(option("", priority)));
        }
    }

    /**
     * Sets a field of an issue made or taken: always on one made, on one taken only where it holds
     * no value, since one that stands may be a person's.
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
        if (left != null && left.fields().get(field) != null) {
            return;
        }
        out.add(new SetField(id(command, prefix + "field-" + name), issue, field, value));
    }

    /** The tracker's option for a priority; one it has none for is refused with its name. */
    private String option(final String id, final @Nullable String priority) {
        final String asked = Objects.requireNonNullElse(priority, "");
        takes.lacks(asked)
                .ifPresent(
                        why -> {
                            throw new StoreException.NotSavable(id, why);
                        });
        return options.option(id, asked);
    }

    /** Refuses a body the tracker does not take. */
    private String longest(final String body) {
        final Takes.Most most = takes.mostText();
        if (!most.holds(body)) {
            throw new StoreException.NotSavable(
                    "", "The new item's text is " + most.longer() + ".");
        }
        return body;
    }

    /**
     * The issue an earlier try of a creation left, which a resend takes rather than make it again:
     * one the window saw of the repository, title, plain body and kind planned that was made since
     * that try began; an issue planned under a parent stands under that parent or none. Null when
     * there is none, or no earlier try. An issue made before is a person's own, whatever it lacks.
     *
     * @param since when the earliest earlier try began, null for none
     * @throws StoreException.NotSavable when several stand so, or the tracker or the planner does
     *     not know the time that tells, since none of them is surely the try's
     */
    private @Nullable Issue madeBefore(
            final ScopeRef scope,
            final String repository,
            final String title,
            final String body,
            final boolean story,
            final @Nullable IssueRef parent,
            final Set<IssueRef> taken,
            final @Nullable Instant since) {
        if (since == null) {
            return null;
        }
        final List<Issue> same = new ArrayList<>();
        boolean undated = false;
        for (final String id : new TreeSet<>(seen.ids())) {
            final Issue item = seen.issue(id);
            if (!scope.equals(item.scope())
                    || !title.equals(item.title())
                    || !plain(body).equals(plain(item.body()))
                    || STORY_TYPE.equals(item.type()) != story
                    || taken.contains(item.ref())
                    || parent != null && item.parent() != null && !parent.equals(item.parent())) {
                continue;
            }
            final Instant created = item.created();
            if (created == null || since.equals(Command.Create.UNKNOWN)) {
                if (item.open()) {
                    undated = true;
                    same.add(item);
                }
            } else if (!created.isBefore(since)) {
                same.add(item);
            }
        }
        if (undated || same.size() > 1) {
            throw new StoreException.NotSavable(
                    "",
                    "the person holds "
                            + same.size()
                            + (same.size() == 1 ? " issue" : " issues")
                            + " with the title and body of a new one in "
                            + repository
                            + (undated ? ", and when the save made it is not known" : "")
                            + ", so none of them is taken as an earlier try's");
        }
        return same.isEmpty() ? null : same.getFirst();
    }

    /** The title of the item a create makes, as it is written; empty for any other command. */
    static String title(final Command command) {
        return switch (command) {
            case Command.CreateIssue create -> create.issue().title().strip();
            case Command.CreateIdea create -> create.idea().title().strip();
            case Command.CreateStory create -> create.story().title().strip();
            default -> "";
        };
    }

    static String plain(final String body) {
        return body.replace("\r\n", "\n").replace('\r', '\n').strip();
    }

    /**
     * A story to make, of the issue type Story and with its priority and rank, on the board; or,
     * the story an earlier try of the same command left.
     *
     * @param since when the earliest such try began; null to make one whatever stands
     * @return the story the later commands name: its local id, or the reference of the one left
     */
    private IssueId newStory(
            final List<org.fuin.porelo.issues.api.command.Command> out,
            final String command,
            final NewIdea idea,
            final String marker,
            final Set<IssueRef> taken,
            final @Nullable Instant since) {
        final LocalId local = storyLocal(command);
        final String title = idea.title().strip();
        final String body = longest(NewItemTexts.storyBody(idea, marker));
        final Issue left =
                madeBefore(
                        own, "the project's own repository", title, body, true, null, taken, since);
        final IssueId target;
        if (left == null) {
            out.add(
                    new CreateIssue(
                            id(command, "story-create"), local, own, title, body, STORY_TYPE));
            target = local;
        } else {
            taken.add(left.ref());
            if (!left.open()) {
                return left.ref();
            }
            target = left.ref();
        }
        if (left == null || !left.onBoard()) {
            out.add(new PutOnBoard(id(command, "story-board"), target));
        }
        newPriority(out, command, "story-", target, left, idea.priority(), chosen(idea.priority()));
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
        final IssueId story = newStory(out, command.id(), idea, "", taken, command.since());
        if (closed(story)) {
            // A person closed the idea the earlier try made: it is named and left as it is.
            return new Translated(
                    command.id(),
                    "new:" + command.id(),
                    out,
                    Map.of(),
                    command.recheck(),
                    List.of(story));
        }
        final IssueRef storyRef = story instanceof IssueRef ref ? ref : null;
        // No issue gives the story its state, so it holds the first; one an earlier try left keeps
        // what it holds.
        if (idea.issues().isEmpty()
                && (storyRef == null
                        || seen.issue(Objects.requireNonNull(seen.idOf(storyRef))).column()
                                == null)) {
            out.add(
                    new MoveTo(
                            id(command.id(), "story-move"), story, workflow.states().getFirst()));
        }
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
                            chosen(idea.priority()),
                            storyRef,
                            board,
                            taken,
                            // The story is made first, so without it none of its issues stands.
                            storyRef == null ? null : command.since()));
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
        final List<IssueId> names = new ArrayList<>();
        if (storyRef != null) {
            names.add(storyRef);
            names.addAll(children);
        }
        return new Translated(
                command.id(), "new:" + command.id(), out, Map.of(), command.recheck(), names);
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
                    new HashSet<>(),
                    null);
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
            newPriority(
                    out,
                    command.id(),
                    "story-",
                    marked.ref(),
                    marked,
                    story.priority(),
                    chosen(story.priority()));
            value(
                    out,
                    command.id(),
                    "story-",
                    marked.ref(),
                    marked,
                    FieldNames.RANK,
                    number(ranker.next(true, story.priority())));
            final List<IssueId> added =
                    children.stream()
                            .filter(
                                    c ->
                                            !(c instanceof IssueRef ref
                                                    && marked.children().contains(ref)))
                            .toList();
            if (!added.isEmpty()) {
                final List<IssueId> wanted = new ArrayList<>(marked.children());
                wanted.addAll(added);
                out.add(
                        new SetChildren(
                                id(command.id(), "children"),
                                marked.ref(),
                                new Members.Exactly<>(wanted)));
            }
        }
        return new Translated(
                command.id(),
                "new:" + command.id(),
                out,
                extra,
                command.recheck(),
                marked == null ? List.of() : List.of(marked.ref()));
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
        final FieldValue heldPriority = held.fields().get(new FieldName(options.field()));
        final String words = FieldValues.words(heldPriority);
        final String priority =
                Objects.requireNonNullElse(words == null ? null : options.read(words), FILLED_IN);
        if (heldPriority == null && options.holds(priority)) {
            field(
                    out,
                    command.id(),
                    held,
                    options.field(),
                    new FieldValue.Option(option(command.issue(), priority)));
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
                            + warned(
                                    parent.archived()
                                            ? Warning.PARENT_ARCHIVED
                                            : Warning.DEPENDS_ON_UNPLACED)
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
     * so it is taken, and so is a closed one whose item is archived.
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
            if (found.archived() && !found.open()) {
                // Finished work leaves the board; the board shows it as a done wait too.
                continue;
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

    /**
     * A comment's text, a refusal made the item's own; one the tracker does not take is refused.
     */
    private String comment(final String item, final java.util.function.Supplier<String> text) {
        final String written;
        try {
            written = text.get();
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(item, "its reason " + e.getMessage());
        }
        if (!takes.mostComment().holds(written)) {
            throw new StoreException.NotSavable(
                    item, "its comment is " + takes.mostComment().longer());
        }
        return written;
    }
}
