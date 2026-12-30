package org.fuin.porelo.planner.core.deputy;

/**
 * What the planner says of a plan's standing task that does not go on, to the person and to the
 * log.
 *
 * @param noun what a task of its kind is called, such as "deputy"
 * @param then what follows once a key it can draw is certified, such as "the plan goes on then"
 */
record PlanTaskWords(String noun, String then) {

    String waits() {
        return "Its "
                + noun
                + " waits after a restart of this computer and does not go on by itself. Start"
                + " it again in Porelo, or stop it there, and the planner starts a new one.";
    }

    String noKey() {
        return "Its "
                + noun
                + " cannot start, as no certified key of the plan is left. Certify more keys"
                + " for the plan in Porelo, and "
                + then
                + ".";
    }

    String notReleased() {
        return "Its "
                + noun
                + " cannot start, as no certified key of the plan is released for the project's"
                + " own repository. Certify one that is in Porelo, and "
                + then
                + ".";
    }

    /** The keys left are kept for others of the plan. */
    String keysKept(final int left, final int kept) {
        return "Its "
                + noun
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
        return "Its "
                + noun
                + " cannot start, as it cannot be told which certified keys the plan's open work"
                + " still wants. The planner tries it again by itself.";
    }

    /** The plan's tasks used what the plan may use, or nobody can tell. */
    String usageReached() {
        return "Its "
                + noun
                + " cannot start, as a usage bound of the plan is reached or cannot be told.";
    }

    /** The log's line of a plan that does not wait for its task. */
    String goesOnWithout(final String plan, final String why) {
        return "the plan " + plan + " goes on without its " + noun + ". " + why;
    }

    /** How the words of a task that waits for memory begin; Porelo's own follow. */
    String memory() {
        return "Its "
                + noun
                + " waits for memory. The planner tries it again by itself. Porelo said: ";
    }

    /** Its agent has no sign-in for the provider of its model. */
    String signIn(final String agent) {
        return "Its "
                + noun
                + " waits for a sign-in: the agent "
                + agent
                + " has none here for the provider of its model. The planner starts it by itself"
                + " after the sign-in.";
    }

    /** The project does not release what the task's role needs, as the sentence given says. */
    String toolsMissing(final String missing) {
        return "Its " + noun + " cannot start. " + missing;
    }

    /** An earlier Start used up its key; what is left of it follows, or nothing. */
    String failed(final String left) {
        return "An earlier try to start its "
                + noun
                + " failed and used its key"
                + left
                + ". The planner tries it again by itself.";
    }

    /** Porelo refused the Start, with its own words or none; its name for it is the log's alone. */
    String refused(final String said) {
        return "Porelo refused the start of its "
                + noun
                + ". The planner tries it again by itself."
                + (said.isEmpty() ? " Porelo gave no reason in words." : " Porelo said: " + said);
    }

    /** The agent the task would run is not signed in; empty where Porelo does not name it. */
    String notSignedIn(final String agent) {
        return "Its "
                + noun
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
