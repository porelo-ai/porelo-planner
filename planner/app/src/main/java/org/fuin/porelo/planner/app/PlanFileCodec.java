package org.fuin.porelo.planner.app;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.Baseline;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Calibration;
import org.fuin.porelo.planner.core.plan.Done;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanCodec;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The plan's events and its file as JSON: an event is one line that starts with its revision and
 * writes no member as null; the file is {@code {"version":2,"taken":N,"oldest":M,"plan":{...}}},
 * with the plan's {@code variants} and the person's {@code readTo} where there are any. It applies
 * a log to the file with the core's one fold, so the file and every read agree.
 */
final class PlanFileCodec implements PlanCodec, PlanJournal.Applier {

    /** The groups a filed placement needs; none in a file written before they were placed. */
    private static List<String> needs(final JsonNode needs) {
        final List<String> named = new ArrayList<>();
        if (needs.isArray()) {
            needs.forEach(need -> named.add(text(need)));
        }
        return named;
    }

    /** Strict, as the work record is: a duplicate member or trailing text is refused. */
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();

    /** Makes the codec; it holds nothing. */
    public PlanFileCodec() {
        // Nothing to hold: every call reads and writes its own bytes.
    }

    @Override
    public String line(final PlanEvent event) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("revision", event.revision());
        node.put("at", event.at().toString());
        node.put("kind", event.kind().name());
        final ObjectNode maker = node.putObject("maker");
        maker.put("kind", event.maker().kind().name());
        putIf(maker, "role", event.maker().role());
        putIf(maker, "task", event.maker().task());
        reason(node.putObject("reason"), event.reason());
        putIf(node, "rule", event.rule());
        node.put("subject", event.subject());
        final ObjectNode change = node.putObject("change");
        event.change().forEach(change::put);
        final String line = JSON.writeValueAsString(node);
        if (line.getBytes(StandardCharsets.UTF_8).length > PlanStore.MOST_EVENT) {
            throw new IllegalArgumentException(
                    "A plan's event is over " + PlanStore.MOST_EVENT + " bytes");
        }
        return line;
    }

    @Override
    public PlanEvent event(final String line) {
        try {
            final JsonNode node = JSON.readTree(line);
            final JsonNode maker = node.required("maker");
            final Map<String, String> change = new LinkedHashMap<>();
            node.required("change")
                    .properties()
                    .forEach(e -> change.put(e.getKey(), text(e.getValue())));
            return new PlanEvent(
                    node.required("revision").longValue(),
                    Instant.parse(text(node.required("at"))),
                    EventKind.valueOf(text(node.required("kind"))),
                    new Maker(
                            Maker.Kind.valueOf(text(maker.required("kind"))),
                            optional(maker, "role"),
                            optional(maker, "task")),
                    reason(node.required("reason")),
                    optional(node, "rule"),
                    text(node.required("subject")),
                    change);
        } catch (final JacksonException
                | java.time.DateTimeException
                | IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "A plan's event cannot be read: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] file(final PlanFile file) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("version", PlanFile.VERSION);
        node.put("taken", file.taken());
        node.put("oldest", file.oldest());
        plan(node.putObject("plan"), file.plan());
        // Each written only where the person kept something, as the plan's own members are.
        if (!file.variants().isEmpty()) {
            final ArrayNode variants = node.putArray("variants");
            file.variants().forEach(variant -> variant(variants.addObject(), variant));
        }
        final Long readTo = file.readTo();
        if (readTo != null) {
            node.put("readTo", readTo.longValue());
        }
        return JSON.writeValueAsBytes(node);
    }

    @Override
    public int size(final PlanVariant variant) {
        final ObjectNode node = JSON.createObjectNode();
        variant(node, variant);
        return JSON.writeValueAsBytes(node).length;
    }

    @Override
    public byte[] current(final byte[] plan) {
        return version(tree(plan)) == PlanFile.VERSION ? plan : file(file(plan));
    }

    private static JsonNode tree(final byte[] bytes) {
        try {
            return JSON.readTree(bytes);
        } catch (final JacksonException e) {
            throw new IllegalArgumentException(
                    "The plan's file cannot be read: " + e.getMessage(), e);
        }
    }

    /** The version a file names, refused where this planner knows no way from it. */
    private static int version(final JsonNode node) {
        final JsonNode version = node.path("version");
        if (!version.isInt() || version.intValue() < 1) {
            throw new IllegalArgumentException("The plan's file names no version");
        }
        if (version.intValue() > PlanFile.VERSION) {
            throw new IllegalArgumentException(
                    "The plan's file of version "
                            + version.intValue()
                            + " was written by a newer planner; this one reads up to version "
                            + PlanFile.VERSION);
        }
        return version.intValue();
    }

    /**
     * Fills in what a file of version 1 may lack: some were written before the person's own limits,
     * what is left of an issue and the assistant's blockers were kept. No assistant had changed an
     * input then, so the limits in force are the person's.
     */
    private static void fromVersion1(final JsonNode node) {
        if (!(node.path("plan").path("inputs") instanceof final ObjectNode inputs)) {
            return;
        }
        if (!inputs.has("person")) {
            final ObjectNode person = inputs.putObject("person");
            for (final String limit : List.of("subAgents", "wip")) {
                final JsonNode inForce = inputs.get(limit);
                if (inForce != null) {
                    person.set(limit, inForce.deepCopy());
                }
            }
        }
        for (final String later : List.of("remaining", "planBlockers")) {
            if (!inputs.has(later)) {
                inputs.putObject(later);
            }
        }
    }

    /**
     * Fills in what a file before version 3 lacks: no lane's agent had given its most sub-agents.
     */
    private static void beforeVersion3(final JsonNode node) {
        if (node.path("plan").path("inputs") instanceof final ObjectNode inputs
                && !inputs.has(PlanFold.SUB_AGENTS_MOST)) {
            inputs.putObject(PlanFold.SUB_AGENTS_MOST);
        }
    }

    @Override
    public PlanFile file(final byte[] bytes) {
        final JsonNode node = tree(bytes);
        final int version = version(node);
        if (version == 1) {
            fromVersion1(node);
        }
        if (version < 3) {
            beforeVersion3(node);
        }
        try {
            final List<PlanVariant> variants = new ArrayList<>();
            node.path("variants").forEach(variant -> variants.add(variant(variant)));
            final JsonNode readTo = node.get("readTo");
            return new PlanFile(
                    node.required("taken").longValue(),
                    node.required("oldest").longValue(),
                    plan(node.required("plan")),
                    variants,
                    readTo == null ? null : readTo.longValue());
        } catch (final JacksonException
                | java.time.DateTimeException
                | IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "The plan's file of version " + version + " cannot be read: " + e.getMessage(),
                    e);
        }
    }

    @Override
    public long taken(final byte @Nullable [] plan) {
        return PlanFold.taken(this, plan);
    }

    @Override
    public byte[] apply(
            final byte @Nullable [] plan, final List<PlanStore.Line> events, final long oldest) {
        return PlanFold.file(this, plan, events, oldest);
    }

    private static void plan(final ObjectNode node, final Plan plan) {
        node.put("id", plan.id());
        node.put("state", plan.state().name());
        node.put("revision", plan.revision());
        node.put("started", plan.started().toString());
        calibration(node.putObject("calibration"), plan.calibration());
        putIf(node, PlanFold.ANALYSIS_OF, plan.analysisOf());
        if (!plan.modes().isEmpty()) {
            final ObjectNode modes = node.putObject(PlanFold.MODES);
            plan.modes().forEach(modes::put);
        }
        if (!plan.done().isEmpty()) {
            final ArrayNode done = node.putArray(DONE);
            for (final Done each : plan.done()) {
                done.addObject()
                        .put("group", each.group())
                        .put("issue", each.issue())
                        .put("offer", each.offer())
                        .put("repository", each.repository())
                        .put("start", each.start().toString())
                        .put("end", each.end().toString());
            }
        }
        if (plan.endedAt() != null) {
            node.put("endedAt", plan.endedAt().toString());
        }
        if (plan.name() != null) {
            node.put("name", plan.name());
        }
        final Plan.@Nullable SavesRead read = plan.saves();
        if (read != null) {
            final ObjectNode saves = node.putObject("saves");
            saves.put("number", read.number());
            strings(saves.putArray("items"), read.items());
        }
        // The plan's issues in its order, each with its story, absent for an issue of no story.
        final ArrayNode scope = node.putArray("scope");
        for (final Scope.Entry entry : plan.scope().issues()) {
            final ObjectNode one = scope.addObject();
            one.put("issue", entry.issue());
            putIf(one, "story", entry.story());
        }
        final ObjectNode bounds = node.putObject("bounds");
        bounds.put("end", plan.bounds().end().toString());
        bounds.put("tokens", plan.bounds().tokens());
        final ObjectNode perModel = bounds.putObject("perModel");
        plan.bounds().perModel().forEach(perModel::put);
        final ObjectNode storyBounds = bounds.putObject("storyBounds");
        plan.bounds()
                .storyBounds()
                .forEach(
                        (story, bound) ->
                                storyBounds
                                        .putObject(story)
                                        .put("issues", bound.issues())
                                        .put("minutes", bound.minutes()));
        if (!plan.bounds().owners().isEmpty()) {
            final ObjectNode owners = bounds.putObject("owners");
            plan.bounds().owners().forEach(owners::put);
        }
        // Written only once a split added to a story.
        if (!plan.bounds().used().isEmpty()) {
            final ObjectNode used = bounds.putObject("used");
            plan.bounds()
                    .used()
                    .forEach(
                            (story, of) ->
                                    used.putObject(story)
                                            .put("issues", of.issues())
                                            .put("minutes", of.minutes()));
        }
        inputs(node.putObject("inputs"), plan.inputs());
        final ArrayNode placements = node.putArray("placements");
        for (final Placement placement : plan.placements()) {
            final ObjectNode placed = placements.addObject();
            placed.put("group", placement.group());
            placed.put("lane", placement.lane());
            final @Nullable String subLane = placement.subLane();
            final @Nullable String repository = placement.repository();
            if (subLane != null) {
                placed.put("subLane", subLane);
            }
            if (repository != null) {
                placed.put("repository", repository);
            }
            placed.put("kind", placement.kind());
            placed.put("order", placement.order());
            reason(placed.putObject("reason"), placement.reason());
            placed.put("startsNow", placement.startsNow());
            final @Nullable Instant start = placement.start();
            final @Nullable Instant end = placement.end();
            if (start != null) {
                placed.put("start", start.toString());
            }
            if (end != null) {
                placed.put("end", end.toString());
            }
            // A step, its needs, the critical path and a missing estimate, each only where it says
            // something.
            final @Nullable String parent = placement.parent();
            final @Nullable String step = placement.step();
            if (parent != null) {
                placed.put("parent", parent);
            }
            if (step != null) {
                placed.put("step", step);
            }
            if (!placement.needs().isEmpty()) {
                final ArrayNode needs = placed.putArray("needs");
                placement.needs().forEach(needs::add);
            }
            if (placement.critical()) {
                placed.put("critical", true);
            }
            if (placement.unestimated()) {
                placed.put("unestimated", true);
            }
        }
        final ObjectNode baselines = node.putObject("baselines");
        plan.baselines()
                .forEach(
                        (story, baseline) -> {
                            final ObjectNode one = baselines.putObject(story);
                            one.put("at", baseline.at().toString());
                            one.put("end", baseline.end().toString());
                            if (baseline.planned() != null) {
                                one.put("planned", baseline.planned().toString());
                            }
                            if (baseline.estimatedMinutes() != null) {
                                one.put(
                                        "estimatedMinutes",
                                        baseline.estimatedMinutes().doubleValue());
                            }
                        });
        final ObjectNode forecasts = node.putObject("forecasts");
        plan.forecasts()
                .forEach(
                        (story, forecast) -> {
                            final ObjectNode one = forecasts.putObject(story);
                            one.put("endByEstimates", forecast.endByEstimates().toString());
                            final Instant p80 = forecast.endWithEveryIssueAtP80();
                            if (p80 != null) {
                                one.put("endWithEveryIssueAtP80", p80.toString());
                            }
                            strings(one.putArray("milestones"), forecast.milestones());
                            if (forecast.reached() != null) {
                                one.put("reached", forecast.reached().toString());
                            }
                        });
        final ArrayNode held = node.putArray("held");
        plan.held().forEach(reason -> reason(held.addObject(), reason));
        final Reason ended = plan.ended();
        if (ended != null) {
            reason(node.putObject("ended"), ended);
        }
    }

    private static void calibration(final ObjectNode node, final Calibration calibration) {
        node.put("factor", calibration.factor());
        node.put("source", calibration.source().name());
        node.put("stories", calibration.stories());
        node.put("plans", calibration.plans());
    }

    private static void estimates(
            final ObjectNode node, final Map<String, Inputs.Estimate> estimates) {
        estimates.forEach(
                (issue, estimate) -> {
                    final ObjectNode one = node.putObject(issue);
                    final Integer minutes = estimate.estimate();
                    if (minutes != null) {
                        one.put("estimate", minutes.intValue());
                    }
                    final Integer remaining = estimate.remaining();
                    if (remaining != null) {
                        one.put("remaining", remaining.intValue());
                    }
                    one.put("source", estimate.source());
                });
    }

    private static Map<String, Inputs.Estimate> estimates(final JsonNode node) {
        final Map<String, Inputs.Estimate> estimates = new LinkedHashMap<>();
        node.properties()
                .forEach(
                        e -> {
                            final JsonNode one = e.getValue();
                            final JsonNode minutes = one.get("estimate");
                            final JsonNode remaining = one.get("remaining");
                            estimates.put(
                                    e.getKey(),
                                    new Inputs.Estimate(
                                            minutes == null ? null : minutes.intValue(),
                                            remaining == null ? null : remaining.intValue(),
                                            text(one.required("source"))));
                        });
        return estimates;
    }

    private static void variant(final ObjectNode node, final PlanVariant variant) {
        node.put("name", variant.name());
        node.put("at", variant.at().toString());
        node.put("revision", variant.revision());
        final ObjectNode inputs = node.putObject("inputs");
        variant.inputs().change().forEach(inputs::put);
        estimates(node.putObject("estimates"), variant.estimates());
        final ObjectNode ends = node.putObject("ends");
        variant.ends()
                .forEach(
                        (story, end) -> {
                            final ObjectNode one = ends.putObject(story);
                            one.put("byEstimates", end.byEstimates().toString());
                            final Instant p80 = end.withEveryIssueAtP80();
                            if (p80 != null) {
                                one.put("withEveryIssueAtP80", p80.toString());
                            }
                            if (end.alone()) {
                                one.put("alone", true);
                            }
                        });
        calibration(node.putObject("calibration"), variant.calibration());
    }

    private static PlanVariant variant(final JsonNode node) {
        final Map<String, String> inputs = new LinkedHashMap<>();
        node.required("inputs")
                .properties()
                .forEach(e -> inputs.put(e.getKey(), text(e.getValue())));
        final Map<String, PlanVariant.Ends> ends = new LinkedHashMap<>();
        node.required("ends")
                .properties()
                .forEach(
                        e ->
                                ends.put(
                                        e.getKey(),
                                        new PlanVariant.Ends(
                                                Instant.parse(
                                                        text(e.getValue().required("byEstimates"))),
                                                instant(e.getValue(), "withEveryIssueAtP80"),
                                                e.getValue().path("alone").asBoolean(false))));
        return new PlanVariant(
                text(node.required("name")),
                Instant.parse(text(node.required("at"))),
                node.required("revision").longValue(),
                InputsChange.read(inputs),
                estimates(node.required("estimates")),
                ends,
                calibration(node));
    }

    private static void inputs(final ObjectNode node, final Inputs inputs) {
        strings(node.putArray("order"), inputs.order());
        estimates(node.putObject("estimates"), inputs.estimates());
        blockers(node.putObject("blockers"), inputs.blockers());
        final ObjectNode subAgents = node.putObject("subAgents");
        inputs.subAgents().forEach(subAgents::put);
        final Integer wip = inputs.wip();
        if (wip != null) {
            node.put("wip", wip.intValue());
        }
        final ObjectNode waits = node.putObject("waits");
        inputs.waits().forEach(waits::put);
        final ObjectNode person = node.putObject("person");
        final ObjectNode personSubAgents = person.putObject("subAgents");
        inputs.person().subAgents().forEach(personSubAgents::put);
        final @Nullable Integer personWip = inputs.person().wip();
        if (personWip != null) {
            person.put("wip", personWip.intValue());
        }
        final ObjectNode remaining = node.putObject("remaining");
        inputs.remaining()
                .forEach(
                        (issue, left) ->
                                remaining
                                        .putObject(issue)
                                        .put("minutes", left.minutes())
                                        .put("at", left.at().toString()));
        blockers(node.putObject("planBlockers"), inputs.planBlockers());
        final ObjectNode most = node.putObject(PlanFold.SUB_AGENTS_MOST);
        inputs.subAgentsMost().forEach(most::put);
    }

    private static void blockers(final ObjectNode node, final Map<String, List<String>> blockers) {
        blockers.forEach((issue, by) -> strings(node.putArray(issue), by));
    }

    private static Map<String, List<String>> blockers(final JsonNode node) {
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        node.properties().forEach(e -> blockers.put(e.getKey(), strings(e.getValue())));
        return blockers;
    }

    private static Map<String, Integer> subAgents(final JsonNode node) {
        final Map<String, Integer> subAgents = new LinkedHashMap<>();
        node.properties().forEach(e -> subAgents.put(e.getKey(), e.getValue().intValue()));
        return subAgents;
    }

    private static Plan plan(final JsonNode node) {
        final JsonNode scopeNode = node.required("scope");
        if (!scopeNode.isArray()) {
            // A scope of stories by their ids is an older form, refused as another version is.
            throw new IllegalArgumentException("its scope is in an older form");
        }
        final List<Scope.Entry> scope = new ArrayList<>();
        for (final JsonNode entry : scopeNode) {
            scope.add(new Scope.Entry(text(entry.required("issue")), optional(entry, "story")));
        }
        final JsonNode bounds = node.required("bounds");
        final Map<String, Long> perModel = new LinkedHashMap<>();
        bounds.required("perModel")
                .properties()
                .forEach(e -> perModel.put(e.getKey(), e.getValue().longValue()));
        final Map<String, Bounds.StoryBound> storyBounds = new LinkedHashMap<>();
        bounds.required("storyBounds")
                .properties()
                .forEach(
                        e ->
                                storyBounds.put(
                                        e.getKey(),
                                        new Bounds.StoryBound(
                                                e.getValue().required("issues").intValue(),
                                                e.getValue().required("minutes").intValue())));
        // A plan written before its lanes were agents names no owners.
        final Map<String, String> owners = new LinkedHashMap<>();
        bounds.path("owners").properties().forEach(e -> owners.put(e.getKey(), text(e.getValue())));
        final Map<String, Bounds.StoryUsed> used = new LinkedHashMap<>();
        bounds.path("used")
                .properties()
                .forEach(
                        e ->
                                used.put(
                                        e.getKey(),
                                        new Bounds.StoryUsed(
                                                e.getValue().required("issues").longValue(),
                                                e.getValue().required("minutes").longValue())));
        final List<Placement> placements = new ArrayList<>();
        for (final JsonNode placed : node.required("placements")) {
            placements.add(
                    new Placement(
                            text(placed.required("group")),
                            text(placed.required("lane")),
                            optional(placed, "subLane"),
                            optional(placed, "repository"),
                            text(placed.required("kind")),
                            placed.required("order").intValue(),
                            reason(placed.required("reason")),
                            placed.path("startsNow").asBoolean(false),
                            placed.has("start")
                                    ? Instant.parse(text(placed.required("start")))
                                    : null,
                            placed.has("end") ? Instant.parse(text(placed.required("end"))) : null,
                            placed.has("parent") ? text(placed.required("parent")) : null,
                            placed.has("step") ? text(placed.required("step")) : null,
                            needs(placed.path("needs")),
                            placed.path("critical").asBoolean(false),
                            placed.path("unestimated").asBoolean(false)));
        }
        final Map<String, Baseline> baselines = new LinkedHashMap<>();
        node.required("baselines")
                .properties()
                .forEach(
                        e ->
                                baselines.put(
                                        e.getKey(),
                                        new Baseline(
                                                Instant.parse(text(e.getValue().required("at"))),
                                                Instant.parse(text(e.getValue().required("end"))),
                                                instant(e.getValue(), "planned"),
                                                e.getValue().has("estimatedMinutes")
                                                        ? e.getValue()
                                                                .required("estimatedMinutes")
                                                                .doubleValue()
                                                        : null)));
        final Map<String, Forecast> forecasts = new LinkedHashMap<>();
        node.required("forecasts")
                .properties()
                .forEach(
                        e -> {
                            final String p80 = optional(e.getValue(), "endWithEveryIssueAtP80");
                            forecasts.put(
                                    e.getKey(),
                                    new Forecast(
                                            Instant.parse(
                                                    text(e.getValue().required("endByEstimates"))),
                                            p80 == null ? null : Instant.parse(p80),
                                            strings(e.getValue().required("milestones")),
                                            instant(e.getValue(), "reached")));
                        });
        final List<Reason> held = new ArrayList<>();
        node.required("held").forEach(reason -> held.add(reason(reason)));
        final JsonNode ended = node.get("ended");
        final JsonNode saves = node.get("saves");
        return new Plan(
                text(node.required("id")),
                PlanState.valueOf(text(node.required("state"))),
                node.required("revision").longValue(),
                Instant.parse(text(node.required("started"))),
                new Scope(scope),
                new Bounds(
                        Instant.parse(text(bounds.required("end"))),
                        bounds.required("tokens").longValue(),
                        perModel,
                        storyBounds,
                        owners,
                        used),
                inputs(node.required("inputs")),
                placements,
                baselines,
                forecasts,
                held,
                ended == null ? null : reason(ended),
                optional(node, "name"),
                saves == null
                        ? null
                        : new Plan.SavesRead(
                                saves.required("number").longValue(),
                                strings(saves.required("items"))),
                calibration(node),
                optional(node, PlanFold.ANALYSIS_OF),
                instant(node, "endedAt"),
                modes(node),
                done(node));
    }

    private static final String DONE = "done";

    /** The landed work a plan's file names, none in a file written before it was kept. */
    private static List<Done> done(final JsonNode plan) {
        final List<Done> done = new ArrayList<>();
        for (final JsonNode each : plan.path(DONE)) {
            done.add(
                    new Done(
                            text(each.required("group")),
                            text(each.required("issue")),
                            text(each.required("offer")),
                            text(each.required("repository")),
                            Instant.parse(text(each.required("start"))),
                            Instant.parse(text(each.required("end")))));
        }
        return done;
    }

    /** The work modes a plan's file names, none in a file written before they were chosen. */
    private static Map<String, String> modes(final JsonNode plan) {
        final Map<String, String> modes = new LinkedHashMap<>();
        final JsonNode node = plan.get(PlanFold.MODES);
        if (node != null) {
            node.properties().forEach(e -> modes.put(e.getKey(), text(e.getValue())));
        }
        return modes;
    }

    private static @Nullable Instant instant(final JsonNode node, final String name) {
        final String value = optional(node, name);
        return value == null ? null : Instant.parse(value);
    }

    private static Calibration calibration(final JsonNode plan) {
        final JsonNode node = plan.get("calibration");
        return node == null
                ? Calibration.NONE
                : new Calibration(
                        node.required("factor").doubleValue(),
                        node.required("stories").intValue(),
                        node.required("plans").intValue(),
                        Calibration.Source.valueOf(text(node.required("source"))));
    }

    private static Inputs inputs(final JsonNode node) {
        final Map<String, Inputs.Estimate> estimates = estimates(node.required("estimates"));
        final Map<String, String> waits = new LinkedHashMap<>();
        node.required("waits").properties().forEach(e -> waits.put(e.getKey(), text(e.getValue())));
        final JsonNode wip = node.get("wip");
        final JsonNode person = node.required("person");
        final JsonNode personWip = person.get("wip");
        final Map<String, Inputs.Remaining> remaining = new LinkedHashMap<>();
        node.required("remaining")
                .properties()
                .forEach(
                        e ->
                                remaining.put(
                                        e.getKey(),
                                        new Inputs.Remaining(
                                                e.getValue().required("minutes").intValue(),
                                                Instant.parse(text(e.getValue().required("at"))))));
        return new Inputs(
                strings(node.required("order")),
                estimates,
                blockers(node.required("blockers")),
                subAgents(node.required("subAgents")),
                wip == null ? null : wip.intValue(),
                waits,
                new Inputs.Person(
                        subAgents(person.required("subAgents")),
                        personWip == null ? null : personWip.intValue()),
                remaining,
                blockers(node.required("planBlockers")),
                subAgents(node.required(PlanFold.SUB_AGENTS_MOST)));
    }

    private static void reason(final ObjectNode node, final Reason reason) {
        node.put("code", reason.code());
        node.put("text", reason.text());
    }

    private static Reason reason(final JsonNode node) {
        return new Reason(text(node.required("code")), text(node.required("text")));
    }

    private static void strings(final ArrayNode array, final List<String> values) {
        values.forEach(array::add);
    }

    private static List<String> strings(final JsonNode array) {
        if (!array.isArray()) {
            throw new IllegalArgumentException("A list of strings is expected");
        }
        final List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(text(value)));
        return values;
    }

    private static void putIf(
            final ObjectNode node, final String name, final @Nullable String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static @Nullable String optional(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        return value == null ? null : text(value);
    }

    private static String text(final JsonNode node) {
        if (!node.isString()) {
            throw new IllegalArgumentException("A string is expected");
        }
        return node.stringValue();
    }
}
