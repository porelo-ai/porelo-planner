package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What became of a command group: every command written, one refused with those before it written
 * and those after it unsent, or the whole group held unsent.
 */
public sealed interface CommandOutcome
        permits CommandOutcome.Done, CommandOutcome.Refused, CommandOutcome.Held {

    /**
     * Every command written.
     *
     * @param board the board after the last command, or null when the store could not answer one
     *     after every command was written: then read the board again
     * @param created what each create made, by the create's command id
     * @param storyLeft whether the tracker did not write the state of a story after its issues
     */
    record Done(@Nullable Board board, Map<String, Created> created, boolean storyLeft)
            implements CommandOutcome {

        /**
         * A group that left no story's state behind.
         *
         * @param board the board after the group, or null
         * @param created what each create made, by the command's id
         */
        public Done(final @Nullable Board board, final Map<String, Created> created) {
            this(board, created, false);
        }

        /** Copies the creates. */
        public Done {
            created = Map.copyOf(created);
        }
    }

    /**
     * One command refused, the first of the group that does not stand: the commands written, each
     * valid on its own version, and every other command that does not stand, held by the refusal or
     * by its own and never written silently.
     *
     * @param refused the command refused
     * @param cause the refusal or failure, as the store's call threw it, an {@link Error} included
     * @param mayHaveWritten false only when the store refused the command before writing any of it;
     *     otherwise part or all of it may stand at the store, and it is never sent again unseen
     * @param done the commands written, in order
     * @param unsent the other commands that do not stand, in order: refused on their own, or not
     *     sent
     * @param created what each create among those written made, by the create's command id
     */
    record Refused(
            Command refused,
            Throwable cause,
            boolean mayHaveWritten,
            List<Command> done,
            List<Command> unsent,
            Map<String, Created> created)
            implements CommandOutcome {

        /** Copies the lists and the creates. */
        public Refused {
            done = List.copyOf(done);
            unsent = List.copyOf(unsent);
            created = Map.copyOf(created);
        }

        /**
         * A refusal of a group that made nothing.
         *
         * @param refused the command refused
         * @param cause what the store's call threw
         * @param mayHaveWritten whether the refused command may have written
         * @param done the commands written before it, in order
         * @param unsent the commands after it, in order
         */
        public Refused(
                final Command refused,
                final Throwable cause,
                final boolean mayHaveWritten,
                final List<Command> done,
                final List<Command> unsent) {
            this(refused, cause, mayHaveWritten, done, unsent, Map.of());
        }

        /**
         * Tells from the cause whether the refused command may have written.
         *
         * @param refused the command refused
         * @param cause what the store's call threw
         * @param done the commands written before it, in order
         * @param unsent the commands after it, in order
         */
        public Refused(
                final Command refused,
                final Throwable cause,
                final List<Command> done,
                final List<Command> unsent) {
            this(refused, cause, !StoreException.refusedBeforeWriting(cause), done, unsent);
        }
    }

    /**
     * The group held for the owner account, the rest of it unsent, such as when the project stayed
     * busy or the outbox could not be written; the commands before stand.
     *
     * @param done the commands written before it was held, in order; empty for none
     * @param unsent the group's commands not written, in order
     * @param why one sentence why
     * @param mayHaveWritten whether anything of the group may stand at the store or may still be
     *     sent by the outbox: true when a command was written, or when the outbox could not keep
     *     how a command went
     * @param created what each create among those written made, by the create's command id
     * @param until when the planner sends the unsent commands itself, for a group the tracker
     *     turned away for its rate limit; null for any other group held
     */
    record Held(
            List<Command> done,
            List<Command> unsent,
            String why,
            boolean mayHaveWritten,
            Map<String, Created> created,
            @Nullable Instant until)
            implements CommandOutcome {

        /**
         * Copies the commands and the creates; written out, since a compact constructor's
         * parameters lose the time's nullness in the class file other modules compile against.
         *
         * @param done the commands written before it was held, in order; empty for none
         * @param unsent the group's commands not written, in order
         * @param why one sentence why
         * @param mayHaveWritten whether anything of the group may stand or may still be sent
         * @param created what each create among those written made, by the create's command id
         * @param until when the planner sends the unsent commands itself, or null
         */
        public Held(
                final List<Command> done,
                final List<Command> unsent,
                final String why,
                final boolean mayHaveWritten,
                final Map<String, Created> created,
                final @Nullable Instant until) {
            this.done = List.copyOf(done);
            this.unsent = List.copyOf(unsent);
            this.why = why;
            this.mayHaveWritten = mayHaveWritten;
            this.created = Map.copyOf(created);
            this.until = until;
        }

        /**
         * A group held for the owner account.
         *
         * @param done the commands written before it was held, in order; empty for none
         * @param unsent the group's commands not written, in order
         * @param why one sentence why
         * @param mayHaveWritten whether anything of the group may stand or may still be sent
         * @param created what each create among those written made, by the create's command id
         */
        public Held(
                final List<Command> done,
                final List<Command> unsent,
                final String why,
                final boolean mayHaveWritten,
                final Map<String, Created> created) {
            this(done, unsent, why, mayHaveWritten, created, null);
        }

        /**
         * A group held that made nothing.
         *
         * @param done the commands written before it was held, in order; empty for none
         * @param unsent the group's commands not written, in order
         * @param why one sentence why
         * @param mayHaveWritten whether anything of the group may stand or may still be sent
         */
        public Held(
                final List<Command> done,
                final List<Command> unsent,
                final String why,
                final boolean mayHaveWritten) {
            this(done, unsent, why, mayHaveWritten, Map.of());
        }

        /**
         * A group held with what it wrote known: it may have written only the commands done.
         *
         * @param done the commands written before it was held, in order; empty for none
         * @param unsent the group's commands not written, in order
         * @param why one sentence why
         */
        public Held(final List<Command> done, final List<Command> unsent, final String why) {
            this(done, unsent, why, !done.isEmpty());
        }
    }

    /**
     * What a create made.
     *
     * @param item the new issue's or story's id
     * @param issues the issues made with a story, in order; empty for an issue
     */
    record Created(String item, List<String> issues) {

        /** Copies the issues. */
        public Created {
            issues = List.copyOf(issues);
        }
    }
}
