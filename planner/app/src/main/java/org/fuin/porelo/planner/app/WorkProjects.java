package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.Installation;

/** The projects the planner was given, with their runs and the installation they work on. */
public interface WorkProjects extends BoardProjects {

    /** One given project with its work. */
    interface Given extends BoardProjects.Given {

        /** Its work service. */
        WorkRun work();
    }

    @Override
    Given given(String project);

    /**
     * Answers a known project's work service with the same lifetime as its store.
     *
     * @param project the project's name
     * @return its work service
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    WorkRun work(String project);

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
     * The planner's own host id, which with a plan's id names the plan's mark in an issue's field
     * Plan.
     *
     * @return the host id
     */
    String host();
}
