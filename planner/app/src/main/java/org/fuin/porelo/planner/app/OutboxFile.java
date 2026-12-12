package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.CommandOutbox.FORMAT;
import static org.fuin.porelo.planner.app.CommandOutbox.MOST;
import static org.fuin.porelo.planner.app.CommandOutbox.MOST_SUBJECT;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.CommandOutbox.Answer;
import org.fuin.porelo.planner.app.CommandOutbox.Document;
import org.fuin.porelo.planner.app.CommandOutbox.Earlier;
import org.fuin.porelo.planner.app.CommandOutbox.Entry;
import org.fuin.porelo.planner.app.CommandOutbox.RecordDue;
import org.fuin.porelo.planner.app.CommandOutbox.Source;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.app.CommandOutbox.Try;
import org.fuin.porelo.planner.app.CommandOutbox.Why;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.ForgeAnswer;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One project's outbox file: read as the account's own and bounded, an older form brought to this
 * one, every command and every group's order checked, and written durably. It keeps no queue.
 */
final class OutboxFile {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxFile.class);

    private final String project;
    private final Path file;
    private final DurableFile durable;
    private final LocalPaths paths;

    /**
     * Keeps the file of one project.
     *
     * @param project the project
     * @param file the file
     * @param durable how the file is read and written
     * @param paths the words of a local path
     */
    OutboxFile(
            final String project,
            final Path file,
            final DurableFile durable,
            final LocalPaths paths) {
        this.project = project;
        this.file = file;
        this.durable = durable;
        this.paths = paths;
    }

    /**
     * Reads the file, its leftovers removed first.
     *
     * @return the document, or null when there is no file
     * @throws WorkRefusal for a file torn, forged, of another project, of a newer form, too large
     *     or not the account's own
     */
    @Nullable Document read() {
        final byte[] bytes;
        try {
            durable.removeLeftovers(file);
            bytes = durable.read(file, MOST);
        } catch (final DurableFile.TooLarge large) {
            throw unavailable("The outbox is larger than 16 MB.");
        } catch (final IOException failed) {
            throw unavailable("The outbox cannot be read", failed);
        }
        return bytes == null ? null : document(bytes);
    }

    private Document document(final byte[] bytes) {
        final JsonNode tree;
        try {
            tree = WorkRecord.JSON.readTree(bytes);
        } catch (final JacksonException invalid) {
            throw unavailable("The outbox is not readable JSON.");
        }
        if (tree == null || !tree.isObject() || holdsNull(tree)) {
            throw unavailable("The outbox does not have its form.");
        }
        final JsonNode format = tree.get("format");
        if (format == null || !format.isInt() || format.intValue() < 1) {
            throw unavailable("The outbox does not have its form.");
        }
        if (format.intValue() > FORMAT) {
            throw unavailable("The outbox was written by a newer planner.");
        }
        if (format.intValue() < 8 && !upgraded(tree, format.intValue())
                || format.intValue() < 9 && !begunless(tree)
                || format.intValue() < FORMAT && !noteless(tree)) {
            throw unavailable("The outbox does not have its form.");
        }
        landed(tree);
        final JsonNode named = tree.get("project");
        if (named == null || !named.isString() || !named.stringValue().equals(project)) {
            throw unavailable("The outbox is another project's.");
        }
        final Document document;
        try {
            document = WorkRecord.JSON.treeToValue(tree, Document.class);
        } catch (final JacksonException | IllegalArgumentException invalid) {
            throw unavailable("The outbox does not have its form.");
        }
        try {
            checked(document);
        } catch (final RuntimeException invalid) {
            throw unavailable("The outbox has a command that fails its check.");
        }
        return document;
    }

    /**
     * Reads a file of an earlier form as this form: a command of form 1, which kept no tries, gets
     * an empty list of them; a try of form 2, which kept no forge's answer, gets none; a command of
     * form 3 or earlier, which kept no caller, is the window's or a run's; a file of form 4 or
     * earlier, which kept no record due, has none; a command of form 5 or earlier, which kept no
     * wait for the tracker, may be sent at once; a command of form 6 or earlier, which kept no
     * plan's events, has none due, and each record due of it names the task alone; a command of
     * form 7 or earlier, which kept no window, is queued by none, and the file keeps no group
     * written.
     *
     * @return false when the file holds what its form did not keep, or is not of its form
     */
    private static boolean upgraded(final JsonNode tree, final int format) {
        if (!(tree instanceof ObjectNode document)
                || document.has("recordsDue") != (format >= 5)
                || document.has("written")) {
            return false;
        }
        // A form before the groups kept written kept none.
        document.putArray("written");
        if (format < 5) {
            // A form before the marks named each task's save in the run that wrote it.
            document.putArray("recordsDue");
        }
        final JsonNode marks = document.get("recordsDue");
        if (marks == null || !marks.isArray()) {
            return false;
        }
        if (format < 7) {
            for (final JsonNode mark : marks.values()) {
                if (!(mark instanceof ObjectNode due) || due.has("name") || due.has("plan")) {
                    return false;
                }
                // A form before the plan's events marked only a task's save, to name the task.
                due.put("name", true);
                due.put("plan", false);
            }
        }
        final List<JsonNode> lists = new ArrayList<>();
        lists.add(tree.get("entries"));
        final JsonNode kept = tree.get("earlier");
        if (kept != null && kept.isArray()) {
            kept.values().forEach(each -> lists.add(each.get("entries")));
        }
        for (final JsonNode list : lists) {
            if (list == null || !list.isArray()) {
                return false;
            }
            for (final JsonNode entry : list.values()) {
                if (!(entry instanceof ObjectNode command)
                        || command.has("window")
                        || command.has("behind")) {
                    return false;
                }
                // A form before the window's id kept the saves of no window apart.
                command.put("window", "");
                command.putArray("behind");
                if (format >= 7) {
                    continue;
                }
                if (command.has("plan") || command.has("notBefore") != (format >= 6)) {
                    return false;
                }
                // A form before the plan's events kept none due.
                command.set("plan", WorkRecord.JSON.valueToTree(CommandOutbox.PlanDue.NONE));
                if (format >= 6) {
                    continue;
                }
                // A form before the tracker's wait sent every command waiting at once.
                command.set("notBefore", WorkRecord.JSON.valueToTree(CommandOutbox.NOW));
                if (format == 1) {
                    if (command.has("tries")) {
                        return false;
                    }
                    command.putArray("tries");
                } else if (format == 2 && !answerless(command.get("tries"))) {
                    return false;
                }
                if (format >= 4) {
                    continue;
                }
                if (command.has("caller")) {
                    return false;
                }
                // A form before the caller wrote only the window's and the runs' saves.
                command.put("caller", "");
            }
        }
        return true;
    }

    /**
     * Gives each command written before landings were kept none, so it is judged as it was: by the
     * board alone.
     */
    static void landed(final JsonNode tree) {
        final List<JsonNode> lists = new ArrayList<>();
        lists.add(tree.get("entries"));
        final JsonNode kept = tree.get("earlier");
        if (kept != null && kept.isArray()) {
            kept.values().forEach(each -> lists.add(each.get("entries")));
        }
        for (final JsonNode list : lists) {
            if (list == null || !list.isArray()) {
                continue;
            }
            for (final JsonNode entry : list.values()) {
                if (entry.get("changes") instanceof ObjectNode changes
                        && !changes.has("landings")) {
                    changes.putObject("landings");
                }
            }
        }
    }

    /**
     * Gives each try of form 8 or earlier, which kept neither when it began nor whether its outcome
     * was told, a begin not known and a told outcome: such a try is never judged as untold by the
     * planner, so its save stays held for the person as it was.
     *
     * @return false when a try holds what its form did not keep
     */
    static boolean begunless(final JsonNode tree) {
        final List<JsonNode> lists = new ArrayList<>();
        lists.add(tree.get("entries"));
        final JsonNode kept = tree.get("earlier");
        if (kept != null && kept.isArray()) {
            kept.values().forEach(each -> lists.add(each.get("entries")));
        }
        for (final JsonNode list : lists) {
            if (list == null || !list.isArray()) {
                return false;
            }
            for (final JsonNode entry : list.values()) {
                final JsonNode tries = entry.get("tries");
                if (tries == null || !tries.isArray()) {
                    return false;
                }
                for (final JsonNode each : tries.values()) {
                    if (!(each instanceof ObjectNode tried)
                            || tried.has("begun")
                            || tried.has("untold")) {
                        return false;
                    }
                    tried.set("begun", WorkRecord.JSON.valueToTree(CommandOutbox.NOW));
                    tried.put("untold", false);
                }
            }
        }
        return true;
    }

    /**
     * Gives each group kept written by a file of form 9 or earlier, which kept no note, none: it
     * was written as it was sent, or nothing tells otherwise.
     *
     * @return false when a group kept written holds what its form did not keep
     */
    static boolean noteless(final JsonNode tree) {
        final JsonNode written = tree.get("written");
        if (written == null || !written.isArray()) {
            return false;
        }
        for (final JsonNode each : written.values()) {
            if (!(each instanceof ObjectNode saved) || saved.has("note")) {
                return false;
            }
            saved.put("note", CommandOutbox.Note.NONE.name());
        }
        return true;
    }

    /** Gives each try of form 2 no forge's answer; false for tries not of that form. */
    static boolean answerless(final @Nullable JsonNode tries) {
        if (tries == null || !tries.isArray()) {
            return false;
        }
        for (final JsonNode each : tries.values()) {
            if (!(each instanceof ObjectNode tried) || tried.has("answer")) {
                return false;
            }
            tried.set("answer", WorkRecord.JSON.valueToTree(Answer.NONE));
        }
        return true;
    }

    static boolean holdsNull(final JsonNode node) {
        if (node.isNull()) {
            return true;
        }
        for (final JsonNode each : node.values()) {
            if (holdsNull(each)) {
                return true;
            }
        }
        return false;
    }

    /** Checks every command and every group's order of states; throws for the first fault. */
    static void checked(final Document document) {
        final Set<String> ids = new HashSet<>();
        final Set<String> groups = new HashSet<>();
        sound(document.source());
        order(document.entries(), ids, groups, true, document.source().repository());
        final Set<Source> sources = new HashSet<>();
        for (final Earlier each : document.earlier()) {
            sound(each.source());
            if (each.source().equals(document.source())
                    || !sources.add(each.source())
                    || each.entries().isEmpty()) {
                throw new IllegalArgumentException("a source kept twice");
            }
            order(each.entries(), ids, groups, false, each.source().repository());
        }
        marked(document.recordsDue(), document.entries());
        saved(document.written());
    }

    /**
     * Checks the groups kept written: each once, at most {@link CommandOutbox#MOST_WRITTEN}, its
     * window a window's id or empty, its revision bounded, naming items as a store answers them and
     * versions only of those items.
     */
    static void saved(final List<CommandOutbox.Saved> written) {
        if (written.size() > CommandOutbox.MOST_WRITTEN) {
            throw new IllegalArgumentException("too many groups kept written");
        }
        final Set<String> groups = new HashSet<>();
        for (final CommandOutbox.Saved each : written) {
            if (!item(each.group()) || !groups.add(each.group())) {
                throw new IllegalArgumentException("a group kept written twice");
            }
            if (!each.window().isEmpty()) {
                CommandGroup.window(each.window());
            }
            if (each.revision().length() > 200
                    || !each.revision().chars().allMatch(c -> c >= '!' && c <= '~')) {
                throw new IllegalArgumentException("a revision out of form");
            }
            if (!each.items().stream().allMatch(OutboxFile::item)
                    || new HashSet<>(each.items()).size() != each.items().size()
                    || !each.items().containsAll(each.left().keySet())
                    || !each.left().values().stream().allMatch(OutboxFile::item)) {
                throw new IllegalArgumentException("a group kept written naming no item");
            }
        }
    }

    /**
     * Checks the records due: each of a command of this source's own that stands written, each
     * once, with a duty left: the record naming the task only of one a task made, the plan's events
     * only of one that keeps moves the plan tells; naming what a create made as item ids, or
     * nothing.
     */
    static void marked(final List<RecordDue> due, final List<Entry> entries) {
        final java.util.Map<String, Entry> written = new java.util.HashMap<>();
        entries.stream().filter(e -> e.state() == State.DONE).forEach(e -> written.put(e.id(), e));
        final Set<String> seen = new HashSet<>();
        for (final RecordDue mark : due) {
            final @Nullable Entry entry = written.get(mark.id());
            if (entry == null
                    || !seen.add(mark.id())
                    || !mark.name() && !mark.plan()
                    || mark.name() && entry.caller().isEmpty()
                    || mark.plan() && entry.plan().none()) {
                throw new IllegalArgumentException("a record due of no written command of its own");
            }
            if (mark.made().isEmpty() ? !mark.issues().isEmpty() : !item(mark.made())) {
                throw new IllegalArgumentException("a record due naming no item");
            }
            if (!mark.issues().stream().allMatch(OutboxFile::item)) {
                throw new IllegalArgumentException("a record due naming no item");
            }
        }
    }

    /** Whether a text is an item's id as a store answers one: short, with no space or control. */
    static boolean item(final String id) {
        return !id.isEmpty()
                && id.length() <= MOST_SUBJECT
                && id.codePoints()
                        .noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }

    static void sound(final Source source) {
        if (source.repository().isBlank() || !source.branch().equals(source.branch().strip())) {
            throw new IllegalArgumentException("no source");
        }
    }

    /**
     * Checks the commands' groups: each whole and once, each command once, a command's changes of
     * its kind, and the states in an order the outbox makes: the done first, then at most one
     * begun, refused or held, then waiting ones, or held ones behind a refused or held one.
     */
    static void order(
            final List<Entry> list,
            final Set<String> ids,
            final Set<String> groups,
            final boolean runs,
            final String repository) {
        String group = null;
        State stop = null;
        for (final Entry entry : list) {
            if (!ids.add(entry.id())) {
                throw new IllegalArgumentException("a command twice");
            }
            if (!entry.group().equals(group)) {
                if (!groups.add(entry.group())) {
                    throw new IllegalArgumentException("a group in two places");
                }
                group = entry.group();
                stop = null;
            }
            final Command command = OutboxStates.command(entry);
            if (!entry.story().isEmpty()) {
                Ids.story(entry.story());
            }
            if (!entry.caller().isEmpty()) {
                CommandGroup.task(entry.caller());
            }
            if (!entry.window().isEmpty()) {
                CommandGroup.window(entry.window());
            } else if (!entry.behind().isEmpty()) {
                throw new IllegalArgumentException("a command behind others of no window");
            }
            if (!entry.behind().stream().allMatch(OutboxFile::item)
                    || entry.behind().contains(entry.group())) {
                throw new IllegalArgumentException("a command behind no group");
            }
            if (!OutboxStates.entry(
                            entry.group(), command, repository, entry.story(), entry.caller())
                    .to(entry.state(), entry.why())
                    .resumed(entry.resumed())
                    .tried(entry.tries())
                    .until(entry.notBefore())
                    .planned(entry.plan())
                    .queued(entry.window(), entry.behind())
                    .equals(entry)) {
                throw new IllegalArgumentException("changes not of their kind");
            }
            if (!entry.plan().sound() || !entry.plan().none() && !entry.story().isEmpty()) {
                // A run's save is told by its run, never by a plan's events due in the outbox.
                throw new IllegalArgumentException("plan's events out of place");
            }
            if (entry.waits() && (!runs || entry.state() != State.QUEUED)) {
                // Only a command of this source put back to wait for the tracker waits for it.
                throw new IllegalArgumentException("a wait out of place");
            }
            final boolean reasoned = entry.state() == State.REFUSED || entry.state() == State.HELD;
            if (reasoned ? !entry.why().sound() : !entry.why().equals(Why.NONE)) {
                throw new IllegalArgumentException("a reason out of place");
            }
            if (!entry.tries().stream().allMatch(Try::sound)) {
                throw new IllegalArgumentException("a try out of place");
            }
            if (!runs && (entry.state() == State.QUEUED || entry.state() == State.IN_FLIGHT)) {
                throw new IllegalArgumentException("a kept command to run");
            }
            final State state = entry.state();
            if (stop == null) {
                if (state != State.DONE) {
                    stop = state;
                }
            } else if (stop == State.QUEUED || stop == State.IN_FLIGHT) {
                // Commands begun together are begun one after another in their group's order.
                if (state == State.QUEUED) {
                    stop = State.QUEUED;
                } else if (state != State.IN_FLIGHT || stop != State.IN_FLIGHT) {
                    throw new IllegalArgumentException("a state out of order");
                }
            } else if (state != State.HELD) {
                throw new IllegalArgumentException("a state out of order");
            }
        }
    }

    /**
     * The bytes of the document as it would stand with every open command held for the longest
     * reason and given one more try for it with the longest forge's answer, as ending, holding or
     * the repair at open gives it.
     */
    static int worst(final Document document) {
        final Why longest =
                new Why("ItemsDirectoryRefused", "😀".repeat(MOST_SUBJECT), "x".repeat(64));
        // A backslash takes two bytes in the file, the most any character of a cleaned text takes.
        final Answer loudest =
                new Answer(999, "\\".repeat(ForgeAnswer.MOST_BYTES), "a".repeat(128));
        final List<Entry> held =
                document.entries().stream()
                        .map(
                                e ->
                                        e.state() == State.DONE
                                                ? e
                                                : e.ended(
                                                        State.HELD, longest, Instant.MAX, loudest))
                        .toList();
        return bytes(
                        new Document(
                                document.format(),
                                document.project(),
                                document.source(),
                                held,
                                document.earlier(),
                                document.recordsDue(),
                                document.written()))
                .length;
    }

    /**
     * Writes the file, and changes memory as told once the new file is in place: a failure before
     * the move leaves both as they were; a failure to sync after it leaves memory following the
     * file, and the caller is told the change may stand.
     */
    void write(final Document document, final int most, final Runnable moved) {
        final byte[] bytes = bytes(document);
        if (bytes.length > most) {
            throw unavailable("The outbox has no room for this change.");
        }
        try {
            durable.write(file, bytes, moved);
        } catch (final DurableFile.NotSynced unsynced) {
            throw unavailable(
                    "The outbox was changed, but its directory could not be synced, so the change"
                            + " may stand",
                    unsynced);
        } catch (final IOException failed) {
            throw unavailable("The outbox cannot be written", failed);
        }
    }

    private static byte[] bytes(final Document document) {
        return WorkRecord.JSON.writeValueAsString(document).getBytes(StandardCharsets.UTF_8);
    }

    WorkRefusal unavailable(final String why) {
        final String reason = paths.relative(why);
        LOG.warn(
                "The outbox of project {} is unavailable: {}",
                LogText.of(project),
                LogText.of(reason));
        return WorkRefusal.recordUnavailable(project, reason);
    }

    WorkRefusal unavailable(final String step, final Exception failed) {
        final String words = failed.getMessage();
        return unavailable(
                step
                        + ": "
                        + (words == null || words.isBlank()
                                ? failed.getClass().getSimpleName()
                                : words));
    }
}
