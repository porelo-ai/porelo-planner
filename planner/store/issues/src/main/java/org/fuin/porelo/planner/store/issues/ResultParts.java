package org.fuin.porelo.planner.store.issues;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StageResult;
import org.jspecify.annotations.Nullable;

/**
 * The parts of an issue a stage's result writes over: sections of its body, its size and its
 * estimate. A part that reads neither as it stood when the result was judged nor as the result
 * writes it is a person's.
 */
public final class ResultParts {

    private static final String SIZE = "Size";

    private static final String ESTIMATE = "Estimate";

    /** What stands for a section of a body whose sections could not be told apart. */
    private static final String UNCLEAR = "unclear";

    /** The sections a result may write, by the name a person is told. */
    private static final Map<String, BodySections.Part> SECTIONS = sections();

    private ResultParts() {}

    private static Map<String, BodySections.Part> sections() {
        final Map<String, BodySections.Part> sections = new LinkedHashMap<>();
        sections.put("Why this size", BodySections.Part.WHY_THIS_SIZE);
        sections.put("Plan", BodySections.Part.PLAN);
        sections.put("To be checked", BodySections.Part.TO_BE_CHECKED);
        sections.put("Findings", BodySections.Part.FINDINGS);
        return sections;
    }

    /**
     * Tells how the parts stand: a digest of each section, the value of each field, empty for one
     * the issue has not.
     *
     * @param issue the issue as the result is judged on it
     * @return the parts by their names
     */
    public static Map<String, String> stood(final Issue issue) {
        final Map<String, String> stood = new LinkedHashMap<>();
        final @Nullable BodySections body = read(issue.text());
        SECTIONS.forEach(
                (name, part) ->
                        stood.put(
                                name, body == null ? UNCLEAR : digest(body.part(part).orElse(""))));
        stood.put(SIZE, size(issue));
        stood.put(ESTIMATE, estimate(issue.estimate()));
        return stood;
    }

    /**
     * Names the parts a result would write over a person's.
     *
     * @param now the issue as it stands
     * @param result the result
     * @param stood the parts as {@link #stood} told them when the result was judged; empty when
     *     nothing is known, which names none
     * @return the parts' names, none when the result may be written
     */
    public static List<String> taken(
            final Issue now, final StageResult result, final Map<String, String> stood) {
        final List<String> taken = new ArrayList<>();
        if (stood.isEmpty()) {
            return taken;
        }
        for (final StageResult.ForIssue given : result.issues()) {
            if (!given.id().equals(now.id())) {
                continue;
            }
            final @Nullable BodySections body = read(now.text());
            final @Nullable BodySections written =
                    body == null ? null : written(body, result, given);
            if (body != null && written != null) {
                SECTIONS.forEach(
                        (name, part) -> {
                            final String stands = body.part(part).orElse("");
                            if (!stands.equals(written.part(part).orElse(""))
                                    && !digest(stands).equals(stood.get(name))) {
                                taken.add(name);
                            }
                        });
            }
            if (!size(now).equals(given.size()) && !size(now).equals(stood.get(SIZE))) {
                taken.add(SIZE);
            }
            final Integer minutes = given.estimateMinutes();
            final String estimate = estimate(now.estimate());
            if (minutes != null
                    && !estimate.equals(estimate(minutes.doubleValue()))
                    && !estimate.equals(stood.get(ESTIMATE))) {
                taken.add(ESTIMATE);
            }
        }
        return taken;
    }

    /** The body, or null when its sections cannot be told apart, so no result is written there. */
    private static @Nullable BodySections read(final String text) {
        final BodySections body = BodySections.read(text);
        return body.ambiguity().isPresent() ? null : body;
    }

    /** The body with the result, or null when it cannot hold it, which the save itself refuses. */
    private static @Nullable BodySections written(
            final BodySections body, final StageResult result, final StageResult.ForIssue given) {
        try {
            return body.withResult(result.kind(), given);
        } catch (final IllegalArgumentException refused) {
            return null;
        }
    }

    private static String size(final Issue issue) {
        final String size = issue.size();
        return size == null ? "" : size;
    }

    private static String estimate(final @Nullable Double minutes) {
        return minutes == null
                ? ""
                : BigDecimal.valueOf(minutes).stripTrailingZeros().toPlainString();
    }

    private static String digest(final String text) {
        if (text.isEmpty()) {
            return "";
        }
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
