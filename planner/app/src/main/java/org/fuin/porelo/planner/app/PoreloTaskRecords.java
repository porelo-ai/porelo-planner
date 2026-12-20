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
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.files.Seconds;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's own task records, read over porelod's socket page by page and checking every field of
 * its answer before any of it is used.
 */
public final class PoreloTaskRecords implements TaskRecords {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PoreloTaskRecords.class);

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

    /** The most issues Porelo records for one task, as many as a list parameter takes values. */
    static final int MOST_ISSUES = 16;

    /** The name of the parameter that lists a task's issues, as the project file declares it. */
    private static final String ISSUE_PARAMETER = "ISSUE";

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

    private static final Set<String> ASKED = Set.of("ASKED", "CANNOT_SAY", "DID_NOT_ASK");

    private static final Set<String> SOURCES = Set.of("stream", "duration", "arrival");

    private static final List<String> TOKEN_KINDS =
            List.of("input", "cacheRead", "cacheWrite", "output", "reasoning");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PoreloCalls calls;

    private final Duration whole;

    private final LongSupplier nanos;

    /** The states not known already said, by task and value, so a pass does not say them again. */
    private final Set<String> saidUnknown = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
                if (next != null
                        && (!(next instanceof Map<?, ?> cursor)
                                || !(cursor.get("asOf") instanceof String)
                                || !(cursor.get("startedAt") instanceof String)
                                || !(cursor.get("task") instanceof String))) {
                    throw new Unanswered("Porelo's field next is no RecordsFrom cursor");
                }
                if (next != null && (listed.isEmpty() || next.equals(from))) {
                    throw new Unanswered("Porelo's pages of task records do not go on");
                }
                for (final JsonNode record : listed) {
                    whole(record, records.size());
                    records.add(
                            new Fields(records.size(), record, saidUnknown).record(project, since));
                }
                from = next;
            } while (from != null);
            return records;
        }

        /** Adds the calls of later pages to a record's first ones. */
        private void whole(final JsonNode record, final int index) {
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
                    if (name.equals("updatedAt") && (value == null || value.isNull())) {
                        continue;
                    }
                    if (value == null || !value.isTextual()) {
                        throw new Unanswered(
                                "Porelo's record " + index + " field " + name + " is no string");
                    }
                    asked.put(name, value.textValue());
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

        /** The values of the task's ISSUE parameter as recorded, in Porelo's order. */
        private List<String> named = List.of();

        private final Set<String> saidUnknown;

        Fields(final int index, final JsonNode record, final Set<String> saidUnknown) {
            this.index = index;
            this.record = record;
            this.saidUnknown = saidUnknown;
        }

        TaskRecord record(final String project, final Instant since) {
            if (!record.isObject()) {
                throw refused("", "is no object");
            }
            task = text(record, "task", "task");
            final String name = text(record, "name", "name");
            // Empty for a record written before Porelo kept the name.
            if (!name.isEmpty() && !Ids.isTask(name)) {
                throw refused("name", "names no task");
            }
            final String named = text(record, "project", "project");
            if (!named.equals(project)) {
                throw refused("project", "names another project than " + project);
            }
            final String repository = textOrNull(record, "repository", "repository");
            final List<String> issues = issues();
            textOrNull(record, "agent", "agent");
            final @Nullable String model = textOrNull(record, "model", "model");
            text(record, "modelFrom", "modelFrom");
            textOrNull(record, "effort", "effort");
            final Instant startedAt = instant(record, "startedAt", "startedAt");
            final Instant endedAt = instantOrNull(record, "endedAt", "endedAt");
            if (endedAt != null && endedAt.isBefore(since)) {
                throw refused("endedAt", "is before " + since + ", the time asked");
            }
            final String end = oneOfOrNull(record, "end", "end", ENDS);
            final @Nullable Long tokens = totals();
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
            final TaskRecord.Closing closing = closing();
            try {
                final TaskRecord read =
                        new TaskRecord(
                                task,
                                name,
                                named,
                                repository,
                                issues,
                                startedAt,
                                endedAt,
                                end == null
                                        ? null
                                        : TaskRecord.End.valueOf(end.toUpperCase(Locale.ROOT)),
                                calls,
                                workspace,
                                place,
                                held,
                                callerKey);
                final TaskRecord counted = read.withTokens(tokens).withModel(model);
                final TaskRecord closed = closing == null ? counted : counted.withClosing(closing);
                final TaskRecord.AfterRestart restart = afterRestart();
                return restart == null
                        ? closed
                        : closed.withRestart(
                                restart, textOrNull(record, "afterRestartWhy", "afterRestartWhy"));
            } catch (final IllegalArgumentException ex) {
                throw new Unanswered(
                        where() + " cannot be a task's record: " + ex.getMessage(), ex);
            }
        }

        /**
         * The issues of the task's start, the values of its parameter ISSUE, at most {@link
         * PoreloTaskRecords#MOST_ISSUES}, each once; a record with no parameters is read as a task
         * for no issue; a value that names no issue id is left out. Every parameter is checked for
         * its form, whatever its name.
         */
        private List<String> issues() {
            final JsonNode parameters = record.get("parameters");
            if (parameters == null || parameters.isNull()) {
                return List.of();
            }
            if (!parameters.isObject()) {
                throw refused("parameters", "is neither a map of parameters nor null");
            }
            List<String> listed = List.of();
            for (final var each : parameters.properties()) {
                final String name = each.getKey();
                final String path = "parameters." + name;
                final JsonNode value = each.getValue();
                if (!value.isObject()) {
                    throw refused(path, "is no object");
                }
                text(value, "origin", path + ".origin");
                final JsonNode values = present(value, "values", path + ".values");
                if (!values.isArray()) {
                    throw refused(path + ".values", "is no array");
                }
                for (int i = 0; i < values.size(); i++) {
                    if (!values.get(i).isTextual()) {
                        throw refused(path + ".values[" + i + "]", "is no string");
                    }
                }
                if (name.equals(ISSUE_PARAMETER)) {
                    listed = issues(values, path + ".values");
                }
            }
            return listed;
        }

        private List<String> issues(final JsonNode values, final String path) {
            if (values.size() > MOST_ISSUES) {
                throw refused(path, "holds more than " + MOST_ISSUES + " values");
            }
            final List<String> recorded = new ArrayList<>();
            final List<String> issues = new ArrayList<>();
            for (int i = 0; i < values.size(); i++) {
                final String issue = named(values.get(i).textValue(), path + "[" + i + "]");
                if (issue == null) {
                    continue;
                }
                if (recorded.contains(issue)) {
                    throw refused(path + "[" + i + "]", "names an issue an earlier value names");
                }
                recorded.add(issue);
                // Two owners' issues of one name are one issue of the board, which names no owner.
                if (!issues.contains(withinProject(issue))) {
                    issues.add(withinProject(issue));
                }
            }
            named = recorded;
            return issues;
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
         * Porelo: the rights, the tasks whose landed work it reads and whether it has the project's
         * services. The planner keeps its own record of what it handed Start and derives nothing
         * from these, so they are checked and not kept.
         */
        private void parts() {
            for (final JsonNode right : list("rights")) {
                if (!right.isTextual() || Role.Right.of(right.textValue()).isEmpty()) {
                    throw refused("rights", "names a right that is none of Porelo's");
                }
            }
            for (final JsonNode read : list("readLanded")) {
                if (!read.isTextual() || !Ids.isTask(read.textValue())) {
                    throw refused("readLanded", "names no task");
                }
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

        /** What a restart of the host made of the task, absent when none took it. */
        private TaskRecord.@Nullable AfterRestart afterRestart() {
            final String value = textOrNull(record, "afterRestart", "afterRestart");
            if (value == null) {
                return null;
            }
            final TaskRecord.AfterRestart state = TaskRecord.AfterRestart.of(value);
            if (state == TaskRecord.AfterRestart.UNKNOWN && saidUnknown.add(task + " " + value)) {
                LOG.warn(
                        "Task {} names an afterRestart state not known, {}",
                        LogText.of(task),
                        LogText.of(value));
            }
            return state;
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

        /**
         * What the record kept of the run's end and of where its work landed; absent in a record
         * that kept none, which is not known and never none, so an absent member gives no detail
         * and no landing and the whole is null when neither is there.
         */
        private TaskRecord.@Nullable Closing closing() {
            final JsonNode agent = record.get("agentEnded");
            final JsonNode landed = record.get("landed");
            final boolean agentKnown = agent != null && !agent.isNull();
            final boolean landedKnown = landed != null && !landed.isNull();
            if (!agentKnown && !landedKnown) {
                return null;
            }
            return new TaskRecord.Closing(
                    agentKnown ? detail(agent) : null, landedKnown ? landings(landed) : List.of());
        }

        private Ended detail(final JsonNode agent) {
            if (!agent.isObject()) {
                throw refused("agentEnded", "is no object");
            }
            final String at = text(agent, "at", "agentEnded.at");
            final JsonNode finished = present(agent, "finished", "agentEnded.finished");
            if (!finished.isBoolean()) {
                throw refused("agentEnded.finished", "is neither true nor false");
            }
            count(agent, "unpushed", "agentEnded.unpushed");
            if (!agent.get("unpushed").canConvertToInt()) {
                throw refused("agentEnded.unpushed", "is no whole number of at least zero");
            }
            final String answer = text(agent, "answer", "agentEnded.answer");
            String why = text(agent, "error", "agentEnded.error");
            WorkEnds.Declared declared = null;
            final JsonNode ended = record.get("ended");
            if (ended != null && !ended.isNull()) {
                if (!ended.isObject()) {
                    throw refused("ended", "is no object");
                }
                why = text(ended, "why", "ended.why");
                declared =
                        switch (oneOf(
                                ended,
                                "outcome",
                                "ended.outcome",
                                Set.of("DONE", "BLOCKED", "FAILED"))) {
                            case "DONE" -> WorkEnds.Declared.DONE;
                            case "BLOCKED" -> WorkEnds.Declared.BLOCKED;
                            // A failed end is derived from the agent's, never declared.
                            default -> null;
                        };
            }
            return new Ended(
                    at,
                    finished.booleanValue(),
                    why,
                    answer,
                    agent.get("unpushed").intValue(),
                    List.of(),
                    declared);
        }

        private List<NextStep.Landing> landings(final JsonNode landed) {
            if (!landed.isArray() || landed.size() > MOST_PARTS) {
                throw refused("landed", "is no list of at most " + MOST_PARTS + " entries");
            }
            final List<NextStep.Landing> landings = new ArrayList<>();
            for (int i = 0; i < landed.size(); i++) {
                final JsonNode one = landed.get(i);
                final String path = "landed[" + i + "]";
                if (!one.isObject()) {
                    throw refused(path, "is no object");
                }
                landings.add(
                        new NextStep.Landing(
                                text(one, "branch", path + ".branch"),
                                text(one, "ref", path + ".ref"),
                                text(one, "remote", path + ".remote"),
                                text(one, "commit", path + ".commit")));
            }
            return landings;
        }

        /**
         * Checks the totals and answers the tokens the task used: input, cache reads, cache writes
         * and output, which holds the reasoning. A kind without a count and with none missing adds
         * nothing, as no request was made yet or the agent's format reports no such kind; null
         * where a request went without a count its format reports, as the sum would then be short.
         */
        private @Nullable Long totals() {
            final JsonNode totals = present(record, "totals", "totals");
            if (!totals.isObject()) {
                throw refused("totals", "is no object");
            }
            count(totals, "requests", "totals.requests");
            long sum = 0;
            boolean whole = true;
            for (final String kind : TOKEN_KINDS) {
                final String path = "totals." + kind;
                final JsonNode tokens = present(totals, kind, path);
                final boolean summed = !kind.equals("reasoning");
                if (!tokens.isObject()) {
                    throw refused(path, "is no object");
                }
                if (tokens.hasNonNull("tokens")) {
                    count(tokens, "tokens", path + ".tokens");
                    try {
                        sum = Math.addExact(sum, summed ? tokens.get("tokens").longValue() : 0);
                    } catch (final ArithmeticException tooMany) {
                        throw refused(path + ".tokens", "sums past a whole number's bound");
                    }
                }
                count(tokens, "missing", path + ".missing");
                whole &= !summed || tokens.get("missing").longValue() == 0;
            }
            return whole ? sum : null;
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
            // A sub-agent is named by its agent; one named as the task's parameter names an issue
            // is that issue's, any other name belongs to no issue.
            final String subAgent = textOrNull(call, "subAgent", path + ".subAgent");
            try {
                return new TaskRecord.Call(
                        subAgent != null && named.contains(subAgent)
                                ? withinProject(subAgent)
                                : null,
                        start,
                        end);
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
