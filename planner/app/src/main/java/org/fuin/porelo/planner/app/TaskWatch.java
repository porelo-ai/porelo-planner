package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.planner.app.porelo.StartsHoldsOverCalls;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Follows porelod's list of tasks and tells of each project whose tasks changed. A connection that
 * breaks or ends is made again after a pause, and its first list is taken as a change of
 * everything, so nothing that happened meanwhile is missed.
 */
final class TaskWatch implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TaskWatch.class);

    /** The pause before the first try anew, doubled after each, before the factor. */
    static final Duration FIRST_PAUSE = Duration.ofSeconds(1);

    /** The longest pause, before the factor {@code polling}. */
    static final Duration LONGEST_PAUSE = Duration.ofSeconds(60);

    /** How long the answer of the limits line may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(10);

    /** How often the record of a task no longer listed is looked for. */
    static final int MOST_LOOKS = 5;

    /** The most vanished tasks looked for at once; the fixed intervals see any other. */
    private static final int MOST_VANISHED = 200;

    /** The members of a listed task whose change is one of its project. */
    private static final List<String> SEEN =
            List.of(
                    "project",
                    "recordUpdatedAt",
                    "reports",
                    "ended",
                    "held",
                    "landed",
                    "callerKey");

    private final PoreloCalls calls;

    private final TaskRecords records;

    private final Supplier<Set<String>> followed;

    private final Predicate<String> known;

    private final Consumer<String> changed;

    private final BiConsumer<Map<String, Set<String>>, Boolean> listed;

    private final Consumer<String> limitsLine;

    private final Duration first;

    private final Duration longest;

    private volatile boolean answers;

    private volatile boolean answeredOnce;

    private volatile boolean closed;

    private @Nullable Thread thread;

    /** The threads looking for vanished tasks' records, by the tasks' names. */
    private final Map<String, Thread> looking = new HashMap<>();

    /**
     * A watch, idle until it is started.
     *
     * @param calls the calls to porelod
     * @param records the task records, where a vanished task's end is looked for
     * @param followed the projects windows follow, told of on each new connection
     * @param known whether the planner was given a project; no other's is read
     * @param changed told of each known project whose tasks changed
     * @param listed takes the keys of the tasks of each whole list by their project, and whether it
     *     is the first list of a connection; before anything else is told of that list
     * @param limitsLine told of the limits line on each new connection
     * @param first the first pause
     * @param longest the longest pause
     */
    TaskWatch(
            final PoreloCalls calls,
            final TaskRecords records,
            final Supplier<Set<String>> followed,
            final Predicate<String> known,
            final Consumer<String> changed,
            final BiConsumer<Map<String, Set<String>>, Boolean> listed,
            final Consumer<String> limitsLine,
            final Duration first,
            final Duration longest) {
        this.calls = calls;
        this.records = records;
        this.followed = followed;
        this.known = known;
        this.changed = changed;
        this.listed = listed;
        this.limitsLine = limitsLine;
        this.first = first;
        this.longest = longest;
    }

    /** Begins to watch. */
    synchronized void start() {
        if (thread == null && !closed) {
            thread = Thread.ofVirtual().name("task-watch").start(this::run);
        }
    }

    /**
     * Whether porelod answers now.
     *
     * @return true while its list is followed
     */
    boolean answers() {
        return answers;
    }

    /**
     * Whether porelod has answered the read of the account's task records since the planner began,
     * so what Porelo runs is known.
     *
     * @return true from the first answer on, also while porelod is not followed later
     */
    boolean answeredOnce() {
        return answeredOnce;
    }

    private void run() {
        Duration pause = first;
        boolean said = false;
        while (!closed) {
            final boolean[] reached = {false};
            String why;
            try {
                follow(reached);
                why = "porelod ended the list of tasks";
            } catch (final RuntimeException e) {
                why = String.valueOf(e.getMessage());
            }
            answers = false;
            if (closed) {
                return;
            }
            if (reached[0]) {
                pause = first;
                said = false;
            }
            if (!said) {
                LOG.warn("porelod's tasks are not followed, tried again: {}", LogText.of(why));
                said = true;
            }
            try {
                Thread.sleep(pause);
            } catch (final InterruptedException stopped) {
                return;
            }
            final Duration twice = pause.multipliedBy(2);
            pause = twice.compareTo(longest) > 0 ? longest : twice;
        }
    }

    private void follow(final boolean[] reached) {
        if (calls.call("Limits", Map.of(), LIMIT).get("line") instanceof String line) {
            limitsLine.accept(line);
        }
        final Rows rows = new Rows();
        calls.follow(
                "Watch",
                Map.of(),
                reply -> {
                    if (closed) {
                        // Read just as the close came, its interrupt not seen in time.
                        return false;
                    }
                    final Map<String, Map<String, Object>> now = rows(reply);
                    if (!reached[0]) {
                        reached[0] = true;
                        answers = true;
                        answeredOnce = true;
                        LOG.info("porelod's tasks are followed");
                    }
                    rows.take(
                            now,
                            new Account(
                                    StartsHoldsOverCalls.held(reply.get("startsHeld")),
                                    StartsHoldsOverCalls.usage(reply.get("usageReached")),
                                    StartsHoldsOverCalls.deputyLive(reply.get("deputy"))));
                    return !closed;
                });
    }

    /** What is seen of each listed task, by its name; a list in another form is no answer. */
    private static Map<String, Map<String, Object>> rows(final Map<String, Object> reply) {
        if (!(reply.get("tasks") instanceof List<?> tasks)) {
            throw new TaskRecords.Unanswered("porelod's Watch names no tasks");
        }
        final Map<String, Map<String, Object>> rows = new HashMap<>();
        for (final Object task : tasks) {
            if (!(task instanceof Map<?, ?> row)
                    || !(row.get("name") instanceof String name)
                    || !(row.get("project") instanceof String)) {
                throw new TaskRecords.Unanswered("porelod's Watch holds a task without its name");
            }
            final Map<String, Object> seen = new HashMap<>();
            for (final String member : SEEN) {
                seen.put(member, row.get(member));
            }
            rows.put(name, seen);
        }
        return rows;
    }

    /**
     * What a Watch answer says of the whole account, which every plan's starts depend on.
     *
     * @param held the holds on its starts
     * @param usage the agents' usage limits
     * @param deputyLive whether the deputy holds nothing back
     */
    private record Account(
            StartsHolds.Held held,
            org.fuin.porelo.planner.core.porelo.PlanHolds.Usage usage,
            boolean deputyLive) {}

    /** The rows of one connection. */
    private final class Rows {

        private @Nullable Map<String, Map<String, Object>> last;

        private @Nullable Account lastAccount;

        void take(final Map<String, Map<String, Object>> now, final Account account) {
            final Map<String, Map<String, Object>> before = last;
            final @Nullable Account accountBefore = lastAccount;
            last = now;
            lastAccount = account;
            keys(now, before == null);
            final Set<String> projects = new LinkedHashSet<>();
            // A hold, a usage limit or the deputy set or lifted changes what every plan may start,
            // so each one looks again; its next pass reads them afresh from porelod's list.
            if (before == null || !account.equals(accountBefore)) {
                projects.addAll(followed.get());
                now.values().forEach(row -> projects.add(project(row)));
            }
            if (before != null) {
                now.forEach(
                        (name, row) -> {
                            if (!row.equals(before.get(name))) {
                                projects.add(project(row));
                            }
                        });
                before.forEach(
                        (name, row) -> {
                            if (!now.containsKey(name)) {
                                projects.add(project(row));
                                look(name, project(row));
                            }
                        });
            }
            projects.forEach(TaskWatch.this::tell);
        }

        private static String project(final Map<String, Object> row) {
            return String.valueOf(row.get("project"));
        }
    }

    private void keys(final Map<String, Map<String, Object>> rows, final boolean anew) {
        final Map<String, Set<String>> keys = new HashMap<>();
        rows.values()
                .forEach(
                        row -> {
                            if (row.get("callerKey") instanceof String key) {
                                keys.computeIfAbsent(Rows.project(row), any -> new HashSet<>())
                                        .add(key);
                            }
                        });
        try {
            listed.accept(keys, anew);
        } catch (final RuntimeException e) {
            LOG.warn(
                    "The list of tasks was not taken for the features held: {}",
                    LogText.of(String.valueOf(e.getMessage())));
        }
    }

    private void tell(final String project) {
        if (!known.test(project)) {
            return;
        }
        try {
            changed.accept(project);
        } catch (final RuntimeException e) {
            // One project's failure never ends the watch of all.
            LOG.warn(
                    "The tasks' change in project {} was not taken: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
    }

    /** Looks for a vanished task's end in its record; a task not found is never taken as ended. */
    private synchronized void look(final String task, final String project) {
        if (closed
                || !known.test(project)
                || looking.containsKey(task)
                || looking.size() >= MOST_VANISHED) {
            return;
        }
        final Instant since = Instant.now().minus(PlaceWatch.SKEW);
        looking.put(
                task,
                Thread.ofVirtual().name("task-look").start(() -> looks(task, project, since)));
    }

    private void looks(final String task, final String project, final Instant since) {
        try {
            for (int i = 0; i < MOST_LOOKS && !closed; i++) {
                if (ended(task, project, since)) {
                    tell(project);
                    return;
                }
                Thread.sleep(first);
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                looking.remove(task);
            }
        }
    }

    private boolean ended(final String task, final String project, final Instant since) {
        try {
            return records.since(project, since).stream()
                    .anyMatch(record -> record.task().equals(task) && over(record));
        } catch (final TaskRecords.Unanswered | IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean over(final TaskRecord record) {
        return record.endedAt() != null;
    }

    @Override
    public void close() {
        final List<Thread> threads;
        synchronized (this) {
            closed = true;
            threads = new ArrayList<>(looking.values());
            final Thread watching = thread;
            if (watching != null) {
                threads.add(watching);
            }
        }
        // An interrupt closes the socket a thread waits on.
        threads.forEach(Thread::interrupt);
        answers = false;
    }
}
