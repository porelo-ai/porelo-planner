package org.fuin.porelo.planner.app;

/**
 * Judges a task's signature of a request for a project, and whether the task may ask for it;
 * Porelo's verifier in the running planner, a stand-in in the tests.
 */
@FunctionalInterface
interface TaskVerifier {

    /** The opening of every refusal by a verifier that could not judge the signature. */
    String CANNOT = "Porelo cannot judge the signature: ";

    /**
     * Judges the signature.
     *
     * @param project The project the task must belong to.
     * @param form The bytes the task signed, as the planner built them from the request.
     * @param signature The SSHSIG blob, its certificate inside.
     * @param operation The operation the request asks for.
     * @return Its verdict; never a throw, so a fault refuses the task and never lets it through.
     */
    Verdict verify(String project, byte[] form, byte[] signature, AgentOperation operation);

    /**
     * A verifier for a planner that cannot ask Porelo: every task is refused, saying why.
     *
     * @param why Why Porelo cannot be asked, free of secrets and local paths.
     * @return The verifier.
     */
    static TaskVerifier none(final String why) {
        final Refused refused = new Refused(CANNOT + why);
        return (project, form, signature, operation) -> refused;
    }

    /** What a verifier answered. */
    sealed interface Verdict permits Certified, NotGranted, Refused {}

    /**
     * The signature holds: the task is certified for the project.
     *
     * @param caller The task.
     */
    record Certified(TaskPrincipal caller) implements Verdict {}

    /**
     * The signature holds, and Porelo does not let the task call the operation.
     *
     * @param operation The operation's name.
     */
    record NotGranted(String operation) implements Verdict {}

    /**
     * The signature is refused, or could not be judged.
     *
     * @param reason Why, on one line, free of secrets and local paths.
     */
    record Refused(String reason) implements Verdict {}
}
