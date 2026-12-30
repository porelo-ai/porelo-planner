package org.fuin.porelo.planner.app;

/**
 * Sees each call of a task once Porelo certified it, before anything of the call is judged or
 * written.
 */
@FunctionalInterface
interface CertifiedCalls {

    /** Lets every certified call go on, as a task's that is no assistant. */
    CertifiedCalls PASSED = (caller, operation, path) -> Caller.Assistant.NO;

    /**
     * Notes the call and says whether it may go on.
     *
     * @param caller the task Porelo certified
     * @param operation the operation it calls
     * @param path the raw path as sent, without its query
     * @return whether the caller is the person's assistant, where the operation depends on it
     * @throws Refusal where it may not
     */
    Caller.Assistant judge(TaskPrincipal caller, AgentOperation operation, String path);
}
