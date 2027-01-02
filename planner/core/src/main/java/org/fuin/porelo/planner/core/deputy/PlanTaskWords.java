package org.fuin.porelo.planner.core.deputy;

/**
 * What the planner says of a plan's standing task that does not go on, to the person and to the
 * log.
 *
 * @param noun what a task of its kind is called, such as "deputy"
 * @param then what follows once a key it can draw is certified, such as "the planner starts it
 *     then"
 * @param shown whether the plan's page shows why it does not run, so that what keeps the plan's
 *     other tasks too is said of it as well; else the log alone tells of it, which leaves that out
 */
record PlanTaskWords(String noun, String then, boolean shown) {

    /** How a sentence of it begins: the plan's page shows the deputy's beside no plan. */
    private String named() {
        return (shown ? "The " : "Its ") + noun;
    }

    /** The account's unattended starts are held; empty where that is not said of it. */
    String startsHeld() {
        return shown
                ? named()
                        + " cannot start, as the account's unattended starts are held. The planner"
                        + " starts it by itself once they are not."
                : "";
    }

    /** The Porelo-Vault is locked; empty where that is not said of it. */
    String vaultLocked() {
        return shown
                ? named()
                        + " cannot start, as the Porelo-Vault is locked. The planner starts it by"
                        + " itself once it is unlocked."
                : "";
    }

    /** Whether a certified key is left cannot be told; empty where that is not said of it. */
    String keysUnreadable() {
        return shown
                ? named()
                        + " cannot start, as it cannot be told which certified keys of the plan are"
                        + " left. The planner tries it again by itself."
                : "";
    }

    /** What the plan used is not measured yet; empty where that is not said of it. */
    String usageUnmeasured() {
        return shown
                ? named()
                        + " cannot start, as what the plan used is not measured yet. The planner"
                        + " starts it by itself once it is."
                : "";
    }

    /** Its last start is too recent for another; empty where that is not said of it. */
    String nextTry() {
        return shown
                ? named()
                        + " ended soon after its start. The planner starts a new one by itself"
                        + " once an interval has passed since then."
                : "";
    }

    /** Whether an earlier Start, whose rights ended, made a task cannot be told yet. */
    String settling() {
        return named()
                + " cannot start yet, as Porelo has not said whether an earlier start of it made a"
                + " task. The planner starts a new one by itself once that is known.";
    }

    /** The planner failed while it looked after it. */
    String lookFailed() {
        return named()
                + " cannot be looked after now, as the planner failed on it; its log says how. The"
                + " planner tries it again by itself.";
    }

    /** It made no call for two intervals. */
    String silent() {
        return named() + " made no call for two intervals. The planner replaces it by itself.";
    }

    /** It is silent, and its agent's usage limit keeps a new one. */
    String silentAtLimit() {
        return shown
                ? named()
                        + " is silent, and no new one can start, as the agents' usage limit is"
                        + " reached or cannot be told. The planner replaces it by itself."
                : "";
    }

    String waits() {
        return named()
                + " waits after a restart of this computer and does not go on by itself. Start"
                + " it again in Porelo, or stop it there, and the planner starts a new one.";
    }

    String noKey() {
        return named()
                + " cannot start, as no certified key of the plan is left. Certify more keys"
                + " for the plan in Porelo, and "
                + then
                + ".";
    }

    String notReleased() {
        return named()
                + " cannot start, as no certified key of the plan is released for the project's"
                + " own repository. Certify one that is in Porelo, and "
                + then
                + ".";
    }

    /** The keys left are kept for others of the plan. */
    String keysKept(final int left, final int kept) {
        return named()
                + " cannot start, as the plan's open work and its deputy still want "
                + kept
                + " certified keys and "
                + left
                + " are left. Certify more keys for the plan in Porelo, and "
                + then
                + ".";
    }

    /** Which keys the plan's work wants cannot be told. */
    String keysUnknown() {
        return named()
                + " cannot start, as it cannot be told which certified keys the plan's open work"
                + " still wants. The planner tries it again by itself.";
    }

    /** The plan's tasks used what the plan may use, or nobody can tell. */
    String usageReached() {
        return named()
                + " cannot start, as a usage bound of the plan is reached or cannot be told.";
    }

    /** The log's line of a plan that does not wait for its task. */
    String goesOnWithout(final String plan, final String why) {
        return "the plan " + plan + " goes on without its " + noun + ". " + why;
    }

    /** How the words of a task that waits for memory begin; Porelo's own follow. */
    String memory() {
        return named() + " waits for memory. The planner tries it again by itself. Porelo said: ";
    }

    /** Its agent has no sign-in for the provider of its model. */
    String signIn(final String agent) {
        return named()
                + " waits for a sign-in: the agent "
                + agent
                + " has none here for the provider of its model. The planner starts it by itself"
                + " after the sign-in.";
    }

    /** The project does not release what the task's role needs, as the sentence given says. */
    String toolsMissing(final String missing) {
        return named() + " cannot start. " + missing;
    }

    /** An earlier Start used up its key; what is left of it follows, or nothing. */
    String failed(final String left) {
        return "An earlier try to start "
                + (shown ? "the " : "its ")
                + noun
                + " failed and used its key"
                + left
                + ". The planner tries it again by itself.";
    }

    /** Porelo refused the Start, with its own words or none; its name for it is the log's alone. */
    String refused(final String said) {
        return "Porelo refused the start of "
                + (shown ? "the " : "its ")
                + noun
                + ". The planner tries it again by itself."
                + (said.isEmpty() ? " Porelo gave no reason in words." : " Porelo said: " + said);
    }

    /** The agent the task would run is not signed in; empty where Porelo does not name it. */
    String notSignedIn(final String agent) {
        return named()
                + " cannot start, as "
                + (agent.isEmpty() ? "its agent" : "the agent " + agent)
                + " is not signed in on this machine. The planner tries it again by itself.";
    }

    /** The log's line of a refused Start. */
    String refusedLine(final String plan, final String refusal, final String said) {
        return "Porelo refused the start of the "
                + noun
                + " of the plan "
                + plan
                + " ("
                + refusal
                + ")"
                + (said.isEmpty() ? "" : ": " + said.replaceAll("\\s+", " "));
    }

    /** The log's line of a look that failed. */
    String notLookedAfter(final String plan, final RuntimeException failed) {
        return "the " + noun + " of the plan " + plan + " was not looked after: " + failed;
    }
}
