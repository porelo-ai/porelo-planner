package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;

/**
 * A project's work rules, held on the planner's side: what is started on an issue and where its
 * work leads. The tracker and its board know nothing of them; a state's kind is the workflow's to
 * say, never theirs.
 */
@FunctionalInterface
public interface ProjectRules {

    /** The rules of a project opened without any: none, and a fault that says so. */
    ProjectRules NONE =
            () -> new Work(Map.of(), List.of("No work rules are read for this project."));

    /**
     * The rules as they were read when the project's files were last looked at, with what could not
     * be read of them.
     *
     * @return the rules, equal to the ones answered before while the file says the same
     */
    Work current();
}
