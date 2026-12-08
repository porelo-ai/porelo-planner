package org.fuin.porelo.planner.app;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts the offers of each project's runs through Porelo's Start, once each, with the offer's id
 * as the caller key. A pass runs on its own thread for each project; changes that come meanwhile
 * are one more pass, and an offer Porelo holds or has no key for is asked again after a pause.
 */
final class OfferStarter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(OfferStarter.class);

    /** How long an offer Porelo holds back waits before it is asked again. */
    private static final java.time.Duration RETRY = java.time.Duration.ofSeconds(5);

    private final Projects projects;

    private final WorkService service;

    private final PoreloStarts starts;

    private final TaskLookup lookup;

    private final StockEnds stockEnds;

    private final String machine;

    private final Map<String, OfferStarts> rules = new HashMap<>();

    private final Set<String> running = new HashSet<>();

    private final Set<String> again = new HashSet<>();

    private boolean closed;

    /**
     * A starter of the planner's offers.
     *
     * @param projects the projects the planner plans
     * @param service takes the report of a refused start
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param stockEnds ends the stocks of runs that are over
     */
    OfferStarter(
            final Projects projects,
            final WorkService service,
            final PoreloStarts starts,
            final TaskLookup lookup,
            final StockEnds stockEnds) {
        this.projects = projects;
        this.service = service;
        this.starts = starts;
        this.lookup = lookup;
        this.stockEnds = stockEnds;
        this.machine = machineName();
    }

    private static String machineName() {
        try {
            final String name = InetAddress.getLocalHost().getHostName();
            return name.isBlank() ? "localhost" : name;
        } catch (final java.io.IOException unknown) {
            return "localhost";
        }
    }

    /**
     * Takes a change of a project's runs or tasks, or a first look at it on a new connection.
     *
     * @param project the project's name
     */
    void changed(final String project) {
        synchronized (this) {
            if (closed) {
                return;
            }
            if (!running.add(project)) {
                again.add(project);
                return;
            }
        }
        Thread.ofVirtual().name("offer-start").start(() -> passes(project));
    }

    private void passes(final String project) {
        boolean more = true;
        while (more) {
            boolean waiting = false;
            try {
                waiting = pass(project) == OfferStarts.Next.AGAIN;
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "The offers of project {} were not started: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            synchronized (this) {
                more = !closed && (again.remove(project) || waiting);
                if (!more) {
                    running.remove(project);
                }
            }
            if (more && waiting) {
                try {
                    Thread.sleep(RETRY);
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** One pass over a project's runs. */
    OfferStarts.Next pass(final String project) {
        if (!projects.known(project)) {
            return OfferStarts.Next.DONE;
        }
        final OfferStarts rule;
        synchronized (this) {
            rule =
                    rules.computeIfAbsent(
                            project,
                            name ->
                                    new OfferStarts(
                                            starts,
                                            lookup,
                                            report -> refused(name, report),
                                            machine,
                                            stockEnds));
        }
        final OfferStarts.Waiting waiting;
        try {
            waiting = OfferStarts.waiting(projects.work(project).snapshot());
        } catch (final IllegalStateException unplaced) {
            LOG.warn(
                    "The offers of project {} cannot be started: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unplaced.getMessage())));
            return OfferStarts.Next.DONE;
        }
        rule.runsEnded(project, waiting.ended());
        return rule.pass(project, waiting.candidates());
    }

    private void refused(final String project, final Report report) {
        final String repository = repository(project, report.offer());
        service.taskEvent(project, repository, report);
    }

    private String repository(final String project, final String offer) {
        for (final Run run : projects.work(project).snapshot().runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    return each.arguments().repository();
                }
            }
        }
        return "porelo";
    }

    /**
     * @return whether no pass that starts offers runs now
     */
    synchronized boolean idle() {
        return running.isEmpty();
    }

    @Override
    public synchronized void close() {
        closed = true;
    }
}
