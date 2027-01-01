package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.fuin.porelo.planner.store.TaskName;
import org.jspecify.annotations.Nullable;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Who made a call: a Porelo task, named by its certificate's principal, or the window, which is
 * named by none. The access filter sets it on a task's request under {@link #ATTRIBUTE}; a request
 * without it is the window's.
 *
 * @param principal the task's name, {@code task:<project>:<task>}, or null for the window
 * @param assistant whether the task is the person's assistant, as the access filter told it
 * @param preAnalyzed the story whose pre-analysis the task is recorded for, or null for none
 */
public record Caller(
        @Nullable String principal, Assistant assistant, @Nullable String preAnalyzed) {

    /** Whether a task is the assistant the planner started for the person. */
    public enum Assistant {
        /** It is another task, or the call asks for nothing only the assistant may. */
        NO,
        /** It is. */
        YES,
        /** It is, and the call lets it do no more than another task may. */
        YES_WITHOUT_RIGHTS,
        /** Porelo's list of tasks could not be read, so nobody can say. */
        UNREAD
    }

    /** The request attribute the access filter sets to a task's caller. */
    public static final String ATTRIBUTE = Caller.class.getName();

    /** The window's calls, which name no caller. */
    public static final Caller WINDOW = new Caller(null);

    /**
     * Refuses a principal that is no task's name, so nothing else is ever written as a caller.
     *
     * @throws IllegalArgumentException for a blank principal or one not of a task
     */
    public Caller {
        if (principal != null) {
            // Checked as a group checks it, before it reaches a log line or the tracker.
            TaskName.checked(principal);
        }
    }

    /**
     * A task that is not the person's assistant, or the window.
     *
     * @param principal the task's name, or null for the window
     */
    public Caller(final @Nullable String principal) {
        this(principal, Assistant.NO);
    }

    /**
     * A task of no story's pre-analysis, or the window.
     *
     * @param principal the task's name, or null for the window
     * @param assistant whether the task is the person's assistant
     */
    public Caller(final @Nullable String principal, final Assistant assistant) {
        this(principal, assistant, null);
    }

    /**
     * Whether the task is recorded for a story's pre-analysis, asked for a new issue under it.
     *
     * @param story the story the issue is made under, or null for none
     * @param state the state the issue names, or null for none, which alone needs the answer
     * @return whether it is
     * @throws Refusal when Porelo's list could not be read, so nobody can say
     */
    boolean preAnalyzes(final @Nullable String story, final @Nullable String state) {
        if (story == null || state != null) {
            return false;
        }
        if (assistant == Assistant.UNREAD) {
            throw Refusal.work(org.fuin.porelo.planner.core.WorkRefusal.tasksUnreadable());
        }
        return story.equals(preAnalyzed);
    }

    /**
     * Answers the caller of a request.
     *
     * @param request the request
     * @return the caller its attribute holds, or the window when it holds none
     * @throws IllegalStateException when the attribute holds anything but a caller, so a task's
     *     call is never taken for the window's
     */
    public static Caller of(final HttpServletRequest request) {
        return of(request.getAttribute(ATTRIBUTE));
    }

    /**
     * Answers the caller of the request this thread serves.
     *
     * @return its caller, or the window on a thread that serves no request, such as a run's
     * @throws IllegalStateException when the attribute holds anything but a caller
     */
    public static Caller current() {
        final RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes served)) {
            return WINDOW;
        }
        return of(served.getRequest());
    }

    private static Caller of(final @Nullable Object attribute) {
        if (attribute == null) {
            return WINDOW;
        }
        if (attribute instanceof Caller caller) {
            return caller;
        }
        throw new IllegalStateException("The request's caller is not a caller.");
    }

    /**
     * Answers the caller's name as a store takes it.
     *
     * @return the task's name, or empty for the window
     */
    public String name() {
        return principal == null ? "" : principal;
    }

    /**
     * Answers whether a task made the call.
     *
     * @return true for a task, false for the window
     */
    public boolean task() {
        return principal != null;
    }
}
