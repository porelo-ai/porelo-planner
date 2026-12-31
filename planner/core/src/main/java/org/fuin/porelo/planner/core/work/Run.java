package org.fuin.porelo.planner.core.work;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkProposal;
import org.jspecify.annotations.Nullable;

/**
 * One story's accepted order, task bindings and retained reading state, where each issue's work
 * waits, by the issue's id, and the offers a read of a kept place or a freed issue's made, by their
 * ids: those follow no end, so no reply to a task's event names them. It also names the issues of
 * the story its Start held back from the building work by a blocker or a wait not done, each until
 * its own building work is offered. A plan's run also keeps the board's issues each of those waited
 * for, and those an issue comes after in its own task, by the issue's id, since the planner removes
 * a blocker's link once the blocker is done, and which of those it saw done, so one sent back holds
 * its issue again and one a person took off holds it no more. It names the plan it belongs to, set
 * when its order made it; a run without the homeserver belongs to none. It names the one issue its
 * Start named, where the Start named exactly one; a run of a story's work names none. It keeps the
 * end of the latest release it saw in its stock when a Start was sent, so a run whose keys are used
 * up is told from one never released, also after a restart. A run whose working state's rule asks
 * for the story's analysis or estimate names the analysis it made and keeps the planner's own move
 * of its issues to that state, each with the state it came from, until the acceptance moved them on
 * or they were moved back; any other run names none. A run whose Start failed keeps that, with the
 * run it replaced, until what it moved is back.
 */
public record Run(
        String id,
        @Nullable String plan,
        String story,
        String to,
        String mode,
        String comment,
        String coordinator,
        int readingRounds,
        List<WorkProposal.IssueRounds> issueReadingRounds,
        List<WorkProposal.Repository> repositories,
        String since,
        List<Offer> offers,
        Map<String, NextStep.Progress> issues,
        boolean stopped,
        boolean halted,
        @Nullable PendingSave pending,
        Map<String, IssuePlace> places,
        List<String> placeOffers,
        List<String> heldBack,
        Map<String, List<String>> waitedFor,
        List<String> seenDone,
        @Nullable String issue,
        @Nullable String lastReleaseEnd,
        @Nullable String analysis,
        @Nullable Claim taken,
        @Nullable FailedStart failed) {
    /** Makes each published run a snapshot rather than a shared mutable object. */
    public Run {
        issueReadingRounds = List.copyOf(issueReadingRounds);
        repositories = List.copyOf(repositories);
        offers = List.copyOf(offers);
        issues = Map.copyOf(issues);
        places = Map.copyOf(places);
        placeOffers = List.copyOf(placeOffers);
        heldBack = List.copyOf(heldBack);
        final Map<String, List<String>> blockers = new HashMap<>();
        waitedFor.forEach((held, by) -> blockers.put(held, List.copyOf(by)));
        waitedFor = Map.copyOf(blockers);
        seenDone = List.copyOf(seenDone);
    }

    /** A run that names no analysis. */
    public Run(
            final String id,
            final @Nullable String plan,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack,
            final Map<String, List<String>> waitedFor,
            final List<String> seenDone,
            final @Nullable String issue,
            final @Nullable String lastReleaseEnd) {
        this(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                seenDone,
                issue,
                lastReleaseEnd,
                null,
                null,
                null);
    }

    /**
     * Whether the run works an issue of no story, or holds it back: such a run is keyed by its
     * issue, and a story is never one of its own issues, so this needs no board.
     *
     * @return true for a run of an issue of no story
     */
    public boolean ofNoStory() {
        return issues.containsKey(story) || heldBack.contains(story);
    }

    /** A run whose analysis moved nothing that is still open. */
    public Run(
            final String id,
            final @Nullable String plan,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack,
            final Map<String, List<String>> waitedFor,
            final List<String> seenDone,
            final @Nullable String issue,
            final @Nullable String lastReleaseEnd,
            final @Nullable String analysis) {
        this(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                seenDone,
                issue,
                lastReleaseEnd,
                analysis,
                null,
                null);
    }

    /** A run of a story's work, or one whose Start named more than one issue. */
    public Run(
            final String id,
            final @Nullable String plan,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack,
            final Map<String, List<String>> waitedFor,
            final List<String> seenDone) {
        this(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                seenDone,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * A run as before, with the end of the latest release seen in its stock.
     *
     * @param end the end, an ISO-8601 instant, or null for none seen
     * @return the run with it
     */
    public Run withLastReleaseEnd(final @Nullable String end) {
        return new Run(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                seenDone,
                issue,
                end,
                analysis,
                taken,
                failed);
    }

    /**
     * The one issue the run's work is for: the one its Start named, while it holds back no other.
     *
     * @return the issue's id, or null for the work of a story
     */
    public @Nullable String issueAlone() {
        final String named = issue;
        return named != null && heldBack.stream().allMatch(named::equals) ? named : null;
    }

    /** A run that saw none of the issues its held issues waited for done. */
    public Run(
            final String id,
            final @Nullable String plan,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack,
            final Map<String, List<String>> waitedFor) {
        this(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                List.of());
    }

    /** A run whose held issues waited for no issue it knows of. */
    public Run(
            final String id,
            final @Nullable String plan,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack) {
        this(
                id,
                plan,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                Map.of());
    }

    /** A run of no plan, as one without the homeserver is. */
    public Run(
            final String id,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers,
            final List<String> heldBack) {
        this(
                id,
                null,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack);
    }

    /** A run of no plan that holds no issue back. */
    public Run(
            final String id,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places,
            final List<String> placeOffers) {
        this(
                id,
                null,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                List.of());
    }

    /** A run of no plan no read of a kept place offered anything in. */
    public Run(
            final String id,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending,
            final Map<String, IssuePlace> places) {
        this(
                id,
                null,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                places,
                List.of(),
                List.of());
    }

    /** A run of no plan keeping no issue's place. */
    public Run(
            final String id,
            final String story,
            final String to,
            final String mode,
            final String comment,
            final String coordinator,
            final int readingRounds,
            final List<WorkProposal.IssueRounds> issueReadingRounds,
            final List<WorkProposal.Repository> repositories,
            final String since,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues,
            final boolean stopped,
            final boolean halted,
            final @Nullable PendingSave pending) {
        this(
                id,
                null,
                story,
                to,
                mode,
                comment,
                coordinator,
                readingRounds,
                issueReadingRounds,
                repositories,
                since,
                offers,
                issues,
                stopped,
                halted,
                pending,
                Map.of(),
                List.of(),
                List.of());
    }
}
