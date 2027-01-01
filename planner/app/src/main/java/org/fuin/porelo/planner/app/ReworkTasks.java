package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.store.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Names the standing tasks a proposed start goes on in, so the window can have their certificates
 * renewed before the order. A proposal never fails for it and waits for it no longer than the limit
 * given: where Porelo does not say in time, no task is named.
 */
final class ReworkTasks {

    /** How long a proposal waits for Porelo, before the factor {@code services}. */
    static final Duration LIMIT = Duration.ofSeconds(5);

    /** Names no task and asks nobody. */
    static final ReworkTasks NONE =
            new ReworkTasks((project, story, repository, issues) -> List.of(), LIMIT);

    private static final Logger LOG = LoggerFactory.getLogger(ReworkTasks.class);

    private final Judge judge;
    private final Duration limit;

    /** Judges which standing tasks a start of issues goes on in. */
    @FunctionalInterface
    interface Judge {
        /**
         * The tasks a start goes on in.
         *
         * @param project the project's name
         * @param story the story
         * @param repository the repository the start works in
         * @param issues its issues there
         * @return the tasks' names, none where there is none or it is not known
         */
        List<String> goesOnIn(String project, String story, String repository, List<String> issues);
    }

    /**
     * Asks the judge given.
     *
     * @param judge judges the tasks, which may ask Porelo
     * @param limit the longest a proposal waits for it
     */
    ReworkTasks(final Judge judge, final Duration limit) {
        this.judge = judge;
        this.limit = limit;
    }

    /**
     * The standing tasks the work proposed goes on in, by repository.
     *
     * @param project the project's name
     * @param story the story
     * @param proposal what is proposed
     * @return the tasks of each repository that has any; empty where they are not all known in time
     */
    Map<String, List<String>> of(
            final String project, final String story, final WorkProposal proposal) {
        final FutureTask<Map<String, List<String>>> asked =
                new FutureTask<>(() -> judged(project, story, proposal));
        Thread.ofVirtual().name("rework-tasks").start(asked);
        try {
            return asked.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException late) {
            LOG.warn(
                    "Porelo did not say within {} which tasks the work of story {} goes on in",
                    limit,
                    LogText.of(story));
        } catch (final ExecutionException failed) {
            LOG.warn(
                    "Which tasks the work of story {} goes on in is not known: {}",
                    LogText.of(story),
                    LogText.of(String.valueOf(failed.getCause())));
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            asked.cancel(true);
        }
        return Map.of();
    }

    private Map<String, List<String>> judged(
            final String project, final String story, final WorkProposal proposal) {
        final Map<String, List<String>> tasks = new LinkedHashMap<>();
        for (final WorkProposal.Repository each : proposal.repositories()) {
            if (each.main().role().pushesWork()) {
                final List<String> named =
                        judge.goesOnIn(project, story, each.repository(), each.issues());
                if (!named.isEmpty()) {
                    tasks.put(each.repository(), named);
                }
            }
        }
        return tasks;
    }
}
