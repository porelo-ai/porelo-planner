package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;

/**
 * One read of the tracker\'s board: the board the window sees, the items it was mapped from, and
 * what it was read with; a write is checked against it.
 *
 * @param board the board
 * @param items every item read, by its Porelo id
 * @param config what it was read with, the field and option ids included
 * @param raw every project item as the tracker gave it, by its node id in the tracker's order;
 *     empty when the snapshot was not read from the tracker's item list, so it is never read again
 *     in part
 * @param fieldFaults the faults of the project's fields and of its repositories' issue lists, which
 *     a read in part keeps
 * @param fieldNames the fields' names by their ids
 * @param restFieldIds the fields' numeric ids by their ids, which the tracker's REST item list
 *     takes to name the fields whose values it gives; empty when they were not read
 * @param waits the issues the items' issues are blocked by that are no items of the project, by
 *     their node ids, each with its state as last read
 * @param parents the parents of the items' issues that are no items of the project, by their node
 *     ids, each with whether it is archived as last read
 * @param unlisted the open issues of the project's repositories as their lists last gave them,
 *     before those that are items of the project are left out; empty when none were read
 * @param tokens the tracker's change tokens of the reads this board and these lists come from,
 *     never of a later read, so a snapshot never vouches for what it lacks
 */
public record Snapshot(
        Board board,
        Map<String, ItemView> items,
        ProjectConfig config,
        Map<String, BoardModel.ProjectItem> raw,
        List<String> fieldFaults,
        Map<String, String> fieldNames,
        Map<String, Long> restFieldIds,
        Map<String, Waited> waits,
        Map<String, Boolean> parents,
        List<Unlisted> unlisted,
        Tokens tokens) {

    /**
     * The tracker's change tokens a board was read with, each handed back unread to ask what
     * changed since.
     *
     * @param board the token of the board's whole read, or null for none
     * @param lists each repository's token of its list of open issues off the board, by repository
     */
    public record Tokens(@Nullable String board, Map<String, String> lists) {

        /** No token: the next look reads whole. */
        public static final Tokens NONE = new Tokens(null, Map.of());

        /** Copies the lists' tokens, keeping their order. */
        public Tokens {
            lists = Collections.unmodifiableMap(new LinkedHashMap<>(lists));
        }
    }

    /**
     * Makes a snapshot without change tokens.
     *
     * @param board the board
     * @param items every item read, by its Porelo id
     * @param config what it was read with
     * @param raw every project item as the tracker gave it, by its node id in the tracker's order
     * @param fieldFaults the faults of the project's fields and of its repositories' issue lists
     * @param fieldNames the fields' names by their ids
     * @param restFieldIds the fields' numeric ids by their ids
     * @param waits the issues the items' issues are blocked by that are no items of the project
     * @param unlisted the open issues of the project's repositories as their lists last gave them
     */
    public Snapshot(
            final Board board,
            final Map<String, ItemView> items,
            final ProjectConfig config,
            final Map<String, BoardModel.ProjectItem> raw,
            final List<String> fieldFaults,
            final Map<String, String> fieldNames,
            final Map<String, Long> restFieldIds,
            final Map<String, Waited> waits,
            final List<Unlisted> unlisted) {
        this(
                board,
                items,
                config,
                raw,
                fieldFaults,
                fieldNames,
                restFieldIds,
                waits,
                Map.of(),
                unlisted,
                Tokens.NONE);
    }

    /**
     * This snapshot with the change tokens given.
     *
     * @param given the tokens
     * @return the snapshot
     */
    public Snapshot withTokens(final Tokens given) {
        return new Snapshot(
                board,
                items,
                config,
                raw,
                fieldFaults,
                fieldNames,
                restFieldIds,
                waits,
                parents,
                unlisted,
                given);
    }

    /**
     * An open issue of one of the project's repositories, as the repository's list gave it.
     *
     * @param nodeId its node id
     * @param repository the project's repository whose list gave it
     * @param mention how a commit message names it so that the tracker finds it
     * @param link where a person reads it, as the tracker names it
     * @param title its title
     * @param type the name of its issue type, or null when it has none
     * @param author the login of the account that opened it, or null when none of a login's form
     *     was given
     * @param authorAssociation how that account stands to the repository, or null when none known
     *     was given
     * @param created when it was made, or null where the tracker told no time
     */
    public record Unlisted(
            String nodeId,
            String repository,
            String mention,
            URI link,
            String title,
            @Nullable String type,
            @Nullable String author,
            @Nullable String authorAssociation,
            @Nullable Instant created) {

        /**
         * An issue whose tracker told no time it was made.
         *
         * @param nodeId its node id
         * @param repository the project's repository whose list gave it
         * @param mention how a commit message names it so that the tracker finds it
         * @param link where a person reads it, as the tracker names it
         * @param title its title
         * @param type the name of its issue type, or null when it has none
         * @param author the login of the account that opened it, or null
         * @param authorAssociation how that account stands to the repository, or null
         */
        public Unlisted(
                final String nodeId,
                final String repository,
                final String mention,
                final URI link,
                final String title,
                final @Nullable String type,
                final @Nullable String author,
                final @Nullable String authorAssociation) {
            this(nodeId, repository, mention, link, title, type, author, authorAssociation, null);
        }

        /**
         * An issue whose author is not known.
         *
         * @param nodeId its node id
         * @param repository the project's repository whose list gave it
         * @param mention how a commit message names it so that the tracker finds it
         * @param link where a person reads it, as the tracker names it
         * @param title its title
         * @param type the name of its issue type, or null when it has none
         */
        public Unlisted(
                final String nodeId,
                final String repository,
                final String mention,
                final URI link,
                final String title,
                final @Nullable String type) {
            this(nodeId, repository, mention, link, title, type, null, null);
        }
    }

    /**
     * Copies the maps, keeping their order; the items and views a board was mapped with, which no
     * one changes, are kept as they are.
     */
    public Snapshot {
        items =
                items instanceof LaidItems.ViewsById
                        ? items
                        : Collections.unmodifiableMap(new LinkedHashMap<>(items));
        raw =
                raw instanceof LaidItems
                        ? raw
                        : Collections.unmodifiableMap(new LinkedHashMap<>(raw));
        fieldFaults = List.copyOf(fieldFaults);
        fieldNames = Collections.unmodifiableMap(new LinkedHashMap<>(fieldNames));
        restFieldIds = Collections.unmodifiableMap(new LinkedHashMap<>(restFieldIds));
        waits = Collections.unmodifiableMap(new LinkedHashMap<>(waits));
        parents = Map.copyOf(parents);
        unlisted = List.copyOf(unlisted);
        java.util.Objects.requireNonNull(tokens, "tokens");
    }

    /**
     * Makes a snapshot whose items' issues wait on no issue outside the project.
     *
     * @param board the board
     * @param items every item read, by its Porelo id
     * @param config what it was read with
     * @param raw every project item as the tracker gave it, by its node id in the tracker's order
     * @param fieldFaults the faults of the project's fields
     * @param fieldNames the fields' names by their ids
     * @param restFieldIds the fields' numeric ids by their ids
     */
    public Snapshot(
            final Board board,
            final Map<String, ItemView> items,
            final ProjectConfig config,
            final Map<String, BoardModel.ProjectItem> raw,
            final List<String> fieldFaults,
            final Map<String, String> fieldNames,
            final Map<String, Long> restFieldIds) {
        this(board, items, config, raw, fieldFaults, fieldNames, restFieldIds, Map.of(), List.of());
    }

    /**
     * Makes a snapshot read without the fields' numeric ids.
     *
     * @param board the board
     * @param items every item read, by its Porelo id
     * @param config what it was read with
     * @param raw every project item as the tracker gave it, by its node id in the tracker's order
     * @param fieldFaults the faults of the project's fields
     * @param fieldNames the fields' names by their ids
     */
    public Snapshot(
            final Board board,
            final Map<String, ItemView> items,
            final ProjectConfig config,
            final Map<String, BoardModel.ProjectItem> raw,
            final List<String> fieldFaults,
            final Map<String, String> fieldNames) {
        this(board, items, config, raw, fieldFaults, fieldNames, Map.of());
    }

    /**
     * Makes a snapshot that is never read again in part.
     *
     * @param board the board
     * @param items every item read, by its Porelo id
     * @param config what it was read with
     */
    public Snapshot(
            final Board board, final Map<String, ItemView> items, final ProjectConfig config) {
        this(board, items, config, Map.of(), List.of(), Map.of(), Map.of());
    }
}
