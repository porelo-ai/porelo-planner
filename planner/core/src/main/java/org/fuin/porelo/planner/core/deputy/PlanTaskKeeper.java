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
 * Keeps one standing task of a kind alive for each running plan of a project whose work rules name
 * a role for it: starts it, replaces one that ended, fell silent or whose certificate ends, at most
 * once an interval, and stops it with its plan. Two never run for one plan: a new one starts only
 * once Porelo says that the one before is gone.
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

    /** Told that a plan's task lives now or no longer, so the plan's starts are judged anew. */
    private final Runnable changed;

    private final Consumer<String> told;

    /** Why a plan's task does not go on by itself, by the plan's id. */
    private final Map<String, String> why = new ConcurrentHashMap<>();

    /** The starts of a task that wait for their agent's sign-in, by the agent and model ordered. */
    private final SignInWaits signIns;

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
        signIns.pass();
        for (final String plan : ids) {
            try {
                look(plan, plans.get(plan));
            } catch (final RuntimeException failed) {
                told.accept(kind.words().notLookedAfter(plan, failed));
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
        // A role that cannot be read now may still be there; a plan that is over needs none.
        if (standing == PlanDeputies.Standing.UNREAD
                || standing == PlanDeputies.Standing.RUNNING && kind.hidden(work)) {
            return;
        }
        final @Nullable Role wanted = standing == PlanDeputies.Standing.RUNNING ? role : null;
        final PlanDeputy.@Nullable Current current = of(plan).current();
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
        if (listed != null && listed.afterRestart() == DeputyTasks.AfterRestart.NOT_BACK) {
            return ended(plan, current);
        }
        if (listed != null
                && listed.afterRestart() == DeputyTasks.AfterRestart.WAITS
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
                if (wanted == null) {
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
        final @Nullable Instant asked = current.stopAsked();
        if (asked != null && now().isBefore(asked.plus(rules.interval()))) {
            return false;
        }
        final PlanDeputy.Why reason;
        if (wanted == null) {
            reason = PlanDeputy.Why.OVER;
        } else if (current.why() != null) {
            reason = current.why();
        } else if (live.silent(current, rules.interval())
                && replaceable(plan, wanted, rules, listed)) {
            reason = PlanDeputy.Why.SILENT;
        } else if (endsSoon(listed, rules) && replaceable(plan, wanted, rules, listed)) {
            reason = PlanDeputy.Why.RENEWED;
        } else {
            return false;
        }
        change(
                plan,
                current.key(),
                task ->
                        reason == PlanDeputy.Why.SILENT
                                        && !live.silent(
                                                Objects.requireNonNull(task.current()),
                                                rules.interval())
                                ? task
                                : task.stopping(reason, now()));
        final PlanDeputy.@Nullable Current judged = of(plan).current();
        if (judged != null && judged.stopAsked() == null) {
            // It called while it was judged, so it lives.
            return false;
        }
        // Its rights are gone with that write, so that is told before Porelo is asked.
        tell();
        return porelo.stops().stop(project.name(), current.key(), current.task()).kind().gone()
                && ended(plan, current);
    }

    private boolean endsSoon(final DeputyTasks.@Nullable Listed listed, final PlanTaskRules rules) {
        final @Nullable Instant end = listed == null ? null : listed.certifiedUntil();
        return end != null && !now().isBefore(end.minus(rules.interval()));
    }

    /** Whether a new task could start now, so that stopping the one that runs helps the plan. */
    private boolean replaceable(
            final String plan,
            final Role role,
            final PlanTaskRules rules,
            final DeputyTasks.@Nullable Listed listed) {
        return due(plan, rules)
                && obstacle(plan, role, rules) == null
                && porelo.holds().usage() instanceof PlanHolds.Usage.Read read
                && !limited(read, rules.agentAfter(listed == null ? "" : listed.agent()));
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
        if (porelo.holds().read().blocksStarts() || project.vaultLocked().getAsBoolean()) {
            return "";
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
            case KeyStocks.StockLeft.NotReadable unread -> "";
            case KeyStocks.StockLeft.Count count when count.keys() == 0 -> kind.words().noKey();
            case KeyStocks.StockLeft.Count count ->
                    count.fitting(DeputyKeys.need(project.ownRepository().get())) == 0
                            ? kind.words().notReleased()
                            : gate.keeps(plan, count);
        };
    }

    private void start(final String plan, final Role role, final Work work) {
        if (!due(plan, kind.rules(work)) || kept(plan, role, kind.rules(work))) {
            return;
        }
        final @Nullable Instant last = of(plan).lastStart();
        final PlanDeputy.Current next = new PlanDeputy.Current(kind.key(plan), role, now());
        // Before its Start, so a planner stopped between the two finds the task by the key.
        project.record().change(kind, plan, task -> task.ordered(next), null);
        send(plan, next, work, task -> task.notStarted(last), task -> task.notStarted(next.sent()));
    }

    private void startAgain(final String plan, final PlanDeputy.Current current, final Work work) {
        if (!due(plan, kind.rules(work)) || kept(plan, current.role(), kind.rules(work))) {
            return;
        }
        final PlanDeputy before = of(plan);
        change(plan, current.key(), task -> task.orderedAgain(now()));
        // Its first Start may still make the task, so its key stays whatever this one is answered.
        send(
                plan,
                current,
                work,
                task ->
                        new PlanDeputy(
                                before.current(), before.lastStart(), task.ran(), task.acts()),
                task -> task);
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
            case PoreloStarts.Refusal.StartsHeld held -> change(plan, key, untried);
            case PoreloStarts.Refusal.VaultLocked locked -> change(plan, key, untried);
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
        return true;
    }

    private void change(
            final String plan, final String key, final UnaryOperator<PlanDeputy> change) {
        project.record()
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
     */
    void called(final String key) {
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
                if (current.called() == null || live.silent(current, rules().interval())) {
                    changed.run();
                }
                return;
            }
        }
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
        return listed == null || listed.afterRestart() == DeputyTasks.AfterRestart.RUNS;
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
        return why.get(plan);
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
