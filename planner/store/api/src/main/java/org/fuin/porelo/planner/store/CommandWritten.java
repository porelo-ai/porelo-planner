package org.fuin.porelo.planner.store;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What became of one command of a group's write, its own outcome whatever became of the others: a
 * conflict or a failure on one item leaves a command on an item of its own written.
 */
public sealed interface CommandWritten
        permits CommandWritten.Done,
                CommandWritten.Unchanged,
                CommandWritten.Conflict,
                CommandWritten.Partly,
                CommandWritten.Failed,
                CommandWritten.Unknown,
                CommandWritten.NotSent {

    /**
     * Answers the command's id.
     *
     * @return the id within its group
     */
    String command();

    /**
     * Written.
     *
     * @param command the command's id
     * @param created what a create made, or null for a command that creates nothing
     */
    record Done(String command, CommandOutcome.@Nullable Created created)
            implements CommandWritten {}

    /**
     * Nothing written, since the store stood so already.
     *
     * @param command the command's id
     */
    record Unchanged(String command) implements CommandWritten {}

    /**
     * Not written: its item moved since it was judged, at places the command writes or its rule
     * read, and the owner account decides.
     *
     * @param command the command's id
     * @param places the places, as {@link Written.Conflict} names them
     * @param items the ids of the items that moved, which may be others than the one the command
     *     writes, as the story a moved issue leaves; none when the store cannot tell them
     */
    record Conflict(String command, List<String> places, List<String> items)
            implements CommandWritten {

        /** Checks the places as a conflict of one command alone checks them. */
        public Conflict {
            places = new Written.Conflict(places).places();
            items = List.copyOf(items);
        }

        /**
         * A conflict that names no item that moved.
         *
         * @param command the command's id
         * @param places the places, as {@link Written.Conflict} names them
         */
        public Conflict(final String command, final List<String> places) {
            this(command, places, List.of());
        }
    }

    /**
     * Written in part: one of its steps failed, and the board read after shows what stands.
     *
     * @param command the command's id
     * @param why the failure of the step that failed
     * @param created what a create made before that step, or null when it made nothing or the store
     *     cannot name it
     */
    record Partly(String command, RuntimeException why, CommandOutcome.@Nullable Created created)
            implements CommandWritten {

        /**
         * A command written in part that made nothing to name.
         *
         * @param command the command's id
         * @param why the failure of the step that failed
         */
        public Partly(final String command, final RuntimeException why) {
            this(command, why, null);
        }
    }

    /**
     * Not written, for certain.
     *
     * @param command the command's id
     * @param why the refusal or failure
     */
    record Failed(String command, RuntimeException why) implements CommandWritten {}

    /**
     * Sent, and no answer came: it may stand or not, and it is never sent again unseen.
     *
     * @param command the command's id
     * @param why the failure of the call that carried it
     * @param lookedUp whether the tracker's side looked the write up to the end and still cannot
     *     tell; it is then never sent again by the planner itself
     * @param matches the issues or comments that lookup found that may be the write's, as the
     *     tracker names them
     * @param left the version the tracker answered the command's item at after the write, when it
     *     answered the item without what the command writes; null otherwise
     */
    record Unknown(
            String command,
            RuntimeException why,
            boolean lookedUp,
            List<String> matches,
            @Nullable Version left)
            implements CommandWritten {

        /** Copies the matches. */
        public Unknown {
            matches = List.copyOf(matches);
        }

        /**
         * A command whose answer was lost, looked up by nobody yet.
         *
         * @param command the command's id
         * @param why the failure of the call that carried it
         */
        public Unknown(final String command, final RuntimeException why) {
            this(command, why, false, List.of(), null);
        }
    }

    /**
     * Not sent, since a command it depends on, or the call before it, did not stand.
     *
     * @param command the command's id
     * @param why what kept it from being sent, such as the tracker's limit with its wait, or null
     *     when only a command beside it did not stand
     */
    record NotSent(String command, @Nullable RuntimeException why) implements CommandWritten {

        /**
         * A command not sent for no reason of its own.
         *
         * @param command the command's id
         */
        public NotSent(final String command) {
            this(command, null);
        }
    }

    /**
     * Whether the command stands as it would have written it.
     *
     * @return true when it was written or stood so already
     */
    default boolean stands() {
        return this instanceof Done || this instanceof Unchanged;
    }
}
