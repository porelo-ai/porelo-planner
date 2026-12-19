package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * What a batch of moves would do and what it can do harm by, answered before it is saved, so a
 * person confirms exactly what the save then writes.
 *
 * @param revision the board's revision the preview was read at
 * @param moves the batch, in the order sent
 * @param issues every issue the batch moves, each once
 * @param stories every story the batch moves
 * @param warnings what the batch can do harm by; empty when it is saved without asking
 * @param targets every item the batch changes with the version it stands at, by id, sorted; the
 *     save checks exactly these
 */
public record MovePreview(
        String revision,
        List<Moves.Move> moves,
        List<MovedIssue> issues,
        List<MovedStory> stories,
        List<Warning> warnings,
        Map<String, String> targets) {

    /**
     * A story's move carries along issues in a working state or of another repository, or finishes
     * issues with it.
     */
    public static final String ISSUES_ALONG = "ISSUES_ALONG";

    /** A move forward past waiting states into an open one. */
    public static final String SKIPS_STATES = "SKIPS_STATES";

    /** Copies the lists and the targets, keeping the targets sorted. */
    public MovePreview {
        moves = List.copyOf(moves);
        issues = List.copyOf(issues);
        stories = List.copyOf(stories);
        warnings = List.copyOf(warnings);
        targets = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(targets));
    }

    /**
     * The preview's targets as the versions a caller who saw it sends back with the save.
     *
     * @return each target with the version it stood at
     */
    public Basis basis() {
        return basis(targets);
    }

    /**
     * Targets with their versions as a basis.
     *
     * @param targets each target's id with its version
     * @return the same as a basis
     */
    static Basis basis(final Map<String, String> targets) {
        Basis basis = Basis.none();
        for (final Map.Entry<String, String> target : targets.entrySet()) {
            basis =
                    basis.with(
                            target.getKey(),
                            new org.fuin.porelo.planner.store.Version(target.getValue()));
        }
        return basis;
    }

    /**
     * Answers each target with the version the board holds of it; a target the board does not hold
     * as one item gets none, so a save sent back with these versions is refused for it.
     *
     * @param board the board the targets were found on
     * @param targets the targets' ids
     * @return each target the board holds once, with its version, by id
     */
    public static Map<String, String> versions(final Board board, final Set<String> targets) {
        final Map<String, String> versions = new java.util.TreeMap<>();
        final BoardIndex index = BoardIndex.of(board);
        for (final String id : targets) {
            final List<String> held = new ArrayList<>();
            index.issues(id).forEach(item -> held.add(item.version().value()));
            index.storiesById(id).forEach(item -> held.add(item.version().value()));
            board.unlisted().stream()
                    .filter(item -> item.id().equals(id))
                    .forEach(item -> held.add(item.version().value()));
            if (held.size() == 1) {
                versions.put(id, held.getFirst());
            }
        }
        return versions;
    }

    /**
     * An issue a batch moves, or one a warning names.
     *
     * @param id the issue's id
     * @param repository the repository that holds it
     * @param from its state now
     * @param to its state after the batch
     */
    public record MovedIssue(String id, String repository, String from, String to) {}

    /**
     * A story a batch moves.
     *
     * @param id the story's id
     * @param from the state it shows now
     * @param to the state it is moved to
     */
    public record MovedStory(String id, String from, String to) {}

    /**
     * One harm a batch can do.
     *
     * @param kind one of the kinds named by this class's constants
     * @param item the story or issue it is about
     * @param from the item's state now
     * @param to the state the batch moves it to, or empty when the batch does not move it
     * @param issues the issues it names, with their states now and after the batch
     * @param skipped the waiting states a move forward passes
     */
    public record Warning(
            String kind,
            String item,
            String from,
            String to,
            List<MovedIssue> issues,
            List<String> skipped) {

        /** Copies the lists. */
        public Warning {
            issues = List.copyOf(issues);
            skipped = List.copyOf(skipped);
        }
    }

    /**
     * A run with tasks at work over items a batch touches.
     *
     * @param story the run's story
     * @param run the run's id
     * @param tasks each task at work
     * @param offers each offer not yet started, which the run's stop voids
     */
    public record Owned(String story, String run, List<String> tasks, List<String> offers) {

        /** Copies the lists. */
        public Owned {
            tasks = List.copyOf(tasks);
            offers = List.copyOf(offers);
        }
    }

    /** Answers the runs whose tasks at work own what a batch touches. */
    @FunctionalInterface
    public interface Running {

        /**
         * Answers the runs with tasks at work over the issues or the stories given.
         *
         * @param issues the issues the batch touches
         * @param stories the stories the batch moves or moves an issue of
         * @return each such run, once
         */
        List<Owned> over(Set<String> issues, Set<String> stories);
    }

    static MovePreview of(final Board board, final List<Moves.Move> moves, final Moves.Plan plan) {
        final Map<String, String> after = plan.states();
        final List<MovedIssue> issues = new ArrayList<>();
        for (final String id : plan.planned().moved()) {
            issues.add(moved(board, id, after));
        }
        final List<MovedStory> stories = new ArrayList<>();
        final Set<String> ownMoves = new HashSet<>();
        for (final Moves.Move move : moves) {
            if (move.story()) {
                stories.add(new MovedStory(move.id(), storyState(board, move.id()), move.to()));
            } else {
                ownMoves.add(move.id());
            }
        }
        final List<Warning> warnings = new ArrayList<>();
        final String own =
                board.repositories().isEmpty() ? "" : board.repositories().getFirst().name();
        final Set<String> working = Set.copyOf(board.workflow().working());
        for (final Map.Entry<String, List<String>> carried : plan.along().entrySet()) {
            // Each issue a story's finish takes along is settled and its file deleted, so all are
            // named.
            final boolean finishes = Moves.completed(board.workflow(), to(moves, carried.getKey()));
            final List<MovedIssue> along =
                    carried.getValue().stream()
                            // An issue's own move in the batch wins, so it was asked for.
                            .filter(id -> !ownMoves.contains(id))
                            .map(id -> moved(board, id, after))
                            .filter(
                                    issue ->
                                            finishes
                                                    || !issue.repository().equals(own)
                                                    || working.contains(issue.from()))
                            .toList();
            if (!along.isEmpty()) {
                final String story = carried.getKey();
                warnings.add(
                        new Warning(
                                ISSUES_ALONG,
                                story,
                                storyState(board, story),
                                to(moves, story),
                                along,
                                List.of()));
            }
        }
        for (final Moves.Move move : moves) {
            final String from =
                    move.story()
                            ? storyState(board, move.id())
                            : board.issue(move.id()).map(Issue::state).orElse("");
            final List<String> skipped = skipped(board.workflow(), working, from, move.to());
            if (!skipped.isEmpty()) {
                warnings.add(
                        new Warning(SKIPS_STATES, move.id(), from, move.to(), List.of(), skipped));
            }
        }
        return new MovePreview(
                board.revision().value(),
                moves,
                issues,
                stories,
                warnings,
                versions(board, Targets.of(board, Operation.MoveBatch.of(moves, plan.planned()))));
    }

    /**
     * Answers the digest over what this preview showed and where its save goes: the project's
     * repository and branch, the batch, every target with its version, the issues and stories it
     * moves with their states and the warnings; never the board's revision nor what works on the
     * items, so a change elsewhere on the board or of a run leaves it as it was.
     *
     * @param repository the project's own repository, as the planner was given it
     * @param branch its branch, or null for the remote's default
     * @return a SHA-256 as 64 lower-case hexadecimal characters
     */
    public String digest(final String repository, final @Nullable String branch) {
        return digest(repository, branch, LaidBoard.NONE);
    }

    /**
     * Answers the digest as {@link #digest(String, String)} does, each target's version as the
     * board laid names it for a digest: a version the window's own saves write is covered as
     * theirs, so one of them landing between the preview and its save leaves the digest as it was.
     *
     * @param repository the project's own repository, as the planner was given it
     * @param branch its branch, or null for the remote's default
     * @param laid names the version the digest covers of each target
     * @return a SHA-256 as 64 lower-case hexadecimal characters
     */
    public String digest(
            final String repository, final @Nullable String branch, final LaidBoard laid) {
        final Digest digest = new Digest();
        digest.add("porelo-planner move preview 2");
        digest.add(repository);
        digest.add(branch == null ? "\u0000" : branch);
        digest.count(moves.size());
        for (final Moves.Move move : moves) {
            digest.add(move.story() ? "story" : "issue");
            digest.add(move.id());
            digest.add(move.to());
        }
        digest.count(targets.size());
        targets.forEach(
                (id, version) -> {
                    digest.add(id);
                    digest.add(laid.version(id, version));
                });
        digest.count(issues.size());
        issues.forEach(digest::issue);
        digest.count(stories.size());
        for (final MovedStory story : stories) {
            digest.add(story.id());
            digest.add(story.from());
            digest.add(story.to());
        }
        warnings(digest, warnings);
        return digest.hex();
    }

    /** Adds each warning to a digest, every field of it. */
    static void warnings(final Digest digest, final List<Warning> warnings) {
        digest.count(warnings.size());
        for (final Warning warning : warnings) {
            digest.add(warning.kind());
            digest.add(warning.item());
            digest.add(warning.from());
            digest.add(warning.to());
            digest.count(warning.issues().size());
            warning.issues().forEach(digest::issue);
            digest.list(warning.skipped());
        }
    }

    /** The waiting states a move forward into an open state passes; none for any other move. */
    private static List<String> skipped(
            final Workflow workflow,
            final Set<String> working,
            final String from,
            final String to) {
        final int start = workflow.states().indexOf(from);
        final int end = workflow.states().indexOf(to);
        // A closed target can be moved back at any time, so passing states on the way is no harm.
        if (start < 0 || end <= start + 1 || workflow.closed().contains(to)) {
            return List.of();
        }
        return workflow.states().subList(start + 1, end).stream()
                .filter(state -> !working.contains(state) && !workflow.closed().contains(state))
                .toList();
    }

    private static MovedIssue moved(
            final Board board, final String id, final Map<String, String> after) {
        final Issue issue = board.issue(id).orElseThrow();
        return new MovedIssue(
                id, issue.repository(), issue.state(), after.getOrDefault(id, issue.state()));
    }

    static String storyState(final Board board, final String id) {
        return board.story(id).map(Story::state).orElse("");
    }

    static String to(final List<Moves.Move> moves, final String story) {
        return moves.stream()
                .filter(move -> move.story() && move.id().equals(story))
                .map(Moves.Move::to)
                .findFirst()
                .orElse("");
    }

    /** Feeds length-prefixed fields to SHA-256, so no two different previews read alike. */
    static final class Digest {

        private final MessageDigest sha;

        Digest() {
            try {
                sha = MessageDigest.getInstance("SHA-256");
            } catch (final NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is missing from the runtime", e);
            }
        }

        void add(final String value) {
            final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            count(bytes.length);
            sha.update(bytes);
        }

        void count(final int value) {
            sha.update(
                    new byte[] {
                        (byte) (value >>> 24),
                        (byte) (value >>> 16),
                        (byte) (value >>> 8),
                        (byte) value
                    });
        }

        void list(final List<String> values) {
            count(values.size());
            values.forEach(this::add);
        }

        void issue(final MovedIssue issue) {
            add(issue.id());
            add(issue.repository());
            add(issue.from());
            add(issue.to());
        }

        String hex() {
            return HexFormat.of().formatHex(sha.digest());
        }
    }
}
