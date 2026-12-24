package org.fuin.porelo.planner.app;

import java.util.function.BiConsumer;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRole;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The one place that judges a call of an operation below a plan that tasks may call: a task's by
 * the offer the planner started it for, never the person's.
 */
final class PlanCallers {

    private static final Logger LOG = LoggerFactory.getLogger(PlanCallers.class);

    /** The request attribute that holds the key of the calling task once Porelo named it. */
    static final String KEY = PlanCallers.class.getName() + ".key";

    private final TaskRole.Keys keys;

    /** Told the project and the key of each task that called. */
    private final BiConsumer<String, String> called;

    PlanCallers(final TaskRole.Keys keys) {
        this(keys, (project, key) -> {});
    }

    /**
     * Judges the calls and tells of each task's, which is the life of a plan's deputy.
     *
     * @param keys reads the key a calling task was started by
     * @param called takes the project and the key of a task that called, before the call is judged
     */
    PlanCallers(final TaskRole.Keys keys, final BiConsumer<String, String> called) {
        this.keys = keys;
        this.called = called;
    }

    /**
     * A caller whose key was read, so that it can be judged in a hold of the work record.
     *
     * @param task the calling task's name, or null for the person
     * @param key the key Porelo lists it under, or null for none
     */
    record Read(@Nullable String task, @Nullable String key) {

        /**
         * Judges the call against the work record; a write judges in the hold it writes in.
         *
         * @param work the work record
         * @param plan the plan the call names
         * @param needed the right the operation needs, or null when any task of the plan may call
         *     it
         * @return what the task was started for, or null for the person's call
         * @throws WorkRefusal {@code NotThisPlan} or {@code NeedsRight}, as {@link TaskRole#inPlan}
         */
        @Nullable TaskRole judge(
                final Snapshot work, final String plan, final Role.@Nullable Right needed) {
            return task == null ? null : TaskRole.inPlan(work, task, key, plan, needed);
        }
    }

    /**
     * Reads who calls; asks Porelo for a task alone, and is never called in a hold of the record.
     *
     * @param project the project the call names
     * @param caller the caller the access filter verified
     * @return the caller, to be judged
     * @throws WorkRefusal {@code TasksUnreadable} when Porelo's list cannot be read
     */
    Read read(final String project, final Caller caller) {
        if (!caller.task()) {
            return new Read(null, null);
        }
        final TaskPrincipal principal = TaskPrincipal.of(caller.name());
        if (principal == null || !principal.project().equals(project)) {
            return new Read(caller.name(), null);
        }
        try {
            final @Nullable String key = keys.of(project, principal.task());
            if (key != null) {
                // Before anything is written in the call, whose maker a deputy is by this key.
                final @Nullable RequestAttributes request =
                        RequestContextHolder.getRequestAttributes();
                if (request != null) {
                    request.setAttribute(KEY, key, RequestAttributes.SCOPE_REQUEST);
                }
                called.accept(project, key);
            }
            return new Read(principal.task(), key);
        } catch (final TaskRecords.Unanswered e) {
            LOG.warn("A task's call on a plan was refused: {}", LogText.of(e.getMessage()));
            throw WorkRefusal.tasksUnreadable();
        }
    }
}
