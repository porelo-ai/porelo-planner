package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.CommandOutbox.ANSWERED;
import static org.fuin.porelo.planner.app.CommandOutbox.AS;
import static org.fuin.porelo.planner.app.CommandOutbox.ATTACHMENT;
import static org.fuin.porelo.planner.app.CommandOutbox.ATTACHMENT_ADDRESS;
import static org.fuin.porelo.planner.app.CommandOutbox.ATTACHMENT_ENTRY;
import static org.fuin.porelo.planner.app.CommandOutbox.ATTACHMENT_LEFT;
import static org.fuin.porelo.planner.app.CommandOutbox.PARAGRAPH;
import static org.fuin.porelo.planner.app.CommandOutbox.SECTION;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.CommandOutbox.CallData;
import org.fuin.porelo.planner.app.CommandOutbox.Changes;
import org.fuin.porelo.planner.app.CommandOutbox.Entry;
import org.fuin.porelo.planner.app.CommandOutbox.Group;
import org.fuin.porelo.planner.app.CommandOutbox.IssueData;
import org.fuin.porelo.planner.app.CommandOutbox.Source;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.app.CommandOutbox.Told;
import org.fuin.porelo.planner.app.CommandOutbox.Try;
import org.fuin.porelo.planner.app.CommandOutbox.Why;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The states the outbox keeps its commands in: a command as the entry the file holds and back as
 * the command the store is sent, and the entries of a group told as the owner account sees them. It
 * holds no file and no queue.
 */
final class OutboxStates {

    private OutboxStates() {}

    static List<Try> oldestFirst(final List<Try> tries) {
        final List<Try> sorted = new ArrayList<>(tries);
        sorted.sort(java.util.Comparator.comparing(Try::at));
        return List.copyOf(sorted);
    }

    /**
     * The commands of a group each one cannot stand without, by its id: those the group names for
     * it, else every one before it.
     */
    static Map<String, List<String>> needs(final CommandGroup group) {
        final Map<String, List<String>> needs = new LinkedHashMap<>();
        final List<String> before = new ArrayList<>();
        for (final Command command : group.commands()) {
            final @Nullable List<String> named = group.needs().get(command.id());
            needs.put(command.id(), named == null ? List.copyOf(before) : named);
            before.add(command.id());
        }
        return needs;
    }

    static Entry entry(
            final String group,
            final Command command,
            final String repository,
            final boolean settles,
            final String caller) {
        final Map<String, String> judged = new LinkedHashMap<>();
        command.basis().items().forEach((id, version) -> judged.put(id, version.value()));
        final Changes none = Changes.NONE;
        final String kind;
        final String target;
        Changes changes = none;
        switch (command) {
            case Command.Write write -> {
                kind = "write";
                target = write.target();
                final Writes writes = write.writes();
                final Map<String, String> workers = new LinkedHashMap<>();
                writes.workers().forEach((id, worker) -> workers.put(id, worker.name()));
                changes =
                        new Changes(
                                writes.issues(),
                                writes.stories(),
                                workers,
                                writes.priorities(),
                                writes.issueReasons(),
                                writes.storyReasons(),
                                // A write keeps no field's value but each issue's plan.
                                writes.plans(),
                                Map.of(),
                                List.of(),
                                List.of(),
                                false,
                                List.of(),
                                List.of(),
                                "",
                                List.of(),
                                writes.landings());
            }
            case Command.SetFields set -> {
                kind = "fields";
                target = set.issue();
                final Map<String, String> values = new LinkedHashMap<>();
                final Fields fields = set.fields();
                for (final Fields.Field field :
                        EnumSet.copyOf(
                                fields.named().isEmpty()
                                        ? EnumSet.noneOf(Fields.Field.class)
                                        : fields.named())) {
                    final Object value =
                            switch (field) {
                                case SIZE -> fields.size();
                                case ESTIMATE -> fields.estimateMinutes();
                                case PRIORITY -> fields.priority();
                                case RANK -> fields.rank();
                            };
                    values.put(field.name(), value == null ? "" : value.toString());
                }
                changes = values(values);
            }
            case Command.SetText set -> {
                kind = "text";
                target = set.item();
                final TextEdit edit = set.edit();
                final Map<String, String> values = new LinkedHashMap<>();
                values.put("kind", edit.kind().name());
                if (edit.title() != null) {
                    values.put("title", edit.title());
                }
                final Map<String, String> parts = new LinkedHashMap<>();
                edit.written().entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .forEach(each -> parts.put(each.getKey().name(), each.getValue()));
                final List<String> removed =
                        edit.removed().stream().sorted().map(Enum::name).toList();
                for (final TextEdit.Section section : edit.sections()) {
                    final String text = section.text();
                    parts.put(SECTION + section.heading(), text == null ? "" : text);
                    final String as = section.as();
                    if (as != null) {
                        values.put(AS + section.heading(), as);
                    }
                }
                int ordinal = 0;
                for (final TextEdit.Paragraph paragraph : edit.paragraphs()) {
                    final String now = paragraph.now();
                    final String key = PARAGRAPH + ordinal++;
                    values.put(key, paragraph.text());
                    parts.put(key, now == null ? "" : now);
                }
                attached(edit.attachment(), values);
                for (int at = 0; at < edit.answered().size(); at++) {
                    values.put(ANSWERED + at, edit.answered().get(at));
                }
                changes =
                        new Changes(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                values,
                                parts,
                                removed,
                                edit.labels() == null ? List.of() : edit.labels(),
                                edit.labels() != null,
                                List.of(),
                                List.of(),
                                "",
                                List.of());
            }
            case Command.SetBlockers set -> {
                kind = "blockers";
                target = set.issue();
                changes = ids(set.blockedBy());
            }
            case Command.SetStoryIssues set -> {
                kind = "storyIssues";
                target = set.story();
                changes = ids(set.issues());
            }
            case Command.SaveResult save -> {
                kind = CommandOutbox.RESULT_KIND;
                target = save.issue();
                changes = values(ResultValues.of(save.result(), save.stage(), save.stood()));
            }
            case Command.AddFigures add -> {
                kind = "figures";
                target = add.issue();
                final RunFigures figures = add.figures();
                final Map<String, String> values = new LinkedHashMap<>();
                values.put("task", figures.task());
                values.put("run", Integer.toString(figures.run()));
                values.put("from", Double.toString(figures.from()));
                values.put("to", Double.toString(figures.to()));
                if (figures.minutes() != null) {
                    values.put("minutes", figures.minutes().toString());
                }
                if (figures.taskTokens() != null) {
                    values.put("taskTokens", figures.taskTokens().toString());
                }
                changes = values(values);
            }
            case Command.CorrectLabels labels -> {
                kind = CommandOutbox.LABELS_KIND;
                target = labels.repository();
                final List<CallData> calls = new ArrayList<>();
                for (final RepositoryWarning.Call call : labels.calls()) {
                    final Map<String, String> set = new LinkedHashMap<>();
                    if (call.color() != null) {
                        set.put("color", call.color());
                    }
                    if (call.description() != null) {
                        set.put("description", call.description());
                    }
                    calls.add(new CallData(call.action().name(), call.label(), set));
                }
                changes =
                        new Changes(
                                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                                Map.of(), Map.of(), List.of(), List.of(), false, List.of(), calls,
                                "", List.of());
            }
            case Command.Comment comment -> {
                kind = "comment";
                target = comment.issue();
                changes =
                        new Changes(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                List.of(),
                                List.of(),
                                false,
                                List.of(),
                                List.of(),
                                comment.text(),
                                List.of());
            }
            case Command.CreateIssue create -> {
                kind = "createIssue";
                target = create.issue().repository();
                changes = issues(Map.of(), List.of(), List.of(create.issue()));
            }
            case Command.CreateIdea create -> {
                kind = "createIdea";
                final NewIdea idea = create.idea();
                target = repository;
                changes =
                        issues(
                                story(idea.title(), idea.gain(), idea.test(), idea.priority()),
                                List.of(),
                                idea.issues());
            }
            case Command.CreateStory create -> {
                kind = "createStory";
                final StoryFromIssues made = create.story();
                target = repository;
                changes =
                        issues(
                                story(made.title(), made.gain(), made.test(), made.priority()),
                                made.existing(),
                                List.of());
            }
            case Command.AddUnlisted add -> {
                kind = "addUnlisted";
                target = add.issue();
            }
        }
        return new Entry(
                group,
                command.id(),
                kind,
                target,
                judged,
                changes,
                State.QUEUED,
                Why.NONE,
                false,
                settles,
                caller,
                List.of());
    }

    static Map<String, String> story(
            final String title, final String gain, final String test, final String priority) {
        final Map<String, String> values = new LinkedHashMap<>();
        values.put("title", title);
        values.put("gain", gain);
        values.put("test", test);
        values.put("priority", priority);
        return values;
    }

    static Changes values(final Map<String, String> values) {
        return new Changes(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), values, Map.of(),
                List.of(), List.of(), false, List.of(), List.of(), "", List.of());
    }

    static Changes ids(final List<String> ids) {
        return new Changes(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(), List.of(), false, ids, List.of(), "", List.of());
    }

    static Changes issues(
            final Map<String, String> values, final List<String> ids, final List<NewIssue> issues) {
        final List<IssueData> data = new ArrayList<>();
        for (final NewIssue issue : issues) {
            final Map<String, String> set = new LinkedHashMap<>();
            if (issue.size() != null) {
                set.put("size", issue.size());
            }
            if (issue.estimateMinutes() != null) {
                set.put("estimate", issue.estimateMinutes().toString());
            }
            if (issue.proposedBy() != null) {
                set.put("proposedBy", issue.proposedBy());
            }
            if (issue.priority() != null) {
                set.put("priority", issue.priority());
            }
            if (issue.story() != null) {
                set.put("story", issue.story());
            }
            if (issue.state() != null) {
                set.put("state", issue.state());
            }
            if (issue.storyPriority() != null) {
                set.put("storyPriority", issue.storyPriority());
            }
            issue.parts().entrySet().stream()
                    .sorted(java.util.Comparator.comparing(each -> each.getKey().name()))
                    .forEach(each -> set.put(PART + each.getKey().name(), each.getValue()));
            data.add(
                    new IssueData(
                            issue.repository(),
                            issue.title(),
                            issue.mustBeTrue(),
                            issue.worker().name(),
                            issue.labels(),
                            set));
        }
        return new Changes(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), values, Map.of(),
                List.of(), List.of(), false, ids, List.of(), "", data);
    }

    /**
     * The command an entry keeps, its rule only the versions it was judged on: every item of them
     * is read again from the store and must stand at its version, not only the target.
     */
    static Command command(final Entry entry) {
        return command(entry.id(), entry.kind(), entry.target(), entry.judged(), entry.changes());
    }

    /**
     * The commands of a group that are not written yet, as the outbox tells them.
     *
     * @param told the group's commands
     * @return those still to be written, in order
     */
    static List<Command> unwritten(final List<CommandOutbox.Told> told) {
        return told.stream()
                .filter(each -> each.state() != CommandOutbox.State.DONE)
                .map(
                        each ->
                                command(
                                        each.id(),
                                        each.kind(),
                                        each.target(),
                                        each.judged(),
                                        each.changes()))
                .toList();
    }

    private static Command command(
            final String commandId,
            final String kind,
            final String target,
            final Map<String, String> judged,
            final Changes changes) {
        final Map<String, Version> versions = new LinkedHashMap<>();
        judged.forEach((id, version) -> versions.put(id, new Version(version)));
        final Basis basis = new Basis(versions);
        final Recheck recheck = fresh(versions);
        return switch (kind) {
            case "write" -> {
                final Map<String, Worker> workers = new LinkedHashMap<>();
                changes.workers().forEach((id, worker) -> workers.put(id, Worker.valueOf(worker)));
                yield new Command.Write(
                        commandId,
                        target,
                        new Writes(
                                changes.issueStates(),
                                changes.storyStates(),
                                workers,
                                changes.priorities(),
                                changes.issueReasons(),
                                changes.storyReasons(),
                                changes.landings(),
                                changes.values()),
                        basis,
                        recheck);
            }
            case "fields" -> {
                final Map<String, String> values = changes.values();
                final Set<Fields.Field> named = EnumSet.noneOf(Fields.Field.class);
                values.keySet().forEach(name -> named.add(Fields.Field.valueOf(name)));
                yield new Command.SetFields(
                        commandId,
                        target,
                        new Fields(
                                named,
                                valueOrCleared(values, "SIZE"),
                                number(valueOrCleared(values, "ESTIMATE")),
                                values.get("PRIORITY"),
                                number(valueOrCleared(values, "RANK"))),
                        basis,
                        recheck);
            }
            case "text" -> {
                final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
                final List<TextEdit.Section> sections = new ArrayList<>();
                final List<TextEdit.Paragraph> paragraphs = new ArrayList<>();
                changes.parts()
                        .forEach(
                                (part, text) -> {
                                    if (part.startsWith(SECTION)) {
                                        sections.add(
                                                new TextEdit.Section(
                                                        part.substring(SECTION.length()),
                                                        text.isEmpty() ? null : text,
                                                        changes.values()
                                                                .get(
                                                                        AS
                                                                                + part.substring(
                                                                                        SECTION
                                                                                                .length()))));
                                    } else if (part.startsWith(PARAGRAPH)) {
                                        paragraphs.add(
                                                new TextEdit.Paragraph(
                                                        need(changes.values(), part),
                                                        text.isEmpty() ? null : text));
                                    } else {
                                        written.put(TextEdit.Part.valueOf(part), text);
                                    }
                                });
                final List<String> answered = new ArrayList<>();
                while (changes.values().containsKey(ANSWERED + answered.size())) {
                    answered.add(need(changes.values(), ANSWERED + answered.size()));
                }
                final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
                changes.removed().forEach(part -> removed.add(TextEdit.Part.valueOf(part)));
                yield new Command.SetText(
                        commandId,
                        target,
                        new TextEdit(
                                TextEdit.Kind.valueOf(need(changes.values(), "kind")),
                                changes.values().get("title"),
                                written,
                                removed,
                                changes.labelsSet() ? changes.labels() : null,
                                sections,
                                paragraphs,
                                attachment(changes.values()),
                                answered),
                        basis,
                        recheck);
            }
            case "blockers" ->
                    new Command.SetBlockers(commandId, target, changes.ids(), basis, recheck);
            case "storyIssues" ->
                    new Command.SetStoryIssues(commandId, target, changes.ids(), basis, recheck);
            case CommandOutbox.RESULT_KIND ->
                    new Command.SaveResult(
                            commandId,
                            target,
                            ResultValues.result(target, changes.values()),
                            ResultValues.stage(changes.values()),
                            basis,
                            recheck,
                            ResultValues.stood(changes.values()));
            case "figures" -> {
                final Map<String, String> values = changes.values();
                final String minutes = values.get("minutes");
                final String taskTokens = values.get("taskTokens");
                yield new Command.AddFigures(
                        commandId,
                        target,
                        new RunFigures(
                                need(values, "task"),
                                Integer.parseInt(need(values, "run")),
                                minutes == null ? null : Double.valueOf(minutes),
                                Double.parseDouble(need(values, "from")),
                                Double.parseDouble(need(values, "to")),
                                taskTokens == null ? null : Long.valueOf(taskTokens)));
            }
            case "labels" -> {
                final List<RepositoryWarning.Call> calls = new ArrayList<>();
                for (final CallData call : changes.calls()) {
                    calls.add(
                            new RepositoryWarning.Call(
                                    RepositoryWarning.Call.Action.valueOf(call.action()),
                                    call.label(),
                                    call.set().get("color"),
                                    call.set().get("description")));
                }
                yield new Command.CorrectLabels(commandId, target, calls);
            }
            case "comment" -> new Command.Comment(commandId, target, changes.text());
            case "createIssue" -> {
                if (changes.issues().size() != 1) {
                    throw new IllegalArgumentException("one issue");
                }
                yield new Command.CreateIssue(
                        commandId, issue(changes.issues().getFirst()), basis, recheck);
            }
            case "createIdea" -> {
                final Map<String, String> values = changes.values();
                yield new Command.CreateIdea(
                        commandId,
                        new NewIdea(
                                need(values, "title"),
                                need(values, "gain"),
                                need(values, "test"),
                                need(values, "priority"),
                                changes.issues().stream().map(OutboxStates::issue).toList()),
                        basis,
                        recheck);
            }
            case "createStory" -> {
                final Map<String, String> values = changes.values();
                yield new Command.CreateStory(
                        commandId,
                        new StoryFromIssues(
                                need(values, "title"),
                                need(values, "gain"),
                                need(values, "test"),
                                need(values, "priority"),
                                changes.ids()),
                        basis,
                        recheck);
            }
            case "addUnlisted" -> new Command.AddUnlisted(commandId, target, basis, recheck);
            default -> throw new IllegalArgumentException("an unknown kind");
        };
    }

    /** What the file calls an entry added and one taken out. */
    private static final String ADDED = "ADD";

    private static final String REMOVED = "REMOVE";

    private static void attached(
            final @Nullable AttachmentEdit edit, final Map<String, String> values) {
        switch (edit) {
            case null -> {
                // A text that leaves the attachments keeps no word of them.
            }
            case AttachmentEdit.Add add -> {
                values.put(ATTACHMENT, ADDED);
                values.put(ATTACHMENT_ADDRESS, add.address());
                values.put(ATTACHMENT_ENTRY, add.entry());
            }
            case AttachmentEdit.Remove remove -> {
                values.put(ATTACHMENT, REMOVED);
                values.put(ATTACHMENT_ADDRESS, remove.address());
                values.put(ATTACHMENT_ENTRY, remove.entry());
                values.put(ATTACHMENT_LEFT, String.valueOf(remove.left()));
            }
        }
    }

    /** The change of an attachment a text command's named values keep, or null for none. */
    static @Nullable AttachmentEdit attachment(final Map<String, String> values) {
        final String kind = values.get(ATTACHMENT);
        if (kind == null) {
            return null;
        }
        final String address = need(values, ATTACHMENT_ADDRESS);
        final String entry = need(values, ATTACHMENT_ENTRY);
        return switch (kind) {
            case ADDED -> new AttachmentEdit.Add(address, entry);
            case REMOVED ->
                    new AttachmentEdit.Remove(
                            address, entry, Integer.parseInt(need(values, ATTACHMENT_LEFT)));
            default -> throw new IllegalArgumentException("an unknown change of an attachment");
        };
    }

    static String need(final Map<String, String> values, final String name) {
        final String value = values.get(name);
        if (value == null) {
            throw new IllegalArgumentException("a value missing");
        }
        return value;
    }

    /**
     * A field's value; a cleared field is written as an empty text, since the file holds no null.
     */
    private static @Nullable String valueOrCleared(
            final Map<String, String> values, final String name) {
        final String value = values.get(name);
        return value == null || value.isEmpty() ? null : value;
    }

    static @Nullable Integer number(final @Nullable String value) {
        return value == null ? null : Integer.valueOf(value);
    }

    /** What the name of a new issue's other part starts with among its values. */
    static final String PART = "part ";

    static NewIssue issue(final IssueData data) {
        final Map<String, String> set = data.set();
        final Map<TextEdit.Part, String> parts = new java.util.EnumMap<>(TextEdit.Part.class);
        set.forEach(
                (name, value) -> {
                    if (name.startsWith(PART)) {
                        parts.put(TextEdit.Part.valueOf(name.substring(PART.length())), value);
                    } else if (!Set.of(
                                    "size",
                                    "estimate",
                                    "proposedBy",
                                    "priority",
                                    "story",
                                    "state",
                                    "storyPriority")
                            .contains(name)) {
                        throw new IllegalArgumentException("an unknown value");
                    }
                });
        return new NewIssue(
                data.repository(),
                data.title(),
                data.mustBeTrue(),
                set.get("size"),
                Worker.valueOf(data.worker()),
                set.get("proposedBy"),
                set.get("priority"),
                set.get("story"),
                set.get("state"),
                data.labels(),
                number(set.get("estimate")),
                parts,
                set.get("storyPriority"));
    }

    /**
     * The rule a command read from the file is checked by: every item it was judged on is read
     * again from the store and must stand at the version judged; one moved refuses it as changed.
     */
    static Recheck fresh(final Map<String, Version> judged) {
        if (judged.isEmpty()) {
            return Recheck.none();
        }
        // A need makes the store read the items named afresh; the parent is the least it reads.
        return new Recheck(
                Set.of(Recheck.Need.PARENT),
                judged.keySet(),
                dependencies -> {
                    final Basis now = Basis.of(dependencies.board());
                    final List<String> moved =
                            judged.entrySet().stream()
                                    .filter(e -> !e.getValue().equals(now.of(e.getKey())))
                                    .map(Map.Entry::getKey)
                                    .sorted()
                                    .toList();
                    if (!moved.isEmpty()) {
                        throw new StoreException.Changed(moved);
                    }
                });
    }

    static List<Group> groups(final Source source, final List<Entry> list, final boolean earlier) {
        final Map<String, List<Told>> byGroup = new LinkedHashMap<>();
        final Set<String> settled = new HashSet<>();
        final Map<String, List<Try>> tries = new HashMap<>();
        for (final Entry entry : list) {
            if (entry.settles()) {
                settled.add(entry.group());
            }
            tries.computeIfAbsent(entry.group(), id -> new ArrayList<>()).addAll(entry.tries());
            byGroup.computeIfAbsent(entry.group(), id -> new ArrayList<>())
                    .add(
                            new Told(
                                    entry.id(),
                                    entry.kind(),
                                    entry.target(),
                                    entry.state(),
                                    entry.why().equals(Why.NONE) ? null : entry.why().failure(),
                                    entry.why().places(),
                                    entry.changes(),
                                    entry.judged(),
                                    entry.why().thrown(),
                                    entry.state() == State.QUEUED
                                            && entry.resumed()
                                            && entry.waits()));
        }
        final List<Group> groups = new ArrayList<>();
        byGroup.forEach(
                (id, told) ->
                        groups.add(
                                new Group(
                                        source,
                                        id,
                                        told,
                                        earlier,
                                        settled.contains(id),
                                        oldestFirst(tries.getOrDefault(id, List.of())))));
        return groups;
    }
}
