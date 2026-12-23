package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.core.porelo.PoreloProjects;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Follows Porelo's list of projects with no window, handing each whole list to the rule; when the
 * stream breaks or Porelo does not answer, the list is followed again after a pause that doubles to
 * a longest one, the first list of a new connection being the whole list read anew.
 */
final class ProjectFollow implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectFollow.class);

    private final PoreloProjects porelo;

    private final ProjectRule rule;

    private final Duration first;

    private final Duration longest;

    private volatile boolean closed;

    private @Nullable Thread thread;

    /**
     * Makes the follow, idle until started.
     *
     * @param porelo Porelo's list
     * @param rule takes each list
     * @param first the first pause before a try anew
     * @param longest the longest pause
     */
    ProjectFollow(
            final PoreloProjects porelo,
            final ProjectRule rule,
            final Duration first,
            final Duration longest) {
        this.porelo = porelo;
        this.rule = rule;
        this.first = first;
        this.longest = longest;
    }

    /** Begins to follow. */
    synchronized void start() {
        if (thread == null && !closed) {
            thread = Thread.ofVirtual().name("project-follow").start(this::run);
        }
    }

    private void run() {
        Duration pause = first;
        boolean said = false;
        while (!closed) {
            final boolean[] reached = {false};
            String why;
            try {
                porelo.watch(
                        list -> {
                            reached[0] = true;
                            if (closed) {
                                // A list after the close would open a project nothing closes.
                                return false;
                            }
                            Traces.passing("planner.projects", () -> rule.apply(list)).run();
                            return !closed;
                        });
                why = "porelod ended the list of projects";
            } catch (final RuntimeException e) {
                why = String.valueOf(e.getMessage());
            }
            if (closed) {
                return;
            }
            if (reached[0]) {
                pause = first;
                said = false;
            }
            if (!said) {
                LOG.warn("porelod's projects are not followed, tried again: {}", LogText.of(why));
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

    @Override
    public synchronized void close() {
        closed = true;
        final Thread running = thread;
        if (running != null) {
            running.interrupt();
        }
    }
}
