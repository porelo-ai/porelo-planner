package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.IssueWrites.Difference;
import org.fuin.porelo.planner.analysis.IssueWrites.Fate;
import org.fuin.porelo.planner.analysis.IssueWrites.Outcome;
import org.fuin.porelo.planner.analysis.IssueWrites.Part;
import org.fuin.porelo.planner.analysis.IssueWrites.Saved;
import org.fuin.porelo.planner.analysis.IssueWrites.Shown;
import org.fuin.porelo.planner.analysis.IssueWrites.Write;
import org.fuin.porelo.planner.analysis.Quote;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandFate;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.jspecify.annotations.Nullable;

/**
 * Writes what an analysis's accepted points change as one command group, whose command ids are the
 * writes' own, so what became of each can be asked for later, also after a restart.
 */
final class AnalysisSaves {

    private final BoardProjects.Given given;
    private final PlanningStore store;
    private final CommandQueue queue;
    private final Function<Throwable, String> words;

    /**
     * Makes the saves of one project.
     *
     * @param given the project's entry
     * @param queue the project's queue
     * @param words the words of a refusal of the board
     */
    AnalysisSaves(
            final BoardProjects.Given given,
            final CommandQueue queue,
            final Function<Throwable, String> words) {
        this.given = given;
        this.store = given.store();
        this.queue = queue;
        this.words = words;
    }

    /** What became of the writes so far, and the first refusal. */
    private static final class Ends {

        private final Map<String, Outcome> outcomes = new HashMap<>();
        private @Nullable RuntimeException refusal;
        private List<Difference> differences = List.of();

        void saved(final String write, final @Nullable String filed) {
            outcomes.put(write, new Outcome(write, Fate.SAVED, filed, null));
        }

        void open(final String write, final Fate fate, final String why) {
            outcomes.put(write, new Outcome(write, fate, null, why.isEmpty() ? null : why));
        }

        void refused(final RuntimeException cause) {
            if (refusal == null) {
                refusal = cause;
            }
        }
    }

    /**
     * Writes everything as one save in its turn among the project's saves.
     *
     * @param save the save's id, which becomes the group's
     * @param writes the writes, the blockers taken out before those added
     * @param shown what the save may write over, or null to ask nothing
     * @return what became of each
     */
    Saved save(final String save, final List<Write> writes, final @Nullable Shown shown) {
        final Ends ends = new Ends();
        given.saves()
                .inTurn(
                        board -> names(board, writes),
                        turn ->
                                turn.free(
                                        () -> {
                                            written(save, writes, shown, ends);
                                            return Boolean.TRUE;
                                        }));
        return new Saved(
                writes.stream()
                        .map(write -> Objects.requireNonNull(ends.outcomes.get(write.id())))
                        .toList(),
                ends.refusal,
                ends.differences);
    }

    private static SaveOrder.Names names(final Board board, final List<Write> writes) {
        final List<SaveOrder.Names> parts = new ArrayList<>();
        for (final Write write : writes) {
            switch (write) {
                case Write.Text text -> parts.add(SaveNames.items(board, Set.of(text.issue())));
                case Write.Sizes sizes -> parts.add(SaveNames.items(board, Set.of(sizes.issue())));
                case Write.Blockers each -> {
                    parts.add(SaveNames.items(board, Set.of(each.issue())));
                    parts.add(SaveNames.blockers(board, each.issue(), blockers(board, each)));
                }
                case Write.NewIssue made ->
                        parts.add(
                                SaveNames.made(
                                        board,
                                        Set.of(
                                                Objects.requireNonNull(
                                                        made.proposal().repository())),
                                        Set.of(Objects.requireNonNull(made.proposal().story()))));
            }
        }
        return SaveNames.all(parts);
    }

    private void written(
            final String save,
            final List<Write> writes,
            final @Nullable Shown shown,
            final Ends ends) {
        final Set<String> again = new HashSet<>();
        List<Write> left = writes;
        for (int part = 0; !left.isEmpty(); part++) {
            left = sent(part == 0 ? save : save + "+" + part, left, shown, ends, again);
        }
    }

    /**
     * Sends the writes as one group; answers those to send in another, which a queue that keeps
     * nothing left unsent behind a refused one they do not need.
     */
    private List<Write> sent(
            final String group,
            final List<Write> all,
            final @Nullable Shown shown,
            final Ends ends,
            final Set<String> again) {
        final Board board = store.board();
        final List<Write> writes = unchanged(board, all, shown, ends);
        final Map<String, List<String>> needs = needs(writes);
        final Map<String, Command> commands = commands(board, writes, needs, ends);
        if (commands.isEmpty()) {
            return List.of();
        }
        final Map<String, List<String>> needed = new HashMap<>();
        commands.keySet()
                .forEach(
                        id ->
                                needed.put(
                                        id,
                                        needs.getOrDefault(id, List.of()).stream()
                                                .filter(commands::containsKey)
                                                .toList()));
        final CommandOutcome outcome =
                queue.submit(
                        new CommandGroup(group, List.copyOf(commands.values())).needing(needed));
        final Set<String> open = new LinkedHashSet<>(commands.keySet());
        switch (outcome) {
            case CommandOutcome.Done done ->
                    commands.values().forEach(each -> stands(each, done.created(), ends, open));
            case CommandOutcome.Refused refused -> {
                refused.done().forEach(each -> stands(each, refused.created(), ends, open));
                return refused(group, writes, refused, needs, ends, open, again);
            }
            case CommandOutcome.Held held -> {
                held.done().forEach(each -> stands(each, held.created(), ends, open));
                final Map<String, CommandFate> fates = queue.fates(group, List.copyOf(open));
                open.forEach(id -> ended(id, fates.get(id), held.why(), Fate.HELD, ends));
                held(fates, ends);
                ends.refused(thrown(held));
                forgotten(group, ends, commands.keySet());
            }
        }
        return List.of();
    }

    /**
     * The writes that write over nothing the person did not say yes to, by the board they are built
     * on. Where one of the first group does, nothing goes out at all; behind it that write alone.
     */
    private static List<Write> unchanged(
            final Board board,
            final List<Write> writes,
            final @Nullable Shown shown,
            final Ends ends) {
        if (shown == null) {
            return writes;
        }
        final boolean first = ends.outcomes.isEmpty();
        final List<Write> left = new ArrayList<>();
        final List<Difference> found = new ArrayList<>();
        for (final Write write : writes) {
            final List<Difference> over =
                    shown.unnamed(Differences.of(board, parts(write), shown.known()));
            found.addAll(over);
            if (over.isEmpty()) {
                left.add(write);
            } else {
                ends.open(
                        write.id(),
                        Fate.REFUSED,
                        over.stream().map(Difference::words).collect(Collectors.joining("; ")));
            }
        }
        if (!first || found.isEmpty()) {
            return left;
        }
        ends.differences = found;
        left.forEach(write -> ends.open(write.id(), Fate.REFUSED, ""));
        return List.of();
    }

    /** The compared parts a write writes, by its issue. */
    private static Map<String, Map<Part, String>> parts(final Write write) {
        return switch (write) {
            case Write.Text text -> {
                final Result.IssueAnalysis analysis = text.analysis();
                yield analysis == null
                        ? Map.of()
                        : Map.of(text.issue(), IssueWrites.sections(analysis));
            }
            case Write.Sizes sizes ->
                    Map.of(sizes.issue(), IssueWrites.sizes(sizes.size(), sizes.estimate()));
            case Write.Blockers each -> Map.of();
            case Write.NewIssue made -> Map.of();
        };
    }

    /** The commands of what does not stand yet; what the board refuses ends here. */
    private Map<String, Command> commands(
            final Board board,
            final List<Write> writes,
            final Map<String, List<String>> needs,
            final Ends ends) {
        final Map<String, Command> commands = new LinkedHashMap<>();
        final Map<String, List<String>> after = after(board, writes);
        for (final Write write : writes) {
            if (behind(write, needs, ends)) {
                continue;
            }
            try {
                final Command command = command(board, write, after);
                if (command == null) {
                    ends.saved(write.id(), null);
                } else {
                    commands.put(write.id(), command);
                }
            } catch (final RuntimeException refused) {
                ends.open(write.id(), Fate.REFUSED, words.apply(refused));
                ends.refused(refused);
            }
        }
        return commands;
    }

    /** What a single save of the board with this outcome is refused with. */
    private RuntimeException thrown(final CommandOutcome outcome) {
        try {
            CommandGroups.done(outcome, store);
        } catch (final RuntimeException refused) {
            return refused;
        }
        return new IllegalStateException("The save has ended.");
    }

    private static void stands(
            final Command command,
            final Map<String, CommandOutcome.Created> created,
            final Ends ends,
            final Set<String> open) {
        final CommandOutcome.Created made = created.get(command.id());
        ends.saved(command.id(), made == null ? null : made.item());
        open.remove(command.id());
    }

    private List<Write> refused(
            final String group,
            final List<Write> writes,
            final CommandOutcome.Refused refused,
            final Map<String, List<String>> needs,
            final Ends ends,
            final Set<String> open,
            final Set<String> again) {
        final String first = refused.refused().id();
        final Map<String, CommandFate> fates = queue.fates(group, List.copyOf(open));
        final RuntimeException cause = CommandGroups.rethrown(refused.cause());
        if (fates.isEmpty()
                && !refused.mayHaveWritten()
                && refused.refused() instanceof Command.CreateIssue
                && refused.cause() instanceof StoreException.Changed
                && again.add(first)) {
            // An issue made before in the same story changed the story. Judged anew, a new issue
            // writes over nothing; any other write would write over what somebody changed.
            return writes.stream().filter(write -> open.contains(write.id())).toList();
        }
        ends.refused(thrown(refused));
        open.remove(first);
        ends.open(
                first, refused.mayHaveWritten() ? Fate.UNKNOWN : Fate.REFUSED, words.apply(cause));
        if (fates.isEmpty()) {
            return writes.stream()
                    .filter(write -> open.contains(write.id()))
                    .filter(write -> !behind(write, needs, ends))
                    .toList();
        }
        open.forEach(id -> ended(id, fates.get(id), "", Fate.UNKNOWN, ends));
        held(fates, ends);
        final Set<String> all = new HashSet<>(open);
        all.add(first);
        forgotten(group, ends, all);
        return List.of();
    }

    /** Takes what the queue tells of a write whose outcome was not answered on its own. */
    private static void ended(
            final String id,
            final @Nullable CommandFate fate,
            final String why,
            final Fate untold,
            final Ends ends) {
        if (fate == null) {
            ends.open(id, untold, why);
            return;
        }
        final String said = fate.words().isEmpty() ? why : fate.words();
        switch (fate.state()) {
            case STANDS -> ends.saved(id, fate.made().isEmpty() ? null : fate.made());
            case REFUSED -> ends.open(id, Fate.REFUSED, said);
            case WAITS -> ends.open(id, Fate.HELD, said);
            case UNSEEN, HELD -> ends.open(id, Fate.UNKNOWN, said);
        }
    }

    /**
     * Leaves the unwritten writes of a save open while the queue still holds another of its writes:
     * they are sent with it once the save is sent again, and would else be written twice.
     */
    private static void held(final Map<String, CommandFate> fates, final Ends ends) {
        if (fates.values().stream()
                .map(CommandFate::state)
                .allMatch(
                        state ->
                                state == CommandFate.State.STANDS
                                        || state == CommandFate.State.REFUSED)) {
            return;
        }
        fates.forEach(
                (id, fate) -> {
                    final Outcome told = ends.outcomes.get(id);
                    if (fate.state() == CommandFate.State.REFUSED && told != null) {
                        final String why = told.words();
                        ends.open(id, Fate.HELD, why == null ? "" : why);
                    }
                });
    }

    /**
     * Has the queue give up what it holds of a group whose every write ended, so nobody sends it
     * later. It goes on telling what of it stands, for a stop before the caller kept it.
     */
    private void forgotten(final String group, final Ends ends, final Set<String> writes) {
        if (writes.stream()
                .map(ends.outcomes::get)
                .allMatch(
                        each ->
                                each != null
                                        && (each.fate() == Fate.SAVED
                                                || each.fate() == Fate.REFUSED))) {
            queue.forget(group);
        }
    }

    /** Whether a write cannot stand, since one it needs does not; it is refused for it. */
    private static boolean behind(
            final Write write, final Map<String, List<String>> needs, final Ends ends) {
        final boolean behind =
                needs.getOrDefault(write.id(), List.of()).stream()
                        .map(ends.outcomes::get)
                        .anyMatch(need -> need != null && need.fate() != Fate.SAVED);
        if (behind) {
            ends.open(write.id(), Fate.REFUSED, "What it needs was not saved.");
        }
        return behind;
    }

    /** An issue's sizes need its text, a blocker added those taken out before it. */
    private static Map<String, List<String>> needs(final List<Write> writes) {
        final Map<String, List<String>> needs = new HashMap<>();
        final Map<String, String> texts = new HashMap<>();
        final List<String> out = new ArrayList<>();
        for (final Write write : writes) {
            switch (write) {
                case Write.Text text -> texts.put(text.issue(), text.id());
                case Write.Sizes sizes -> {
                    final String text = texts.get(sizes.issue());
                    if (text != null) {
                        needs.put(sizes.id(), List.of(text));
                    }
                }
                case Write.Blockers each -> {
                    if (!each.added().isEmpty()) {
                        needs.put(each.id(), List.copyOf(out));
                    }
                    if (!each.removed().isEmpty()) {
                        out.add(each.id());
                    }
                }
                case Write.NewIssue made -> {}
            }
        }
        return needs;
    }

    /** Each issue's blockers as the save leaves them, for those whose blockers it writes. */
    private static Map<String, List<String>> after(final Board board, final List<Write> writes) {
        final Map<String, List<String>> after = new HashMap<>();
        for (final Write write : writes) {
            if (write instanceof Write.Blockers each) {
                after.put(each.issue(), blockers(board, each));
            }
        }
        return after;
    }

    private static List<String> blockers(final Board board, final Write.Blockers write) {
        final Set<String> blockers =
                new LinkedHashSet<>(
                        board.issue(write.issue()).map(Issue::blockedBy).orElse(List.of()));
        write.removed().forEach(blockers::remove);
        blockers.addAll(write.added());
        return List.copyOf(blockers);
    }

    /** The command of a write, judged as the board judges it, or null where all of it stands. */
    private @Nullable Command command(
            final Board board, final Write write, final Map<String, List<String>> after) {
        return switch (write) {
            case Write.Text text -> {
                final Issue issue = issue(board, text.issue());
                final TextEdit edit =
                        edit(issue.text(), text.analysis(), text.decisions(), text.answered());
                if (edit == null) {
                    yield null;
                }
                final TextEdit checked = Edits.text(board, issue.id(), edit);
                judge(issue.id(), issue.text(), checked, text.answered());
                yield store.textChanges(issue.id(), checked)
                        ? new Command.SetText(
                                text.id(), issue.id(), checked, basis(issue), Recheck.none())
                        : null;
            }
            case Write.Sizes sizes -> {
                final Issue issue = issue(board, sizes.issue());
                final Fields fields = fields(sizes.size(), sizes.estimate());
                Edits.fields(board, issue.id(), fields);
                yield holds(issue, sizes)
                        ? null
                        : new Command.SetFields(
                                sizes.id(), issue.id(), fields, basis(issue), Recheck.none());
            }
            case Write.Blockers each -> {
                final Issue issue = issue(board, each.issue());
                final List<String> blockers = Objects.requireNonNull(after.get(issue.id()));
                yield Edits.blockedBy(
                                ProposalChecks.with(board, after, issue.id()), issue.id(), blockers)
                        ? new Command.SetBlockers(
                                each.id(),
                                issue.id(),
                                blockers,
                                basis(issue),
                                new Recheck(
                                        Set.of(Recheck.Need.BLOCKERS),
                                        Set.copyOf(after.keySet()),
                                        found ->
                                                Edits.blockedBy(
                                                        ProposalChecks.with(
                                                                found.board(), after, issue.id()),
                                                        issue.id(),
                                                        blockers)))
                        : null;
            }
            case Write.NewIssue made -> create(board, made);
        };
    }

    /**
     * Why the board would refuse a proposed new issue.
     *
     * @param board the board
     * @param proposal the proposal of a new issue
     * @return the refusal's words, or null where the issue can be made
     */
    static @Nullable String refusal(final Board board, final Result.Proposal proposal) {
        try {
            NewItemTexts.issueBody(checked(board, proposal));
            return null;
        } catch (final Refusal refused) {
            return refused.getMessage() + " " + refused.parameters();
        } catch (final Moves.Refused | StoreException.NotSavable refused) {
            return String.valueOf(refused.getMessage());
        }
    }

    private static NewIssue checked(final Board board, final Result.Proposal proposal) {
        final NewIssue checked =
                NewIssues.check(
                        board,
                        proposal.repository(),
                        proposal.title(),
                        proposal.text(),
                        proposal.size(),
                        null);
        NewIssues.startable(board, checked.repository());
        BoardTextChecks.judge(BoardTextChecks.newIssue(checked), true);
        return checked;
    }

    private static Command create(final Board board, final Write.NewIssue write) {
        final Result.Proposal proposal = write.proposal();
        final String story = Objects.requireNonNull(proposal.story());
        final NewIssue checked = checked(board, proposal);
        final Version version =
                board.story(story)
                        .map(Story::version)
                        .orElseThrow(
                                () ->
                                        NewIssues.refused(
                                                "story", "The story is no story of the project."));
        NewIssues.joins(board, story);
        return new Command.CreateIssue(
                write.id(),
                new NewIssue(
                        checked.repository(),
                        checked.title(),
                        checked.mustBeTrue(),
                        checked.size(),
                        checked.worker(),
                        checked.proposedBy(),
                        null,
                        story,
                        null,
                        List.of(),
                        proposal.estimate(),
                        Map.of(),
                        raise(board, story)),
                new Basis(Map.of(story, version)),
                Recheck.none());
    }

    /** The priority a new issue raises its story to, or null where the story is not below it. */
    private static @Nullable String raise(final Board board, final String story) {
        // A proposal names no priority, so the store fills one in where the tracker has it.
        return board.takes().lacks(Takes.FILLED_IN).isPresent()
                ? null
                : Edits.raisedByNewIssue(board, story, Takes.FILLED_IN, null).get(story);
    }

    private static Issue issue(final Board board, final String id) {
        return board.issue(id)
                .orElseThrow(
                        () ->
                                new Moves.Refused(
                                        "NoSuchIssue",
                                        "The issue is not on the board.",
                                        Map.of("issue", id)));
    }

    private static Basis basis(final Issue read) {
        return new Basis(Map.of(read.id(), read.version()));
    }

    private static boolean holds(final Issue issue, final Write.Sizes sizes) {
        final Integer estimate = sizes.estimate();
        return (sizes.size() == null || sizes.size().equals(issue.size()))
                && (estimate == null
                        || Double.valueOf(estimate.doubleValue()).equals(issue.estimate()));
    }

    /** The size and estimate as the board's fields. */
    static Fields fields(final @Nullable String size, final @Nullable Integer estimate) {
        final Set<Fields.Field> named = new LinkedHashSet<>();
        if (size != null) {
            named.add(Fields.Field.SIZE);
        }
        if (estimate != null) {
            named.add(Fields.Field.ESTIMATE);
        }
        return new Fields(named, size, estimate, null, null);
    }

    /**
     * The edit that writes an accepted analysis and the decisions that do not stand in the text yet
     * and takes out the answered entries of its Open questions that stand there for certain, or
     * null where there is nothing to write. A heading in them is written as text: the person who
     * accepts an agent's words cannot reword them, as the writer's refusal of a heading asks.
     */
    static @Nullable TextEdit edit(
            final String text,
            final Result.@Nullable IssueAnalysis analysis,
            final List<String> decisions,
            final List<String> answered) {
        final Map<TextEdit.Part, String> parts = new HashMap<>();
        if (analysis != null) {
            IssueWrites.sections(analysis)
                    .forEach(
                            (part, written) ->
                                    parts.put(
                                            TextEdit.Part.valueOf(part.name()),
                                            BodySections.headingsAsText(written)));
        }
        final BodySections body = BodySections.read(text);
        if (analysis != null && analysis.plan() == null) {
            final String checks = body.section(TextEdit.Part.TO_BE_CHECKED.heading()).orElse("");
            final String more = added(checks, analysis.toCheck());
            if (!more.equals(checks)) {
                parts.put(TextEdit.Part.TO_BE_CHECKED, firstAsText(more));
            }
        }
        final List<String> settled = answered.stream().filter(body::takesAnswered).toList();
        final String held = body.section(AnalysisService.OPERATOR_DECISIONS).orElse("");
        final String all = added(held, decisions);
        final List<TextEdit.Section> sections =
                all.length() == held.length()
                        ? List.of()
                        : List.of(new TextEdit.Section(AnalysisService.OPERATOR_DECISIONS, all));
        return parts.isEmpty() && sections.isEmpty() && settled.isEmpty()
                ? null
                : new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        parts,
                        Set.of(),
                        null,
                        sections,
                        List.of(),
                        null,
                        settled);
    }

    /**
     * A section's text whose first line is no heading of the first or second level. None can stand
     * in a section: such a line is code whose indent the read took off, and the writer refuses it.
     */
    private static String firstAsText(final String section) {
        final int end = section.indexOf('\n');
        final String first = end < 0 ? section : section.substring(0, end);
        return first.matches("#{1,2}([ \\t].*)?")
                ? BodySections.headingsAsText(first) + section.substring(first.length())
                : section;
    }

    /** A section's text with each line added as an entry that does not stand there yet. */
    private static String added(final String held, final List<String> lines) {
        final StringBuilder all = new StringBuilder(held);
        for (final String each : lines) {
            final String line = BodySections.headingsAsText("- " + each);
            if (!("\n" + all + "\n").contains("\n" + line + "\n")) {
                all.append(all.isEmpty() ? "" : "\n").append(line);
            }
        }
        return all.toString();
    }

    /**
     * Refuses an edit of an issue's text for a dated line it adds. The words copied from the
     * issue's Open questions into a decision are no new prose, so no date in them counts.
     *
     * @param issue the issue
     * @param text its text
     * @param edit the edit
     * @param copied the words copied
     */
    static void judge(
            final String issue, final String text, final TextEdit edit, final List<String> copied) {
        BoardTextChecks.judge(
                BoardTextChecks.edit(issue, text, edit, held -> Quote.without(held, copied)), true);
    }

    /**
     * Finds out what became of writes of an earlier save: what the queue knows of each by its id,
     * also of a new issue. One the queue holds stays open, since the planner itself judges held
     * saves by the board and the person decides on the rest. Only for a new issue the queue keeps
     * nothing of, as after its save was dropped, the tracker is asked. A write told as refused is
     * surely sent by nobody later.
     *
     * @param save the save's id
     * @param writes the ids asked about, each with the new issue it makes
     * @param others the issues it surely did not make
     * @return what became of each
     */
    List<Outcome> settled(
            final String save,
            final Map<String, Optional<Result.Proposal>> writes,
            final Set<String> others) {
        final Map<String, CommandFate> fates = queue.fates(save, List.copyOf(writes.keySet()));
        final boolean never =
                fates.isEmpty() && queue.known(save) instanceof CommandQueue.Known.NeverTaken;
        final Ends ends = new Ends();
        final Set<String> taken = new HashSet<>(others);
        final Map<String, Result.Proposal> sought = new LinkedHashMap<>();
        writes.forEach(
                (id, asked) -> {
                    final CommandFate fate = fates.get(id);
                    final boolean untold =
                            fate == null
                                    ? !never
                                    : fate.state() == CommandFate.State.STANDS
                                            && fate.made().isEmpty();
                    if (untold && asked.isPresent()) {
                        sought.put(id, asked.get());
                        return;
                    }
                    ended(id, fate, "", Fate.REFUSED, ends);
                    if (fate != null && !fate.made().isEmpty()) {
                        taken.add(fate.made());
                    }
                });
        if (!sought.isEmpty()) {
            // Read anew: the board held can be older than a save right before a stop.
            final Board now = store.refresh();
            sought.forEach(
                    (id, proposal) ->
                            looked(id, made(now, proposal, taken), fates.containsKey(id), ends)
                                    .ifPresent(taken::add));
        }
        held(fates, ends);
        if (!fates.isEmpty()) {
            forgotten(save, ends, writes.keySet());
        }
        return writes.keySet().stream()
                .map(id -> Objects.requireNonNull(ends.outcomes.get(id)))
                .toList();
    }

    /** Takes a new issue for the one found on the board, where that is the only one. */
    private static Optional<String> looked(
            final String id, final List<String> found, final boolean stands, final Ends ends) {
        if (found.size() == 1) {
            ends.saved(id, found.getFirst());
            return Optional.of(found.getFirst());
        }
        if (found.isEmpty()) {
            ends.open(id, stands ? Fate.UNKNOWN : Fate.REFUSED, "");
        } else {
            ends.open(
                    id,
                    Fate.UNKNOWN,
                    "More than one issue could be the one it made: "
                            + String.join(", ", found)
                            + ".");
        }
        return Optional.empty();
    }

    /** The issues of the proposal's story that could be the one it proposes, by all it proposes. */
    private static List<String> made(
            final Board board, final Result.Proposal proposal, final Set<String> others) {
        final Integer proposed = proposal.estimate();
        final Double estimate = proposed == null ? null : Double.valueOf(proposed);
        final String title = Objects.requireNonNull(proposal.title()).strip();
        return board
                .story(Objects.requireNonNull(proposal.story()))
                .map(Story::issues)
                .orElse(List.of())
                .stream()
                .filter(id -> !others.contains(id))
                .map(board::issue)
                .flatMap(Optional::stream)
                .filter(issue -> issue.repository().equals(proposal.repository()))
                .filter(issue -> issue.title().equals(title))
                .filter(issue -> Objects.equals(estimate, issue.estimate()))
                .map(Issue::id)
                .toList();
    }
}
