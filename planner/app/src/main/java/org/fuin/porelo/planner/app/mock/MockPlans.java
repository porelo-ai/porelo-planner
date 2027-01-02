package org.fuin.porelo.planner.app.mock;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.planner.Plan;
import org.fuin.porelo.contracts.planner.PlansList;
import org.fuin.porelo.planner.app.FixedPlans;
import org.fuin.porelo.planner.app.PlanChanges;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The mock mode's fixed plans, their times moved so that their round started 90 minutes before the
 * read. A native image fixes its beans when it is built, so this one always stands and answers only
 * in the mock mode.
 */
@Component
public class MockPlans implements FixedPlans {

    /** The plan of a project, its times counted from {@link #START}. */
    public static final String PLAN = "mock/plan.json";

    /** The five plans of the two open projects, their times counted from {@link #START}. */
    public static final String PLANS = "mock/plans.json";

    /** The start of the round, which a read moves to 90 minutes before its own time. */
    private static final Instant START = Instant.parse("2026-01-01T14:00:00Z");

    /** The plan {@link #plan} answers, whose name a rename changes in the list too. */
    private static final String PLAN_ID = "mock-plan";

    private final ObjectProvider<MockMode> mode;
    private final ObjectProvider<MockStore> store;
    private final JsonMapper json;
    private final PlanChanges changes;

    /**
     * Makes the plans.
     *
     * @param mode present only when the planner was started with {@code --mock}
     * @param store the mock store, made only then, which keeps a rename until its reset
     * @param json the application's HTTP mapper
     * @param changes the plans' changes, told of a rename, which no work record writes
     */
    public MockPlans(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<MockStore> store,
            final JsonMapper json,
            final PlanChanges changes) {
        this.mode = mode;
        this.store = store;
        this.json = json;
        this.changes = changes;
    }

    @Override
    public boolean answered() {
        return mode.getIfAvailable() != null;
    }

    @Override
    public Instant started() {
        return Instant.now().minus(Duration.ofMinutes(90));
    }

    @Override
    public void rename(final String name) {
        store.getObject().planName(name);
        changes.told();
    }

    @Override
    public List<PlanVariant> variants() {
        return store.getObject().planVariants();
    }

    @Override
    public void variants(final List<PlanVariant> variants) {
        store.getObject().planVariants(variants);
    }

    @Override
    public Plan plan(final boolean placements) {
        final JsonNode tree = read(PLAN);
        final @Nullable String renamed = store.getObject().planName();
        if (renamed != null && tree instanceof ObjectNode plan) {
            plan.put("name", renamed);
        }
        if (!placements && tree instanceof ObjectNode plan) {
            plan.remove("placements");
            plan.remove("done");
            plan.remove("agents");
        }
        return Plan.read(Json.parse(tree.toString())).orThrow();
    }

    @Override
    public PlansList plans() {
        final JsonNode tree = read(PLANS);
        final @Nullable String renamed = store.getObject().planName();
        if (renamed != null) {
            for (final JsonNode plan : tree.path("plans")) {
                if (PLAN_ID.equals(plan.path("id").asString())
                        && plan instanceof ObjectNode named) {
                    named.put("name", renamed);
                }
            }
        }
        return PlansList.read(Json.parse(tree.toString())).orThrow();
    }

    /** Reads a file of the mock with its times moved to the read. */
    private JsonNode read(final String file) {
        final JsonNode tree;
        try (InputStream in = new ClassPathResource(file).getInputStream()) {
            tree = json.readTree(in);
        } catch (final IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
        moved(tree, Duration.between(START, started()));
        return tree;
    }

    /**
     * Moves every time in a tree by a shift.
     *
     * @param node the tree
     * @param shift how far
     */
    private static void moved(final JsonNode node, final Duration shift) {
        if (node instanceof ObjectNode object) {
            for (final String name : List.copyOf(object.propertyNames())) {
                final JsonNode value = object.get(name);
                if (value.isString() && value.asString().matches("\\d{4}-\\d{2}-\\d{2}T.*Z")) {
                    object.put(name, Instant.parse(value.asString()).plus(shift).toString());
                } else {
                    moved(value, shift);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (final JsonNode element : array) {
                moved(element, shift);
            }
        }
    }
}
