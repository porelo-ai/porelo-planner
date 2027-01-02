package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * What a plan's assistant may call: every read, and no write but one that needs its right. Each of
 * its calls below its plan is a sign that it lives. An assistant is known by its key, also while it
 * is stopped, once it was replaced and after its end. Here too a deputy the person switched off is
 * refused each write that does not judge its rights itself, until its task is gone.
 */
final class AssistantCalls implements CertifiedCalls {

    private static final Logger LOG = LoggerFactory.getLogger(AssistantCalls.class);

    /** The raw path of an operation of one plan, which it names. */
    private static final Pattern BELOW_PLAN =
            Pattern.compile("/projects/[^/]+/plans/([^/]+)(?:/.*)?");

    /** The deputy's own two writes, which judge its rights in the very hold they write in. */
    private static final Set<String> JUDGED_IN_THE_HOLD = Set.of("answerNeedsYou", "reportTask");

    private final Function<String, Snapshot> records;

    private final Listed listed;

    private final BoardAssistantTasks persons;

    private final BiFunction<String, String, @Nullable String> lastKeys;

    private final BiConsumer<String, String> called;

    /** Porelo's list of standing tasks, asked anew. */
    @FunctionalInterface
    interface Listed {

        /**
         * Reads the key a standing task was started under.
         *
         * @param project the project's name
         * @param task the task's name in it
         * @return the key, blank for a task started without one; empty where the list names no such
         *     task
         * @throws TaskRecords.Unanswered when the list cannot be read
         */
        Optional<String> key(String project, String task);
    }

    /**
     * Judges the calls.
     *
     * @param records reads a project's work record
     * @param listed Porelo's list, asked for writes alone
     * @param lastKeys the key of a project's task as Porelo's list last named it, which asks
     *     nothing, or null for none
     * @param called takes the project and the key of an assistant that called below its plan
     */
    AssistantCalls(
            final Function<String, Snapshot> records,
            final Listed listed,
            final BiFunction<String, String, @Nullable String> lastKeys,
            final BiConsumer<String, String> called) {
        this.records = records;
        this.persons =
                new BoardAssistantTasks(
                        project -> records.apply(project).boardAssistants(), listed);
        this.listed = listed;
        this.lastKeys = lastKeys;
        this.called = called;
    }

    @Override
    public Caller judge(
            final TaskPrincipal caller, final AgentOperation operation, final String path) {
        alive(caller, path);
        if (operation.access() == ToolAccess.WRITE
                && !Role.Right.PLAN.word().equals(operation.right())
                && !mayWrite(caller)) {
            final String name = String.valueOf(operation.name());
            throw new Refusal(
                    "OperationNotGranted",
                    HttpStatus.FORBIDDEN,
                    "A plan's assistant writes nothing but its own plan, so it may not call "
                            + name
                            + ". Read the plan and answer the person in its chat; the person makes"
                            + " this change in the window.",
                    Map.of("operation", name));
        }
        if (operation.access() == ToolAccess.WRITE
                && !JUDGED_IN_THE_HOLD.contains(operation.name())
                && switchedOff(caller)) {
            final String name = String.valueOf(operation.name());
            throw new Refusal(
                    "OperationNotGranted",
                    HttpStatus.FORBIDDEN,
                    "This task is no longer the deputy of its plan, so it may not call "
                            + name
                            + " any more.",
                    Map.of("operation", name));
        }
        return persons.judge(caller, operation);
    }

    /** Keeps the call as the assistant's life; what keeps that from being kept fails no call. */
    private void alive(final TaskPrincipal caller, final String path) {
        final Matcher below = BELOW_PLAN.matcher(path);
        if (!below.matches()) {
            return;
        }
        final @Nullable String key = lastKeys.apply(caller.project(), caller.task());
        if (key == null || !PlanTaskKeys.ASSISTANT.names(below.group(1), key)) {
            return;
        }
        try {
            called.accept(caller.project(), key);
        } catch (final RuntimeException failed) {
            LOG.warn(
                    "A call of the assistant {} was not kept as its life: {}",
                    LogText.of(caller.name()),
                    LogText.of(failed.toString()));
        }
    }

    /**
     * Whether the caller is a deputy the person switched off, or one its plan no longer keeps: an
     * ended task may be started again in Porelo while its certificate holds.
     */
    private boolean switchedOff(final TaskPrincipal caller) {
        try {
            final java.util.Collection<PlanDeputy> deputies =
                    records.apply(caller.project()).deputies().values();
            return !deputies.isEmpty()
                    && listed.key(caller.project(), caller.task())
                            .filter(PlanTaskKeys.DEPUTY::names)
                            .filter(key -> deputies.stream().noneMatch(each -> keeps(each, key)))
                            .isPresent();
        } catch (final WorkRefusal unread) {
            throw Refusal.work(unread);
        } catch (final TaskRecords.Unanswered unread) {
            throw Refusal.work(WorkRefusal.tasksUnreadable());
        }
    }

    /** Whether a plan that has its deputy switched on still keeps the key's task for one. */
    private static boolean keeps(final PlanDeputy deputy, final String key) {
        final PlanDeputy.@Nullable Current current = deputy.current();
        return deputy.on()
                && current != null
                && current.key().equals(key)
                && current.why() != PlanDeputy.Why.SWITCHED_OFF;
    }

    /**
     * Whether the caller is no assistant. One the list does not name may be an assistant that just
     * ended, since its certificate holds on, so it is taken for one.
     */
    private boolean mayWrite(final TaskPrincipal caller) {
        try {
            return records.apply(caller.project()).assistants().isEmpty()
                    || listed.key(caller.project(), caller.task())
                            .filter(key -> !PlanTaskKeys.ASSISTANT.names(key))
                            .isPresent();
        } catch (final WorkRefusal unread) {
            throw Refusal.work(unread);
        } catch (final TaskRecords.Unanswered unread) {
            throw Refusal.work(WorkRefusal.tasksUnreadable());
        }
    }
}
