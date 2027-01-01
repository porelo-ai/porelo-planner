package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The inputs the person sets on a running plan; a member left null stays as it is, a member given
 * replaces the plan's whole member.
 *
 * @param order the plan's issues in the order they are placed
 * @param subAgents the sub-agents per lane, by the lane's name
 * @param wip the most groups at work at once
 * @param end when the plan ends at the latest
 * @param tokens the usage bound in tokens in total
 * @param perModel the usage bound per model, by the model's name
 * @param storyBounds per story, what the assistant may add
 */
public record InputsChange(
        @Nullable List<String> order,
        @Nullable Map<String, Integer> subAgents,
        @Nullable Integer wip,
        @Nullable Instant end,
        @Nullable Long tokens,
        @Nullable Map<String, Long> perModel,
        @Nullable Map<String, Bounds.StoryBound> storyBounds) {

    private static final String ORDER = "order";
    static final String SUB_AGENTS = "subAgents";
    static final String WIP = "wip";
    private static final String END = "end";
    private static final String TOKENS = "tokens";
    private static final String PER_MODEL = "perModel";
    private static final String STORY_BOUNDS = "storyBounds";

    /** Keeps every list and map in its order and refuses a name the event's form cannot carry. */
    public InputsChange {
        order = order == null ? null : List.copyOf(order);
        subAgents = subAgents == null ? null : kept(subAgents);
        perModel = perModel == null ? null : kept(perModel);
        storyBounds = storyBounds == null ? null : kept(storyBounds);
        if (wip != null && wip < 1 || tokens != null && tokens < 1) {
            throw new IllegalArgumentException("The WIP limit and the usage bound are above 0");
        }
        if (subAgents != null && subAgents.values().stream().anyMatch(n -> n < 0)) {
            throw new IllegalArgumentException("A lane's sub-agents are not negative");
        }
    }

    private static <V> Map<String, V> kept(final Map<String, V> map) {
        for (final String name : map.keySet()) {
            if (name.isEmpty() || name.indexOf(',') >= 0 || name.indexOf('=') >= 0) {
                throw new IllegalArgumentException("A name holds no comma and no equals sign");
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    /**
     * The change as an event's members of strings.
     *
     * @return the members
     */
    public Map<String, String> change() {
        final Map<String, String> change = new LinkedHashMap<>();
        if (order != null) {
            change.put(ORDER, String.join(",", order));
        }
        if (subAgents != null) {
            change.put(SUB_AGENTS, pairs(subAgents, String::valueOf));
        }
        if (wip != null) {
            change.put(WIP, wip.toString());
        }
        if (end != null) {
            change.put(END, end.toString());
        }
        if (tokens != null) {
            change.put(TOKENS, tokens.toString());
        }
        if (perModel != null) {
            change.put(PER_MODEL, pairs(perModel, String::valueOf));
        }
        if (storyBounds != null) {
            change.put(
                    STORY_BOUNDS,
                    pairs(storyBounds, bound -> bound.issues() + "/" + bound.minutes()));
        }
        return change;
    }

    /**
     * The inputs an event's members name.
     *
     * @param change the members, as {@link #change()} writes them; another member is passed over
     * @return the inputs
     */
    public static InputsChange read(final Map<String, String> change) {
        final String order = change.get(ORDER);
        final String subAgents = change.get(SUB_AGENTS);
        final String wip = change.get(WIP);
        final String end = change.get(END);
        final String tokens = change.get(TOKENS);
        final String perModel = change.get(PER_MODEL);
        final String storyBounds = change.get(STORY_BOUNDS);
        return new InputsChange(
                order == null ? null : list(order),
                subAgents == null ? null : parsed(subAgents, Integer::valueOf),
                wip == null ? null : Integer.valueOf(wip),
                end == null ? null : Instant.parse(end),
                tokens == null ? null : Long.valueOf(tokens),
                perModel == null ? null : parsed(perModel, Long::valueOf),
                storyBounds == null ? null : parsed(storyBounds, InputsChange::bound));
    }

    private static Bounds.StoryBound bound(final String text) {
        final int slash = text.indexOf('/');
        return new Bounds.StoryBound(
                Integer.parseInt(text.substring(0, slash)),
                Integer.parseInt(text.substring(slash + 1)));
    }

    /**
     * The plan with an INPUT_CHANGED event applied: a task's change is put in force beside what the
     * person set, any other is the person's, which makes both new.
     *
     * @param plan the plan
     * @param event the event
     * @return the plan
     */
    static Plan applied(final Plan plan, final PlanEvent event) {
        if (event.maker().kind() == Maker.Kind.TASK) {
            return plan.with(
                    plan.bounds(),
                    AssistantChange.read(event.change()).applied(plan.inputs(), event.at()));
        }
        final InputsChange given = read(event.change());
        final Bounds bounds = plan.bounds();
        return plan.with(
                new Bounds(
                        given.end() == null ? bounds.end() : given.end(),
                        given.tokens() == null ? bounds.tokens() : given.tokens(),
                        given.perModel() == null ? bounds.perModel() : given.perModel(),
                        given.storyBounds() == null ? bounds.storyBounds() : given.storyBounds(),
                        bounds.owners(),
                        bounds.used()),
                given.set(plan.inputs()));
    }

    /** The inputs with what the person sets here as theirs and in force. */
    private Inputs set(final Inputs was) {
        final Inputs.Person person = was.person();
        return new Inputs(
                order == null ? was.order() : order,
                was.estimates(),
                was.blockers(),
                subAgents == null ? was.subAgents() : subAgents,
                wip == null ? was.wip() : wip,
                was.waits(),
                new Inputs.Person(
                        subAgents == null ? person.subAgents() : subAgents,
                        wip == null ? person.wip() : wip),
                was.remaining(),
                was.planBlockers(),
                was.subAgentsMost());
    }

    private static <V> String pairs(final Map<String, V> map, final Function<V, String> text) {
        final List<String> pairs = new ArrayList<>();
        map.forEach((name, value) -> pairs.add(name + "=" + text.apply(value)));
        return String.join(",", pairs);
    }

    private static List<String> list(final String text) {
        return text.isEmpty() ? List.of() : Arrays.asList(text.split(","));
    }

    private static <V> Map<String, V> parsed(final String text, final Function<String, V> value) {
        final Map<String, V> map = new LinkedHashMap<>();
        for (final String pair : list(text)) {
            final int equals = pair.indexOf('=');
            map.put(pair.substring(0, equals), value.apply(pair.substring(equals + 1)));
        }
        return map;
    }
}
