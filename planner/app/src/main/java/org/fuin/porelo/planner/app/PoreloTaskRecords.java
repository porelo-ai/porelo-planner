package org.fuin.porelo.planner.app;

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
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.daemon.common.AgentEnded;
import org.fuin.porelo.contracts.daemon.common.Landed;
import org.fuin.porelo.contracts.daemon.common.ParameterValue;
import org.fuin.porelo.contracts.daemon.common.TaskEnded;
import org.fuin.porelo.contracts.daemon.taskhistory.Operation;
import org.fuin.porelo.contracts.daemon.taskhistory.RecordCallsAnswer;
import org.fuin.porelo.contracts.daemon.taskhistory.RecordCallsRequest;
import org.fuin.porelo.contracts.daemon.taskhistory.RecordsAnswer;
import org.fuin.porelo.contracts.daemon.taskhistory.RecordsFrom;
import org.fuin.porelo.contracts.daemon.taskhistory.RecordsRequest;
import org.fuin.porelo.contracts.daemon.taskhistory.TaskHistoryClient;
import org.fuin.porelo.contracts.daemon.taskhistory.ToolCall;
import org.fuin.porelo.contracts.daemon.taskhistory.UsageCount;
import org.fuin.porelo.contracts.daemon.taskhistory.UsageTotals;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.files.Seconds;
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

    /** The most issues Porelo records for one task, as many as a list parameter takes values. */
    static final int MOST_ISSUES = 16;

    /** The name of the parameter that lists a task's issues, as the project file declares it. */
    private static final String ISSUE_PARAMETER = "ISSUE";

    private static final Pattern UNSOUND =
            Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029]");

    private static final Set<String> ENDS = Set.of("done", "failed", "stopped", "removed");

    /** The most rights or tasks read a record's start names; more is no record of Porelo's. */
    private static final int MOST_PARTS = 64;

    private static final Set<String> ASKED = Set.of("ASKED", "CANNOT_SAY", "DID_NOT_ASK");

    private static final Set<String> SOURCES = Set.of("stream", "duration", "arrival");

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
            RecordsFrom from = null;
            do {
                final RecordsRequest asked = new RecordsRequest(project, since.toString(), from);
                final RecordsAnswer page =
                        page(
                                Operation.RECORDS,
                                (porelod, limits) ->
                                        new TaskHistoryClient(porelod).records(asked, limits));
                final RecordsFrom next = page.next();
                if (next != null && (page.records().isEmpty() || next.equals(from))) {
                    throw new Unanswered("Porelo's pages of task records do not go on");
                }
                for (final org.fuin.porelo.contracts.daemon.taskhistory.TaskRecord record :
                        page.records()) {
                    final List<ToolCall> calls = calls(record);
                    records.add(
                            new Fields(records.size(), record, calls, saidUnknown)
                                    .record(project, since));
                }
                from = next;
            } while (from != null);
            return records;
        }

        /** A record's calls: its first ones and those of the later pages. */
        private List<ToolCall> calls(
                final org.fuin.porelo.contracts.daemon.taskhistory.TaskRecord record) {
            if (record.toolCallsNext() == null) {
                return record.toolCalls();
            }
            final List<ToolCall> calls = new ArrayList<>(record.toolCalls());
            Long next = record.toolCallsNext();
            while (next != null) {
                final long at = next;
                if (at < 0) {
                    throw new Unanswered("Porelo's field toolCallsNext is no position");
                }
                // As Records answered them, unchanged: a text written otherwise names no record.
                final RecordCallsRequest asked =
                        new RecordCallsRequest(
                                project, record.task(), record.startedAt(), record.updatedAt(), at);
                final RecordCallsAnswer page =
                        page(
                                Operation.RECORD_CALLS,
                                (porelod, limits) ->
                                        new TaskHistoryClient(porelod).recordCalls(asked, limits));
                calls.addAll(page.toolCalls());
                next = page.next();
                if (next != null && (page.toolCalls().isEmpty() || next <= at)) {
                    throw new Unanswered("Porelo's pages of a record's calls do not go on");
                }
            }
            return calls;
        }

        private <A extends WireRecord> A page(
                final Operation operation, final PoreloCalls.Ask<A> ask) {
            if (++pages > MOST_PAGES) {
                throw new Unanswered(
                        "Porelo's task records take more than " + MOST_PAGES + " pages");
            }
            final long left = until - nanos.getAsLong();
            if (left <= 0) {
                throw new Unanswered(
                        "Porelo's task records were not whole within " + Seconds.of(whole) + " s");
            }
            final A page =
                    calls.call(
                            operation,
                            left < LIMIT.toNanos() ? Duration.ofNanos(left) : LIMIT,
                            ask);
            size += page.toJson().length();
            if (size > READING_LIMIT) {
                throw new Unanswered(
                        "Porelo's task records are larger than " + READING_LIMIT + " characters");
            }
            return page;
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

        private final org.fuin.porelo.contracts.daemon.taskhistory.TaskRecord record;

        private final List<ToolCall> toolCalls;

        private @Nullable String task;

        /** The values of the task's ISSUE parameter as recorded, in Porelo's order. */
        private List<String> named = List.of();

        private final Set<String> saidUnknown;

        Fields(
                final int index,
                final org.fuin.porelo.contracts.daemon.taskhistory.TaskRecord record,
                final List<ToolCall> toolCalls,
                final Set<String> saidUnknown) {
            this.index = index;
            this.record = record;
            this.toolCalls = toolCalls;
            this.saidUnknown = saidUnknown;
        }

        TaskRecord record(final String project, final Instant since) {
            task = record.task();
            final String name = record.name();
            // Empty for a record written before Porelo kept the name.
            if (!name.isEmpty() && !Ids.isTask(name)) {
                throw refused("name", "names no task");
            }
            final String named = record.project();
            if (!named.equals(project)) {
                throw refused("project", "names another project than " + project);
            }
            final List<String> issues = issues();
            final Instant startedAt = utc(record.startedAt(), "startedAt");
            final Instant endedAt = utcOrNull(record.endedAt(), "endedAt");
            if (endedAt != null && endedAt.isBefore(since)) {
                throw refused("endedAt", "is before " + since + ", the time asked");
            }
            final String end = record.end() == null ? null : oneOf(record.end(), "end", ENDS);
            final TaskTokens tokens = totals();
            oneOf(record.toolCallsAsked(), "toolCallsAsked", ASKED);
            final List<TaskRecord.Call> calls = calls();
            final Role.Workspace workspace =
                    PoreloPlaces.workspace(record.workspace(), "workspace", this::refused);
            if (workspace == null) {
                // Porelo writes the kind out for every task, so the planner never derives one.
                throw refused("workspace", "is missing");
            }
            parts();
            final RunPlace place = PoreloPlaces.place(record.place(), "place", this::refused);
            final Integer held =
                    record.held() == null ? null : (Integer) small(record.held(), "held");
            final String callerKey = callerKey();
            final TaskRecord.Closing closing = closing();
            try {
                final TaskRecord read =
                        new TaskRecord(
                                task,
                                name,
                                named,
                                record.repository(),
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
                final TaskRecord counted =
                        read.withTokens(tokens)
                                .withModel(record.model())
                                .withRuns(runs())
                                .withProtection(protection());
                final TaskRecord closed = closing == null ? counted : counted.withClosing(closing);
                final TaskRecord.AfterRestart restart = afterRestart();
                return restart == null
                        ? closed
                        : closed.withRestart(restart, record.afterRestartWhy());
            } catch (final IllegalArgumentException ex) {
                throw new Unanswered(
                        where() + " cannot be a task's record: " + ex.getMessage(), ex);
            }
        }

        /**
         * What the record says of the task's protection, in Porelo's words. One that calls the task
         * whole without naming its runtime and what it lacks contradicts itself and is not taken
         * for whole.
         */
        private org.fuin.porelo.planner.core.TaskProtection protection() {
            final boolean proven = record.runtime() != null && record.lacks() != null;
            return new org.fuin.porelo.planner.core.TaskProtection(
                    record.weaker() ? Boolean.TRUE : proven ? Boolean.FALSE : null,
                    record.runtime(),
                    record.lacks());
        }

        /**
         * The issues of the task's start, the values of its parameter ISSUE, at most {@link
         * PoreloTaskRecords#MOST_ISSUES}, each once; a record with no parameters is read as a task
         * for no issue; a value that names no issue id is left out.
         */
        private List<String> issues() {
            final ParameterValue given =
                    record.parameters() == null ? null : record.parameters().get(ISSUE_PARAMETER);
            return given == null
                    ? List.of()
                    : issues(given.values(), "parameters." + ISSUE_PARAMETER + ".values");
        }

        private List<String> issues(final List<String> values, final String path) {
            if (values.size() > MOST_ISSUES) {
                throw refused(path, "holds more than " + MOST_ISSUES + " values");
            }
            final List<String> recorded = new ArrayList<>();
            for (int i = 0; i < values.size(); i++) {
                final String issue = named(values.get(i), path + "[" + i + "]");
                if (issue == null) {
                    continue;
                }
                if (recorded.contains(issue)) {
                    throw refused(path + "[" + i + "]", "names an issue an earlier value names");
                }
                recorded.add(issue);
            }
            named = recorded;
            return recorded;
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
            return ItemNames.isMention(issue) && !issue.matches("[0-9]+") ? issue : null;
        }

        /**
         * Checks the parts the record's start recorded beside its workspace, each written out by
         * Porelo: the rights, the tasks whose landed work it reads and whether it has the project's
         * services. The planner keeps its own record of what it handed Start and derives nothing
         * from these, so they are checked and not kept.
         */
        private void parts() {
            for (final String right : most(record.rights(), "rights")) {
                if (Role.Right.of(right).filter(Role.Right::porelos).isEmpty()) {
                    throw refused("rights", "names a right that is none of Porelo's");
                }
            }
            for (final String read : most(record.readLanded(), "readLanded")) {
                if (!Ids.isTask(read)) {
                    throw refused("readLanded", "names no task");
                }
            }
        }

        private <T> List<T> most(final List<T> listed, final String name) {
            if (listed.size() > MOST_PARTS) {
                throw refused(name, "is no list of at most " + MOST_PARTS + " entries");
            }
            return listed;
        }

        /** What a restart of the host made of the task, absent when none took it. */
        private TaskRecord.@Nullable AfterRestart afterRestart() {
            final String value = record.afterRestart();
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
            final String key = record.callerKey();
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
            final AgentEnded agent = record.agentEnded();
            final List<Landed> landed = record.landed();
            return agent == null && landed == null
                    ? null
                    : new TaskRecord.Closing(
                            agent == null ? null : detail(agent),
                            landed == null
                                    ? List.of()
                                    : most(landed, "landed").stream()
                                            .map(
                                                    one ->
                                                            new NextStep.Landing(
                                                                    one.branch(),
                                                                    one.ref(),
                                                                    one.remote(),
                                                                    one.commit()))
                                            .toList());
        }

        private Ended detail(final AgentEnded agent) {
            final int unpushed = small(agent.unpushed(), "agentEnded.unpushed");
            String why = agent.error();
            WorkEnds.Declared declared = null;
            final TaskEnded ended = record.ended();
            if (ended != null) {
                why = ended.why();
                declared =
                        switch (oneOf(
                                ended.outcome(),
                                "ended.outcome",
                                Set.of("DONE", "BLOCKED", "FAILED"))) {
                            case "DONE" -> WorkEnds.Declared.DONE;
                            case "BLOCKED" -> WorkEnds.Declared.BLOCKED;
                            // A failed end is derived from the agent's, never declared.
                            default -> null;
                        };
            }
            return new Ended(
                    agent.at(),
                    agent.finished(),
                    why,
                    agent.answer(),
                    unpushed,
                    List.of(),
                    declared);
        }

        /**
         * Checks the totals and answers the tokens Porelo counted: input, cache reads, cache writes
         * and output, which holds the reasoning. A kind the agent's format does not report misses
         * no count. A request that broke off misses every kind, so the kind that misses the most
         * tells how many requests lack a count.
         */
        private TaskTokens totals() {
            final UsageTotals totals = record.totals();
            final long requests = count(totals.requests(), "totals.requests");
            counted(totals.reasoning(), "reasoning");
            final Map<String, UsageCount> summed = new LinkedHashMap<>();
            summed.put("input", totals.input());
            summed.put("cacheRead", totals.cacheRead());
            summed.put("cacheWrite", totals.cacheWrite());
            summed.put("output", totals.output());
            long sum = 0;
            long uncounted = 0;
            for (final Map.Entry<String, UsageCount> kind : summed.entrySet()) {
                try {
                    sum = Math.addExact(sum, counted(kind.getValue(), kind.getKey()));
                } catch (final ArithmeticException tooMany) {
                    throw refused(
                            "totals." + kind.getKey() + ".tokens",
                            "sums past a whole number's bound");
                }
                uncounted = Math.max(uncounted, kind.getValue().missing());
            }
            return new TaskTokens(sum, requests, uncounted);
        }

        /**
         * The runs the record sums, with the new tokens Porelo counted: cache reads are left out. A
         * request that broke off never gets a count, so it adds nothing; only a task with no count
         * at all has none.
         */
        private TaskRecord.@Nullable Runs runs() {
            final Long runs = record.runs();
            final int count = runs == null ? 0 : small(runs, "runs");
            if (count == 0) {
                return null;
            }
            final UsageTotals totals = record.totals();
            Long sum = null;
            for (final UsageCount kind :
                    List.of(totals.input(), totals.cacheWrite(), totals.output())) {
                final Long tokens = kind.tokens();
                if (tokens != null) {
                    sum = (sum == null ? 0 : sum) + tokens;
                }
            }
            return new TaskRecord.Runs(count, sum);
        }

        /** A kind's tokens, 0 where it has no count. */
        private long counted(final UsageCount kind, final String name) {
            count(kind.missing(), "totals." + name + ".missing");
            return kind.tokens() == null ? 0 : count(kind.tokens(), "totals." + name + ".tokens");
        }

        private List<TaskRecord.Call> calls() {
            final List<TaskRecord.Call> result = new ArrayList<>(toolCalls.size());
            for (int i = 0; i < toolCalls.size(); i++) {
                result.add(call(toolCalls.get(i), "toolCalls[" + i + "]"));
            }
            return result;
        }

        private TaskRecord.Call call(final ToolCall call, final String path) {
            final Instant start = utc(call.start(), path + ".start");
            oneOf(call.startFrom(), path + ".startFrom", SOURCES);
            final Instant end = utcOrNull(call.end(), path + ".end");
            if (call.endFrom() != null) {
                oneOf(call.endFrom(), path + ".endFrom", SOURCES);
            }
            if ((end == null) != (call.endFrom() == null)) {
                throw refused(
                        path + ".endFrom", "is null where end is not, or the other way round");
            }
            // A later Porelo may add a kind; one not known is a call like any other.
            if ("shell".equals(call.kind()) != (call.command() != null)) {
                throw refused(
                        path + ".command",
                        call.command() == null
                                ? "is missing"
                                : "is given for a call that is no shell call");
            }
            // A sub-agent is named by its agent; one named as the task's parameter names an issue
            // is that issue's, any other name belongs to no issue.
            final String subAgent = call.subAgent();
            try {
                return new TaskRecord.Call(
                        subAgent != null && named.stream().anyMatch(subAgent::equalsIgnoreCase)
                                ? subAgent
                                : null,
                        start,
                        end,
                        call.run() == null ? null : small(call.run(), path + ".run"));
            } catch (final IllegalArgumentException ex) {
                throw refused(path, "cannot be a call: " + ex.getMessage());
            }
        }

        private String oneOf(final String value, final String path, final Set<String> allowed) {
            if (!allowed.contains(value)) {
                throw refused(path, "is none of " + allowed);
            }
            return value;
        }

        private @Nullable Instant utcOrNull(final @Nullable String value, final String path) {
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

        private long count(final long value, final String path) {
            if (value < 0) {
                throw refused(path, "is no whole number of at least zero");
            }
            return value;
        }

        private int small(final long value, final String path) {
            if (value > Integer.MAX_VALUE) {
                throw refused(path, "is no whole number of at least zero");
            }
            return (int) count(value, path);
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
