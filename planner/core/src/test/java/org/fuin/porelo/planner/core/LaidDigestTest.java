package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Version;
import org.junit.jupiter.api.Test;

/**
 * A preview's digest is judged on the board with the window's own saves laid on it: one of them
 * landing between the preview and its save changes no digest, while another writer's change still
 * does.
 */
class LaidDigestTest extends WorkRunSupport {

    private static final String REPOSITORY = "https://example.org/own.git";

    private static final List<Moves.Move> MOVES = List.of(new Moves.Move(false, "AA1", "Review"));

    /**
     * The window's saves as the planner keeps them: the items a pending save writes, and the
     * version each written save of the window left; such a version is covered as the window's own.
     */
    private static final class WindowSaves implements LaidBoard {

        final Set<String> pending = new HashSet<>();

        final Map<String, String> left = new HashMap<>();

        @Override
        public Board apply(final Board board) {
            return board;
        }

        @Override
        public String version(final String item, final String version) {
            return pending.contains(item) || version.equals(left.get(item)) ? "own" : version;
        }

        /** The window's pending save of an item lands, leaving the version the store reads. */
        void landed(final String item, final String version) {
            pending.remove(item);
            left.put(item, Version.of(version).value());
        }
    }

    @Test
    void theWindowsOwnSaveLandingBetweenPreviewAndSaveDoesNotChangeThePreview() {
        // Harm: the person's second move is refused as PreviewChanged only because the person's
        // own first move was written while the second's preview stood open.
        final Fixture f = new Fixture();
        f.store.current = versioned(NextStepTest.board("Backlog", "Backlog"), "AA1", "v1");
        final WindowSaves saves = new WindowSaves();
        saves.pending.add("AA1");
        final MovePreview preview = f.run.itemSaves().batches().preview(MOVES, saves);
        final String digest = preview.digest(REPOSITORY, null, saves);

        f.store.current = versioned(f.store.current, "AA1", "v2");
        saves.landed("AA1", "v2");

        final String saved =
                f.run.itemSaves()
                        .batches()
                        .moves(
                                MOVES,
                                // The versions the window saw with its own save's lifted, as the
                                // queue's seenBy answers them.
                                Basis.of(f.store.board()),
                                digest,
                                REPOSITORY,
                                null,
                                saves,
                                (board, held) -> {
                                    throw new AssertionError("a move that changes nothing");
                                },
                                runs -> "saved");

        assertThat(saved).as("the save goes on").isEqualTo("saved");
    }

    @Test
    void anotherWritersChangeBetweenPreviewAndSaveStillChangesThePreview() {
        // Harm: a change by someone else is hidden behind the window's own save, and the person's
        // confirmation counts for a board they were never shown.
        final Fixture f = new Fixture();
        f.store.current = versioned(NextStepTest.board("Backlog", "Backlog"), "AA1", "v1");
        final WindowSaves saves = new WindowSaves();
        saves.pending.add("AA1");
        final MovePreview preview = f.run.itemSaves().batches().preview(MOVES, saves);
        final String digest = preview.digest(REPOSITORY, null, saves);
        f.store.current = versioned(f.store.current, "AA1", "v2");
        saves.landed("AA1", "v2");

        // Another writer changes the item after the window's own save landed.
        f.store.current = versioned(f.store.current, "AA1", "v3");
        final var saved = new java.util.concurrent.atomic.AtomicBoolean();

        final Throwable refused =
                catchThrowable(
                        () ->
                                f.run.itemSaves()
                                        .batches()
                                        .moves(
                                                MOVES,
                                                // The versions as they stand, so only the digest
                                                // judges.
                                                Basis.of(f.store.board()),
                                                digest,
                                                REPOSITORY,
                                                null,
                                                saves,
                                                (board, held) -> {
                                                    throw new AssertionError(
                                                            "a move that changes nothing");
                                                },
                                                runs -> saved.getAndSet(true)));

        assertThat(conflictOf(refused)).as("refused").isEqualTo("PreviewChanged");
        assertThat(saved).as("nothing reaches the store").isFalse();
    }

    /** The board with the issue given at another version, as its store reads it. */
    private static Board versioned(final Board board, final String id, final String version) {
        final List<Issue> issues =
                board.issues().stream()
                        .map(
                                issue ->
                                        issue.id().equals(id)
                                                ? issue.withVersion(Version.of(version))
                                                : issue)
                        .toList();
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                issues,
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted());
    }
}
