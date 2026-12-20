package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.PlaceReviews;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * What is open at a run's place, read by running Porelo's executable's {@code review open} command
 * and checking every member of its answer before any of it is used.
 */
public final class PoreloReviewOpen implements PlaceReviews {

    /** How long one run of Porelo may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Refusals that say nothing of the place. */
    private static final Set<String> OTHER = Set.of("Failed", "NotAllowed", "NoSuchProject");

    /** A name as Porelo's contract gives one, such as why an answer is incomplete. */
    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("[A-Z][A-Za-z]{0,63}");

    private static final ObjectMapper JSON = new ObjectMapper();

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
            return parse(calls.call("ReviewOpen", asked(project, place, task), LIMIT));
        } catch (final PoreloCalls.Refusal refused) {
            throw refusal(refused);
        }
    }

    /** The call's parameters; the one place they are named. */
    static Map<String, Object> asked(
            final String project, final RunPlace place, final @Nullable String task) {
        final Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("project", project);
        final Map<String, Object> at = new LinkedHashMap<>();
        final RunPlace.GatePush gate = place.gatePush();
        if (gate != null) {
            final Map<String, Object> push = new LinkedHashMap<>();
            if (gate.repository() != null) {
                push.put("repository", gate.repository());
            }
            push.put("name", gate.name());
            at.put("gatePush", push);
        } else if (place.pullRequest() != null) {
            at.put("pullRequest", place.pullRequest());
        } else {
            at.put("ownPullRequest", true);
        }
        asked.put("place", at);
        if (task != null) {
            asked.put("task", task);
        }
        return asked;
    }

    /** A refusal of Porelo's own by its name, its reason a name too; any other is no answer. */
    private static Unanswered refusal(final PoreloCalls.Refusal refused) {
        if (!NAME.matcher(refused.error()).matches() || OTHER.contains(refused.error())) {
            return refused;
        }
        final Object reason =
                "PlaceUnreadable".equals(refused.error())
                        ? refused.parameters().get("reason")
                        : null;
        if (reason != null && !(reason instanceof String said && NAME.matcher(said).matches())) {
            return refused("reason", "is no name");
        }
        return new PlaceReviews.Refused(refused.error(), (String) reason);
    }

    static ReviewOpen parse(final Map<String, Object> answer) {
        final JsonNode root = JSON.valueToTree(answer);
        final List<ReviewOpen.Point> points = new ArrayList<>();
        final JsonNode listed = present(root, "points", "points");
        if (!listed.isArray()) {
            throw refused("points", "is no array");
        }
        for (int i = 0; i < listed.size(); i++) {
            points.add(point(listed.get(i), "points[" + i + "]"));
        }
        final String decision = text(root, "decision", "decision");
        final ReviewOpen.Decision named;
        try {
            named = ReviewOpen.Decision.valueOf(decision);
        } catch (final IllegalArgumentException ex) {
            throw refused("decision", "is none of " + List.of(ReviewOpen.Decision.values()));
        }
        final JsonNode complete = present(root, "complete", "complete");
        if (!complete.isBoolean()) {
            throw refused("complete", "is no boolean");
        }
        // Who rejected a push decides nothing here: the decision does; it is only held to be text.
        textOrNull(root, "rejectedBy", "rejectedBy");
        final String since = textOrNull(root, "decisionSince", "decisionSince");
        final String reason = textOrNull(root, "reason", "reason");
        if (reason != null && !NAME.matcher(reason).matches()) {
            // Only Porelo's name for why an answer is incomplete is taken, never free text.
            throw refused("reason", "is no name of Porelo's");
        }
        try {
            return new ReviewOpen(
                    textOrNull(root, "head", "head"),
                    named,
                    textOrNull(root, "mergedCommit", "mergedCommit"),
                    textOrNull(root, "mergedHead", "mergedHead"),
                    since == null ? null : utc(since, "decisionSince"),
                    points,
                    count(root, "findings", "findings"),
                    count(root, "held", "held"),
                    complete.booleanValue(),
                    reason,
                    text(root, "version", "version"),
                    textOrNull(root, "pullRequest", "pullRequest"));
        } catch (final IllegalArgumentException ex) {
            throw new Unanswered(
                    "Porelo's answer of what is open cannot be one: " + ex.getMessage(), ex);
        }
    }

    private static ReviewOpen.Point point(final JsonNode point, final String path) {
        if (!point.isObject()) {
            throw refused(path, "is no object");
        }
        final JsonNode line = point.get("line");
        Integer at = null;
        if (line != null && !line.isNull()) {
            if (!line.isIntegralNumber() || !line.canConvertToInt() || line.intValue() < 1) {
                throw refused(path + ".line", "is no line number");
            }
            at = line.intValue();
        }
        try {
            return new ReviewOpen.Point(
                    text(point, "thread", path + ".thread"),
                    textOrNull(point, "path", path + ".path"),
                    at,
                    text(point, "lastBy", path + ".lastBy"),
                    utc(text(point, "lastAt", path + ".lastAt"), path + ".lastAt"));
        } catch (final IllegalArgumentException ex) {
            throw refused(path, "cannot be an open point: " + ex.getMessage());
        }
    }

    private static JsonNode present(final JsonNode object, final String name, final String path) {
        final JsonNode value = object.get(name);
        if (value == null) {
            throw refused(path, "is missing");
        }
        return value;
    }

    private static String text(final JsonNode object, final String name, final String path) {
        final JsonNode value = present(object, name, path);
        if (!value.isTextual()) {
            throw refused(path, "is no string");
        }
        return value.textValue();
    }

    private static @Nullable String textOrNull(
            final JsonNode object, final String name, final String path) {
        final JsonNode value = object.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw refused(path, "is neither absent nor a string");
        }
        return value.textValue();
    }

    private static int count(final JsonNode object, final String name, final String path) {
        final JsonNode value = present(object, name, path);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw refused(path, "is no whole number of at least zero");
        }
        return value.intValue();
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
