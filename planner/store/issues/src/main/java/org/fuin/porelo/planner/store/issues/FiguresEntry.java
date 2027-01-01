package org.fuin.porelo.planner.store.issues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.store.RunFigures;
import org.jspecify.annotations.Nullable;

/**
 * What an issue keeps of one run's figures: what was added to its number fields and the fields as
 * they stood before, so the same run is never added twice and a write cut off is finished.
 *
 * @param task the task, joined with its first start
 * @param run which run of the task
 * @param minutes the minutes added, or null when they were not known
 * @param tokens the new tokens added, or null when they were not known
 * @param taskTokens the task's new tokens over all its runs so far, or null when not known; the
 *     next run adds only what is new since
 * @param base the fields before
 */
public record FiguresEntry(
        String task,
        int run,
        @Nullable Double minutes,
        @Nullable Long tokens,
        @Nullable Long taskTokens,
        Base base) {

    /** The number fields a run adds to. */
    static final List<String> FIELDS =
            List.of(FieldNames.MINUTES, FieldNames.TOKENS, FieldNames.STAGES);

    private static final Set<String> NAMES =
            Set.of("task", "run", "minutes", "tokens", "taskTokens", "base");

    private static final Set<String> BASE_NAMES = Set.of("minutes", "tokens", "stages");

    /**
     * An issue's number fields as they stood before a run was added to them.
     *
     * @param minutes the field Minutes
     * @param tokens the field Tokens
     * @param stages the field Stages
     */
    public record Base(double minutes, double tokens, double stages) {

        /** Refuses a value the fields never hold. */
        public Base {
            if (!IssueMapping.inBounds(FieldNames.MINUTES, minutes)
                    || !IssueMapping.inBounds(FieldNames.TOKENS, tokens)
                    || !IssueMapping.inBounds(FieldNames.STAGES, stages)) {
                throw new IllegalArgumentException("The fields before a run lie in their bounds");
            }
        }

        double of(final String field) {
            return switch (field) {
                case FieldNames.MINUTES -> minutes;
                case FieldNames.TOKENS -> tokens;
                case FieldNames.STAGES -> stages;
                default -> throw new IllegalArgumentException(field);
            };
        }
    }

    /** Refuses values no run has. */
    public FiguresEntry {
        // The run's own rules hold for what is kept of it.
        Objects.requireNonNull(new RunFigures(task, run, minutes, 0, 1, taskTokens));
        if ((tokens == null) != (taskTokens == null)
                || tokens != null && (tokens < 0 || tokens > RunFigures.MOST_TOKENS)) {
            throw new IllegalArgumentException("A run adds tokens where its task's are known");
        }
    }

    /**
     * What the run adds to a field.
     *
     * @param field one of {@link #FIELDS}
     * @return the figure, 0 for one not known
     */
    double figure(final String field) {
        return switch (field) {
            case FieldNames.MINUTES -> minutes == null ? 0 : minutes;
            case FieldNames.TOKENS -> tokens == null ? 0 : tokens;
            case FieldNames.STAGES -> 1;
            default -> throw new IllegalArgumentException(field);
        };
    }

    /**
     * Tells whether the entry is of the run given.
     *
     * @param figures a run's figures
     * @return true for the same run of the same task
     */
    boolean of(final RunFigures figures) {
        return task.equals(figures.task()) && run == figures.run();
    }

    /**
     * Writes the entry as its JSON object.
     *
     * @return the object
     */
    public ObjectNode json() {
        final ObjectNode node = CommentBlock.object();
        node.put("task", task);
        node.put("run", run);
        node.put("minutes", minutes);
        node.put("tokens", tokens);
        node.put("taskTokens", taskTokens);
        final ObjectNode before = node.putObject("base");
        before.put("minutes", base.minutes());
        before.put("tokens", (long) base.tokens());
        before.put("stages", (long) base.stages());
        return node;
    }

    /**
     * Reads an entry's JSON object.
     *
     * @param node the object
     * @return the entry
     * @throws IllegalArgumentException when it holds a field or a value an entry cannot have
     */
    public static FiguresEntry read(final JsonNode node) {
        final JsonNode before = node.path("base");
        if (!names(node).equals(NAMES)
                || !names(before).equals(BASE_NAMES)
                || !node.get("task").isTextual()
                || !node.get("run").isIntegralNumber()
                || !node.get("run").canConvertToInt()) {
            throw new IllegalArgumentException("it holds other fields than a run's figures");
        }
        final JsonNode minutes = node.get("minutes");
        return new FiguresEntry(
                node.get("task").asText(),
                node.get("run").asInt(),
                minutes.isNull() ? null : Double.valueOf(number(minutes)),
                whole(node.get("tokens")),
                whole(node.get("taskTokens")),
                new Base(
                        number(before.get("minutes")),
                        number(before.get("tokens")),
                        number(before.get("stages"))));
    }

    private static Set<String> names(final JsonNode node) {
        final Set<String> names = new HashSet<>();
        node.properties().forEach(field -> names.add(field.getKey()));
        return names;
    }

    private static double number(final JsonNode node) {
        if (!node.isNumber()) {
            throw new IllegalArgumentException("a figure is no number");
        }
        return node.asDouble();
    }

    private static @Nullable Long whole(final JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new IllegalArgumentException("a count of tokens is no whole number");
        }
        return node.asLong();
    }
}
