package org.fuin.porelo.planner.core.work;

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
 * its own building work is offered.
 */
public record Run(
        String id,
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
        List<String> heldBack) {
    /** Makes each published run a snapshot rather than a shared mutable object. */
    public Run {
        issueReadingRounds = List.copyOf(issueReadingRounds);
        repositories = List.copyOf(repositories);
        offers = List.copyOf(offers);
        issues = Map.copyOf(issues);
        places = Map.copyOf(places);
        placeOffers = List.copyOf(placeOffers);
        heldBack = List.copyOf(heldBack);
    }

    /** A run that holds no issue back. */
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

    /** A run no read of a kept place offered anything in. */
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
                List.of());
    }

    /** A run keeping no issue's place. */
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
                List.of());
    }
}
