package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/** The projects the planner was given, with their runs and the installation they work on. */
public interface WorkProjects {

    /** One given project with its work. */
    interface Given {

        /** Its tracker part. */
        BoardProjects.Given board();

        /** Its own repository's clone URL. */
        default String repository() {
            return board().repository();
        }

        /** Its branch, or null for the remote's default. */
        default @Nullable String branch() {
            return board().branch();
        }

        /** Its store. */
        default PlanningStore store() {
            return board().store();
        }

        /** Its work service. */
        WorkRun work();
    }

    /**
     * The projects as the tracker has them open.
     *
     * @return them
     */
    BoardProjects tracker();

    /**
     * Answers a known project's parts from one entry.
     *
     * @param project the project's name
     * @return the project as given
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    Given given(String project);

    /**
     * Answers a known project's store.
     *
     * @param project the project's name
     * @return its store
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    PlanningStore store(String project);

    /**
     * Answers a known project's work service with the same lifetime as its store.
     *
     * @param project the project's name
     * @return its work service
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    WorkRun work(String project);

    /**
     * Answers a known project's work service as {@link #work} does, waiting for none that is being
     * opened.
     *
     * @param project the project's name
     * @return its work service
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     * @throws WorkRefusal {@code WorkRecordUnavailable} while its work is not open
     */
    default WorkRun openWork(final String project) {
        return work(project);
    }

    /**
     * Answers whether the planner was given the project.
     *
     * @param project the project's name
     * @return true when it is given
     */
    boolean known(String project);

    /**
     * The names of every project the planner was given, sorted.
     *
     * @return the names
     */
    List<String> names();

    /**
     * The current installation, without opening a store or changing the board.
     *
     * @return the fact, including a reason when unreadable
     */
    Installation.Fact installation();

    /**
     * The installation for a call of a plan, asked anew where the one known would refuse it.
     *
     * @return the fact
     */
    Installation.Fact installationForPlans();

    /**
     * What judges the tools of the roles that work uses.
     *
     * @return the check, which refuses every role that names tools until one is given
     */
    default org.fuin.porelo.planner.core.ToolCheck tools() {
        return org.fuin.porelo.planner.core.ToolCheck.UNASKED;
    }

    /**
     * The planner's own host id, which with a plan's id names the plan's mark in an issue's field
     * Plan.
     *
     * @return the host id
     */
    String host();

    /**
     * Tells whoever reads where a project's work waits that a task of it reported an event.
     *
     * @param project the project's name
     */
    default void taskReported(final String project) {}
}
