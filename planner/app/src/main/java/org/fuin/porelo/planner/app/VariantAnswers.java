package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.Plan;
import org.fuin.porelo.contracts.planner.PlanCalibration;
import org.fuin.porelo.contracts.planner.PlanInputs;
import org.fuin.porelo.contracts.planner.PlanPlacement;
import org.fuin.porelo.contracts.planner.PlanStory;
import org.fuin.porelo.contracts.planner.PlanStoryBound;
import org.fuin.porelo.contracts.planner.PlanTokens;
import org.fuin.porelo.contracts.planner.PlanVariantEnd;
import org.fuin.porelo.contracts.planner.PlanVariantEstimate;
import org.fuin.porelo.contracts.planner.PlanVariants;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Calibration;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.jspecify.annotations.Nullable;

/** A plan's variants as the description answers them, and those of a fixed plan. */
final class VariantAnswers {

    /** The characters a page holds besides its variants: its members and the longest next. */
    private static final int ENVELOPE = "{\"variants\":[],\"next\":\"\"}".length() + 240;

    /** The most the variants of one page may measure together. */
    static final int MOST = PlanService.MOST_PAGE - 1 - ENVELOPE;

    private VariantAnswers() {}

    /** How long a variant is in an answer. */
    static int size(final PlanVariant variant) {
        return AnswerJson.write(answer(variant)).length();
    }

    /** One page as the description answers it. */
    static PlanVariants page(final Plans.VariantPage page) {
        return new PlanVariants(
                page.variants().stream().map(VariantAnswers::answer).toList(), page.next());
    }

    /** One variant as the description answers it. */
    static org.fuin.porelo.contracts.planner.PlanVariant answer(final PlanVariant variant) {
        final Calibration calibration = variant.calibration();
        return new org.fuin.porelo.contracts.planner.PlanVariant(
                variant.name(),
                variant.at().toString(),
                variant.revision(),
                inputs(variant.inputs()),
                variant.estimates().entrySet().stream()
                        .map(
                                each ->
                                        new PlanVariantEstimate(
                                                each.getKey(),
                                                whole(each.getValue().estimate()),
                                                whole(each.getValue().remaining()),
                                                each.getValue().source()))
                        .toList(),
                variant.ends().entrySet().stream()
                        .map(each -> end(each.getKey(), each.getValue()))
                        .toList(),
                new PlanCalibration(
                        calibration.factor(),
                        calibration.source().name(),
                        calibration.stories(),
                        calibration.plans()));
    }

    private static PlanVariantEnd end(final String run, final PlanVariant.Ends ends) {
        final @Nullable Instant p80 = ends.withEveryIssueAtP80();
        return new PlanVariantEnd(
                ends.alone() ? null : run,
                ends.alone() ? run : null,
                ends.byEstimates().toString(),
                p80 == null ? null : p80.toString());
    }

    private static PlanInputs inputs(final InputsChange inputs) {
        final @Nullable Instant end = inputs.end();
        final @Nullable Long tokens = inputs.tokens();
        return new PlanInputs(
                inputs.order(),
                mapped(inputs.subAgents(), Integer::longValue),
                whole(inputs.wip()),
                end == null ? null : end.toString(),
                tokens == null
                        ? null
                        : new PlanTokens(tokens, mapped(inputs.perModel(), Function.identity())),
                mapped(
                        inputs.storyBounds(),
                        bound -> new PlanStoryBound(bound.issues(), bound.minutes())));
    }

    private static @Nullable Long whole(final @Nullable Integer minutes) {
        return minutes == null ? null : minutes.longValue();
    }

    private static <F, V> @Nullable Map<String, V> mapped(
            final @Nullable Map<String, F> members, final Function<F, V> as) {
        if (members == null) {
            return null;
        }
        final Map<String, V> mapped = new LinkedHashMap<>();
        members.forEach((name, value) -> mapped.put(name, as.apply(value)));
        return mapped;
    }

    /**
     * A variant of a fixed plan: the inputs given beside the plan's own bounds, with the ends the
     * plan is written down with, since nothing places a fixed plan anew. The plan tells no order
     * and no sub-agents set, so those stand empty where none is given.
     *
     * @param plan the plan with its placements
     * @param name the variant's checked name
     * @param given the inputs given
     * @param now when it is kept
     * @return the variant
     */
    static PlanVariant ofFixed(
            final Plan plan, final String name, final InputsChange given, final Instant now) {
        final Map<String, PlanVariant.Ends> ends = new LinkedHashMap<>();
        for (final PlanStory each : plan.stories()) {
            final @Nullable String story = each.story();
            final @Nullable String issue = each.issue();
            final @Nullable String p80 = each.endWithEveryIssueAtP80();
            final @Nullable String run = story == null ? issue : story;
            if (run != null) {
                ends.put(
                        run,
                        new PlanVariant.Ends(
                                Instant.parse(each.endByEstimates()),
                                p80 == null ? null : Instant.parse(p80),
                                story == null));
            }
        }
        final Map<String, Inputs.Estimate> estimates = new LinkedHashMap<>();
        final @Nullable List<PlanPlacement> placements = plan.placements();
        for (final PlanPlacement placed :
                placements == null ? List.<PlanPlacement>of() : placements) {
            final @Nullable String start = placed.start();
            final @Nullable String end = placed.end();
            if (Placement.GROUP.equals(placed.kind())) {
                estimates.put(
                        placed.group().substring(placed.group().lastIndexOf(':') + 1),
                        new Inputs.Estimate(
                                start == null || end == null
                                        ? null
                                        : Math.toIntExact(
                                                Duration.between(
                                                                Instant.parse(start),
                                                                Instant.parse(end))
                                                        .toMinutes()),
                                null,
                                PlanVariantEstimate.SourceWords.TRACKER));
            }
        }
        final @Nullable Instant end = given.end();
        final @Nullable Long tokens = given.tokens();
        final @Nullable Map<String, Long> perModel = plan.bounds().perModel();
        final @Nullable Map<String, PlanStoryBound> storyBounds = plan.bounds().storyBounds();
        final PlanCalibration calibration = plan.calibration();
        return new PlanVariant(
                name,
                now,
                plan.revision(),
                new InputsChange(
                        Objects.requireNonNullElse(given.order(), List.of()),
                        Objects.requireNonNullElse(given.subAgents(), Map.of()),
                        given.wip(),
                        end == null ? Instant.parse(plan.bounds().end()) : end,
                        tokens == null ? plan.bounds().tokens() : tokens,
                        given.perModel() == null
                                ? Objects.requireNonNullElse(perModel, Map.of())
                                : given.perModel(),
                        given.storyBounds() == null
                                ? Objects.requireNonNullElse(
                                        mapped(
                                                storyBounds,
                                                bound ->
                                                        new Bounds.StoryBound(
                                                                Math.toIntExact(bound.issues()),
                                                                Math.toIntExact(bound.minutes()))),
                                        Map.of())
                                : given.storyBounds()),
                estimates,
                ends,
                new Calibration(
                        calibration.factor(),
                        Math.toIntExact(calibration.stories()),
                        Math.toIntExact(calibration.plans()),
                        Calibration.Source.valueOf(calibration.source())));
    }

    /**
     * A variant of a fixed plan with the end of one kept before, where none was given: the fixed
     * plan's own end moves with every read, which makes no other inputs.
     */
    static PlanVariant endingAs(
            final PlanVariant made, final InputsChange given, final PlanVariant was) {
        if (given.end() != null) {
            return made;
        }
        final InputsChange inputs = made.inputs();
        return new PlanVariant(
                made.name(),
                made.at(),
                made.revision(),
                new InputsChange(
                        inputs.order(),
                        inputs.subAgents(),
                        inputs.wip(),
                        was.inputs().end(),
                        inputs.tokens(),
                        inputs.perModel(),
                        inputs.storyBounds()),
                made.estimates(),
                made.ends(),
                made.calibration());
    }
}
