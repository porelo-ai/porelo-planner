package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.files.HostSystem;
import org.fuin.porelo.planner.store.files.Seconds;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's own task records, read by running its executable's {@code task records} command and
 * checking every field of its answer before any of it is used.
 */
public final class PoreloTaskRecords implements TaskRecords {

    /** The most of an answer read; a longer one is refused as cut off. */
    static final int ANSWER_LIMIT = 16 * 1024 * 1024;

    /** The most of Porelo's error output kept. */
    static final int ERROR_LIMIT = 64 * 1024;

    /** The names of the planner's environment a child gets, so no secret of it reaches Porelo. */
    static final List<String> PASSED =
            List.of("PATH", "HOME", "LANG", "XDG_STATE_HOME", "XDG_RUNTIME_DIR");

    /**
     * What Windows also needs to find its state and run: the profile and application folders, the
     * system root and the temporary folders. Never a token or secret.
     */
    static final List<String> PASSED_ON_WINDOWS =
            List.of("LOCALAPPDATA", "APPDATA", "USERPROFILE", "SYSTEMROOT", "TEMP", "TMP");

    /**
     * The part of the planner's environment a child of Porelo gets.
     *
     * @param source the planner's environment
     * @return the named variables found; on Windows also its own, each found in any case, as
     *     Windows reads a variable's name
     */
    static Map<String, String> passed(final Map<String, String> source) {
        return passed(source, HostSystem.WINDOWS);
    }

    static Map<String, String> passed(final Map<String, String> source, final boolean windows) {
        final Map<String, String> passed = new LinkedHashMap<>();
        final List<String> names = new java.util.ArrayList<>(PASSED);
        if (windows) {
            names.addAll(PASSED_ON_WINDOWS);
        }
        for (final String name : names) {
            String value = source.get(name);
            if (value == null && windows) {
                for (final Map.Entry<String, String> variable : source.entrySet()) {
                    if (variable.getKey().equalsIgnoreCase(name)) {
                        value = variable.getValue();
                        break;
                    }
                }
            }
            if (value != null) {
                passed.put(name, value);
            }
        }
        return Map.copyOf(passed);
    }

    /** How long one run of Porelo may take, before the factor {@code services}. */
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

    private static final Set<String> KINDS =
            Set.of("shell", "edit", "read", "sub-agent", "search", "web", "other");

    private static final Set<String> SOURCES = Set.of("stream", "duration", "arrival");

    private static final List<String> TOKEN_KINDS =
            List.of("input", "cacheRead", "cacheWrite", "output", "reasoning");

    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** What a run of Porelo's executable answered. */
    record Result(int code, byte[] out, boolean cutOff, String err) {}

    /** Runs a command; throws {@link TaskRecords.Unanswered} when it cannot run it to its end. */
    @FunctionalInterface
    interface Runner {
        /**
         * @param command the executable and each argument, one element each
         * @param environment the whole environment the child gets
         * @return what it answered
         */
        Result run(List<String> command, Map<String, String> environment);
    }

    private final Path executable;

    private final Runner runner;

    private final Map<String, String> environment;

    /** The factors handed on to Porelo before its verb. */
    private final LimitFactors limits;

    /**
     * Runs Porelo's executable as a process of its own.
     *
     * @param executable the absolute path of Porelo's executable
     */
    public PoreloTaskRecords(final Path executable) {
        this(executable, LimitFactors.DEFAULT);
    }

    /**
     * Runs Porelo's executable as a process of its own, handing it the factors and giving it as
     * long as the factor {@code services} says.
     *
     * @param executable the absolute path of Porelo's executable
     * @param limits the factors
     */
    public PoreloTaskRecords(final Path executable, final LimitFactors limits) {
        this(
                executable,
                new ProcessRunner(limits.services(LIMIT), "task records"),
                System.getenv(),
                limits);
    }

    PoreloTaskRecords(
            final Path executable, final Runner runner, final Map<String, String> source) {
        this(executable, runner, source, LimitFactors.DEFAULT);
    }

    PoreloTaskRecords(
            final Path executable,
            final Runner runner,
            final Map<String, String> source,
            final LimitFactors limits) {
        if (!executable.isAbsolute()) {
            throw new IllegalArgumentException(
                    "Porelo's executable must be given by an absolute path");
        }
        this.executable = executable;
        this.runner = runner;
        this.environment = passed(source);
        this.limits = limits;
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
        final Result result =
                runner.run(
                        List.of(
                                executable.toString(),
                                LimitFactors.OPTION,
                                limits.line(),
                                "task",
                                "records",
                                "-p",
                                project,
                                "--since",
                                since.toString(),
                                "--json"),
                        environment);
        if (result.code() == 74) {
            throw new Unanswered("Porelo cannot read its task records");
        }
        if (result.code() == 64) {
            throw new Unanswered("Porelo refused the time " + since + " as a start of its records");
        }
        if (result.code() != 0) {
            // Its error output may echo a command or a token, so none of it is shown.
            throw new Unanswered("Porelo's task records failed with exit code " + result.code());
        }
        if (result.cutOff()) {
            throw new Unanswered(
                    "Porelo's task records were cut off after " + ANSWER_LIMIT + " bytes");
        }
        return parse(result.out(), project, since);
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

    private static List<TaskRecord> parse(
            final byte[] answer, final String project, final Instant since) {
        final JsonNode root;
        try {
            root = JSON.readTree(answer);
        } catch (final IOException ex) {
            // The parser's message quotes the answer, which may hold a masked command.
            throw new Unanswered("Porelo's task records are no single JSON document");
        }
        if (root == null || !root.isArray()) {
            throw new Unanswered("Porelo's task records are no JSON array");
        }
        final List<TaskRecord> records = new ArrayList<>(root.size());
        for (int i = 0; i < root.size(); i++) {
            records.add(new Fields(i, root.get(i)).record(project, since));
        }
        return records;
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
            final JsonNode work = present(record, "work", "work");
            if (work.isNull()) {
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
            if (!record.has("callerKey")) {
                return null;
            }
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
                if (!present(tokens, "tokens", path + ".tokens").isNull()) {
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
            final String kind = oneOf(call, "kind", path + ".kind", KINDS);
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
            final JsonNode value = present(object, name, path);
            if (value.isNull()) {
                return null;
            }
            if (!value.isTextual()) {
                throw refused(path, "is neither null nor a string");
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

    /** Runs a command as a process of its own, without a shell, within a time limit. */
    static final class ProcessRunner implements Runner {

        private final Duration limit;

        /** The words of what is read, told in every refusal: no path, no secret. */
        private final String label;

        /**
         * @param limit how long the process may run before it and its children are killed
         * @param label the words of what is read, such as "task records", told in every refusal
         */
        ProcessRunner(final Duration limit, final String label) {
            this.limit = limit;
            this.label = label;
        }

        private String named(final String reason) {
            return reason + " (" + label + ")";
        }

        @Override
        public Result run(final List<String> command, final Map<String, String> environment) {
            return run(command, environment, new byte[0]);
        }

        /**
         * Runs the command with the bytes given on its standard input, closed after them.
         *
         * @param command the executable and each argument, one element each
         * @param environment the whole environment the child gets
         * @param input what the child reads on its standard input; empty for a child that reads
         *     nothing
         * @return what it answered
         */
        Result run(
                final List<String> command,
                final Map<String, String> environment,
                final byte[] input) {
            final ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().clear();
            builder.environment().putAll(environment);
            final Process process;
            try {
                process = builder.start();
            } catch (final IOException ex) {
                // The executable's path is local and stays out of every message.
                throw new Unanswered(named("Porelo's executable cannot be started"), ex);
            }
            final long deadline = System.nanoTime() + limit.toNanos();
            // Drained before the input is written, so a child that answers before it has read
            // everything never blocks on a full pipe while the planner writes.
            final CompletableFuture<Capture> out = drain(process.getInputStream(), ANSWER_LIMIT);
            final CompletableFuture<Capture> err = drain(process.getErrorStream(), ERROR_LIMIT);
            if (input.length == 0) {
                try {
                    // Porelo reads nothing: its input is closed at once, on every platform.
                    process.getOutputStream().close();
                } catch (final IOException ex) {
                    kill(process);
                    out.cancel(true);
                    err.cancel(true);
                    throw new Unanswered(named("Porelo's input could not be closed"), ex);
                }
            } else {
                // Written on a thread of its own, so a child that never reads cannot block the
                // planner on a full pipe before the limit below is counted; killing the child at
                // the limit breaks the pipe and ends the write.
                Thread.ofVirtual().start(() -> feed(process, input));
            }
            try {
                if (!process.waitFor(limit.toNanos(), TimeUnit.NANOSECONDS)) {
                    kill(process);
                    throw new Unanswered(
                            named("Porelo gave no answer within " + Seconds.of(limit) + " s"));
                }
                final long left = Math.max(0, deadline - System.nanoTime());
                final Capture answer = out.get(left, TimeUnit.NANOSECONDS);
                final Capture errors =
                        err.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                return new Result(
                        process.exitValue(),
                        answer.bytes(),
                        answer.cutOff(),
                        new String(errors.bytes(), StandardCharsets.UTF_8));
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                kill(process);
                throw new Unanswered(named("Reading Porelo's answer was interrupted"), ex);
            } catch (final TimeoutException ex) {
                kill(process);
                throw new Unanswered(
                        named("Porelo gave no answer within " + Seconds.of(limit) + " s"), ex);
            } catch (final ExecutionException ex) {
                kill(process);
                throw new Unanswered(named("Porelo's answer could not be read"), ex);
            } finally {
                out.cancel(true);
                err.cancel(true);
            }
        }

        /** Writes a child's input and closes it, after the input or once the pipe broke. */
        private static void feed(final Process process, final byte[] input) {
            try (var in = process.getOutputStream()) {
                in.write(input);
            } catch (final IOException ex) {
                // A child that ended or was killed before it read its input answers by its exit
                // code, which the wait reads; the pipe it left is no fault of its own.
            }
        }

        private static void kill(final Process process) {
            // Children first, while they can still be found as the process's descendants.
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }

        private static CompletableFuture<Capture> drain(final InputStream stream, final int max) {
            final CompletableFuture<Capture> result = new CompletableFuture<>();
            Thread.ofVirtual()
                    .start(
                            () -> {
                                try {
                                    result.complete(read(stream, max));
                                } catch (final IOException | RuntimeException ex) {
                                    result.completeExceptionally(ex);
                                }
                            });
            return result;
        }

        private static Capture read(final InputStream stream, final int max) throws IOException {
            try (stream) {
                final ByteArrayOutputStream kept = new ByteArrayOutputStream();
                final byte[] buffer = new byte[8192];
                boolean cutOff = false;
                int n;
                // Reads past the limit too, discarding it, so a full pipe never blocks the child.
                while ((n = stream.read(buffer)) >= 0) {
                    final int room = max - kept.size();
                    if (n > room) {
                        cutOff = true;
                    }
                    kept.write(buffer, 0, Math.min(n, room));
                }
                return new Capture(kept.toByteArray(), cutOff);
            }
        }

        private record Capture(byte[] bytes, boolean cutOff) {}
    }
}
