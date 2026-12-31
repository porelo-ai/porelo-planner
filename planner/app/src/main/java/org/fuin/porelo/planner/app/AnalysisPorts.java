package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Journal;
import org.fuin.porelo.planner.app.porelo.AnalysisTasks;
import org.fuin.porelo.planner.app.porelo.PoreloAgents;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;

/** What the analyses of the projects reach outside the planner: Porelo and their journals. */
public interface AnalysisPorts {

    /**
     * Whether the planner runs in the mock mode, which keeps no analysis.
     *
     * @return true in the mock mode
     */
    boolean mock();

    /**
     * A project's journal of analyses.
     *
     * @param project the project's checked name
     * @return its journal
     */
    Journal journal(String project);

    /**
     * A project's agents' tasks.
     *
     * @param project the project's checked name
     * @param roles the role each agent's role name stands for, or null for none
     * @param repositories what Porelo calls the project's repositories
     * @param numbers the number of a story as its tracker writes it, by its id
     * @return the tasks
     */
    AgentTasks tasks(
            String project,
            Function<String, @Nullable Role> roles,
            Supplier<RepositoryKeys> repositories,
            UnaryOperator<String> numbers);

    /**
     * The keys left in Porelo's key stocks and the stocks' ends, the planner's one, shared with the
     * plans, so a stock Porelo did not answer for is ended by a later pass.
     *
     * @return the stocks
     */
    StockEnds stocks();

    /**
     * The ports over Porelo and each project's state directory.
     *
     * @param mock whether the planner runs in the mock mode
     * @param calls the calls to porelod
     * @param stocks the planner's one end of key stocks
     * @param records Porelo's task records, which an analysis's usage is summed from
     * @param files the platform's private files
     * @param base a state directory given instead of the account's; empty for none
     * @return the ports
     */
    static AnalysisPorts of(
            final boolean mock,
            final PoreloCalls calls,
            final StockEnds stocks,
            final PlanListService.Records records,
            final PrivateFiles files,
            final String base) {
        final PoreloAgents agents = new PoreloAgents(calls);
        return new AnalysisPorts() {
            @Override
            public boolean mock() {
                return mock;
            }

            @Override
            public Journal journal(final String project) {
                return new AnalysisJournal(
                        files,
                        () -> {
                            try {
                                return ProjectFiles.directory(
                                        files, System.getenv(), base, project);
                            } catch (final IOException refused) {
                                throw new UncheckedIOException(refused);
                            }
                        });
            }

            @Override
            public AgentTasks tasks(
                    final String project,
                    final Function<String, @Nullable Role> roles,
                    final Supplier<RepositoryKeys> repositories,
                    final UnaryOperator<String> numbers) {
                return new AnalysisTasks(
                        calls,
                        project,
                        MachineName.get(),
                        roles,
                        agents::takingNoModelOrNone,
                        records,
                        repositories,
                        numbers);
            }

            @Override
            public StockEnds stocks() {
                return stocks;
            }
        };
    }
}
