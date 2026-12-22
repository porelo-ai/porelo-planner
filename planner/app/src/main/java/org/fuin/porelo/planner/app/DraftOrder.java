package org.fuin.porelo.planner.app;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.analysis.Extension;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.jspecify.annotations.Nullable;

/**
 * The order a plan's draft adds to its analysis: the agents give the draft's order as moves and the
 * blockers between its issues in one result member, {@code order}, and each one taken becomes a
 * revision of the draft by the planner, naming the agent, with no answer of the person. The
 * blockers stay in the draft until its release writes them to the board.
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

    /** What the agents are given on the member, beside the analysis's own files. */
    static final String GUIDE =
            """
            # The plan's order

            The stories you analyze are a plan's draft. Besides the analysis's members, your result \
            may hold one member `order`, an object with two lists, each optional:

            - `moves`: the plan's order, as `{"issue": "<id>", "place": <n>}`, place 1 the first \
            issue worked; the moves apply one after another.
            - `blockers`: blockers between the plan's issues, as `{"issue": "<id>", "blocker": \
            "<id>", "added": true}`; `"added": false` takes one out.

            Give the plan's order here, not as a finding about time and order. Each one is applied \
            to the draft at once, as a revision of the plan named after you; the blockers hold \
            their issues on the board from the plan's release on.
            """;

    private final String draft;

    private final Function<String, @Nullable Plans> plans;

    /**
     * The order of one draft.
     *
     * @param draft the draft's id
     * @param work the project's work run, asked only when an order applies
     */
    DraftOrder(final String draft, final java.util.function.Supplier<WorkRun> work) {
        this.draft = draft;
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
    public List<String> check(final String agent, final String member, final Object value) {
        final List<String> faults = new ArrayList<>();
        if (value == JSON_NULL) {
            return faults;
        }
        if (!(value instanceof Map<?, ?> order)) {
            faults.add("order: It must be an object of moves and blockers.");
            return faults;
        }
        for (final Object name : order.keySet()) {
            if (!"moves".equals(name) && !"blockers".equals(name)) {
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
        if (faults.isEmpty()) {
            final @Nullable Plans found = plans.apply(draft);
            final @Nullable Plan plan = found == null ? null : found.plan();
            if (plan != null && plan.state() == PlanState.DRAFT) {
                final @Nullable String circle = cycle(ordered(plan, order).blockers());
                if (circle != null) {
                    faults.add(
                            "order.blockers: Issue "
                                    + circle
                                    + " would wait on itself through the plan's blockers.");
                }
            }
        }
        return faults;
    }

    @Override
    public List<String> apply(
            final String analysis,
            final int revision,
            final String agent,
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
        final Ordered ordered = ordered(plan, order);
        if (ordered.lines().isEmpty()) {
            return List.of();
        }
        // The lines follow from the member and the draft's issues alone, which an order keeps, so
        // an application asked again after a restart answers the lines of the first.
        if (found.ordered(analysis, revision)) {
            return ordered.lines();
        }
        // An order the draft holds already forms no revision.
        if (ordered.entries().equals(plan.scope().issues())
                && ordered.blockers().equals(plan.inputs().blockers())) {
            return List.of();
        }
        return found.orderDraft(
                        analysis,
                        revision,
                        plan.revision(),
                        agent,
                        new Scope(ordered.entries()),
                        ordered.blockers())
                ? ordered.lines()
                : List.of();
    }

    /** The draft's issues and blockers as an order leaves them, with a line for each proposal. */
    private record Ordered(
            List<Scope.Entry> entries, Map<String, List<String>> blockers, List<String> lines) {}

    private static Ordered ordered(final Plan plan, final Map<?, ?> order) {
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
        return new Ordered(List.copyOf(entries), blockers, lines);
    }

    /** An issue the blockers lead back to itself, or null where they hold no cycle. */
    private static @Nullable String cycle(final Map<String, List<String>> blockers) {
        final Set<String> done = new java.util.HashSet<>();
        for (final String start : blockers.keySet()) {
            final @Nullable String found = cycle(start, blockers, new LinkedHashSet<>(), done);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static @Nullable String cycle(
            final String issue,
            final Map<String, List<String>> blockers,
            final Set<String> path,
            final Set<String> done) {
        if (path.contains(issue)) {
            return issue;
        }
        if (!done.add(issue)) {
            return null;
        }
        path.add(issue);
        for (final String by : blockers.getOrDefault(issue, List.of())) {
            final @Nullable String found = cycle(by, blockers, path, done);
            if (found != null) {
                return found;
            }
        }
        path.remove(issue);
        return null;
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
