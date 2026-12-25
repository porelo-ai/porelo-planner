package org.fuin.porelo.planner.app;

/**
 * Sees each call of a task once Porelo certified it, before anything of the call is judged or
 * written.
 */
@FunctionalInterface
interface CertifiedCalls {

    /** Lets every certified call go on. */
    CertifiedCalls PASSED = (caller, operation, path) -> {};

    /**
     * Notes the call and says whether it may go on.
     *
     * @param caller the task Porelo certified
     * @param operation the operation it calls
     * @param path the raw path as sent, without its query
     * @throws Refusal where it may not
     */
    void judge(TaskPrincipal caller, AgentOperation operation, String path);
}
