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
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.TaskName;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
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
            tree = StateJson.MAPPER.readTree(bytes);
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
                || format.intValue() < 10 && !noteless(tree)
                || format.intValue() < 11 && !unnumbered(tree)
                || format.intValue() < 12 && holdsResult(tree)
                || format.intValue() < 13 && !plansRead(tree)
                || format.intValue() < 14 && !settled(tree)
                || format.intValue() < 15 && !unmade(tree)
                || format.intValue() < 16 && !numberless(tree)
                || format.intValue() < 17 && !ruleless(tree)) {
            throw unavailable("The outbox does not have its form.");
        }
        landed(tree);
        final JsonNode named = tree.get("project");
        if (named == null || !named.isString() || !named.stringValue().equals(project)) {
            throw unavailable("The outbox is another project's.");
        }
        final Document document;
        try {
            document = StateJson.MAPPER.treeToValue(tree, Document.class);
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
                command.putObject("plan").putArray("moves");
                if (format >= 6) {
                    continue;
                }
                // A form before the tracker's wait sent every command waiting at once.
                command.set("notBefore", StateJson.MAPPER.valueToTree(CommandOutbox.NOW));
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
     * Reads a file of an earlier form as this form: a command that named the story whose run saved
     * it is one its maker settles, found again by its group, and every other is not.
     *
     * @return false when the file holds what its form did not keep
     */
    static boolean settled(final JsonNode tree) {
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
                        || command.has("settles")
                        || !(command.remove("story") instanceof final JsonNode story)
                        || !story.isString()) {
                    return false;
                }
                command.put("settles", !story.stringValue().isEmpty());
            }
        }
        return true;
    }

    /**
     * Gives each ended group of form 14 or earlier, which kept no issue made in a story, none.
     *
     * @return false when a group holds what its form did not keep
     */
    static boolean unmade(final JsonNode tree) {
        final JsonNode written = tree.get("written");
        if (written == null || !written.isArray()) {
            return false;
        }
        for (final JsonNode each : written.values()) {
            if (!(each instanceof ObjectNode saved) || saved.has("made")) {
                return false;
            }
            saved.putObject("made");
        }
        return true;
    }

    /**
     * Gives each ended group of form 15 or earlier, which kept no item by the create that made it,
     * none.
     *
     * @return false when a group holds what its form did not keep
     */
    static boolean numberless(final JsonNode tree) {
        final JsonNode written = tree.get("written");
        if (written == null || !written.isArray()) {
            return false;
        }
        for (final JsonNode each : written.values()) {
            if (!(each instanceof ObjectNode saved) || saved.has("numbers")) {
                return false;
            }
            saved.putObject("numbers");
        }
        return true;
    }

    /**
     * Gives each command and each ended group of form 16 or earlier, which kept no work rule, none:
     * nobody can tell later which rule the planner followed.
     *
     * @return false when the file holds what its form did not keep
     */
    static boolean ruleless(final JsonNode tree) {
        final JsonNode written = tree.get("written");
        if (written == null || !written.isArray()) {
            return false;
        }
        final List<JsonNode> lists = new ArrayList<>();
        lists.add(tree.get("entries"));
        final JsonNode kept = tree.get("earlier");
        if (kept != null && kept.isArray()) {
            kept.values().forEach(each -> lists.add(each.get("entries")));
        }
        for (final JsonNode each : written.values()) {
            if (!(each instanceof ObjectNode saved) || saved.has("rules")) {
                return false;
            }
            saved.putObject("rules");
            lists.add(saved.get("refused"));
        }
        for (final JsonNode list : lists) {
            if (list == null || !list.isArray()) {
                return false;
            }
            for (final JsonNode entry : list.values()) {
                if (!(entry instanceof ObjectNode command) || command.has("rule")) {
                    return false;
                }
                command.put("rule", "");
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
                    tried.set("begun", StateJson.MAPPER.valueToTree(CommandOutbox.NOW));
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

    /**
     * Reads a file of form 10 or earlier as form 11: no group that ended had a number, a caller, a
     * reason or states, so the numbers begin after it; nothing was known of one in part; no reason
     * named a failure's class; no command kept when it began, and each could not stand without
     * every one of its group before it; no try was looked up or ended more commands than its own.
     *
     * @return false when the file holds what its form did not keep
     */
    static boolean unnumbered(final JsonNode tree) {
        if (!(tree instanceof ObjectNode document)
                || document.has("ended")
                || document.has("parts")) {
            return false;
        }
        document.put("ended", 0L);
        document.putArray("parts");
        for (final JsonNode each : document.get("written").values()) {
            if (!(each instanceof ObjectNode saved) || saved.has("number")) {
                return false;
            }
            saved.put("number", 0L);
            saved.put("caller", "");
            saved.set("why", StateJson.MAPPER.valueToTree(Why.NONE));
            saved.putObject("before");
            saved.putObject("after");
            saved.putArray("refused");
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
            final java.util.Map<JsonNode, List<JsonNode>> groups = new java.util.HashMap<>();
            for (final JsonNode entry : list.values()) {
                if (!(entry instanceof ObjectNode command)
                        || command.has("begun")
                        || command.has("needs")
                        || !unthrown(command.get("why"))
                        || command.get("group") == null
                        || command.get("id") == null
                        || command.get("tries") == null) {
                    return false;
                }
                command.set("begun", StateJson.MAPPER.valueToTree(CommandOutbox.NOW));
                final List<JsonNode> before =
                        groups.computeIfAbsent(command.get("group"), id -> new ArrayList<>());
                command.putArray("needs").addAll(before);
                before.add(command.get("id"));
                for (final JsonNode each : command.get("tries").values()) {
                    if (!(each instanceof ObjectNode tried)
                            || tried.has("lookedUp")
                            || !unthrown(tried.get("why"))) {
                        return false;
                    }
                    tried.put("lookedUp", false);
                    tried.putArray("matches");
                    tried.putObject("outcomes");
                }
            }
        }
        return true;
    }

    /**
     * Reads a file of an earlier form as this form, in which the plans read the saves that ended
     * instead of being told of them: a command keeps of the plan's events it had due only where
     * each item came from, and a record due names the task and nothing else.
     *
     * @return false when the file holds what its form did not keep
     */
    static boolean plansRead(final JsonNode tree) {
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
                        || command.has("before")
                        || !(command.remove("plan") instanceof ObjectNode due)
                        || !(due.get("moves") instanceof ArrayNode moves)) {
                    return false;
                }
                final ObjectNode before = command.putObject("before");
                for (final JsonNode move : moves.values()) {
                    if (!move.path("item").isString() || !move.path("from").isString()) {
                        return false;
                    }
                    before.put(move.path("item").stringValue(), move.path("from").stringValue());
                }
            }
        }
        if (!(tree.get("recordsDue") instanceof ArrayNode marks)) {
            return false;
        }
        for (int at = marks.size() - 1; at >= 0; at--) {
            if (!(marks.get(at) instanceof ObjectNode due)
                    || !(due.remove("plan") instanceof JsonNode plan)
                    || !plan.isBoolean()
                    || !(due.remove("name") instanceof JsonNode name)
                    || !name.isBoolean()) {
                return false;
            }
            if (!name.booleanValue()) {
                marks.remove(at);
            }
        }
        return true;
    }

    /** Gives a reason of an earlier form no failure's class; false for one not of that form. */
    private static boolean unthrown(final @Nullable JsonNode why) {
        if (!(why instanceof ObjectNode reason) || reason.has("thrown")) {
            return false;
        }
        reason.put("thrown", "");
        return true;
    }

    /** Whether a file holds a stage's result, which one of form 11 or earlier never did. */
    private static boolean holdsResult(final JsonNode tree) {
        return tree.findValuesAsString("kind").contains(CommandOutbox.RESULT_KIND);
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
            tried.set("answer", StateJson.MAPPER.valueToTree(Answer.NONE));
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
        saved(document.written(), document.ended(), document.source().repository());
        parts(document.parts(), document.entries());
    }

    /**
     * Checks what is known of the groups in part: each of a group of this source once, a refusal
     * told only of a command that does not stand, what was made and left only by those that do.
     */
    static void parts(final List<CommandOutbox.Part> parts, final List<Entry> entries) {
        final java.util.Map<String, List<Entry>> groups = new java.util.HashMap<>();
        entries.forEach(e -> groups.computeIfAbsent(e.group(), id -> new ArrayList<>()).add(e));
        final Set<String> seen = new HashSet<>();
        for (final CommandOutbox.Part part : parts) {
            final List<Entry> of = groups.getOrDefault(part.group(), List.of());
            final Set<String> stopped = new HashSet<>();
            final Set<String> done = new HashSet<>();
            final Set<String> wrote = new HashSet<>();
            for (final Entry entry : of) {
                if (entry.stopped()) {
                    stopped.add(entry.id());
                } else if (entry.state() == State.DONE) {
                    done.add(entry.id());
                    wrote.add(entry.target());
                }
            }
            if (of.isEmpty()
                    || !seen.add(part.group())
                    || part.none()
                    || !stopped.containsAll(part.told())
                    || !done.containsAll(part.made().keySet())
                    || !wrote.containsAll(part.left().keySet())
                    || !part.left().values().stream().allMatch(OutboxFile::item)
                    || !part.made().values().stream()
                            .allMatch(
                                    made ->
                                            item(made.item())
                                                    && made.issues().stream()
                                                            .allMatch(OutboxFile::item))) {
                throw new IllegalArgumentException("a part of no group");
            }
        }
    }

    /**
     * Checks the groups kept as ended: each once, at most {@link CommandOutbox#MOST_WRITTEN}, its
     * window a window's id or empty, its revision bounded, naming items as a store answers them and
     * versions only of those items, its number none given since, and the commands of a refused one
     * its own.
     */
    static void saved(
            final List<CommandOutbox.Saved> written, final long ended, final String repository) {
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
            if (each.number() < 0 || each.number() > ended) {
                throw new IllegalArgumentException(
                        "a group kept written with no number of its own");
            }
            if (!each.caller().isEmpty()) {
                TaskName.checked(each.caller());
            }
            if (each.stopped() ? !each.why().sound() : !each.refused().isEmpty()) {
                throw new IllegalArgumentException("a reason out of place");
            }
            if (!each.before().keySet().stream().allMatch(OutboxFile::item)
                    || !each.after().keySet().stream().allMatch(OutboxFile::item)
                    || !each.before().values().stream().allMatch(OutboxFile::state)
                    || !each.after().values().stream().allMatch(OutboxFile::state)) {
                throw new IllegalArgumentException("a state of no item");
            }
            if (!each.items().containsAll(each.made().keySet())
                    || !each.made().values().stream().allMatch(OutboxFile::item)) {
                throw new IllegalArgumentException("an issue made that its group did not write");
            }
            if (!each.numbers().keySet().stream().allMatch(OutboxFile::item)
                    || !each.items().containsAll(each.numbers().values())) {
                throw new IllegalArgumentException("a create that made no item of its group");
            }
            if (!each.after().keySet().containsAll(each.rules().keySet())
                    || !each.rules().values().stream().allMatch(OutboxFile::state)) {
                throw new IllegalArgumentException("a rule of no issue moved");
            }
            for (final Entry refused : each.refused()) {
                if (!refused.group().equals(each.group()) || !refused.stopped()) {
                    throw new IllegalArgumentException("a refused command of another group");
                }
            }
            order(each.refused(), new HashSet<>(), new HashSet<>(), false, repository);
        }
    }

    /**
     * Checks the records due: each of a task's command of this source's own that stands written,
     * each once; naming what a create made as item ids, or nothing.
     */
    static void marked(final List<RecordDue> due, final List<Entry> entries) {
        final java.util.Map<String, Entry> written = new java.util.HashMap<>();
        entries.stream().filter(e -> e.state() == State.DONE).forEach(e -> written.put(e.id(), e));
        final Set<String> seen = new HashSet<>();
        for (final RecordDue mark : due) {
            final @Nullable Entry entry = written.get(mark.id());
            if (entry == null || !seen.add(mark.id()) || entry.caller().isEmpty()) {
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

    /** Whether a text is a state as a store answers one: not blank, short, with no control. */
    static boolean state(final String state) {
        return !state.isBlank()
                && state.codePointCount(0, state.length()) <= MOST_SUBJECT
                && state.codePoints().noneMatch(Character::isISOControl);
    }

    /** Whether a text is an item's id as a store answers one: short, with no space or control. */
    static boolean item(final String id) {
        if (id.isEmpty() || id.length() > MOST_SUBJECT) {
            return false;
        }
        // Every item of every group kept is checked at each write: a plain loop keeps that cheap.
        for (int at = 0; at < id.length(); at++) {
            // No white space and no control character lies beyond the first plane.
            final char c = id.charAt(at);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    static void sound(final Source source) {
        if (source.repository().isBlank() || !source.branch().equals(source.branch().strip())) {
            throw new IllegalArgumentException("no source");
        }
    }

    /**
     * Checks the commands' groups: each whole and once, each command once, a command's changes of
     * its kind, and the states as the outbox makes them: a command that cannot stand without an
     * earlier one of its group neither waits nor is begun once that one was refused or is held, and
     * is begun only with it or after it stands.
     */
    static void order(
            final List<Entry> list,
            final Set<String> ids,
            final Set<String> groups,
            final boolean runs,
            final String repository) {
        String group = null;
        final java.util.Map<String, State> before = new java.util.HashMap<>();
        for (final Entry entry : list) {
            if (!ids.add(entry.id())) {
                throw new IllegalArgumentException("a command twice");
            }
            if (!entry.group().equals(group)) {
                if (!groups.add(entry.group())) {
                    throw new IllegalArgumentException("a group in two places");
                }
                group = entry.group();
                before.clear();
            }
            final Command command = OutboxStates.command(entry);
            if (!entry.caller().isEmpty()) {
                TaskName.checked(entry.caller());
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
                            entry.group(), command, repository, entry.settles(), entry.caller())
                    .to(entry.state(), entry.why())
                    .resumed(entry.resumed())
                    .tried(entry.tries())
                    .until(entry.notBefore())
                    .from(entry.before())
                    .queued(entry.window(), entry.behind())
                    .begun(entry.begun())
                    .needing(entry.needs())
                    .under(entry.rule())
                    .equals(entry)) {
                throw new IllegalArgumentException("changes not of their kind");
            }
            if (!entry.gives().keySet().containsAll(entry.before().keySet())
                    || !entry.before().values().stream().allMatch(OutboxFile::state)
                    || !entry.before().isEmpty() && !entry.tells()) {
                // A run's save that names no rule is told by its run, never by states kept here.
                throw new IllegalArgumentException("a state before of no item it moves");
            }
            if (!entry.rule().isEmpty()
                    && (!state(entry.rule()) || !entry.gives().containsKey(entry.target()))) {
                throw new IllegalArgumentException("a rule of no issue it moves");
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
            for (final String need : entry.needs()) {
                final @Nullable State on = before.get(need);
                if (on == null ? runs : !follows(entry.state(), on)) {
                    throw new IllegalArgumentException("a state out of order");
                }
            }
            before.put(entry.id(), entry.state());
        }
    }

    /** Whether a command can stand in a state while one it cannot stand without is in another. */
    private static boolean follows(final State state, final State on) {
        return switch (state) {
            case QUEUED -> on != State.REFUSED && on != State.HELD;
            case IN_FLIGHT -> on == State.DONE || on == State.IN_FLIGHT;
            case DONE -> on != State.QUEUED;
            case REFUSED, HELD -> on != State.QUEUED;
        };
    }

    /** The bytes a group kept as ended takes in the file. */
    static int size(final CommandOutbox.Saved saved) {
        return StateJson.MAPPER.writeValueAsString(saved).getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * The bytes of the document as it would stand with every open command held for the longest
     * reason and given one more try for it with the longest forge's answer, as ending, holding or
     * the repair at open gives it.
     */
    static int worst(final Document document) {
        final Why longest =
                new Why(
                        "ItemsDirectoryRefused",
                        "😀".repeat(MOST_SUBJECT),
                        "x".repeat(64),
                        List.of(),
                        "x".repeat(128));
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
                                document.written(),
                                document.ended(),
                                document.parts()))
                .length;
    }

    /**
     * Writes the file, and changes memory as told once the new file is in place: a failure before
     * the move leaves both as they were; a failure to sync after it leaves memory following the
     * file, and the caller is told the change may stand. A document the next start would refuse is
     * never written, since every save in the file would be lost with it.
     */
    void write(final Document document, final int most, final Runnable moved) {
        write(document, most, moved, false);
    }

    /**
     * Writes the file as {@link #write(Document, int, Runnable)} does for a call whose refusal
     * leaves nothing written and nothing queued: a failure before the new file is in place says so.
     */
    void writeCall(final Document document, final int most, final Runnable moved) {
        write(document, most, moved, true);
    }

    private void write(
            final Document document, final int most, final Runnable moved, final boolean unsaved) {
        try {
            checked(document);
        } catch (final RuntimeException invalid) {
            throw unavailable(
                    "The outbox was not changed, as the change fails its check", invalid, unsaved);
        }
        final byte[] bytes = bytes(document);
        if (bytes.length > most) {
            throw unavailable("The outbox has no room for this change.", unsaved);
        }
        try {
            durable.write(file, bytes, moved);
        } catch (final DurableFile.NotSynced unsynced) {
            throw unavailable(
                    "The outbox was changed, but its directory could not be synced, so the change"
                            + " may stand",
                    unsynced,
                    false);
        } catch (final IOException failed) {
            throw unavailable("The outbox cannot be written", failed, unsaved);
        }
    }

    private static byte[] bytes(final Document document) {
        return StateJson.MAPPER.writeValueAsString(document).getBytes(StandardCharsets.UTF_8);
    }

    /** A refusal of a call before anything of it is written. */
    WorkRefusal unavailable(final String why) {
        return unavailable(why, true);
    }

    /**
     * A refusal that says whether anything of the call may stand or still be written.
     *
     * @param why why
     * @param nothingSaved false for a change of a group already queued
     * @return the refusal
     */
    WorkRefusal unavailable(final String why, final boolean nothingSaved) {
        final String reason = paths.relative(why);
        LOG.warn(
                "The outbox of project {} is unavailable: {}",
                LogText.of(project),
                LogText.of(reason));
        return WorkRefusal.savesUnavailable(project, reason, nothingSaved);
    }

    WorkRefusal unavailable(final String step, final Exception failed) {
        return unavailable(step, failed, true);
    }

    private WorkRefusal unavailable(
            final String step, final Exception failed, final boolean nothingSaved) {
        final String words = failed.getMessage();
        return unavailable(
                step
                        + ": "
                        + (words == null || words.isBlank()
                                ? failed.getClass().getSimpleName()
                                : words),
                nothingSaved);
    }
}
