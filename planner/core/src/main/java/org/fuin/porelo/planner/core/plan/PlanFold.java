package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * Applies a plan's events to the plan, in order: the one way the plan's file and every read of the
 * plan are computed, so both agree.
 */
public final class PlanFold {

    /**
     * The member of a landing that names the issues whose work landed with its task, for which
     * {@link #REPOSITORY}, {@link #START} and {@link #END} tell where and when they were built.
     */
    public static final String LANDED = "landed";

    /** The member of a landing that names when its task started. */
    public static final String START = "start";

    /** The member of a landing that names when its task ended. */
    public static final String END = "end";

    /**
     * The member of a landing that tells more of a push its plan's log named already, such as the
     * merge of the pull request it was forwarded to.
     */
    public static final String MORE = "more";

    /** The member of a change that names a removal. */
    public static final String REMOVED = "removed";

    /** The member of a plan's start that names the agent of each repository. */
    public static final String OWNERS = "owners";

    /**
     * The key of a plan's start or a change of its scope whose value {@code true} says the story it
     * names is an issue of no story, which joins as the owner of its own group.
     */
    public static final String ALONE = "alone";

    /**
     * The key of a task's start whose value {@code true} says the offer went on in a task that
     * stood already, whose one record names the offer it was made for.
     */
    public static final String AGAIN = "again";

    /** The member of a start that went on in a standing task that names that task. */
    public static final String TASK = "task";

    /** The member of a placement that names the repository whose task works it. */
    public static final String REPOSITORY = "repository";

    /** The member of a placement that names its sub-agent's row, absent for the agent's own. */
    public static final String SUB_LANE = "subLane";

    /** The member of a story's PLACED event that names its end by the estimates. */
    public static final String END_BY_ESTIMATES = "endByEstimates";

    /** The member of a story's PLACED event that names its end with every issue at its p80. */
    public static final String END_AT_P80 = "endWithEveryIssueAtP80";

    /** The member of a PLAN_RENAMED event that names the plan's new name. */
    public static final String NAME = "name";

    /** The most code points of a plan's name. */
    public static final int MOST_NAME = 120;

    /**
     * The member of a draft's change, and of the start that releases it, that names the plan's
     * issues in order: each {@code <issue>;<story>;<wait>}, its story or wait empty where it has
     * none, joined by commas.
     */
    public static final String SCOPE = "scope";

    /** The member of a plan's start that names the newest ended save then: it reads those after. */
    public static final String SAVES = "saves";

    /** The member of an item's move, or of a new issue, that names the save that made it. */
    public static final String SAVE = "save";

    /** The member of an item's move, or of a new issue, that names the number of its save. */
    public static final String NUMBER = "number";

    /** The member of a new issue that names the split of the plan's assistant that made it. */
    public static final String SPLIT = "split";

    /** The member of a split's new issue that names its estimate in minutes. */
    public static final String MINUTES = "minutes";

    /** The start key naming the plan or story this temporary plan analyzes. */
    public static final String ANALYSIS_OF = "analysisOf";

    /**
     * The member of a draft's change and of its release that names the work mode the person chose
     * for each story and issue of no story, {@code <run>=<mode>} joined by commas; absent where
     * none was chosen.
     */
    public static final String MODES = "modes";

    /** The member of a first end by estimates that names the whole estimate at joining. */
    public static final String ESTIMATED_MINUTES = "estimatedMinutes";

    /**
     * The member of a draft's change, and of the start that releases it, that names the blockers
     * the draft's analysis set between its issues: each {@code <issue>;<blocker>;<blocker>...},
     * joined by commas, absent where it set none.
     */
    public static final String BLOCKERS = "blockers";

    /**
     * The member of a draft's change, and of the start that releases it, that names the most
     * sub-agents each lane's agent found sensible: {@code <lane>=<most>} joined by commas, absent
     * where none gave a figure.
     */
    public static final String SUB_AGENTS_MOST = "subAgentsMost";

    /** The member of a draft's change by its analysis's agent that names that analysis. */
    public static final String ANALYSIS = "analysis";

    /**
     * The member of a draft's change by its analysis's agent that names the analysis's revision
     * whose result it applies, so a restart never applies one result twice.
     */
    public static final String ANALYSIS_REVISION = "analysisRevision";

    private PlanFold() {}

    /**
     * A plan's name as the person gave it, its blanks at the ends taken off, when it keeps the
     * name's rules: 1 to {@link #MOST_NAME} code points, no control character, no line or paragraph
     * separator and no unpaired surrogate, so it shows on one line wherever it is read.
     *
     * @param name the name given
     * @return the name kept, or {@code null} when it breaks a rule
     */
    public static java.lang.@org.jspecify.annotations.Nullable String checkedName(
            final String name) {
        final String kept = name.strip();
        if (kept.isEmpty() || kept.codePointCount(0, kept.length()) > MOST_NAME) {
            return null;
        }
        for (int at = 0; at < kept.length(); at++) {
            final char unit = kept.charAt(at);
            if (Character.isHighSurrogate(unit)
                    && at + 1 < kept.length()
                    && Character.isLowSurrogate(kept.charAt(at + 1))) {
                at++;
            } else if (Character.isSurrogate(unit)
                    || Character.isISOControl(unit)
                    || unit == '\u2028'
                    || unit == '\u2029') {
                return null;
            }
        }
        return kept;
    }

    /**
     * The plan after an event; an event before the first plan started or was drafted changes
     * nothing, and a draft's change folds into a draft alone.
     *
     * @param plan the plan, or null for none
     * @param event the event
     * @return the plan after it, or null while none started and none was drafted
     */
    public static @Nullable Plan apply(final @Nullable Plan plan, final PlanEvent event) {
        if (event.kind() == EventKind.PLAN_STARTED) {
            return started(plan, event);
        }
        if (event.kind() == EventKind.DRAFT_CHANGED
                && (plan == null || plan.state() == PlanState.DRAFT)) {
            return drafted(plan, event);
        }
        if (plan == null) {
            return null;
        }
        final Map<String, String> change = event.change();
        Plan next = revised(plan, event.revision());
        switch (event.kind()) {
            case PLAN_ENDED ->
                    next =
                            copy(
                                            next,
                                            PlanState.ENDED,
                                            next.scope(),
                                            next.bounds(),
                                            next.placements(),
                                            next.baselines(),
                                            next.forecasts(),
                                            next.held(),
                                            event.reason())
                                    .measured(next.calibration(), next.analysisOf(), event.at());
            case REVIEW_REACHED -> next = reviewed(next, event);
            case SCOPE_CHANGED -> next = scope(next, event);
            case BOUND_CHANGED -> next = bounds(next, change);
            case PLACED ->
                    next =
                            change.containsKey(END_BY_ESTIMATES)
                                    ? forecast(next, event)
                                    : placed(next, event);
            case INPUT_CHANGED -> next = InputsChange.applied(next, event);
            case PLAN_RENAMED -> next = named(next, required(change, NAME));
            case TASK_STARTED -> next = reached(next, change, Forecast.TASK_STARTED);
            case WORK_AT_GATE -> next = reached(next, change, Forecast.WORK_AT_GATE);
            case WORK_LANDED ->
                    next = reached(next, change, Forecast.WORK_LANDED).withDone(done(next, event));
            case TASK_ENDED ->
                    next =
                            "true".equals(change.get("built"))
                                    ? reached(next, change, Forecast.BUILT)
                                    : next;
            case PLAN_HELD, USAGE_REACHED -> {
                final List<Reason> held = new ArrayList<>(next.held());
                held.removeIf(reason -> reason.code().equals(event.reason().code()));
                held.add(event.reason());
                next = withHeld(next, held);
            }
            case PLAN_RESUMED -> {
                final List<Reason> held = new ArrayList<>(next.held());
                held.removeIf(reason -> reason.code().equals(change.get("held")));
                next = withHeld(next, held);
            }
            case ISSUE_MOVED -> next = next.read(read(next.saves(), event));
            case ISSUE_CREATED -> next = created(next, event);
            default -> {
                // The other kinds are kept in the log alone; the plan only takes their revision.
            }
        }
        return next;
    }

    /**
     * The plan after the events of lines, in the order given.
     *
     * @param codec reads the lines
     * @param plan the plan, or null for none
     * @param lines the lines
     * @return the plan after them
     */
    public static @Nullable Plan apply(
            final PlanCodec codec, final @Nullable Plan plan, final List<PlanStore.Line> lines) {
        Plan next = plan;
        for (final PlanStore.Line line : lines) {
            next = apply(next, codec.event(line.line()));
        }
        return next;
    }

    /**
     * The last revision a plan's file has taken.
     *
     * @param codec reads the file
     * @param bytes the file's bytes, or null for none
     * @return the revision, 0 for none
     */
    public static long taken(final PlanCodec codec, final byte @Nullable [] bytes) {
        return bytes == null ? 0 : codec.file(bytes).taken();
    }

    /**
     * The plan's file with events applied; its {@code taken} is the last event's revision.
     *
     * @param codec reads and writes the file and the events
     * @param bytes the file's bytes, or null for none
     * @param lines the events, in revision order
     * @param oldest the oldest revision the log keeps
     * @return the new file's bytes
     * @throws IllegalStateException when no plan started in them, as no file holds none
     */
    public static byte[] file(
            final PlanCodec codec,
            final byte @Nullable [] bytes,
            final List<PlanStore.Line> lines,
            final long oldest) {
        final @Nullable PlanFile was = bytes == null ? null : codec.file(bytes);
        final @Nullable Plan before = was == null ? null : was.plan();
        final @Nullable Plan after = apply(codec, before, lines);
        final long stood = was == null ? 0 : was.taken();
        final long taken = lines.isEmpty() ? stood : lines.get(lines.size() - 1).revision();
        if (after == null) {
            throw new IllegalStateException("The plan's log holds no started plan");
        }
        return codec.file(
                new PlanFile(
                        taken,
                        oldest,
                        revised(after, taken),
                        was == null ? List.of() : was.variants(),
                        was == null ? null : was.readTo()));
    }

    /**
     * A plan started: by a run's story, or by the release of its own draft, whose scope the start
     * names whole and whose name it keeps.
     */
    private static Plan started(final @Nullable Plan plan, final PlanEvent event) {
        final Map<String, String> change = event.change();
        final Instant end = Instant.parse(required(change, "end"));
        final long tokens = Long.parseLong(required(change, "tokens"));
        final @Nullable String released = change.get(SCOPE);
        final Scope scope;
        final List<String> runs;
        if (released != null) {
            scope = scope(released);
            runs = scope.runs();
        } else {
            final String story = required(change, "story");
            scope =
                    "true".equals(change.get(ALONE))
                            ? withNoStory(Scope.EMPTY, story)
                            : Scope.EMPTY.withStory(story, issues(change));
            runs = List.of(story);
        }
        // Each run of the scope, a story or an issue of no story, has its baseline from the start.
        final Map<String, Baseline> baselines = new LinkedHashMap<>();
        final Map<String, Forecast> forecasts = new LinkedHashMap<>();
        for (final String run : runs) {
            baselines.put(run, new Baseline(event.at(), end));
            forecasts.put(run, new Forecast(end, null, List.of(Forecast.JOINED)));
        }
        final @Nullable String name =
                plan != null && plan.state() == PlanState.DRAFT && plan.id().equals(event.subject())
                        ? plan.name()
                        : null;
        return new Plan(
                        event.subject(),
                        PlanState.RUNNING,
                        event.revision(),
                        event.at(),
                        scope,
                        new Bounds(end, tokens, Map.of(), Map.of(), owners(change.get(OWNERS))),
                        inputs(change),
                        List.of(),
                        baselines,
                        forecasts,
                        List.of(),
                        null,
                        name,
                        change.containsKey(SAVES)
                                ? new Plan.SavesRead(
                                        Long.parseLong(required(change, SAVES)), List.of())
                                : null)
                .measured(Calibration.read(change), change.get(ANALYSIS_OF), null)
                .withModes(owners(change.get(MODES)));
    }

    /** A new issue: a split's counts against its story's bound, any other names the save read. */
    private static Plan created(final Plan plan, final PlanEvent event) {
        final Map<String, String> change = event.change();
        if (!change.containsKey(SPLIT)) {
            return plan.read(read(plan.saves(), event));
        }
        return plan.with(
                plan.bounds()
                        .withAdded(
                                required(change, "story"),
                                Long.parseLong(required(change, MINUTES))),
                plan.inputs());
    }

    /**
     * How far the ended saves are read after a move or a new issue: up to its save, where it names
     * a newer.
     */
    private static Plan.@Nullable SavesRead read(
            final Plan.@Nullable SavesRead before, final PlanEvent moved) {
        final @Nullable String number = moved.change().get(NUMBER);
        if (number == null) {
            return before;
        }
        final long save = Long.parseLong(number);
        if (before != null && before.number() > save) {
            return before;
        }
        final List<String> items = new ArrayList<>();
        if (before != null && before.number() == save) {
            items.addAll(before.items());
        }
        items.add(moved.subject());
        return new Plan.SavesRead(save, items);
    }

    /**
     * A draft: the first change makes it, each later one sets its scope and bounds anew; its name
     * stays.
     */
    private static Plan drafted(final @Nullable Plan plan, final PlanEvent event) {
        final Map<String, String> change = event.change();
        return new Plan(
                        event.subject(),
                        PlanState.DRAFT,
                        event.revision(),
                        plan == null ? event.at() : plan.started(),
                        scope(required(change, SCOPE)),
                        new Bounds(
                                Instant.parse(required(change, "end")),
                                Long.parseLong(required(change, "tokens")),
                                Map.of(),
                                Map.of(),
                                owners(change.get(OWNERS))),
                        inputs(change),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null,
                        plan == null ? null : plan.name())
                .withModes(owners(change.get(MODES)));
    }

    /**
     * The inputs a draft's change or its start names: the blockers its analysis set and the most
     * sub-agents per lane.
     */
    private static Inputs inputs(final Map<String, String> change) {
        final Map<String, Integer> most = new LinkedHashMap<>();
        owners(change.get(SUB_AGENTS_MOST))
                .forEach((lane, count) -> most.put(lane, Integer.valueOf(count)));
        return new Inputs(
                List.of(),
                Map.of(),
                blockers(change.getOrDefault(BLOCKERS, "")),
                Map.of(),
                null,
                Map.of(),
                new Inputs.Person(Map.of(), null),
                Map.of(),
                Map.of(),
                most);
    }

    /**
     * The most sub-agents per lane as a draft's change or a release carries them.
     *
     * @param most the most per lane, by the lane's name
     * @return the text of {@link #SUB_AGENTS_MOST}
     */
    static String subAgentsMost(final Map<String, Integer> most) {
        final Map<String, String> texts = new LinkedHashMap<>();
        most.forEach((lane, count) -> texts.put(lane, count.toString()));
        return pairs(texts);
    }

    /**
     * The blockers as a draft's change or a release carries them.
     *
     * @param blockers each issue's blockers, by the issue's id
     * @return the text of {@link #BLOCKERS}
     */
    public static String blockers(final Map<String, List<String>> blockers) {
        final List<String> entries = new ArrayList<>();
        blockers.forEach(
                (issue, by) -> {
                    if (!by.isEmpty()) {
                        entries.add(issue + ";" + String.join(";", by));
                    }
                });
        return String.join(",", entries);
    }

    /**
     * The blockers a draft's change or a release carries.
     *
     * @param text the text of {@link #BLOCKERS}
     * @return each issue's blockers, by the issue's id
     */
    public static Map<String, List<String>> blockers(final String text) {
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        if (text.isEmpty()) {
            return blockers;
        }
        for (final String entry : text.split(",")) {
            final String[] parts = entry.split(";");
            if (parts.length < 2) {
                throw new IllegalArgumentException("A blockers' entry is <issue>;<blocker>...");
            }
            blockers.put(parts[0], List.of(parts).subList(1, parts.length));
        }
        return blockers;
    }

    /**
     * A scope as a draft's change or a release carries it.
     *
     * @param scope the scope
     * @return the text of {@link #SCOPE}
     */
    public static String scope(final Scope scope) {
        final List<String> entries = new ArrayList<>();
        for (final Scope.Entry entry : scope.issues()) {
            final @Nullable String story = entry.story();
            entries.add(entry.issue() + ";" + (story == null ? "" : story));
        }
        return String.join(",", entries);
    }

    /**
     * The scope a draft's change or a release carries.
     *
     * @param text the text of {@link #SCOPE}
     * @return the scope
     * @throws IllegalArgumentException when an entry is not {@code <issue>;<story>}
     */
    public static Scope scope(final String text) {
        final List<Scope.Entry> entries = new ArrayList<>();
        if (text.isEmpty()) {
            return Scope.EMPTY;
        }
        for (final String each : text.split(",", -1)) {
            final String[] parts = each.split(";", -1);
            if (parts.length != 2 || parts[0].isEmpty()) {
                throw new IllegalArgumentException("A scope's entry is <issue>;<story>");
            }
            entries.add(new Scope.Entry(parts[0], parts[1].isEmpty() ? null : parts[1]));
        }
        return new Scope(entries);
    }

    private static Plan scope(final Plan plan, final PlanEvent event) {
        final String story = event.subject();
        final Map<String, Baseline> baselines = new LinkedHashMap<>(plan.baselines());
        final Map<String, Forecast> forecasts = new LinkedHashMap<>(plan.forecasts());
        final Scope scope;
        if ("true".equals(event.change().get(REMOVED))) {
            scope =
                    plan.scope().touches(story)
                            ? plan.scope().withoutStory(story)
                            : plan.scope().without(story);
            baselines.remove(story);
            forecasts.remove(story);
        } else if ("true".equals(event.change().get(ALONE))) {
            scope = withNoStory(plan.scope(), story);
        } else {
            scope = plan.scope().withStory(story, issues(event.change()));
        }
        // An issue of no story a joining story lists is the story's from now on: its own ends go.
        for (final String gone : plan.scope().ids()) {
            if (plan.scope().noStory(gone) && !scope.noStory(gone)) {
                baselines.remove(gone);
                forecasts.remove(gone);
            }
        }
        if (scope.runs().contains(story) && !"true".equals(event.change().get(REMOVED))) {
            // Frozen as it joins: a later change of the plan's end leaves it as it was.
            baselines.putIfAbsent(story, new Baseline(event.at(), plan.bounds().end()));
            forecasts.putIfAbsent(
                    story, new Forecast(plan.bounds().end(), null, List.of(Forecast.JOINED)));
        }
        return copy(
                plan,
                plan.state(),
                scope,
                plan.bounds(),
                plan.placements(),
                baselines,
                forecasts,
                plan.held(),
                plan.ended());
    }

    /**
     * A scope with an issue of no story at its end, its place kept where it holds it already; an
     * issue a story of the scope lists stays that story's, and the scope is unchanged.
     */
    private static Scope withNoStory(final Scope scope, final String issue) {
        return scope.storyOf(issue) != null ? scope : scope.with(new Scope.Entry(issue, null));
    }

    private static Plan bounds(final Plan plan, final Map<String, String> change) {
        final String end = change.get("end");
        final String tokens = change.get("tokens");
        final Bounds bounds =
                new Bounds(
                        end == null ? plan.bounds().end() : Instant.parse(end),
                        tokens == null ? plan.bounds().tokens() : Long.parseLong(tokens),
                        plan.bounds().perModel(),
                        plan.bounds().storyBounds(),
                        plan.bounds().owners(),
                        plan.bounds().used());
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                bounds,
                plan.placements(),
                plan.baselines(),
                plan.forecasts(),
                plan.held(),
                plan.ended());
    }

    /** A placed event's member naming the group of the issue a step is of. */
    static final String PARENT = "parent";

    /** A placed event's member naming the sub-issue a step is. */
    static final String STEP = "step";

    /** A placed event's member naming the groups a placement needs, joined by commas. */
    static final String NEEDS = "needs";

    /** A placed event's member saying that a placement is on the critical path. */
    static final String CRITICAL = "critical";

    /** A placed event's member saying that a placement's issue has no estimate. */
    static final String UNESTIMATED = "unestimated";

    /**
     * Writes a placement's step, needs, critical path and missing estimate into a placed event's
     * change, each only when it says something, so an event of a plain placement stays as before.
     *
     * @param placement the placement
     * @param change the change being written
     */
    static void steps(final Placement placement, final Map<String, String> change) {
        final @Nullable String parent = placement.parent();
        final @Nullable String step = placement.step();
        if (parent != null) {
            change.put(PARENT, parent);
        }
        if (step != null) {
            change.put(STEP, step);
        }
        if (!placement.needs().isEmpty()) {
            change.put(NEEDS, String.join(",", placement.needs()));
        }
        if (placement.critical()) {
            change.put(CRITICAL, "true");
        }
        if (placement.unestimated()) {
            change.put(UNESTIMATED, "true");
        }
    }

    /** The groups a placed event names as needed; none where it names none, as an old one. */
    static List<String> needs(final @Nullable String joined) {
        return joined == null || joined.isEmpty() ? List.of() : List.of(joined.split(","));
    }

    private static Plan placed(final Plan plan, final PlanEvent event) {
        final List<Placement> placements = new ArrayList<>(plan.placements());
        placements.removeIf(placement -> placement.group().equals(event.subject()));
        if (!"true".equals(event.change().get(REMOVED))) {
            placements.add(
                    new Placement(
                            event.subject(),
                            required(event.change(), "lane"),
                            event.change().get(SUB_LANE),
                            event.change().get(REPOSITORY),
                            required(event.change(), "kind"),
                            Integer.parseInt(required(event.change(), "order")),
                            event.reason(),
                            "true".equals(event.change().get("startsNow")),
                            instant(event.change().get("start")),
                            instant(event.change().get("end")),
                            event.change().get(PARENT),
                            event.change().get(STEP),
                            needs(event.change().get(NEEDS)),
                            "true".equals(event.change().get(CRITICAL)),
                            "true".equals(event.change().get(UNESTIMATED))));
        }
        placements.sort(Comparator.comparingInt(Placement::order));
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                plan.bounds(),
                placements,
                plan.baselines(),
                plan.forecasts(),
                plan.held(),
                plan.ended());
    }

    /** A story's forecast ends as a recompute moved them; its milestones stay. */
    private static Plan forecast(final Plan plan, final PlanEvent event) {
        final Forecast forecast = plan.forecasts().get(event.subject());
        if (forecast == null) {
            return plan;
        }
        final Map<String, Forecast> forecasts = new LinkedHashMap<>(plan.forecasts());
        final Map<String, Baseline> baselines = new LinkedHashMap<>(plan.baselines());
        final Baseline baseline = baselines.get(event.subject());
        // The first end by estimates after joining is the promise a result is measured against.
        if (baseline != null && baseline.planned() == null) {
            final @Nullable String minutes = event.change().get(ESTIMATED_MINUTES);
            baselines.put(
                    event.subject(),
                    new Baseline(
                            baseline.at(),
                            baseline.end(),
                            Instant.parse(required(event.change(), END_BY_ESTIMATES)),
                            minutes == null ? null : Double.valueOf(minutes)));
        }
        forecasts.put(
                event.subject(),
                new Forecast(
                        Instant.parse(required(event.change(), END_BY_ESTIMATES)),
                        instant(event.change().get(END_AT_P80)),
                        forecast.milestones(),
                        forecast.reached()));
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                plan.bounds(),
                plan.placements(),
                baselines,
                forecasts,
                plan.held(),
                plan.ended());
    }

    /** First review wins, including after rework or a restart. */
    private static Plan reviewed(final Plan plan, final PlanEvent event) {
        final Forecast forecast = plan.forecasts().get(event.subject());
        if (forecast == null || forecast.reached() != null) {
            return plan;
        }
        final Map<String, Forecast> forecasts = new LinkedHashMap<>(plan.forecasts());
        forecasts.put(
                event.subject(),
                new Forecast(
                        forecast.endByEstimates(),
                        forecast.endWithEveryIssueAtP80(),
                        forecast.milestones(),
                        event.at()));
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                plan.bounds(),
                plan.placements(),
                plan.baselines(),
                forecasts,
                plan.held(),
                plan.ended());
    }

    private static @Nullable Instant instant(final @Nullable String text) {
        return text == null ? null : Instant.parse(text);
    }

    /** The issues whose work landed with an event's task, none where it names no such issue. */
    private static List<Done> done(final Plan plan, final PlanEvent event) {
        final Map<String, String> change = event.change();
        final @Nullable String landed = change.get(LANDED);
        if (landed == null) {
            return List.of();
        }
        final Instant start = Instant.parse(required(change, START));
        final Instant end = Instant.parse(required(change, END));
        final List<Done> done = new ArrayList<>();
        for (final String issue : landed.split(",")) {
            // A task may hold an issue the person took out of the plan meanwhile.
            if (plan.scope().holds(issue)) {
                done.add(
                        new Done(
                                plan.placements().stream()
                                        .filter(p -> p.kind().equals(Placement.GROUP))
                                        .map(Placement::group)
                                        .filter(group -> Placement.last(group).equals(issue))
                                        .findFirst()
                                        .orElseGet(
                                                () ->
                                                        PlanSchedule.key(
                                                                plan.scope().runOf(issue), issue)),
                                issue,
                                event.subject(),
                                required(change, REPOSITORY),
                                start,
                                end));
            }
        }
        return done;
    }

    private static Plan reached(
            final Plan plan, final Map<String, String> change, final String milestone) {
        final String story = change.get("story");
        final Forecast forecast = story == null ? null : plan.forecasts().get(story);
        if (story == null || forecast == null) {
            return plan;
        }
        final Map<String, Forecast> forecasts = new LinkedHashMap<>(plan.forecasts());
        forecasts.put(story, forecast.reached(milestone));
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                plan.bounds(),
                plan.placements(),
                plan.baselines(),
                forecasts,
                plan.held(),
                plan.ended());
    }

    private static Plan withHeld(final Plan plan, final List<Reason> held) {
        return copy(
                plan,
                plan.state(),
                plan.scope(),
                plan.bounds(),
                plan.placements(),
                plan.baselines(),
                plan.forecasts(),
                held,
                plan.ended());
    }

    private static Plan revised(final Plan plan, final long revision) {
        return new Plan(
                plan.id(),
                plan.state(),
                revision,
                plan.started(),
                plan.scope(),
                plan.bounds(),
                plan.inputs(),
                plan.placements(),
                plan.baselines(),
                plan.forecasts(),
                plan.held(),
                plan.ended(),
                plan.name(),
                plan.saves(),
                plan.calibration(),
                plan.analysisOf(),
                plan.endedAt(),
                plan.modes(),
                plan.done());
    }

    private static Plan named(final Plan plan, final String name) {
        return new Plan(
                plan.id(),
                plan.state(),
                plan.revision(),
                plan.started(),
                plan.scope(),
                plan.bounds(),
                plan.inputs(),
                plan.placements(),
                plan.baselines(),
                plan.forecasts(),
                plan.held(),
                plan.ended(),
                name,
                plan.saves(),
                plan.calibration(),
                plan.analysisOf(),
                plan.endedAt(),
                plan.modes(),
                plan.done());
    }

    private static Plan copy(
            final Plan plan,
            final PlanState state,
            final Scope scope,
            final Bounds bounds,
            final List<Placement> placements,
            final Map<String, Baseline> baselines,
            final Map<String, Forecast> forecasts,
            final List<Reason> held,
            final @Nullable Reason ended) {
        return new Plan(
                plan.id(),
                state,
                plan.revision(),
                plan.started(),
                scope,
                bounds,
                plan.inputs(),
                placements,
                baselines,
                forecasts,
                held,
                ended,
                plan.name(),
                plan.saves(),
                plan.calibration(),
                plan.analysisOf(),
                plan.endedAt(),
                plan.modes(),
                plan.done());
    }

    private static List<String> issues(final Map<String, String> change) {
        final String issues = change.get("issues");
        return issues == null || issues.isEmpty() ? List.of() : Arrays.asList(issues.split(","));
    }

    /**
     * A map of repository to agent as an event carries it, {@code <repository>=<agent>} joined by
     * commas.
     *
     * @param owners the owners
     * @return the text
     */
    static String pairs(final Map<String, String> owners) {
        final List<String> pairs = new ArrayList<>();
        owners.forEach((repository, agent) -> pairs.add(repository + "=" + agent));
        return String.join(",", pairs);
    }

    /** The owners an event names, empty where it names none. */
    private static Map<String, String> owners(final @Nullable String text) {
        final Map<String, String> owners = new LinkedHashMap<>();
        if (text == null || text.isEmpty()) {
            return owners;
        }
        for (final String pair : text.split(",")) {
            final int equals = pair.indexOf('=');
            if (equals > 0) {
                owners.put(pair.substring(0, equals), pair.substring(equals + 1));
            }
        }
        return owners;
    }

    private static String required(final Map<String, String> change, final String member) {
        final String value = change.get(member);
        if (value == null) {
            throw new IllegalArgumentException("The event's change names no " + member);
        }
        return value;
    }

    /** The member of an event a deputy's report made that names what was found. */
    public static final String FINDING = "finding";

    /**
     * Writes what a deputy reported of a task into the event it made.
     *
     * @param report the report
     * @param change the event's members
     */
    static void report(final ReportedTask report, final Map<String, String> change) {
        change.put(FINDING, report.finding().name());
        final @Nullable Long measured = report.measured();
        final @Nullable Long bound = report.bound();
        if (measured != null && bound != null) {
            change.put("measured", Long.toString(measured));
            change.put("bound", Long.toString(bound));
        }
        final @Nullable String rule = report.rule();
        if (rule != null) {
            change.put("rule", rule);
        }
    }
}
