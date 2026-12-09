package org.fuin.porelo.planner.store;

/**
 * What a store read once to judge a group's commands, handed to its write so the write reads
 * nothing again for the rules. A store that reads its tracker for a judgment answers its own kind,
 * carrying that read; its write takes only the judgments it made itself.
 */
public interface Judgment {

    /**
     * Answers the group judged.
     *
     * @return the group, with the commands still to write, in order
     */
    CommandGroup group();

    /**
     * A group judged on the board the store holds, for a store whose write reads what it needs
     * itself.
     *
     * @param group the group judged
     */
    record Held(CommandGroup group) implements Judgment {}
}
