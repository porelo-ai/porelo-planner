package org.fuin.porelo.planner.store.git;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.Set;

/**
 * The planner's own settings in the planning repository, the file {@code planner.yml} beside {@code
 * project.yml}: which tracker keeps the project's stories and issues. Porelo's {@code project.yml}
 * carries no setting of the planner.
 */
public final class PlannerFile {

    /** The file, at the root of the project's own repository. */
    public static final String FILE = "planner.yml";

    /** The keys the file may name. */
    private static final Set<String> KEYS = Set.of("tracker");

    /** The keys an adapter tracker names, each of them. */
    private static final Set<String> ADAPTER_KEYS = Set.of("kind", "adapter", "board");

    private PlannerFile() {}

    /**
     * The tracker the file names under {@code tracker}, which keeps the project's stories and
     * issues.
     *
     * @param kind the tracker's kind: {@code adapter} for a board an installed adapter's issues
     *     service serves, or {@code local} for a directory on the person's computer
     * @param adapter the adapter whose issues service serves the board, as Porelo names its
     *     adapters; empty unless the kind is {@code adapter}
     * @param board the board's https address, the scope the adapter's issues service reads; empty
     *     unless the kind is {@code adapter}
     */
    public record Tracker(String kind, String adapter, String board) {

        /** The kind of a tracker that is a directory on the person's computer. */
        public static final String LOCAL = "local";

        /** The kind of a tracker an adapter's issues service serves. */
        public static final String ADAPTER = "adapter";

        private static final java.util.regex.Pattern KIND =
                java.util.regex.Pattern.compile("[a-z][a-z0-9-]{0,19}");

        /** The longest board address, the bound of a scope in the issues service. */
        private static final int MOST_BOARD = 256;

        /** Checks the kind, and the adapter and board of an adapter tracker. */
        public Tracker {
            known(kind);
            if (ADAPTER.equals(kind)) {
                if (!KIND.matcher(adapter).matches()) {
                    throw new IllegalArgumentException(
                            FILE + " tracker: adapter must be a lower-case name");
                }
                if (!httpsAddress(board)) {
                    throw new IllegalArgumentException(
                            FILE + " tracker: board must be an https address");
                }
            } else if (!adapter.isEmpty() || !board.isEmpty()) {
                throw new IllegalArgumentException(
                        FILE + " tracker: only an adapter tracker names an adapter and a board");
            }
        }

        private static boolean httpsAddress(final String text) {
            if (text.isEmpty() || text.length() > MOST_BOARD) {
                return false;
            }
            try {
                final java.net.URI address = new java.net.URI(text);
                return "https".equals(address.getScheme())
                        && address.getHost() != null
                        && address.getRawUserInfo() == null
                        && address.getRawQuery() == null
                        && address.getRawFragment() == null;
            } catch (final java.net.URISyntaxException e) {
                return false;
            }
        }

        /**
         * Refuses a kind the planner keeps no store for, naming it and the kinds there are, so a
         * project of a removed or misspelled kind never opens on another tracker.
         *
         * @param kind the kind the file names
         * @throws IllegalArgumentException when the kind is no lower-case name or neither {@code
         *     adapter} nor {@code local}
         */
        static void known(final String kind) {
            if (!KIND.matcher(kind).matches()) {
                throw new IllegalArgumentException(
                        FILE + " tracker: kind must be a lower-case name");
            }
            if (!ADAPTER.equals(kind) && !LOCAL.equals(kind)) {
                // The kind is a short lower-case name here, so it is shown as it stands.
                throw new IllegalArgumentException(
                        FILE
                                + " tracker: unknown kind '"
                                + kind
                                + "'; the trackers are adapter and local");
            }
        }
    }

    /**
     * Reads the tracker the file names: a mapping of {@code kind: adapter} with its {@code adapter}
     * and {@code board}, or of {@code kind: local} alone. A key the file does not know is refused
     * by its name, never passed over.
     *
     * @param text the file's text
     * @return the tracker, or empty when the file names none or is empty or comments alone
     * @throws IllegalArgumentException when the text is no YAML mapping, names a key the file does
     *     not know, or its tracker is of an unknown kind or has another shape
     */
    public static Optional<Tracker> tracker(final String text) {
        if (text.lines().allMatch(line -> line.isBlank() || line.strip().startsWith("#"))) {
            // An empty file, or one of comments alone, holds no setting.
            return Optional.empty();
        }
        final JsonNode settings = Project.yaml(text, FILE);
        settings.fieldNames()
                .forEachRemaining(
                        key -> {
                            if (!KEYS.contains(key)) {
                                throw new IllegalArgumentException(
                                        FILE + ": unknown key '" + Central.shown(key) + "'");
                            }
                        });
        final JsonNode tracker = settings.get("tracker");
        if (tracker == null) {
            return Optional.empty();
        }
        final String where = FILE + " tracker";
        if (tracker.isObject() && Tracker.LOCAL.equals(tracker.path("kind").asText())) {
            // A local tracker names no path, so no machine's place enters the planning repository.
            if (tracker.size() != 1) {
                throw new IllegalArgumentException(
                        where + ": a local tracker names its kind alone");
            }
            return Optional.of(new Tracker(Tracker.LOCAL, "", ""));
        }
        if (tracker.isObject() && tracker.path("kind").isTextual()) {
            // The kind is judged before the shape, so a kind with no store says so whatever else
            // the mapping holds.
            Tracker.known(tracker.path("kind").asText());
        }
        if (tracker.isObject() && Tracker.ADAPTER.equals(tracker.path("kind").asText())) {
            final String form = "an adapter tracker names kind, adapter and board";
            tracker.fieldNames()
                    .forEachRemaining(
                            key -> {
                                if (!ADAPTER_KEYS.contains(key)) {
                                    throw new IllegalArgumentException(
                                            where
                                                    + ": unknown key '"
                                                    + Central.shown(key)
                                                    + "'; "
                                                    + form);
                                }
                            });
            if (tracker.size() != ADAPTER_KEYS.size()) {
                throw new IllegalArgumentException(where + ": " + form);
            }
            return Optional.of(
                    new Tracker(
                            Tracker.ADAPTER,
                            Project.string(tracker, "adapter", where),
                            Project.string(tracker, "board", where)));
        }
        // Every kind there is was read above, so what is left names no kind the file can have.
        throw new IllegalArgumentException(where + ": expected a mapping that names its kind");
    }
}
