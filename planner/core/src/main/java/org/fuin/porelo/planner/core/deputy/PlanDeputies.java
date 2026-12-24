package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one deputy alive for each running plan of a project whose work rules name a deputy role:
 * starts it before anything else of the plan, replaces one that ended, fell silent or whose
 * certificate ends, at most once an interval, and stops it with its plan. Two never run for one
 * plan: a new one starts only once Porelo says that the one before is gone.
 */
public final class PlanDeputies implements PlanStarts.Deputies {

    private static final String WAITS =
            "Its deputy waits after a restart of this computer and does not go on by itself. Start"
                    + " it again in Porelo, or stop it there, and the planner starts a new one.";

    private static final String NO_KEY =
            "Its deputy cannot start, as no certified key of the plan is left. Certify more keys"
                    + " for the plan in Porelo, and the plan goes on then.";

    private static final String NOT_RELEASED =
            "Its deputy cannot start, as no certified key of the plan is released for the project's"
                    + " own repository. Certify one that is in Porelo, and the plan goes on then.";

    /**
     * How long a Start without an answer is looked for after its plan is over: long past any build
     * of an image, and never shorter for a short interval.
     */
    private static final Duration LOST_AFTER = Duration.ofHours(24);

    /** How a plan stands. */
    public enum Standing {
        /** It runs. */
        RUNNING,
        /** It cannot be read now, so nothing of its deputy changes. */
        UNREAD
    }

    /**
     * The project whose plans have deputies.
     *
     * @param name its name
     * @param plans how each of its plans stands, by id; one not named is over or was never released
     * @param rules its work rules as read last
     * @param ownRepository its own repository, or null where it is not known; Porelo settles a
     *     deputy there
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param record its work record's deputies
     */
    public record Project(
            String name,
            Supplier<Map<String, Standing>> plans,
            Supplier<Work> rules,
            Supplier<@Nullable String> ownRepository,
            BooleanSupplier vaultLocked,
            DeputyWrites record) {}

    /**
     * Porelo as the deputies need it.
     *
     * @param starts its Start
     * @param lookup finds a task by its key
     * @param stops stops a task found by its key
     * @param stocks the stocks of certified keys
     * @param holds what keeps the account's starts back
     * @param tasks what its list says of a deputy's task
     * @param tools whether the project releases what the deputy's role needs
     */
    public record Porelo(
            PoreloStarts starts,
            TaskLookup lookup,
            RunStops stops,
            KeyStocks stocks,
            StartsHolds holds,
            DeputyTasks tasks,
            DeputyTools tools) {}

    private final Project project;

    private final Porelo porelo;

    private final LiveDeputy live;

    private final Clock clock;

    /** Told that a plan's deputy lives now or no longer, so the plan's starts are judged anew. */
    private final Runnable changed;

    private final Consumer<String> told;

    /** Why a plan's deputy does not go on by itself, by the plan's id. */
    private final Map<String, String> why = new ConcurrentHashMap<>();

    /** How the words of a deputy that waits for memory begin; Porelo's own follow. */
    private static final String MEMORY =
            "Its deputy waits for memory. The planner tries it again by itself. Porelo said: ";

    /** Whether the rules named a deputy role when they could last tell, or null before that. */
    private volatile @Nullable Boolean wantedAtLast;

    /** The plans whose deputy lived at the last look. */
    private Set<String> living = Set.of();

    /**
     * Keeps the deputies of one project.
     *
     * @param project the project
     * @param porelo Porelo
     * @param live judges whether a deputy lives
     * @param clock the time source
     * @param changed told that a deputy began or ceased to live; must not wait
     * @param told takes a line about a plan whose deputy could not be looked after or whose start
     *     Porelo refused
     */
    public PlanDeputies(
            final Project project,
            final Porelo porelo,
            final LiveDeputy live,
            final Clock clock,
            final Runnable changed,
            final Consumer<String> told) {
        this.project = project;
        this.porelo = porelo;
        this.live = live;
        this.clock = clock;
        this.changed = changed;
        this.told = told;
    }

    /** Looks after the deputy of each plan once: starts, replaces and stops what is due. */
    public synchronized void look() {
        final Map<String, Standing> plans = project.plans().get();
        final Set<String> ids = new TreeSet<>(plans.keySet());
        project.record()
                .latest()
                .deputies()
                .forEach(
                        (plan, deputy) -> {
                            if (deputy.current() != null) {
                                ids.add(plan);
                            }
                        });
        why.keySet().retainAll(ids);
        for (final String plan : ids) {
            try {
                look(plan, plans.get(plan));
            } catch (final RuntimeException failed) {
                told.accept("the deputy of the plan " + plan + " was not looked after: " + failed);
            }
        }
        tell();
    }

    private void look(final String plan, final @Nullable Standing standing) {
        // Times left ahead by a clock set back would count for as long as it takes to catch up.
        final PlanDeputy kept = of(plan);
        if (!kept.notAfter(now()).equals(kept)) {
            project.record().change(plan, deputy -> deputy.notAfter(now()), null);
        }
        final Work work = project.rules().get();
        final @Nullable Role role = DeputyRole.of(work);
        // A role that cannot be read now may still be there; a plan that is over needs none.
        if (standing == Standing.UNREAD || standing == Standing.RUNNING && hidden(work)) {
            return;
        }
        final @Nullable Role wanted = standing == Standing.RUNNING ? role : null;
        final PlanDeputy.@Nullable Current current = of(plan).current();
        if (current != null && !gone(plan, current, wanted, work.deputy())) {
            return;
        }
        if (wanted == null) {
            why.remove(plan);
        } else {
            start(plan, wanted, work.deputy());
        }
    }

    /** Follows the deputy's task, stopping it where it must go; whether none is left of it. */
    private boolean gone(
            final String plan,
            final PlanDeputy.Current current,
            final @Nullable Role wanted,
            final DeputyRules rules) {
        final DeputyTasks.@Nullable Listed listed =
                porelo.tasks().of(project.name(), current.key());
        if (listed != null && listed.afterRestart() == DeputyTasks.AfterRestart.NOT_BACK) {
            return ended(plan, current);
        }
        if (listed != null
                && listed.afterRestart() == DeputyTasks.AfterRestart.WAITS
                && wanted != null
                && current.stopAsked() == null) {
            why.put(plan, WAITS);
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
                startAgain(plan, current, rules);
                yield false;
            }
            case TaskLookup.Found.Task task when task.state() == TaskLookup.State.ENDED ->
                    ended(plan, current);
            case TaskLookup.Found.Task task -> {
                why.remove(plan);
                change(plan, current.key(), deputy -> deputy.running(task.container(), now()));
                yield stopped(plan, wanted, rules, listed);
            }
        };
    }

    /** Stops the running deputy where it is due; whether Porelo confirmed that it is gone. */
    private boolean stopped(
            final String plan,
            final @Nullable Role wanted,
            final DeputyRules rules,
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
        } else if (live.silent(current, rules) && replaceable(plan, wanted, rules, listed)) {
            reason = PlanDeputy.Why.SILENT;
        } else if (endsSoon(listed, rules) && replaceable(plan, wanted, rules, listed)) {
            reason = PlanDeputy.Why.RENEWED;
        } else {
            return false;
        }
        change(plan, current.key(), deputy -> deputy.stopping(reason, now()));
        // Its rights are gone with that write, so the plan is held before Porelo is asked.
        tell();
        return porelo.stops().stop(project.name(), current.key(), current.task()).kind().gone()
                && ended(plan, current);
    }

    private boolean endsSoon(final DeputyTasks.@Nullable Listed listed, final DeputyRules rules) {
        final @Nullable Instant end = listed == null ? null : listed.certifiedUntil();
        return end != null && !now().isBefore(end.minus(rules.interval()));
    }

    /** Whether a new deputy could start now, so that stopping the one that runs helps the plan. */
    private boolean replaceable(
            final String plan,
            final Role role,
            final DeputyRules rules,
            final DeputyTasks.@Nullable Listed listed) {
        return due(plan, rules)
                && obstacle(plan, role) == null
                && porelo.holds().usage() instanceof PlanHolds.Usage.Read read
                && !limited(read, rules.agentAfter(listed == null ? "" : listed.agent()));
    }

    /** Whether the new deputy's agent is at its limit; one nobody names is not. */
    private static boolean limited(final PlanHolds.Usage.Read read, final String agent) {
        return !agent.isBlank() && read.keeps(agent);
    }

    /** Whether an interval passed since the last Start of a deputy of the plan. */
    private boolean due(final String plan, final DeputyRules rules) {
        final @Nullable Instant last = of(plan).lastStart();
        return last == null || !now().isBefore(last.plus(rules.interval()));
    }

    /** What keeps a deputy from starting: words for the person, empty for what passes by itself. */
    private @Nullable String obstacle(final String plan, final Role role) {
        if (porelo.holds().read().blocksStarts() || project.vaultLocked().getAsBoolean()) {
            return "";
        }
        final @Nullable String missing = porelo.tools().missing(project.name(), role);
        if (missing != null) {
            return "Its deputy cannot start. " + missing;
        }
        return switch (porelo.stocks().left(project.name(), StockPurposes.plan(plan))) {
            case KeyStocks.StockLeft.NotReadable unread -> "";
            case KeyStocks.StockLeft.Count count when count.keys() == 0 -> NO_KEY;
            case KeyStocks.StockLeft.Count count ->
                    count.fitting(DeputyKeys.need(project.ownRepository().get())) == 0
                            ? NOT_RELEASED
                            : null;
        };
    }

    private void start(final String plan, final Role role, final DeputyRules rules) {
        if (!due(plan, rules) || kept(plan, role)) {
            return;
        }
        final @Nullable Instant last = of(plan).lastStart();
        final PlanDeputy.Current next =
                new PlanDeputy.Current(UUID.randomUUID().toString(), role, now());
        // Before its Start, so a planner stopped between the two finds the task by the key.
        project.record().change(plan, deputy -> deputy.ordered(next), null);
        send(
                plan,
                next,
                rules,
                deputy -> deputy.notStarted(last),
                deputy -> deputy.notStarted(next.sent()));
    }

    private void startAgain(
            final String plan, final PlanDeputy.Current current, final DeputyRules rules) {
        if (!due(plan, rules) || kept(plan, current.role())) {
            return;
        }
        final PlanDeputy before = of(plan);
        change(plan, current.key(), deputy -> deputy.orderedAgain(now()));
        // Its first Start may still make the task, so its key stays whatever this one is answered.
        send(
                plan,
                current,
                rules,
                deputy ->
                        new PlanDeputy(
                                before.current(), before.lastStart(), deputy.ran(), deputy.acts()),
                deputy -> deputy);
    }

    private boolean kept(final String plan, final Role role) {
        final @Nullable String obstacle = obstacle(plan, role);
        if (obstacle == null) {
            // A wait for memory is told in its first words until its Start is answered otherwise,
            // since Porelo's figures change at every look and each change is an event of the plan.
            why.computeIfPresent(plan, (id, words) -> words.startsWith(MEMORY) ? words : null);
        } else if (obstacle.isEmpty()) {
            why.remove(plan);
        } else {
            why.put(plan, obstacle);
        }
        return obstacle != null;
    }

    /**
     * Sends a deputy's Start.
     *
     * @param untried what becomes of the deputy where Porelo tried nothing, so once that is lifted
     *     it goes out at once
     * @param refused what becomes of it where Porelo refused it
     */
    private void send(
            final String plan,
            final PlanDeputy.Current next,
            final DeputyRules rules,
            final UnaryOperator<PlanDeputy> untried,
            final UnaryOperator<PlanDeputy> refused) {
        switch (porelo.starts()
                .start(DeputyOrder.of(project.name(), plan, next.key(), next.role(), rules))) {
            case PoreloStarts.Outcome.Started started -> {
                why.remove(plan);
                change(plan, next.key(), deputy -> deputy.running(started.container(), now()));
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
                why.compute(
                        plan,
                        (id, words) ->
                                words != null && words.startsWith(MEMORY)
                                        ? words
                                        : MEMORY + little.detail());
            }
            case PoreloStarts.Refusal.NoCertifiedKey none -> {
                change(plan, key, refused);
                why.put(plan, NO_KEY);
            }
            case PoreloStarts.Refusal.NotReleased none -> {
                change(plan, key, refused);
                why.put(plan, NOT_RELEASED);
            }
            default -> {
                change(plan, key, refused);
                final StartRefusal said =
                        StartRefusal.clipped(refusal.name(), Map.of(), detail(refusal));
                final String words = said.detail().strip();
                why.put(
                        plan,
                        "Porelo refused the start of its deputy ("
                                + said.name()
                                + "). The planner tries it again by itself."
                                + (words.isEmpty() ? "" : " Porelo said: " + words));
                told.accept(
                        "Porelo refused the start of the deputy of the plan "
                                + plan
                                + " ("
                                + said.name()
                                + ")"
                                + (words.isEmpty() ? "" : ": " + words.replaceAll("\\s+", " ")));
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

    /** Settles a key Porelo refused as used: its Start made a task, failed, or is under way. */
    private void used(
            final String plan, final String key, final PoreloStarts.Refusal.CallerKeyUsed used) {
        switch (porelo.starts().usedKey(project.name(), key, used)) {
            // Where its task is gone by now, the next look finds that and ends it.
            case PoreloStarts.UsedKey.Ran ran ->
                    change(plan, key, deputy -> deputy.running(ran.container(), now()));
            case PoreloStarts.UsedKey.Free free -> failed(plan, key, "");
            case PoreloStarts.UsedKey.Kept left -> failed(plan, key, "; " + left.why());
            // Whether a task stands is found by the key at the next look.
            case PoreloStarts.UsedKey.Unsettled open -> {}
        }
    }

    private void failed(final String plan, final String key, final String left) {
        change(plan, key, deputy -> deputy.notStarted(now()));
        why.put(
                plan,
                "An earlier try to start its deputy failed and used its key"
                        + left
                        + ". The planner tries it again by itself.");
    }

    private boolean ended(final String plan, final PlanDeputy.Current current) {
        final PlanDeputy.@Nullable Current stands = of(plan).current();
        final boolean silent = stands != null && stands.why() == PlanDeputy.Why.SILENT;
        project.record()
                .change(
                        plan,
                        deputy -> held(deputy, current.key()) ? deputy.ended(now()) : deputy,
                        silent
                                ? new PlanEvent(
                                        0,
                                        now(),
                                        EventKind.TASK_STOPPED,
                                        Maker.PLANNER,
                                        PlanReasons.DEPUTY_SILENT,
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
                .change(plan, deputy -> held(deputy, key) ? change.apply(deputy) : deputy, null);
    }

    private static boolean held(final PlanDeputy deputy, final String key) {
        final PlanDeputy.@Nullable Current current = deputy.current();
        return current != null && current.key().equals(key);
    }

    /**
     * Notes that a task called the planner, which is a plan's deputy's life where the task is one.
     * Any other task changes nothing.
     *
     * @param key the key Porelo lists the calling task under
     */
    public void called(final String key) {
        for (final Map.Entry<String, PlanDeputy> each :
                project.record().latest().deputies().entrySet()) {
            final PlanDeputy.@Nullable Current current = each.getValue().current();
            if (current != null && current.is(key)) {
                project.record()
                        .change(
                                each.getKey(),
                                deputy -> held(deputy, key) ? deputy.called(now()) : deputy,
                                null);
                if (current.called() == null || live.silent(current, rules())) {
                    changed.run();
                }
                return;
            }
        }
    }

    /** Tells once that the plans whose deputy lives are others than before. */
    private void tell() {
        final Snapshot work = project.record().latest();
        final DeputyRules rules = rules();
        final Set<String> now = new TreeSet<>();
        for (final String plan : work.deputies().keySet()) {
            if (lives(work, plan, rules)) {
                now.add(plan);
            }
        }
        if (!now.equals(living)) {
            living = now;
            changed.run();
        }
    }

    @Override
    public Map<String, PlanHeld> missing(final Collection<String> plans) {
        if (!wanted()) {
            return Map.of();
        }
        final Snapshot work = project.record().latest();
        final DeputyRules rules = rules();
        final Map<String, PlanHeld> held = new LinkedHashMap<>();
        for (final String plan : plans) {
            if (!lives(work, plan, rules)) {
                final @Nullable String words = why.get(plan);
                held.put(
                        plan,
                        words == null
                                ? new PlanHeld(PlanHeld.Code.NO_DEPUTY)
                                : new PlanHeld(PlanHeld.Code.NO_DEPUTY, words, List.of()));
            }
        }
        return held;
    }

    /** Whether a plan's deputy lives, which one Porelo lists as not running does not. */
    private boolean lives(final Snapshot work, final String plan, final DeputyRules rules) {
        final PlanDeputy.@Nullable Current current = DeputyRecord.of(work, plan).current();
        if (current == null || !live.lives(work, plan, rules)) {
            return false;
        }
        final DeputyTasks.@Nullable Listed listed =
                porelo.tasks().of(project.name(), current.key());
        return listed == null || listed.afterRestart() == DeputyTasks.AfterRestart.RUNS;
    }

    @Override
    public boolean wanted() {
        final Work work = project.rules().get();
        if (!hidden(work)) {
            wantedAtLast = DeputyRole.of(work) != null;
            return wantedAtLast;
        }
        final @Nullable Boolean before = wantedAtLast;
        // A planner begun anew knows it from the deputies its record keeps.
        return before != null ? before : !project.record().latest().deputies().isEmpty();
    }

    /** Whether the rules name no deputy role and have a fault, which may be what hides it. */
    private static boolean hidden(final Work work) {
        return DeputyRole.of(work) == null && !work.faults().isEmpty();
    }

    private DeputyRules rules() {
        return project.rules().get().deputy();
    }

    private PlanDeputy of(final String plan) {
        return DeputyRecord.of(project.record().latest(), plan);
    }

    private Instant now() {
        return clock.instant();
    }
}
