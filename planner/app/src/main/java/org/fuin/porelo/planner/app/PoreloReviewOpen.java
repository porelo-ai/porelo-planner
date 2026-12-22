package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.common.PlaceUnreadable;
import org.fuin.porelo.contracts.daemon.gate.GateClient;
import org.fuin.porelo.contracts.daemon.gate.OpenPoint;
import org.fuin.porelo.contracts.daemon.gate.Operation;
import org.fuin.porelo.contracts.daemon.gate.ReviewOpenAnswer;
import org.fuin.porelo.contracts.daemon.gate.ReviewOpenRequest;
import org.fuin.porelo.contracts.http.ContractException;
import org.fuin.porelo.planner.app.porelo.DaemonWords;
import org.fuin.porelo.planner.core.PlaceReviews;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * What is open at a run's place, asked of porelod and each value checked before any of it is used.
 */
public final class PoreloReviewOpen implements PlaceReviews {

    /** How long one answer of porelod may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /**
     * The errors that say nothing of the place, by name: an error comes without its type where a
     * parameter is missing, and the call's own two always do.
     */
    private static final Set<String> OF_NO_PLACE =
            Set.of("Failed", "NotAllowed", "InvalidParameter", "MethodNotFound", "NoSuchProject");

    /** A name as Porelo's contract gives one, such as why an answer is incomplete. */
    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("[A-Z][A-Za-z]{0,63}");

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloReviewOpen(final PoreloCalls calls) {
        this.calls = calls;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException when the project is no repository name, or a pull request is
     *     asked about without the task, a caller's error and not Porelo's
     */
    @Override
    public ReviewOpen open(
            final String project, final RunPlace place, final @Nullable String task) {
        Ids.name(project);
        if (place.gatePush() == null && task == null) {
            throw new IllegalArgumentException("A pull request is read with its task");
        }
        try {
            final ReviewOpenRequest request =
                    new ReviewOpenRequest(project, DaemonWords.place(place), task);
            return parse(
                    calls.call(
                            Operation.REVIEW_OPEN,
                            LIMIT,
                            (porelod, limits) ->
                                    new GateClient(porelod).reviewOpen(request, limits)));
        } catch (final PoreloCalls.Refusal refused) {
            throw refusal(refused);
        }
    }

    /** A refusal of Porelo's own by its name, its reason a name too; any other is no answer. */
    private static Unanswered refusal(final PoreloCalls.Refusal refused) {
        final ContractException answer = refused.answer();
        if (!NAME.matcher(refused.error()).matches() || OF_NO_PLACE.contains(refused.error())) {
            return refused;
        }
        final String reason =
                answer instanceof PlaceUnreadable unreadable ? unreadable.reason() : null;
        if (reason != null && !NAME.matcher(reason).matches()) {
            return refused("reason", "is no name");
        }
        return new PlaceReviews.Refused(refused.error(), reason);
    }

    static ReviewOpen parse(final ReviewOpenAnswer answer) {
        final List<ReviewOpen.Point> points = new ArrayList<>();
        for (int i = 0; i < answer.points().size(); i++) {
            points.add(point(answer.points().get(i), "points[" + i + "]"));
        }
        final ReviewOpen.Decision named;
        try {
            named = ReviewOpen.Decision.valueOf(answer.decision());
        } catch (final IllegalArgumentException ex) {
            throw refused("decision", "is none of " + List.of(ReviewOpen.Decision.values()));
        }
        final String since = answer.decisionSince();
        final String reason = answer.reason();
        if (reason != null && !NAME.matcher(reason).matches()) {
            // Only Porelo's name for why an answer is incomplete is taken, never free text.
            throw refused("reason", "is no name of Porelo's");
        }
        try {
            return new ReviewOpen(
                    answer.head(),
                    named,
                    answer.mergedCommit(),
                    answer.mergedHead(),
                    since == null ? null : utc(since, "decisionSince"),
                    points,
                    count(answer.findings(), "findings"),
                    count(answer.held(), "held"),
                    answer.complete(),
                    reason,
                    answer.version(),
                    answer.pullRequest());
        } catch (final IllegalArgumentException ex) {
            throw new Unanswered(
                    "Porelo's answer of what is open cannot be one: " + ex.getMessage(), ex);
        }
    }

    private static ReviewOpen.Point point(final OpenPoint point, final String path) {
        final Long line = point.line();
        if (line != null && (line < 1 || line > Integer.MAX_VALUE)) {
            throw refused(path + ".line", "is no line number");
        }
        try {
            return new ReviewOpen.Point(
                    point.thread(),
                    point.path(),
                    line == null ? null : line.intValue(),
                    point.lastBy(),
                    utc(point.lastAt(), path + ".lastAt"));
        } catch (final IllegalArgumentException ex) {
            throw refused(path, "cannot be an open point: " + ex.getMessage());
        }
    }

    private static int count(final long value, final String path) {
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw refused(path, "is no whole number of at least zero");
        }
        return (int) value;
    }

    private static Instant utc(final String value, final String path) {
        // Instant.parse also takes an offset, which the contract does not allow.
        if (!value.endsWith("Z")) {
            throw refused(path, "is no UTC instant ending in Z");
        }
        try {
            return Instant.parse(value);
        } catch (final DateTimeParseException ex) {
            throw refused(path, "is no UTC instant ending in Z");
        }
    }

    private static Unanswered refused(final String path, final String what) {
        return new Unanswered(
                "Porelo's answer of what is open"
                        + (path.isEmpty() ? "" : " field " + path)
                        + " "
                        + what);
    }
}
