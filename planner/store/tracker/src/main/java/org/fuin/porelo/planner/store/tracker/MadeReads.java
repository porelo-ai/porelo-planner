package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Completes an execute's answer with the issues the save made, so the board holds each of them with
 * its version as soon as the save answers. The batch contract lets a tracker leave a made issue out
 * of its answer, or answer it before its project holds it or before the batch hung its issues under
 * it, and tells the caller to read it by name; it may even leave a creation out of its created map.
 * Every made issue is read by name once, after the whole batch, and that read is laid over the
 * answer; a placed issue still read off the project, or without the links the batch gave it, is
 * laid with what the save wrote of it.
 */
final class MadeReads {

    private static final Logger LOG = LoggerFactory.getLogger(MadeReads.class);

    /**
     * The answer completed.
     *
     * @param commands each planner command's outcome, a create the tracker left unnamed named by
     *     what the read found where it could tell
     * @param issues the issues to lay on the board, the answer's and those read by name
     * @param filled each issue laid with what the save wrote that the tracker's read did not carry
     *     yet, as {@link #key} names it with the version read, and the parts filled in, which that
     *     version does not hold, as {@link Seen#filledParts} tells them
     */
    record Completed(
            List<CommandWritten> commands, List<Issue> issues, Map<String, Set<Part>> filled) {

        /** Copies the lists. */
        Completed {
            commands = List.copyOf(commands);
            issues = List.copyOf(issues);
            filled = Map.copyOf(filled);
        }

        /**
         * Names an issue at a version.
         *
         * @param issue the issue
         * @return its reference and version, apart by a character neither holds
         */
        static String key(final Issue issue) {
            return issue.ref().value() + "\u0000" + issue.version().value();
        }

        /** The outcomes and issues, none of them filled in. */
        Completed(final List<CommandWritten> commands, final List<Issue> issues) {
            this(commands, issues, Map.of());
        }
    }

    /**
     * How a create the tracker left unnamed is found: by the parent its issue that stands took, or
     * by the child its story gained.
     *
     * @param command the planner command's id
     * @param asked the issue read to find it
     * @param story whether it is found as the parent of {@code asked}, else as a new child
     * @param before the children {@code asked} had before the save; none for a story's lookup
     */
    private record Lookup(String command, IssueRef asked, boolean story, Set<String> before) {}

    private MadeReads() {}

    /**
     * Reads by name every issue the save made, whatever its answer gave of it, and the issues that
     * tell a create the tracker left unnamed. A read that fails never fails the save, which stands
     * at the tracker: the made issues are handed to {@code unread}, and the outcomes stay as the
     * tracker told them.
     *
     * @param reader the board's reader
     * @param config the project's files
     * @param held the board held when the save began
     * @param ran what the run came to
     * @param commands the save's planner commands
     * @param unread takes the references of made issues the read could not give
     * @return the outcomes and the issues to lay
     */
    static Completed of(
            final TrackerBoardReader reader,
            final ProjectConfig config,
            final Snapshot held,
            final PlanRun.Ran ran,
            final List<Command> commands,
            final Consumer<Set<String>> unread) {
        final Map<String, Issue> answered = new LinkedHashMap<>();
        ran.issues().forEach(issue -> answered.put(issue.ref().value(), issue));
        final Set<IssueRef> ask = new LinkedHashSet<>();
        // Each made issue is read back after the batch, whatever the answer gave of it: an answer
        // may give it as it stood at its create, before the batch hung its issues under it or set
        // its values, and a version taken from that is one no later write is judged on.
        ask.addAll(ran.made().keySet());
        final List<Lookup> lookups = lookups(held, ran, commands);
        lookups.forEach(lookup -> ask.add(lookup.asked()));
        if (ask.isEmpty()) {
            return completed(ran.commands(), ran, ran.issues());
        }
        final IssueSet read;
        try {
            read = reader.named(config, List.copyOf(ask));
        } catch (final RuntimeException failed) {
            // The save stands at the tracker: never answered as failed, or a retry makes it twice.
            LOG.info(
                    "The issues a save made could not be read by name: {}",
                    failed.getClass().getSimpleName());
            final Set<String> made = new LinkedHashSet<>();
            ask.stream().filter(ran.made()::containsKey).forEach(ref -> made.add(ref.value()));
            if (!made.isEmpty()) {
                unread.accept(made);
            }
            return completed(ran.commands(), ran, ran.issues());
        }
        final Map<String, Issue> byRef = new LinkedHashMap<>();
        read.issues().forEach((ref, issue) -> byRef.put(ref.value(), issue));
        final Set<String> lay = new LinkedHashSet<>();
        ran.made().keySet().stream().filter(ask::contains).forEach(ref -> lay.add(ref.value()));
        final Map<String, CommandOutcome.Created> found = new LinkedHashMap<>();
        for (final Lookup lookup : lookups) {
            final String ref = found(lookup, byRef);
            if (ref != null) {
                found.put(lookup.command(), new CommandOutcome.Created(ref, List.of()));
                lay.add(ref);
            }
        }
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : ran.issues()) {
            final String ref = issue.ref().value();
            final Issue now = lay.contains(ref) ? byRef.get(ref) : null;
            issues.add(now == null || older(now, issue) ? issue : now);
        }
        for (final String ref : lay) {
            final Issue now = byRef.get(ref);
            if (now != null && !answered.containsKey(ref)) {
                issues.add(now);
            } else if (now == null && ran.made().containsKey(new IssueRef(ref))) {
                // Asked and not answered: the next look or save reads it again.
                unread.accept(Set.of(ref));
            }
        }
        final List<CommandWritten> outcomes = new ArrayList<>();
        for (final CommandWritten each : ran.commands()) {
            final CommandOutcome.Created named = found.get(each.command());
            outcomes.add(named == null ? each : new CommandWritten.Done(each.command(), named));
        }
        return completed(outcomes, ran, issues);
    }

    /**
     * The creates whose outcome stands done with nothing named, with the issue whose read can tell
     * what they made: a story over issues that stand by the parent its first issue took, an issue
     * under a story by the child that story gained; an idea, or an issue under no story, leaves no
     * such trace and stays unnamed.
     */
    private static List<Lookup> lookups(
            final Snapshot held, final PlanRun.Ran ran, final List<Command> commands) {
        final Map<String, Command> byId = new LinkedHashMap<>();
        commands.forEach(command -> byId.put(command.id(), command));
        final List<Lookup> lookups = new ArrayList<>();
        for (final CommandWritten each : ran.commands()) {
            if (!(each instanceof CommandWritten.Done done) || done.created() != null) {
                continue;
            }
            switch (byId.get(done.command())) {
                case Command.CreateStory story -> {
                    final ItemView first = held.items().get(story.story().existing().getFirst());
                    if (first != null) {
                        lookups.add(
                                new Lookup(
                                        done.command(),
                                        new IssueRef(first.issueId()),
                                        true,
                                        Set.of()));
                    }
                }
                case Command.CreateIssue issue when issue.issue().story() != null -> {
                    final ItemView story = held.items().get(issue.issue().story());
                    if (story != null) {
                        lookups.add(
                                new Lookup(
                                        done.command(),
                                        new IssueRef(story.issueId()),
                                        false,
                                        Set.copyOf(story.subIssueIds())));
                    }
                }
                case null, default -> {}
            }
        }
        return lookups;
    }

    /** The reference of what a lookup found, or null when the read tells no one issue. */
    private static @Nullable String found(final Lookup lookup, final Map<String, Issue> read) {
        final Issue asked = read.get(lookup.asked().value());
        if (asked == null) {
            return null;
        }
        if (lookup.story()) {
            // The save hung every issue named under the story, so the first one's parent is the
            // story it made, or the one an earlier try made that it took, whose parent may be
            // that story already.
            final IssueRef parent = asked.parent();
            return parent == null ? null : parent.value();
        }
        final List<String> gained =
                asked.children().stream()
                        .map(IssueRef::value)
                        .filter(child -> !lookup.before().contains(child))
                        .toList();
        return gained.size() == 1 ? gained.getFirst() : null;
    }

    /**
     * Whether a read by name gave an older form of the issue than the save's answer did: a replica
     * that lags is never laid over what the save itself got.
     */
    private static boolean older(final Issue read, final Issue answered) {
        final java.time.Instant was = read.updated();
        final java.time.Instant is = answered.updated();
        return was != null && is != null && was.isBefore(is);
    }

    /**
     * Whether a read gives an issue as a save left it: on the project, in the column, with the
     * fields and under the links that save wrote, every other part as read before. The board's
     * order is left out, since a reordering is never a conflict. An issue the save moved to no
     * column stands so in none, and in the first one too, where a project may put each item added
     * to it: the board shows both alike. The columns it may move to are left out too: a tracker
     * names them only of an issue on the project, so a read that lags the project has none.
     *
     * @param was the issue as the save's answer was laid
     * @param first the workflow's first state
     * @param fresh the issue as read since
     * @return true when nothing a person sees of it differs
     */
    static boolean asLeft(final Issue was, final String first, final Issue fresh) {
        return fresh.onBoard()
                && fresh.archived() == was.archived()
                && (Objects.equals(fresh.column(), was.column())
                        || was.column() == null && first.equals(fresh.column()))
                && FieldValues.same(unordered(fresh.fields()), unordered(was.fields()))
                && Objects.equals(fresh.title(), was.title())
                && Objects.equals(fresh.body(), was.body())
                && Objects.equals(fresh.type(), was.type())
                && fresh.open() == was.open()
                && Objects.equals(fresh.closeReason(), was.closeReason())
                && Set.copyOf(fresh.assignees()).equals(Set.copyOf(was.assignees()))
                && Set.copyOf(fresh.labels()).equals(Set.copyOf(was.labels()))
                && Objects.equals(fresh.parent(), was.parent())
                && Set.copyOf(fresh.children()).equals(Set.copyOf(was.children()))
                && Set.copyOf(fresh.blockedBy()).equals(Set.copyOf(was.blockedBy()));
    }

    private static Map<FieldName, FieldValue> unordered(final Map<FieldName, FieldValue> fields) {
        final Map<FieldName, FieldValue> all = new LinkedHashMap<>(fields);
        all.remove(new FieldName(FieldNames.RANK));
        return all;
    }

    /**
     * The issues with each one the save made and put on the project, still answered off it, without
     * its column or fields, or without its parent or children, laid with what the save wrote where
     * the answer has none: the tracker catches up later, and the board never shows it gone, without
     * a state or without its issues. Each such issue keeps the tracker's version, which holds none
     * of what is filled in, and is named filled in at that version: a write on it expects no place
     * on the project, and one that would guard another part filled in reads it by name first and is
     * refused as changed unless the tracker now gives it as the save left it, so a person's change
     * made meanwhile is never written over.
     */
    private static Completed completed(
            final List<CommandWritten> commands, final PlanRun.Ran ran, final List<Issue> issues) {
        final Map<String, Set<Part>> filled = new LinkedHashMap<>();
        return new Completed(commands, placed(ran, issues, filled), filled);
    }

    private static List<Issue> placed(
            final PlanRun.Ran ran, final List<Issue> issues, final Map<String, Set<Part>> filled) {
        final List<Issue> laid = new ArrayList<>();
        for (final Issue issue : issues) {
            final PlanRun.Made made = ran.made().get(issue.ref());
            if (made == null || !made.placed()) {
                laid.add(issue);
                continue;
            }
            final Set<Part> lacking = new LinkedHashSet<>();
            if (!issue.onBoard()
                    || issue.column() == null && made.column() != null
                    || !unordered(issue.fields())
                            .keySet()
                            .containsAll(unordered(made.fields()).keySet())) {
                lacking.add(Part.Own.ON_BOARD);
            }
            if (issue.parent() == null && made.parent() != null) {
                lacking.add(Part.Own.PARENT);
            }
            if (!issue.children().containsAll(made.children())) {
                lacking.add(Part.Own.CHILDREN);
            }
            if (lacking.isEmpty()) {
                laid.add(issue);
                continue;
            }
            final Map<FieldName, FieldValue> fields = new LinkedHashMap<>(issue.fields());
            if (lacking.contains(Part.Own.ON_BOARD)) {
                made.fields().forEach(fields::putIfAbsent);
            }
            final Set<IssueRef> children = new LinkedHashSet<>(made.children());
            children.addAll(issue.children());
            // The version stays the tracker's, which holds none of what is filled in here.
            filled.put(Completed.key(issue), Set.copyOf(lacking));
            laid.add(
                    new Issue(
                            issue.ref(),
                            issue.sortKey(),
                            issue.shortName(),
                            issue.mention(),
                            issue.url(),
                            issue.scope(),
                            issue.version(),
                            issue.updated(),
                            issue.created(),
                            issue.author(),
                            issue.title(),
                            issue.body(),
                            issue.type(),
                            issue.open(),
                            issue.closed(),
                            issue.closeReason(),
                            issue.assignees(),
                            issue.labels(),
                            issue.parent() != null ? issue.parent() : made.parent(),
                            lacking.contains(Part.Own.CHILDREN)
                                    ? List.copyOf(children)
                                    : issue.children(),
                            issue.blockedBy(),
                            true,
                            issue.archived(),
                            issue.column() != null ? issue.column() : made.column(),
                            issue.movesTo(),
                            fields,
                            issue.fieldsSet()));
        }
        return laid;
    }
}
