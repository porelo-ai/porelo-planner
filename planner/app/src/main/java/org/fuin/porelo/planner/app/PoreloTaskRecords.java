package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.files.Seconds;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's own task records, read over porelod's socket page by page and checking every field of
 * its answer before any of it is used.
 */
public final class PoreloTaskRecords implements TaskRecords {

    /** The most all pages of one reading hold, as their text; more is refused, never read on. */
    static final int READING_LIMIT = 64 * 1024 * 1024;

    /** The most pages one reading takes, of records and of their calls together. */
    static final int MOST_PAGES = 1000;

    /** How often a reading starts anew because a record changed under it. */
    static final int MOST_READINGS = 3;

    /** How long one answer of porelod may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /**
     * Answers a tracker's issue as the board names it, its owner left off; an issue of the Git
     * store as it is.
     */
    private static String withinProject(final String issue) {
        return issue.substring(issue.indexOf('/') + 1);
    }

    /** The most issue and phase pairs Porelo records for one task's work. */
    static final int MOST_PAIRS = 16;

    /** An issue by its old id, or a tracker's issue with its owner, as Start is handed it. */
    private static final Pattern ISSUE =
            Pattern.compile(
                    "[A-Z]{1,4}[0-9]{1,6}|(?![^#]*\\.\\.)[A-Za-z0-9][A-Za-z0-9._-]{0,99}"
                            + "/[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8}");

    private static final Pattern UNSOUND =
            Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029]");

    private static final Set<String> ENDS = Set.of("done", "failed", "stopped", "removed");

    /** The most rights or tasks read a record's start names; more is no record of Porelo's. */
    private static final int MOST_PARTS = 64;

    /** A task's name as Porelo's Start takes it. */
    private static final java.util.regex.Pattern TASK =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");

    private static final Set<String> ASKED = Set.of("ASKED", "CANNOT_SAY", "DID_NOT_ASK");

    private static final Set<String> SOURCES = Set.of("stream", "duration", "arrival");

    private static final List<String> TOKEN_KINDS =
            List.of("input", "cacheRead", "cacheWrite", "output", "reasoning");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PoreloCalls calls;

    private final Duration whole;

    private final LongSupplier nanos;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param limits the factors, which the time of a whole reading follows
     */
    public PoreloTaskRecords(final PoreloCalls calls, final LimitFactors limits) {
        this(calls, limits.services(LIMIT), System::nanoTime);
    }

    PoreloTaskRecords(final PoreloCalls calls, final Duration whole, final LongSupplier nanos) {
        this.calls = calls;
        this.whole = whole;
        this.nanos = nanos;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException when the project is no repository name, a caller's error and
     *     not Porelo's
     */
    @Override
    public List<TaskRecord> since(final String project, final Instant since) {
        Ids.name(project);
        for (int i = 1; ; i++) {
            try {
                return new Reading(project, since).records();
            } catch (final PoreloCalls.Refusal refused) {
                // A record written while its pages were read: the whole reading starts anew.
                if (!refused.error().equals("RecordChanged") || i == MOST_READINGS) {
                    throw refused;
                }
            }
        }
    }

    /** One reading of a project's records, its pages bounded together. */
    private final class Reading {

        private final String project;

        private final Instant since;

        private final long until = nanos.getAsLong() + whole.toNanos();

        private int pages;

        private long size;

        Reading(final String project, final Instant since) {
            this.project = project;
            this.since = since;
        }

        List<TaskRecord> records() {
            final List<TaskRecord> records = new ArrayList<>();
            Object from = null;
            do {
                final Map<String, Object> asked = new LinkedHashMap<>();
                asked.put("project", project);
                asked.put("since", since.toString());
                if (from != null) {
                    asked.put("from", from);
                }
                final Map<String, Object> page = page("Records", asked);
                final JsonNode listed = array(page, "records");
                final Object next = page.get("next");
                if (next != null && (listed.isEmpty() || next.equals(from))) {
                    throw new Unanswered("Porelo's pages of task records do not go on");
                }
                for (final JsonNode record : listed) {
                    whole(record);
                    records.add(new Fields(records.size(), record).record(project, since));
                }
                from = next;
            } while (from != null);
            return records;
        }

        /** Adds the calls of later pages to a record's first ones. */
        private void whole(final JsonNode record) {
            JsonNode next = record.get("toolCallsNext");
            if (!(record instanceof ObjectNode kept)
                    || next == null
                    || next.isNull()
                    || !(record.get("toolCalls") instanceof ArrayNode first)) {
                return;
            }
            while (next != null && !next.isNull()) {
                if (!next.isIntegralNumber() || !next.canConvertToInt() || next.intValue() < 0) {
                    throw new Unanswered("Porelo's field toolCallsNext is no position");
                }
                final int at = next.intValue();
                final Map<String, Object> asked = new LinkedHashMap<>();
                asked.put("project", project);
                // As Records answered them, unchanged: a text written otherwise names no record.
                for (final String name : List.of("task", "startedAt", "updatedAt")) {
                    final JsonNode value = kept.get(name);
                    if (value != null && value.isTextual()) {
                        asked.put(name, value.textValue());
                    }
                }
                asked.put("from", at);
                final Map<String, Object> page = page("RecordCalls", asked);
                final JsonNode more = array(page, "toolCalls");
                more.forEach(first::add);
                next = page.get("next") == null ? null : JSON.valueToTree(page.get("next"));
                if (next != null
                        && !next.isNull()
                        && (more.isEmpty() || !next.isIntegralNumber() || next.longValue() <= at)) {
                    throw new Unanswered("Porelo's pages of a record's calls do not go on");
                }
            }
        }

        private Map<String, Object> page(final String method, final Map<String, Object> asked) {
            if (++pages > MOST_PAGES) {
                throw new Unanswered(
                        "Porelo's task records take more than " + MOST_PAGES + " pages");
            }
            final long left = until - nanos.getAsLong();
            if (left <= 0) {
                throw new Unanswered(
                        "Porelo's task records were not whole within " + Seconds.of(whole) + " s");
            }
            final Map<String, Object> page =
                    calls.call(
                            method, asked, left < LIMIT.toNanos() ? Duration.ofNanos(left) : LIMIT);
            size += JSON.valueToTree(page).toString().length();
            if (size > READING_LIMIT) {
                throw new Unanswered(
                        "Porelo's task records are larger than " + READING_LIMIT + " characters");
            }
            return page;
        }

        private JsonNode array(final Map<String, Object> page, final String name) {
            final JsonNode value = JSON.valueToTree(page.get(name));
            if (value == null || !value.isArray()) {
                throw new Unanswered("Porelo's answer has no list " + name);
            }
            return value;
        }
    }

    private static String escaped(final String text) {
        final StringBuilder out = new StringBuilder(text.length());
        text.codePoints()
                .forEach(
                        c -> {
                            if (Character.isISOControl(c)) {
                                out.append(String.format(Locale.ROOT, "\\u%04x", c));
                            } else {
                                out.appendCodePoint(c);
                            }
                        });
        return out.toString();
    }

    /** Reads one record, naming it and the field in every refusal, never a value. */
    private static final class Fields {

        private final int index;

        private final JsonNode record;

        private @Nullable String task;

        Fields(final int index, final JsonNode record) {
            this.index = index;
            this.record = record;
        }

        TaskRecord record(final String project, final Instant since) {
            if (!record.isObject()) {
                throw refused("", "is no object");
            }
            task = text(record, "task", "task");
            final String named = text(record, "project", "project");
            if (!named.equals(project)) {
                throw refused("project", "names another project than " + project);
            }
            final String repository = textOrNull(record, "repository", "repository");
            final List<String> issues = work();
            textOrNull(record, "agent", "agent");
            textOrNull(record, "model", "model");
            text(record, "modelFrom", "modelFrom");
            textOrNull(record, "effort", "effort");
            final Instant startedAt = instant(record, "startedAt", "startedAt");
            final Instant endedAt = instantOrNull(record, "endedAt", "endedAt");
            if (endedAt != null && endedAt.isBefore(since)) {
                throw refused("endedAt", "is before " + since + ", the time asked");
            }
            final String end = oneOfOrNull(record, "end", "end", ENDS);
            totals();
            oneOf(record, "toolCallsAsked", "toolCallsAsked", ASKED);
            final List<TaskRecord.Call> calls = calls();
            final Role.Workspace workspace =
                    PoreloPlaces.workspace(record, "workspace", "workspace", this::refused);
            if (workspace == null) {
                // Porelo writes the kind out for every task, so the planner never derives one.
                throw refused("workspace", "is missing");
            }
            parts();
            final RunPlace place = PoreloPlaces.place(record, "place", "place", this::refused);
            final Integer held = heldOrNull();
            final String callerKey = callerKey();
            try {
                return new TaskRecord(
                        task,
                        named,
                        repository,
                        issues,
                        startedAt,
                        endedAt,
                        end == null ? null : TaskRecord.End.valueOf(end.toUpperCase(Locale.ROOT)),
                        calls,
                        workspace,
                        place,
                        held,
                        callerKey);
            } catch (final IllegalArgumentException ex) {
                throw new Unanswered(
                        where() + " cannot be a task's record: " + ex.getMessage(), ex);
            }
        }

        /**
         * The issues of the task's work, a list of at most {@link PoreloTaskRecords#MOST_PAIRS}
         * issue and phase pairs, each issue once; a Porelo that records one pair as an object, or
         * none as null, is read the same, so the planner reads a record of either; a pair that
         * names no issue id is left out.
         */
        private List<String> work() {
            final JsonNode work = record.get("work");
            if (work == null || work.isNull()) {
                return List.of();
            }
            if (work.isObject()) {
                final String issue = pair(work, "work");
                return issue == null ? List.of() : List.of(withinProject(issue));
            }
            if (!work.isArray()) {
                throw refused("work", "is neither a list of issue and phase pairs nor null");
            }
            if (work.size() > MOST_PAIRS) {
                throw refused("work", "holds more than " + MOST_PAIRS + " pairs");
            }
            final List<String> named = new ArrayList<>();
            final List<String> issues = new ArrayList<>();
            for (int i = 0; i < work.size(); i++) {
                final String issue = pair(work.get(i), "work[" + i + "]");
                if (issue == null) {
                    continue;
                }
                if (named.contains(issue)) {
                    throw refused("work[" + i + "].issue", "names an issue an earlier pair names");
                }
                named.add(issue);
                // Two owners' issues of one name are one issue of the board, which names no owner.
                if (!issues.contains(withinProject(issue))) {
                    issues.add(withinProject(issue));
                }
            }
            return issues;
        }

        /** The pair's issue, or null for one that names no issue id. */
        private @Nullable String pair(final JsonNode pair, final String path) {
            if (!pair.isObject()) {
                throw refused(path, "is no object");
            }
            final String issue = named(text(pair, "issue", path + ".issue"), path + ".issue");
            final String phase = text(pair, "phase", path + ".phase");
            if (phase.isBlank() || phase.length() > 64 || UNSOUND.matcher(phase).find()) {
                throw refused(
                        path + ".phase",
                        "is no phase (one line that is not blank, at most 64 characters)");
            }
            return issue;
        }

        /**
         * An issue as a board names it, or null for one that names no issue id, as a task started
         * by hand with a plain number records it: that names no issue of a board, so it is left out
         * and the record read, never every record of the answer refused for it.
         */
        private @Nullable String named(final String issue, final String path) {
            if (issue.isEmpty() || issue.length() > 200 || UNSOUND.matcher(issue).find()) {
                throw refused(
                        path, "is empty, longer than 200 characters or holds a control character");
            }
            return ISSUE.matcher(issue).matches() ? issue : null;
        }

        /**
         * Checks the parts the record's start recorded beside its workspace, each written out by
         * Porelo: the rights, the tasks whose landed work it reads, the account it writes as and
         * whether it has the project's services. The planner keeps its own record of what it handed
         * Start and derives nothing from these, so they are checked and not kept.
         */
        private void parts() {
            for (final JsonNode right : list("rights")) {
                if (!right.isTextual() || Role.Right.of(right.textValue()).isEmpty()) {
                    throw refused("rights", "names a right that is none of Porelo's");
                }
            }
            for (final JsonNode read : list("readLanded")) {
                if (!read.isTextual() || !TASK.matcher(read.textValue()).matches()) {
                    throw refused("readLanded", "names no task");
                }
            }
            if (Role.WriteAs.of(text(record, "writeAs", "writeAs")).isEmpty()) {
                throw refused("writeAs", "is neither author nor review");
            }
            if (!present(record, "projectServices", "projectServices").isBoolean()) {
                throw refused("projectServices", "is neither true nor false");
            }
        }

        private JsonNode list(final String name) {
            final JsonNode value = present(record, name, name);
            if (!value.isArray() || value.size() > MOST_PARTS) {
                throw refused(name, "is no list of at most " + MOST_PARTS + " entries");
            }
            return value;
        }

        /**
         * The count of held items, absent or null in a record Porelo kept before it counted them.
         */
        private @Nullable Integer heldOrNull() {
            final JsonNode value = record.get("held");
            if (value == null || value.isNull()) {
                return null;
            }
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
                throw refused("held", "is no whole number of at least zero");
            }
            return value.intValue();
        }

        /**
         * The key the task's start was given, absent or null when it was given none: at most
         * {@value TaskRecord#MOST_CALLER_KEY} characters with no control character, as Porelo keeps
         * it; any other caller's key is read too, and only the planner's own are used.
         */
        private @Nullable String callerKey() {
            final String key = textOrNull(record, "callerKey", "callerKey");
            if (key != null
                    && (key.length() > TaskRecord.MOST_CALLER_KEY
                            || key.codePoints().anyMatch(Character::isISOControl))) {
                throw refused(
                        "callerKey",
                        "is longer than "
                                + TaskRecord.MOST_CALLER_KEY
                                + " characters or holds a control character");
            }
            return key;
        }

        private void totals() {
            final JsonNode totals = present(record, "totals", "totals");
            if (!totals.isObject()) {
                throw refused("totals", "is no object");
            }
            count(totals, "requests", "totals.requests");
            for (final String kind : TOKEN_KINDS) {
                final String path = "totals." + kind;
                final JsonNode tokens = present(totals, kind, path);
                if (!tokens.isObject()) {
                    throw refused(path, "is no object");
                }
                if (tokens.hasNonNull("tokens")) {
                    count(tokens, "tokens", path + ".tokens");
                }
                count(tokens, "missing", path + ".missing");
            }
        }

        private List<TaskRecord.Call> calls() {
            final JsonNode calls = present(record, "toolCalls", "toolCalls");
            if (!calls.isArray()) {
                throw refused("toolCalls", "is no array");
            }
            final List<TaskRecord.Call> result = new ArrayList<>(calls.size());
            for (int i = 0; i < calls.size(); i++) {
                result.add(call(calls.get(i), "toolCalls[" + i + "]"));
            }
            return result;
        }

        private TaskRecord.Call call(final JsonNode call, final String path) {
            if (!call.isObject()) {
                throw refused(path, "is no object");
            }
            text(call, "task", path + ".task");
            text(call, "tool", path + ".tool");
            // A later Porelo may add a kind; one not known is a call like any other.
            final String kind = text(call, "kind", path + ".kind");
            final Instant start = instant(call, "start", path + ".start");
            oneOf(call, "startFrom", path + ".startFrom", SOURCES);
            final Instant end = instantOrNull(call, "end", path + ".end");
            final String endFrom = oneOfOrNull(call, "endFrom", path + ".endFrom", SOURCES);
            if ((end == null) != (endFrom == null)) {
                throw refused(
                        path + ".endFrom", "is null where end is not, or the other way round");
            }
            if ("shell".equals(kind)) {
                text(call, "command", path + ".command");
            } else if (call.has("command") && !call.get("command").isNull()) {
                throw refused(path + ".command", "is given for a call that is no shell call");
            }
            if (!present(call, "background", path + ".background").isBoolean()) {
                throw refused(path + ".background", "is no boolean");
            }
            final String given = textOrNull(call, "issue", path + ".issue");
            final String issue = given == null ? null : named(given, path + ".issue");
            try {
                return new TaskRecord.Call(issue == null ? null : withinProject(issue), start, end);
            } catch (final IllegalArgumentException ex) {
                throw refused(path, "cannot be a call: " + ex.getMessage());
            }
        }

        private JsonNode present(final JsonNode object, final String name, final String path) {
            final JsonNode value = object.get(name);
            if (value == null) {
                throw refused(path, "is missing");
            }
            return value;
        }

        private String text(final JsonNode object, final String name, final String path) {
            final JsonNode value = present(object, name, path);
            if (!value.isTextual()) {
                throw refused(path, "is no string");
            }
            return value.textValue();
        }

        private @Nullable String textOrNull(
                final JsonNode object, final String name, final String path) {
            final JsonNode value = object.get(name);
            if (value == null || value.isNull()) {
                return null;
            }
            if (!value.isTextual()) {
                throw refused(path, "is neither absent, null nor a string");
            }
            return value.textValue();
        }

        private String oneOf(
                final JsonNode object,
                final String name,
                final String path,
                final Set<String> allowed) {
            final String value = text(object, name, path);
            if (!allowed.contains(value)) {
                throw refused(path, "is none of " + allowed);
            }
            return value;
        }

        private @Nullable String oneOfOrNull(
                final JsonNode object,
                final String name,
                final String path,
                final Set<String> allowed) {
            final String value = textOrNull(object, name, path);
            if (value != null && !allowed.contains(value)) {
                throw refused(path, "is neither null nor one of " + allowed);
            }
            return value;
        }

        private Instant instant(final JsonNode object, final String name, final String path) {
            return utc(text(object, name, path), path);
        }

        private @Nullable Instant instantOrNull(
                final JsonNode object, final String name, final String path) {
            final String value = textOrNull(object, name, path);
            return value == null ? null : utc(value, path);
        }

        private Instant utc(final String value, final String path) {
            // Instant.parse also takes an offset, which the contract does not allow.
            if (!value.endsWith("Z")) {
                throw refused(path, "is no UTC instant ending in Z");
            }
            try {
                return Instant.parse(value);
            } catch (final DateTimeParseException ex) {
                throw refused(path, "is no UTC instant ending in Z");
            }
        }

        private void count(final JsonNode object, final String name, final String path) {
            final JsonNode value = present(object, name, path);
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
                throw refused(path, "is no whole number of at least zero");
            }
        }

        private Unanswered refused(final String path, final String what) {
            return new Unanswered(where() + (path.isEmpty() ? "" : " field " + path) + " " + what);
        }

        private String where() {
            final String name = task;
            final String shown =
                    name == null
                            ? ""
                            : " (task "
                                    + escaped(
                                            name.length() > 64
                                                    ? name.substring(0, 64) + "..."
                                                    : name)
                                    + ")";
            return "Porelo's task record " + index + shown;
        }
    }
}
