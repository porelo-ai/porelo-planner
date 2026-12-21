package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanResult;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.store.PlanResults;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Strict result JSON through trees, so persistence needs no reflective native binding. */
final class PlanResultCodec {

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();

    /** Encodes the retained result as one line. */
    byte[] bytes(final PlanResult result) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("id", result.id());
        node.put("start", result.start().toString());
        node.put("end", result.end().toString());
        node.putObject("reason")
                .put("code", result.reason().code())
                .put("text", result.reason().text());
        node.put("modelVersion", result.modelVersion());
        node.put("factor", result.factor());
        node.put("kind", result.kind().name());
        final var items = node.putArray("items");
        for (final PlanResult.Item item : result.items()) {
            final ObjectNode one = items.addObject();
            one.put("id", item.id());
            one.put("joined", item.joined().toString());
            if (item.planned() != null) {
                one.put("planned", item.planned().toString());
            }
            if (item.reached() != null) {
                one.put("reached", item.reached().toString());
            }
            if (item.estimatedMinutes() != null) {
                one.put("estimatedMinutes", item.estimatedMinutes().doubleValue());
            }
        }
        return JSON.writeValueAsBytes(node);
    }

    /** Validates every retained field; a damaged line is never skipped. */
    PlanResult result(final byte[] bytes) {
        try {
            final JsonNode node = JSON.readTree(bytes);
            final String id = text(node, "id");
            if (!org.fuin.porelo.planner.core.work.PlanIds.valid(id)) {
                throw new IllegalArgumentException("Invalid result plan id");
            }
            final JsonNode rows = node.required("items");
            if (!rows.isArray()) {
                throw new IllegalArgumentException("Result items must be an array");
            }
            final List<PlanResult.Item> items = new ArrayList<>();
            for (final JsonNode row : rows) {
                final JsonNode givenMinutes = row.get("estimatedMinutes");
                final JsonNode minutes =
                        givenMinutes == null || givenMinutes.isNull() ? null : givenMinutes;
                if (minutes != null
                        && (!minutes.isNumber()
                                || !Double.isFinite(minutes.doubleValue())
                                || minutes.doubleValue() < 0)) {
                    throw new IllegalArgumentException("Invalid result estimate");
                }
                items.add(
                        new PlanResult.Item(
                                text(row, "id"),
                                instant(row, "joined"),
                                optional(row, "planned"),
                                optional(row, "reached"),
                                minutes == null ? null : minutes.doubleValue()));
            }
            final JsonNode factor = node.required("factor");
            final JsonNode model = node.required("modelVersion");
            if (!factor.isNumber()
                    || !model.isIntegralNumber()
                    || !model.canConvertToInt()
                    || model.intValue() < 1) {
                throw new IllegalArgumentException("Invalid result model or factor");
            }
            final JsonNode reason = node.required("reason");
            return new PlanResult(
                    id,
                    instant(node, "start"),
                    instant(node, "end"),
                    new Reason(text(reason, "code"), text(reason, "text")),
                    model.intValue(),
                    factor.doubleValue(),
                    PlanResult.Kind.valueOf(text(node, "kind")),
                    items);
        } catch (final RuntimeException failed) {
            throw new IllegalArgumentException(
                    "A plan result cannot be read: " + failed.getMessage(), failed);
        }
    }

    /** The result's validated identity and retention order. */
    PlanResults.Key key(final byte[] bytes) {
        final PlanResult result = result(bytes);
        return new PlanResults.Key(result.id(), result.end());
    }

    /**
     * What a plan's journal keeps its result by: the plan's events and file as {@link
     * PlanFileCodec} writes them, the results opened only when a result is due.
     */
    PlanJournal.Results journal(final Supplier<PlanResults> results) {
        final PlanFileCodec plans = new PlanFileCodec();
        return new PlanJournal.Results() {
            @Override
            public boolean ends(final PlanStore.Line line) {
                return plans.event(line.line()).kind() == EventKind.PLAN_ENDED;
            }

            @Override
            public void keep(final byte[] plan) {
                PlanResultCodec.this.keep(plans.file(plan).plan(), results.get());
            }
        };
    }

    /** Keeps an ended plan once, also when a restart found its ending already folded. */
    void keep(final Plan plan, final PlanResults results) {
        final PlanResult result = PlanResult.of(plan);
        if (result != null) {
            // Validate all lines before deciding that this plan was already kept.
            final List<PlanResult> prior = results.results().stream().map(this::result).toList();
            if (prior.stream().noneMatch(each -> each.id().equals(result.id()))) {
                results.keep(bytes(result));
            }
        }
    }

    private static String text(final JsonNode node, final String name) {
        final JsonNode value = node.required(name);
        if (!value.isString() || value.stringValue().isBlank()) {
            throw new IllegalArgumentException("A result names a nonempty " + name);
        }
        return value.stringValue();
    }

    private static Instant instant(final JsonNode node, final String name) {
        return Instant.parse(text(node, name));
    }

    private static @Nullable Instant optional(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : instant(node, name);
    }
}
