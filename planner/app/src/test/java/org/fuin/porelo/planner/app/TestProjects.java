package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.jspecify.annotations.Nullable;

/**
 * Makes the projects of a test: the tracker's part and the work beside it, told on the thread that
 * tells, so a project's work is open once the project is.
 */
final class TestProjects {

    /** Porelo releases every tool asked for. */
    static final org.fuin.porelo.planner.core.ToolCheck RELEASED =
            new org.fuin.porelo.planner.core.ToolCheck(
                    (project, tools) ->
                            new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer.Released());

    /** Opens a project's store from its own repository. */
    @FunctionalInterface
    interface Opener {

        /**
         * Opens a store.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store
         * @throws Refusal if the URL or the branch is refused
         */
        PlanningStore open(String project, String repository, @Nullable String branch);

        /**
         * Opens a store with the project's work rules, which the planner holds beside it.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store and the rules; no rules from an opener that reads none
         * @throws Refusal if the URL or the branch is refused
         */
        default Opened opened(
                final String project, final String repository, final @Nullable String branch) {
            return new Opened(open(project, repository, branch), ProjectRules.NONE);
        }

        /**
         * An opener that reads a project's work rules too.
         *
         * @param opener opens the store with the rules
         * @return the opener
         */
        static Opener ruled(final Ruled opener) {
            return new Opener() {
                @Override
                public PlanningStore open(
                        final String project,
                        final String repository,
                        final @Nullable String branch) {
                    return opener.open(project, repository, branch).store();
                }

                @Override
                public Opened opened(
                        final String project,
                        final String repository,
                        final @Nullable String branch) {
                    return opener.open(project, repository, branch);
                }
            };
        }
    }

    /** Opens a project's store together with its work rules. */
    @FunctionalInterface
    interface Ruled {

        /**
         * Opens a store with the project's work rules.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store and the rules
         * @throws Refusal if the URL or the branch is refused
         */
        Opened open(String project, String repository, @Nullable String branch);
    }

    /**
     * An opened project: what its tracker keeps and the rules its work follows.
     *
     * @param store the project's store
     * @param rules the project's work rules
     * @param projectFile the text of its {@code project.yml}
     */
    record Opened(
            PlanningStore store,
            ProjectRules rules,
            java.util.function.Supplier<String> projectFile) {

        Opened(final PlanningStore store, final ProjectRules rules) {
            this(store, rules, () -> "");
        }
    }

    private TestProjects() {}

    /** Projects that keep nothing on disk. */
    static Projects of(final Opener opener) {
        return of(opener, new WorkRecord(Map.of(), true));
    }

    /** Projects over the work records given. */
    static Projects of(final Opener opener, final WorkRecord records) {
        return of(opener, records, new RunnerQueues());
    }

    /** Projects whose saves go through the queues given. */
    static Projects of(final Opener opener, final WorkRecord records, final ProjectQueues queues) {
        return of(opener, records, queues, PlanVelocities.NONE);
    }

    /** Projects whose plans read the velocity samples given. */
    static Projects of(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities) {
        return of(opener, records, queues, velocities, Installation.READY);
    }

    /** Projects whose work reads the installation given, under a host id of their own. */
    static Projects of(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation) {
        return of(opener, records, queues, velocities, installation, UUID.randomUUID().toString());
    }

    /** Projects whose plans mark their issues with the host id given. */
    static Projects of(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation,
            final String host) {
        return of(opener, records, queues, velocities, installation, host, FeatureHolder.none());
    }

    /** Projects whose plans hold the features given. */
    static Projects of(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation,
            final String host,
            final FeatureHolder features) {
        final Map<String, ProjectRules> rules = new ConcurrentHashMap<>();
        return new Projects(
                new TrackerProjects(
                        (project, repository, branch) -> {
                            final Opened given = opener.opened(project, repository, branch);
                            rules.put(project, given.rules());
                            return new TrackerProjects.Opened(
                                    given.store(),
                                    () -> null,
                                    (service, tools) ->
                                            org.fuin.porelo.planner.store.git.ProjectFileLines
                                                    .missing(
                                                            given.projectFile().get(),
                                                            service,
                                                            tools));
                        },
                        records.files(),
                        queues,
                        TrackerTells.atOnce()),
                (project, given) -> rules.getOrDefault(project, ProjectRules.NONE),
                records,
                velocities,
                installation,
                host,
                features,
                null,
                Projects.WAIT);
    }

    /** Projects opened from Git as the planner opens them, with nothing kept on disk. */
    static Projects fromGit(final GitProjects git) {
        return new Projects(
                new TrackerProjects(
                        StoreConfiguration.opener(git),
                        ProjectFiles.inMemory(),
                        new RunnerQueues(),
                        TrackerTells.atOnce()),
                StoreConfiguration::rules,
                new WorkRecord(Map.of(), true),
                PlanVelocities.NONE,
                Installation.READY,
                UUID.randomUUID().toString(),
                FeatureHolder.none(),
                null,
                Projects.WAIT);
    }
}
