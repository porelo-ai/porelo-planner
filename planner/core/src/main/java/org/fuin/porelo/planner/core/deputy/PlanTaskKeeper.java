package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.SignInWaits;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one standing task of a kind alive for each running plan of a project that wants one and
 * whose work rules name a role for it: starts it, replaces one that ended, fell silent or whose
 * certificate ends, at most once an interval, and stops it with its plan. Two never run for one
 * plan: a new one starts only once Porelo says that the one before is gone.
 */
final class PlanTaskKeeper {

    /**
     * How long a Start without an answer is looked for after its plan is over: long past any build
     * of an image, and never shorter for a short interval.
     */
    private static final Duration LOST_AFTER = Duration.ofHours(24);

    private final PlanTaskKind kind;

    private final StartGate gate;

    private final PlanDeputies.Project project;

    private final PlanDeputies.Porelo porelo;

    private final LiveDeputy live;

    private final Clock clock;

    /** Told that a plan's task lives now or no longer. */
    private final Runnable changed;

    private final Consumer<String> told;

    /** Why a plan's task does not go on by itself, by the plan's id. */
    private final Map<String, String> why = new ConcurrentHashMap<>();

    /** The plans whose last look failed, whatever was known of their task before. */
    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    /** Whether the last look failed before it came to any plan. */
    private volatile boolean allFailed;

    /** The starts of a task that wait for their agent's sign-in, by the agent and model ordered. */
    private final SignInWaits signIns;

    /**
     * When Porelo was last asked to stop a task, by its key. Its rights may have ended long before,
     * as a switch-off writes that alone, so the record's time of it says nothing of the ask; asking
     * once more after a restart does no harm.
     */
    private final Map<String, Instant> stopsAsked = new ConcurrentHashMap<>();

    /** The plans whose task lived at the last look. */
    private Set<String> living = Set.of();

    /**
     * Keeps the tasks of one kind of one project.
     *
     * @param kind the kind
     * @param gate what else keeps one of them from starting
     * @param project the project
     * @param porelo Porelo
     * @param live judges whether a task lives
     * @param clock the time source
     * @param changed told that a task began or ceased to live; must not wait
     * @param told takes a line about a plan whose task could not be looked after or whose start
     *     Porelo refused
     */
    PlanTaskKeeper(
            final PlanTaskKind kind,
            final StartGate gate,
            final PlanDeputies.Project project,
            final PlanDeputies.Porelo porelo,
            final LiveDeputy live,
            final Clock clock,
            final Runnable changed,
            final Consumer<String> told) {
        this.kind = kind;
        this.gate = gate;
        this.project = project;
        this.porelo = porelo;
        this.live = live;
        this.clock = clock;
        this.changed = changed;
        this.told = told;
        this.signIns = new SignInWaits(porelo.signIns(), clock);
    }

    /** Looks after the task of each plan once: starts, replaces and stops what is due. */
    synchronized void look() {
        allFailed = true;
        final Map<String, PlanDeputies.Standing> plans = project.plans().get();
        final Set<String> ids = new TreeSet<>(plans.keySet());
        kind.kept(project.record().latest())
                .forEach(
                        (plan, task) -> {
                            if (task.current() != null) {
                                ids.add(plan);
                            }
                        });
        why.keySet().retainAll(ids);
        failed.retainAll(ids);
        signIns.pass();
        allFailed = false;
        for (final String plan : ids) {
            try {
                look(plan, plans.get(plan));
                failed.remove(plan);
            } catch (final RuntimeException thrown) {
                failed.add(plan);
                told.accept(kind.words().notLookedAfter(plan, thrown));
            }
        }
        tell();
    }

    private void look(final String plan, final PlanDeputies.@Nullable Standing standing) {
        // Times left ahead by a clock set back would count for as long as it takes to catch up.
        final PlanDeputy kept = of(plan);
        if (!kept.notAfter(now()).equals(kept)) {
            project.record().change(kind, plan, task -> task.notAfter(now()), null);
        }
        final Work work = project.rules().get();
        final @Nullable Role role = kind.role(work);
        final boolean on = kind.on(of(plan));
        if (!on) {
            why.remove(plan);
        }
        final PlanDeputy.@Nullable Current current = of(plan).current();
        // A role that cannot be read now may still be there; a plan that is over or switched off
        // needs none, and a task already told to end goes all the same.
        if (on
                && (current == null || current.why() == null)
                && (standing == PlanDeputies.Standing.UNREAD
                        || standing == PlanDeputies.Standing.RUNNING && kind.hidden(work))) {
            return;
        }
        final @Nullable Role wanted = on && standing == PlanDeputies.Standing.RUNNING ? role : null;
        if (current != null && !gone(plan, current, wanted, work)) {
            return;
        }
        if (wanted == null) {
            why.remove(plan);
        } else {
            start(plan, wanted, work);
        }
    }

    /** Follows the plan's task, stopping it where it must go; whether none is left of it. */
    private boolean gone(
            final String plan,
            final PlanDeputy.Current current,
            final @Nullable Role wanted,
            final Work work) {
        final DeputyTasks.@Nullable Listed listed =
                porelo.tasks().of(project.name(), current.key());
        if (listed != null
                && listed.afterRestart(current.called()) == DeputyTasks.AfterRestart.NOT_BACK) {
            return ended(plan, current);
        }
        if (listed != null
                && listed.afterRestart(current.called()) == DeputyTasks.AfterRestart.WAITS
                && wanted != null
                && current.stopAsked() == null) {
            why.put(plan, kind.words().waits());
            return false;
        }
        return switch (porelo.lookup().byCallerKey(project.name(), current.key())) {
            case TaskLookup.Found.NotReadable unread -> false;
            case TaskLookup.Found.NotFound none -> {
                if (current.task() != null) {
                    yield ended(plan, current);
                }
                if (wanted == null || current.why() != null) {
                    if (wanted != null) {
                        say(plan, kind.words().settling());
                    }
                    // Its Start may still be under way, so its task is looked for much longer.
                    yield !now().isBefore(current.sent().plus(LOST_AFTER)) && ended(plan, current);
                }
                // Not answered, its Start may still make the task, so it is sent again as it was
                // and Porelo refuses it where the task stands.
                startAgain(plan, current, work);
                yield false;
            }
            case TaskLookup.Found.Task found when found.state() == TaskLookup.State.ENDED ->
                    ended(plan, current);
            case TaskLookup.Found.Task found -> {
                why.remove(plan);
                change(plan, current.key(), task -> task.running(found.container(), now()));
                yield stopped(plan, wanted, kind.rules(work), listed);
            }
        };
    }

    /** Stops the running task where it is due; whether Porelo confirmed that it is gone. */
    private boolean stopped(
            final String plan,
            final @Nullable Role wanted,
            final PlanTaskRules rules,
            final DeputyTasks.@Nullable Listed listed) {
        final PlanDeputy.@Nullable Current current = of(plan).current();
        if (current == null) {
            return true;
        }
        if (current.stopAsked() != null && askedLately(current.key(), rules.interval())) {
            return false;
        }
        final PlanDeputy.Why reason;
        if (current.why() != null) {
            reason = current.why();
        } else if (wanted == null) {
            reason = kind.on(of(plan)) ? PlanDeputy.Why.OVER : PlanDeputy.Why.SWITCHED_OFF;
        } else if (live.silent(current, rules.interval())) {
            final @Nullable String kept = keepsNew(plan, wanted, rules, listed);
            if (kept != null) {
                if (kind.words().shown()) {
                    say(plan, kept);
                }
                return false;
            }
            reason = PlanDeputy.Why.SILENT;
        } else if (endsSoon(listed, rules) && keepsNew(plan, wanted, rules, listed) == null) {
            reason = PlanDeputy.Why.RENEWED;
        } else {
            return false;
        }
        if (current.why() != reason) {
            change(
                    plan,
                    current.key(),
                    task -> lasts(task, reason, rules) ? task : task.stopping(reason, now()));
        }
        final PlanDeputy.@Nullable Current judged = of(plan).current();
        if (judged != null && judged.stopAsked() == null) {
            // It called or was switched on again while it was judged.
            return false;
        }
        // Its rights are gone with that write, so that is told before Porelo is asked.
        tell();
        stopsAsked.put(current.key(), now());
        return porelo.stops().stop(project.name(), current.key(), current.task()).kind().gone()
                && ended(plan, current);
    }

    /** Whether Porelo was asked to stop a task within an interval; a clock set back counts not. */
    private boolean askedLately(final String key, final Duration interval) {
        final @Nullable Instant asked = stopsAsked.get(key);
        return asked != null && !now().isBefore(asked) && now().isBefore(asked.plus(interval));
    }

    /** Whether the reason a task was judged to stop for holds no more as the record stands. */
    private boolean lasts(
            final PlanDeputy task, final PlanDeputy.Why reason, final PlanTaskRules rules) {
        return switch (reason) {
            case SILENT -> !live.silent(Objects.requireNonNull(task.current()), rules.interval());
            case SWITCHED_OFF -> kind.on(task);
            case OVER, RENEWED -> false;
        };
    }

    private boolean endsSoon(final DeputyTasks.@Nullable Listed listed, final PlanTaskRules rules) {
        final @Nullable Instant end = listed == null ? null : listed.certifiedUntil();
        return end != null && !now().isBefore(end.minus(rules.interval()));
    }

    /**
     * What keeps a new task from starting now, so that stopping the one that runs would not help
     * the plan: words for the person, empty for what passes by itself, null where nothing does.
     */
    private @Nullable String keepsNew(
            final String plan,
            final Role role,
            final PlanTaskRules rules,
            final DeputyTasks.@Nullable Listed listed) {
        if (!due(plan, rules)) {
            return "";
        }
        final @Nullable String obstacle = obstacle(plan, role, rules);
        if (obstacle != null) {
            return obstacle;
        }
        return porelo.holds().usage() instanceof PlanHolds.Usage.Read read
                        && !limited(read, rules.agentAfter(listed == null ? "" : listed.agent()))
                ? null
                : kind.words().silentAtLimit();
    }

    /** Whether the new task's agent is at its limit; one nobody names is not. */
    private static boolean limited(final PlanHolds.Usage.Read read, final String agent) {
        return !agent.isBlank() && read.keeps(agent);
    }

    /** Whether an interval passed since the last Start of a task of the plan. */
    private boolean due(final String plan, final PlanTaskRules rules) {
        final @Nullable Instant last = of(plan).lastStart();
        return last == null || !now().isBefore(last.plus(rules.interval()));
    }

    /** What keeps a task from starting: words for the person, empty for what passes by itself. */
    private @Nullable String obstacle(
            final String plan, final Role role, final PlanTaskRules rules) {
        if (porelo.holds().read().blocksStarts()) {
            return kind.words().startsHeld();
        }
        if (project.vaultLocked().getAsBoolean()) {
            return kind.words().vaultLocked();
        }
        final @Nullable String missing = porelo.tools().missing(project.name(), role);
        if (missing != null) {
            return kind.words().toolsMissing(missing);
        }
        final List<String> order = List.of(rules.agent(), rules.model());
        if (signIns.wantsAnswer(order)) {
            signIns.answered(signIns.ask());
        }
        final SignInWaits.@Nullable Standing signIn = signIns.standing(order);
        if (signIn != null) {
            return kind.words().signIn(signIn.agent());
        }
        return switch (porelo.stocks().left(project.name(), StockPurposes.plan(plan))) {
            case KeyStocks.StockLeft.NotReadable unread -> kind.words().keysUnreadable();
            // Nobody tells the planner when a certification ends or is refused.
            case KeyStocks.StockLeft.Count count when count.keys() == 0 ->
                    project.keysToCome().test(plan) ? "" : kind.words().noKey();
            case KeyStocks.StockLeft.Count count ->
                    count.fitting(DeputyKeys.need(project.ownRepository().get())) == 0
                            ? kind.words().notReleased()
                            : gate.keeps(plan, count);
        };
    }

    private void start(final String plan, final Role role, final Work work) {
        if (!due(plan, kind.rules(work))) {
            // Why the last one failed says more than the wait after it.
            if (why.get(plan) == null) {
                say(plan, kind.words().nextTry());
            }
            return;
        }
        final boolean deputy = DeputyRecord.of(project.record().latest(), plan).on();
        if (kept(plan, role, kind.rules(work))) {
            return;
        }
        final @Nullable Instant last = of(plan).lastStart();
        final PlanDeputy.Current next = new PlanDeputy.Current(kind.key(plan), role, now());
        // Before its Start, so a planner stopped between the two finds the task by the key.
        if (!project.record()
                .ordered(kind, plan, deputy, task -> kind.on(task) ? task.ordered(next) : task)) {
            // The deputy was switched since it was judged, which also changes the keys it keeps.
            return;
        }
        send(plan, next, work, task -> task.notStarted(last), task -> task.notStarted(next.sent()));
    }

    private void startAgain(final String plan, final PlanDeputy.Current current, final Work work) {
        if (!due(plan, kind.rules(work)) || kept(plan, current.role(), kind.rules(work))) {
            return;
        }
        final PlanDeputy before = of(plan);
        if (!change(
                plan, current.key(), task -> mayStart(task) ? task.orderedAgain(now()) : task)) {
            // Its rights ended since it was judged.
            return;
        }
        // Its first Start may still make the task, so its key stays whatever this one is answered.
        send(plan, current, work, task -> task.notRepeated(before), task -> task);
    }

    /** Whether a task ordered before may still be sent to Porelo: never one whose rights ended. */
    private boolean mayStart(final PlanDeputy task) {
        final PlanDeputy.@Nullable Current current = task.current();
        return kind.on(task) && current != null && current.why() == null;
    }

    private boolean kept(final String plan, final Role role, final PlanTaskRules rules) {
        final @Nullable String obstacle = obstacle(plan, role, rules);
        if (obstacle == null) {
            // A wait for memory is told in its first words until its Start is answered otherwise,
            // since Porelo's figures change at every look and each change is an event of the plan.
            why.computeIfPresent(
                    plan, (id, words) -> words.startsWith(kind.words().memory()) ? words : null);
        } else if (obstacle.isEmpty()) {
            why.remove(plan);
        } else {
            why.put(plan, obstacle);
        }
        return obstacle != null;
    }

    /**
     * Sends a task's Start.
     *
     * @param untried what becomes of the task where Porelo tried nothing, so once that is lifted it
     *     goes out at once
     * @param refused what becomes of it where Porelo refused it
     */
    private void send(
            final String plan,
            final PlanDeputy.Current next,
            final Work work,
            final UnaryOperator<PlanDeputy> untried,
            final UnaryOperator<PlanDeputy> refused) {
        final PlanTaskRules rules = kind.rules(work);
        final List<String> order = List.of(rules.agent(), rules.model());
        final PoreloStarts.Outcome outcome =
                porelo.starts()
                        .start(
                                kind.order(
                                        project.name(),
                                        plan,
                                        project.planName().apply(plan),
                                        next,
                                        work));
        if (outcome instanceof PoreloStarts.Outcome.Refused answer
                && answer.refusal() instanceof PoreloStarts.Refusal.SignInNeeded needed) {
            signIns.refused(order, needed.agent());
        } else {
            signIns.forget(order::equals);
        }
        switch (outcome) {
            case PoreloStarts.Outcome.Started started -> {
                why.remove(plan);
                change(plan, next.key(), task -> task.running(started.container(), now()));
            }
            // Whether a task stands is found by the key at the next look.
            case PoreloStarts.Outcome.NoAnswer unknown -> {}
            case PoreloStarts.Outcome.Refused answer ->
                    refused(plan, next.key(), answer.refusal(), untried, refused);
        }
    }

    private void refused(
            final String plan,
            final String key,
            final PoreloStarts.Refusal refusal,
            final UnaryOperator<PlanDeputy> untried,
            final UnaryOperator<PlanDeputy> refused) {
        switch (refusal) {
            case PoreloStarts.Refusal.CallerKeyUsed used -> used(plan, key, used);
            case PoreloStarts.Refusal.StartsHeld held -> {
                change(plan, key, untried);
                say(plan, kind.words().startsHeld());
            }
            case PoreloStarts.Refusal.VaultLocked locked -> {
                change(plan, key, untried);
                say(plan, kind.words().vaultLocked());
            }
            case PoreloStarts.Refusal.MemoryShort little -> {
                change(plan, key, untried);
                final String memory = kind.words().memory();
                why.compute(
                        plan,
                        (id, words) ->
                                words != null && words.startsWith(memory)
                                        ? words
                                        : memory + little.detail());
            }
            case PoreloStarts.Refusal.SignInNeeded needed -> {
                change(plan, key, untried);
                why.put(plan, kind.words().signIn(needed.agent()));
            }
            case PoreloStarts.Refusal.NoCertifiedKey none -> {
                change(plan, key, refused);
                why.put(plan, kind.words().noKey());
            }
            case PoreloStarts.Refusal.NotReleased none -> {
                change(plan, key, refused);
                why.put(plan, kind.words().notReleased());
            }
            default -> {
                change(plan, key, refused);
                final StartRefusal said =
                        StartRefusal.clipped(refusal.name(), parameters(refusal), detail(refusal));
                final String words = said.detail().strip();
                why.put(
                        plan,
                        "SignInNeeded".equals(said.name())
                                ? kind.words()
                                        .notSignedIn(said.parameters().getOrDefault("agent", ""))
                                : kind.words().refused(words));
                told.accept(kind.words().refusedLine(plan, said.name(), words));
            }
        }
    }

    /** Keeps what is said of a plan's task, nothing where the words are empty. */
    private void say(final String plan, final String words) {
        if (!words.isEmpty()) {
            why.put(plan, words);
        }
    }

    /** Porelo's own words of a refusal, empty where it has none. */
    private static String detail(final PoreloStarts.Refusal refusal) {
        return switch (refusal) {
            case PoreloStarts.Refusal.Other other -> other.detail();
            case PoreloStarts.Refusal.ConversationUnreachable gone -> gone.detail();
            default -> "";
        };
    }

    /** What Porelo named beside a refusal, empty where it has none. */
    private static Map<String, String> parameters(final PoreloStarts.Refusal refusal) {
        final Map<String, String> named = new LinkedHashMap<>();
        if (refusal instanceof PoreloStarts.Refusal.Other other) {
            other.parameters().forEach(each -> named.put(each.name(), each.value()));
        }
        return named;
    }

    /** Settles a key Porelo refused as used: its Start made a task, failed, or is under way. */
    private void used(
            final String plan, final String key, final PoreloStarts.Refusal.CallerKeyUsed used) {
        switch (porelo.starts().usedKey(project.name(), key, used)) {
            // Where its task is gone by now, the next look finds that and ends it.
            case PoreloStarts.UsedKey.Ran ran ->
                    change(plan, key, task -> task.running(ran.container(), now()));
            case PoreloStarts.UsedKey.Free free -> failed(plan, key, "");
            case PoreloStarts.UsedKey.Kept left -> failed(plan, key, "; " + left.why());
            // Whether a task stands is found by the key at the next look.
            case PoreloStarts.UsedKey.Unsettled open -> {}
        }
    }

    private void failed(final String plan, final String key, final String left) {
        change(plan, key, task -> task.notStarted(now()));
        why.put(plan, kind.words().failed(left));
    }

    private boolean ended(final String plan, final PlanDeputy.Current current) {
        final PlanDeputy.@Nullable Current stands = of(plan).current();
        final boolean silent = stands != null && stands.why() == PlanDeputy.Why.SILENT;
        project.record()
                .change(
                        kind,
                        plan,
                        task -> held(task, current.key()) ? task.ended(now()) : task,
                        silent
                                ? new PlanEvent(
                                        0,
                                        now(),
                                        EventKind.TASK_STOPPED,
                                        Maker.PLANNER,
                                        kind.silent(),
                                        null,
                                        plan,
                                        Map.of())
                                : null);
        why.remove(plan);
        stopsAsked.remove(current.key());
        return true;
    }

    private boolean change(
            final String plan, final String key, final UnaryOperator<PlanDeputy> change) {
        return project.record()
                .change(kind, plan, task -> held(task, key) ? change.apply(task) : task, null);
    }

    private static boolean held(final PlanDeputy task, final String key) {
        final PlanDeputy.@Nullable Current current = task.current();
        return current != null && current.key().equals(key);
    }

    /**
     * Notes that a task called the planner, which is a sign of life of a plan's task where it is
     * one. Any other task changes nothing.
     *
     * @param key the key Porelo lists the calling task under
     * @return whether the task lives only now
     */
    boolean called(final String key) {
        for (final Map.Entry<String, PlanDeputy> each :
                kind.kept(project.record().latest()).entrySet()) {
            final PlanDeputy.@Nullable Current current = each.getValue().current();
            if (current != null && current.is(key)) {
                project.record()
                        .change(
                                kind,
                                each.getKey(),
                                task ->
                                        task.current() != null && task.current().is(key)
                                                ? task.called(now())
                                                : task,
                                null);
                final boolean begins = !lives(current, rules());
                if (begins) {
                    changed.run();
                }
                return begins;
            }
        }
        return false;
    }

    /** Tells once that the plans whose task lives are others than before. */
    private void tell() {
        final Snapshot work = project.record().latest();
        final Set<String> now = living(work, kind.kept(work).keySet());
        if (!now.equals(living)) {
            living = now;
            changed.run();
        }
    }

    /**
     * Finds the plans whose task lives, all by one reading of the record and the rules.
     *
     * @param plans the ids of the plans to judge
     * @return the ids of those whose task does
     */
    Set<String> living(final Collection<String> plans) {
        return living(project.record().latest(), plans);
    }

    private Set<String> living(final Snapshot work, final Collection<String> plans) {
        final PlanTaskRules rules = rules();
        final Set<String> found = new TreeSet<>();
        for (final String plan : plans) {
            if (lives(kind.kept(work, plan).current(), rules)) {
                found.add(plan);
            }
        }
        return found;
    }

    /** Whether a task lives, which one Porelo lists as not running does not. */
    private boolean lives(final PlanDeputy.@Nullable Current current, final PlanTaskRules rules) {
        if (current == null || !live.lives(current, rules.interval())) {
            return false;
        }
        final DeputyTasks.@Nullable Listed listed =
                porelo.tasks().of(project.name(), current.key());
        return listed == null
                || listed.afterRestart(current.called()) == DeputyTasks.AfterRestart.RUNS;
    }

    /**
     * Why the tasks of the plans do not go on by themselves.
     *
     * @return the words for the person, by the plan's id
     */
    Map<String, String> why() {
        return Map.copyOf(why);
    }

    /**
     * Why a plan's task does not go on by itself.
     *
     * @param plan the plan's id
     * @return the words for the person, or null where there is nothing to say
     */
    @Nullable String why(final String plan) {
        return allFailed || failed.contains(plan) ? kind.words().lookFailed() : why.get(plan);
    }

    /**
     * Whether a plan's task stands and fell silent, also while Porelo has not confirmed its stop.
     *
     * @param plan the plan's id
     * @return whether it did
     */
    boolean silent(final String plan) {
        final PlanDeputy.@Nullable Current current = of(plan).current();
        return current != null
                && current.task() != null
                && (current.why() == PlanDeputy.Why.SILENT
                        || current.why() == null && live.silent(current, rules().interval()));
    }

    private PlanTaskRules rules() {
        return kind.rules(project.rules().get());
    }

    private PlanDeputy of(final String plan) {
        return kind.kept(project.record().latest(), plan);
    }

    private Instant now() {
        return clock.instant();
    }
}
