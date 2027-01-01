package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.OutboxStates.need;
import static org.fuin.porelo.planner.app.OutboxStates.number;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.jspecify.annotations.Nullable;

/**
 * A stage's result of one issue, with the stage's figures, as the plain values the outbox keeps. A
 * value it does not know is left out of what it reads, so the outbox's check, which writes what it
 * read again and compares, refuses a file that holds one.
 */
final class ResultValues {

    private static final String KIND = "kind";
    private static final String FROM = "from";
    private static final String TO = "to";
    private static final String REASON = "reason";
    private static final String PLAN = "plan";
    private static final String SIZE = "size";
    private static final String SIZE_WHY = "sizeWhy";
    private static final String ESTIMATE = "estimate";

    /** Opens the name of a line to be checked, its place behind it. */
    private static final String CHECK = "check:";

    /** Opens the name of a finding, its place behind it. */
    private static final String FINDING = "finding:";

    /** The mark that counts the stage once. */
    private static final String STAGE = "stage";

    private static final String STAGE_KIND = "stage.kind";
    private static final String STAGE_RESULT = "stage.result";
    private static final String ACTOR = "stage.actor";
    private static final String MODEL = "stage.model";
    private static final String EFFORT = "stage.effort";
    private static final String MINUTES = "stage.minutes";
    private static final String VM_MINUTES = "stage.vmMinutes";

    /** Opens the name of a count of tokens, its model and kind behind it. */
    private static final String TOKENS = "stage.tokens:";

    /** Opens the name of a part the result writes over, as it stood when it was judged. */
    private static final String STOOD = "stood:";

    private ResultValues() {}

    /**
     * Writes a result of one issue as values.
     *
     * @param result the result
     * @param stage the stage's figures, or null for none
     * @param stood how the parts it writes over stood when it was judged
     * @return the values by their names
     */
    static Map<String, String> of(
            final StageResult result,
            final @Nullable StageEntry stage,
            final Map<String, String> stood) {
        final Map<String, String> values = new LinkedHashMap<>();
        values.put(KIND, result.kind().name());
        for (final StageResult.Verdict verdict : result.verdicts()) {
            values.put(FROM, verdict.from());
            values.put(TO, verdict.to());
            put(values, REASON, verdict.reason());
        }
        for (final StageResult.ForIssue issue : result.issues()) {
            values.put(FROM, issue.from());
            values.put(TO, issue.to());
            put(values, PLAN, issue.plan());
            values.put(SIZE, issue.size());
            values.put(SIZE_WHY, issue.sizeWhy());
            put(values, ESTIMATE, issue.estimateMinutes());
            lines(values, CHECK, issue.toBeChecked());
            lines(values, FINDING, issue.findings());
        }
        if (stage != null) {
            values.put(STAGE, stage.key());
            values.put(STAGE_KIND, stage.stage());
            values.put(STAGE_RESULT, stage.result());
            values.put(ACTOR, stage.actor());
            put(values, MODEL, stage.model());
            put(values, EFFORT, stage.effort());
            values.put(MINUTES, Double.toString(stage.minutes()));
            values.put(VM_MINUTES, Double.toString(stage.vmMinutes()));
            stage.tokens().forEach((kind, count) -> values.put(TOKENS + kind, count.toString()));
        }
        stood.forEach((part, value) -> values.put(STOOD + part, value));
        return values;
    }

    /**
     * Reads how the parts a result writes over stood when it was judged.
     *
     * @param values the values
     * @return the parts by their names, none when none were kept
     */
    static Map<String, String> stood(final Map<String, String> values) {
        final Map<String, String> stood = new LinkedHashMap<>();
        values.forEach(
                (name, value) -> {
                    if (name.startsWith(STOOD)) {
                        stood.put(name.substring(STOOD.length()), value);
                    }
                });
        return stood;
    }

    /**
     * Reads the state a result gives its issue.
     *
     * @param issue the issue's id
     * @param values the values
     * @return the state by the issue's id, none when the values name none
     */
    static Map<String, String> gives(final String issue, final Map<String, String> values) {
        final @Nullable String to = values.get(TO);
        return to == null ? Map.of() : Map.of(issue, to);
    }

    /**
     * Reads a result from its values.
     *
     * @param issue the issue's id
     * @param values the values
     * @return the result
     * @throws IllegalArgumentException for values that are no result
     */
    static StageResult result(final String issue, final Map<String, String> values) {
        final StageResult.Kind kind = StageResult.Kind.valueOf(need(values, KIND));
        if (kind == StageResult.Kind.READINESS) {
            return new StageResult(
                    kind,
                    List.of(),
                    List.of(
                            new StageResult.Verdict(
                                    issue,
                                    need(values, FROM),
                                    need(values, TO),
                                    values.get(REASON))));
        }
        return new StageResult(
                kind,
                List.of(
                        new StageResult.ForIssue(
                                issue,
                                need(values, FROM),
                                need(values, TO),
                                values.get(PLAN),
                                need(values, SIZE),
                                need(values, SIZE_WHY),
                                number(values.get(ESTIMATE)),
                                lines(values, CHECK),
                                lines(values, FINDING))));
    }

    /**
     * Reads the stage's figures from a result's values.
     *
     * @param values the values
     * @return the figures, or null when none are kept
     * @throws IllegalArgumentException for values that are no stage's figures
     */
    static @Nullable StageEntry stage(final Map<String, String> values) {
        final String key = values.get(STAGE);
        if (key == null) {
            return null;
        }
        final Map<String, Long> tokens = new LinkedHashMap<>();
        values.forEach(
                (name, count) -> {
                    if (name.startsWith(TOKENS)) {
                        tokens.put(name.substring(TOKENS.length()), Long.valueOf(count));
                    }
                });
        return new StageEntry(
                key,
                need(values, STAGE_KIND),
                need(values, STAGE_RESULT),
                need(values, ACTOR),
                values.get(MODEL),
                values.get(EFFORT),
                Double.parseDouble(need(values, MINUTES)),
                Double.parseDouble(need(values, VM_MINUTES)),
                tokens);
    }

    private static void put(
            final Map<String, String> values, final String name, final @Nullable Object value) {
        if (value != null) {
            values.put(name, value.toString());
        }
    }

    private static void lines(
            final Map<String, String> values, final String name, final List<String> lines) {
        for (int at = 0; at < lines.size(); at++) {
            values.put(name + at, lines.get(at));
        }
    }

    private static List<String> lines(final Map<String, String> values, final String name) {
        final List<String> lines = new ArrayList<>();
        for (String line = values.get(name + 0);
                line != null;
                line = values.get(name + lines.size())) {
            lines.add(line);
        }
        return lines;
    }
}
