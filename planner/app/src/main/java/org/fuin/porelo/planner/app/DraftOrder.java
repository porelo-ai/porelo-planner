package org.fuin.porelo.planner.app;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.Extension;
import org.fuin.porelo.planner.core.DraftAnalyses;
import org.fuin.porelo.planner.core.PlanBlockers;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.jspecify.annotations.Nullable;

/**
 * The order a plan's draft adds to its analysis: the agents give the draft's order as moves, the
 * blockers between its issues and the most sub-agents their own lane takes in one result member,
 * {@code order}, and each one taken becomes a revision of the draft by the planner, naming the
 * agent, with no answer of the person. The blockers stay in the draft until its release writes them
 * to the board.
 *
 * <p>It is made for any key of its form, also one a restart reads from the journal, and reaches the
 * draft only when it applies: a draft that was released, deleted or changed to other issues
 * meanwhile takes nothing from it.
 */
final class DraftOrder implements Extension {

    /** The key's prefix, before the draft's id. */
    static final String PREFIX = "plan:";

    /** The one result member it reads. */
    static final String MEMBER = "order";

    /** The member of an order that names the most sub-agents the agent's own lane takes. */
    private static final String MOST = "subAgentsMost";

    /** What the agents are given on the member, beside the analysis's own files. */
    static final String GUIDE =
            """
            # The plan's order

            The stories you analyze are a plan's draft. Besides the analysis's members, your result \
            may hold one member `order`, an object with two lists and a number, each optional:

            - `moves`: the plan's order, as `{"issue": "<id>", "place": <n>}`, place 1 the first \
            issue worked; the moves apply one after another.
            - `blockers`: blockers between the plan's issues, as `{"issue": "<id>", "blocker": \
            "<id>", "added": true}`; `"added": false` takes one out.
            - `subAgentsMost`: the most sub-agents that make sense at once for the work of your own \
            lane, a whole number from 0 to %d; the person gives your lane as many or fewer. A \
            reviewer of the whole set has no lane and leaves it out.

            Give the plan's order here, not as a finding about time and order. Each one is applied \
            to the draft at once, as a revision of the plan named after you; the blockers hold \
            their issues on the board from the plan's release on.
            """
                    .formatted(PlanSchedule.MOST_SUB_AGENTS);

    private final String draft;

    private final Function<String, @Nullable Plans> plans;

    private final BiPredicate<String, List<String>> covers;

    /**
     * The order of one draft.
     *
     * @param draft the draft's id
     * @param work the project's work run, asked only when an order applies
     * @param covers whether the analysis of an id analyzes exactly the stories given
     */
    DraftOrder(
            final String draft,
            final java.util.function.Supplier<WorkRun> work,
            final BiPredicate<String, List<String>> covers) {
        this.draft = draft;
        this.covers = covers;
        this.plans = id -> work.get().plans(id);
    }

    /**
     * The draft's id a key names.
     *
     * @param key the extension's key
     * @return the draft's id, or null for a key of another form
     */
    static @Nullable String draftOf(final String key) {
        return key.startsWith(PREFIX) && key.length() > PREFIX.length()
                ? key.substring(PREFIX.length())
                : null;
    }

    /**
     * The key a draft's analysis is journaled under.
     *
     * @param draft the draft's id
     * @return the key
     */
    static String keyOf(final String draft) {
        return PREFIX + draft;
    }

    @Override
    public String key() {
        return keyOf(draft);
    }

    @Override
    public String chat() {
        // The draft's id was refused before its analysis was made where it gives no chat name.
        return Objects.requireNonNullElse(PlanChat.name(draft), "plan-" + draft);
    }

    @Override
    public String noun() {
        return "plan";
    }

    @Override
    public Map<String, String> given() {
        return Map.of("order.md", GUIDE);
    }

    @Override
    public Set<String> members() {
        return Set.of(MEMBER);
    }

    @Override
    public List<String> check(final Agent agent, final String member, final Object value) {
        final List<String> faults = new ArrayList<>();
        if (value == JSON_NULL) {
            return faults;
        }
        if (!(value instanceof Map<?, ?> order)) {
            faults.add("order: It must be an object of moves, blockers and subAgentsMost.");
            return faults;
        }
        for (final Object name : order.keySet()) {
            if (!"moves".equals(name) && !"blockers".equals(name) && !MOST.equals(name)) {
                faults.add("order." + name + ": It is no member of an order.");
            }
        }
        each(
                order.get("moves"),
                "order.moves",
                faults,
                (move, at) -> {
                    text(move.get("issue"), at + ".issue", faults);
                    if (!(move.get("place") instanceof BigDecimal place)
                            || place.signum() <= 0
                            || place.stripTrailingZeros().scale() > 0
                            || place.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                        faults.add(at + ".place: It must be a whole number from 1.");
                    }
                    only(move, Set.of("issue", "place"), at, faults);
                });
        each(
                order.get("blockers"),
                "order.blockers",
                faults,
                (blocker, at) -> {
                    text(blocker.get("issue"), at + ".issue", faults);
                    text(blocker.get("blocker"), at + ".blocker", faults);
                    if (!(blocker.get("added") instanceof Boolean)) {
                        faults.add(at + ".added: It must be true or false.");
                    }
                    if (Objects.equals(blocker.get("issue"), blocker.get("blocker"))) {
                        faults.add(at + ": An issue cannot block itself.");
                    }
                    only(blocker, Set.of("issue", "blocker", "added"), at, faults);
                });
        if (order.containsKey(MOST)) {
            if (agent.kind() != Agent.Kind.LANE) {
                faults.add("order.subAgentsMost: A reviewer of the whole set has no lane.");
            } else if (!(order.get(MOST) instanceof BigDecimal most)
                    || most.signum() < 0
                    || most.stripTrailingZeros().scale() > 0
                    || most.compareTo(BigDecimal.valueOf(PlanSchedule.MOST_SUB_AGENTS)) > 0) {
                faults.add(
                        "order.subAgentsMost: It must be a whole number from 0 to "
                                + PlanSchedule.MOST_SUB_AGENTS
                                + ".");
            }
        }
        if (faults.isEmpty()) {
            final @Nullable Plans found = plans.apply(draft);
            final @Nullable Plan plan = found == null ? null : found.plan();
            if (found != null && plan != null && plan.state() == PlanState.DRAFT) {
                final Ordered ordered = ordered(plan, agent, order);
                final @Nullable String circle = PlanBlockers.circle(ordered.blockers());
                if (circle != null) {
                    faults.add(
                            "order.blockers: Issue "
                                    + circle
                                    + " would wait on itself through the plan's blockers.");
                }
                // Before the result is kept, which would else be applied again at each start.
                if (!found.orderFits(
                        plan,
                        agent.name(),
                        new Scope(ordered.entries()),
                        ordered.blockers(),
                        ordered.most())) {
                    faults.add("order: " + Plans.DRAFT_TOO_LARGE);
                }
            }
        }
        return faults;
    }

    @Override
    public List<String> apply(
            final String analysis,
            final int revision,
            final Agent agent,
            final String member,
            final Object value) {
        if (value == JSON_NULL || !(value instanceof Map<?, ?> order)) {
            return List.of();
        }
        final @Nullable Plans found = plans.apply(draft);
        final @Nullable Plan plan = found == null ? null : found.plan();
        if (found == null || plan == null || plan.state() != PlanState.DRAFT) {
            return List.of();
        }
        final Ordered ordered = ordered(plan, agent, order);
        if (ordered.lines().isEmpty()) {
            return List.of();
        }
        // The draft's stories changed, and its old analysis is not ended yet.
        if (!covers.test(analysis, DraftAnalyses.stories(plan.scope()))) {
            return List.of();
        }
        // The lines follow from the member and the draft's issues alone, which an order keeps, so
        // an application asked again after a restart answers the lines of the first.
        if (found.ordered(analysis, revision)) {
            return ordered.lines();
        }
        // An order the draft holds already forms no revision.
        if (ordered.entries().equals(plan.scope().issues())
                && ordered.blockers().equals(plan.inputs().blockers())
                && ordered.most().equals(plan.inputs().subAgentsMost())) {
            return List.of();
        }
        return found.orderDraft(
                        analysis,
                        revision,
                        plan.revision(),
                        agent.name(),
                        new Scope(ordered.entries()),
                        ordered.blockers(),
                        ordered.most())
                ? ordered.lines()
                : List.of();
    }

    @Override
    public Map<String, List<String>> blockers() {
        final @Nullable Plans found = plans.apply(draft);
        final @Nullable Plan plan = found == null ? null : found.plan();
        if (plan == null || plan.state() != PlanState.DRAFT) {
            return Map.of();
        }
        final Map<String, List<String>> held = new LinkedHashMap<>();
        for (final Map<String, List<String>> each :
                List.of(plan.inputs().blockers(), plan.inputs().planBlockers())) {
            each.keySet()
                    .forEach(
                            issue -> held.put(issue, List.copyOf(plan.inputs().blockersOf(issue))));
        }
        return held;
    }

    /**
     * The draft's issues, blockers and most sub-agents per lane as an order leaves them, with a
     * line for each proposal.
     */
    private record Ordered(
            List<Scope.Entry> entries,
            Map<String, List<String>> blockers,
            Map<String, Integer> most,
            List<String> lines) {}

    private static Ordered ordered(final Plan plan, final Agent agent, final Map<?, ?> order) {
        final List<String> lines = new ArrayList<>();
        final List<Scope.Entry> entries = new ArrayList<>(plan.scope().issues());
        for (final Object item : list(order.get("moves"))) {
            final Map<?, ?> move = (Map<?, ?>) item;
            final String issue = (String) move.get("issue");
            final int at = indexOf(entries, issue);
            if (at < 0) {
                continue;
            }
            final int place =
                    Math.min(
                            ((BigDecimal) Objects.requireNonNull(move.get("place"))).intValue(),
                            entries.size());
            entries.add(place - 1, entries.remove(at));
            lines.add("Issue " + issue + " moved to place " + place + " of the plan.");
        }
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        plan.inputs().blockers().forEach((issue, by) -> blockers.put(issue, List.copyOf(by)));
        for (final Object item : list(order.get("blockers"))) {
            final Map<?, ?> blocker = (Map<?, ?>) item;
            final String issue = (String) blocker.get("issue");
            final String by = (String) blocker.get("blocker");
            if (indexOf(entries, issue) < 0 || indexOf(entries, by) < 0) {
                continue;
            }
            final Set<String> now = new LinkedHashSet<>(blockers.getOrDefault(issue, List.of()));
            if (Boolean.TRUE.equals(blocker.get("added"))) {
                now.add(by);
                lines.add("Issue " + issue + " is blocked by " + by + ".");
            } else {
                now.remove(by);
                lines.add("Issue " + issue + " is no longer blocked by " + by + ".");
            }
            if (now.isEmpty()) {
                blockers.remove(issue);
            } else {
                blockers.put(issue, List.copyOf(now));
            }
        }
        final Map<String, Integer> most = new LinkedHashMap<>(plan.inputs().subAgentsMost());
        if (order.get(MOST) instanceof BigDecimal given) {
            most.put(agent.name(), given.intValue());
            lines.add(
                    "Lane " + agent.name() + " takes at most " + given.intValue() + " sub-agents.");
        }
        return new Ordered(List.copyOf(entries), blockers, most, lines);
    }

    private static int indexOf(final List<Scope.Entry> entries, final @Nullable String issue) {
        for (int at = 0; at < entries.size(); at++) {
            if (entries.get(at).issue().equals(issue)) {
                return at;
            }
        }
        return -1;
    }

    private static List<?> list(final @Nullable Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    /** Checks one entry of a list member. */
    private interface Entry {
        void check(Map<?, ?> entry, String at);
    }

    private static void each(
            final @Nullable Object value,
            final String name,
            final List<String> faults,
            final Entry entry) {
        if (value == null) {
            return;
        }
        if (!(value instanceof List<?> list)) {
            faults.add(name + ": It must be a list.");
            return;
        }
        for (int at = 0; at < list.size(); at++) {
            if (list.get(at) instanceof Map<?, ?> map) {
                entry.check(map, name + "[" + at + "]");
            } else {
                faults.add(name + "[" + at + "]: It must be an object.");
            }
        }
    }

    private static void text(
            final @Nullable Object value, final String at, final List<String> faults) {
        if (!(value instanceof String text) || text.isBlank()) {
            faults.add(at + ": It must be an issue's id.");
        }
    }

    private static void only(
            final Map<?, ?> entry,
            final Set<String> names,
            final String at,
            final List<String> faults) {
        for (final Object name : entry.keySet()) {
            if (!names.contains(name)) {
                faults.add(at + "." + name + ": It is no member here.");
            }
        }
    }
}
