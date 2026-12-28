package org.fuin.porelo.planner.app;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.HandedIdeas;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.StageOrder;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The checks of a work record read from its file: every run, offer, place, kept refusal and handed
 * idea or result must be one this planner could have written. It reads no file and writes nothing.
 */
final class RecordValidation {

    private RecordValidation() {}

    private static void planId(final String id) {
        if (!PlanIds.valid(id)) {
            throw new IllegalArgumentException("a plan id fails its check");
        }
    }

    private static void present(final @Nullable Object... values) {
        for (final @Nullable Object value : values) {
            java.util.Objects.requireNonNull(value);
        }
    }

    static void validate(final WorkRecord.Document doc) {
        doc.ideas().forEach(HandedIdeas::validate);
        doc.followed()
                .keySet()
                .forEach(
                        offer -> {
                            if (!HandedIdeas.offerKey(offer)) {
                                throw new IllegalArgumentException(
                                        "a followed offer fails its check");
                            }
                        });
        doc.reports().keySet().forEach(Ids::task);
        doc.results().forEach(HandedResults::validate);
        doc.planEvents().keySet().forEach(RecordValidation::planId);
        doc.markings().forEach(RecordValidation::checkedMarking);
        doc.moves()
                .waiting()
                .forEach(
                        (key, issues) -> {
                            RunKeys.checked(key);
                            issues.keySet().forEach(Ids::issue);
                        });
        // The build itself refuses what no build holds.
        doc.builds().keySet().forEach(Ids::issue);
        // A count below one is refused by the refused starts themselves.
        doc.refusedStarts()
                .forEach(
                        (issue, refused) -> {
                            Ids.issue(issue);
                            planId(refused.plan());
                        });
        doc.deputy().forEach(DeputyItem::checked);
        planTasks(doc.deputies());
        planTasks(doc.assistants());
        // What a report must hold beside its names is refused by the report itself.
        doc.reported()
                .forEach(
                        (offer, report) -> {
                            planId(report.plan());
                            Ids.task(report.task());
                            report.issues().forEach(Ids::issue);
                        });
        doc.splits().forEach(RecordValidation::split);
        final Set<String> ids = new HashSet<>();
        doc.runs()
                .forEach(
                        (key, run) -> {
                            RunKeys.checked(key);
                            final String story = run.story();
                            final @Nullable String plan = run.plan();
                            if (plan != null) {
                                planId(plan);
                            }
                            present(
                                    run.to(),
                                    run.mode(),
                                    run.comment(),
                                    run.coordinator(),
                                    run.since());
                            if (!key.equals(RunKeys.of(run))
                                    || !UUID.fromString(run.id()).toString().equals(run.id())
                                    || run.readingRounds() < 1) {
                                throw new IllegalArgumentException("a run fails its check");
                            }
                            final PendingSave mark = run.pending();
                            if (mark != null) {
                                PendingSave.checked(mark);
                            }
                            run.issues()
                                    .forEach(
                                            (id, progress) -> {
                                                Ids.issue(id);
                                                present(progress.reason(), progress.answer());
                                                progress.findings()
                                                        .forEach(
                                                                f ->
                                                                        present(
                                                                                f.severity(),
                                                                                f.text()));
                                                if (progress.rounds().rounds() < 0
                                                        || progress.rounds().roundsMost() < 1
                                                        || progress.findings().size() > 100) {
                                                    throw new IllegalArgumentException(
                                                            "an issue fails its check");
                                                }
                                            });
                            for (final Offer offer : run.offers()) {
                                final String machine = offer.machine();
                                if (machine != null) {
                                    WorkInputs.checkedMachine(machine);
                                }
                                // The parts Start is handed are the rule's role's, and a role
                                // the work rules would not load is none a record may hold.
                                final org.fuin.porelo.planner.core.Role role =
                                        offer.arguments().role();
                                if (role == null
                                        || !role.equals(offer.binding().role())
                                        || !role.broken().isEmpty()) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                present(
                                        offer.arguments().agent(),
                                        offer.arguments().model(),
                                        offer.arguments().mode(),
                                        offer.arguments().prompt(),
                                        offer.binding().role().name(),
                                        offer.binding().state(),
                                        offer.binding().mode(),
                                        offer.binding().rule().done(),
                                        offer.binding().rule().per(),
                                        offer.status(),
                                        offer.fingerprint(),
                                        offer.reworkComment());
                                if (!ids.add(offer.id())
                                        || offer.reworkComment()
                                                        .codePointCount(
                                                                0, offer.reworkComment().length())
                                                > 4000
                                        || !UUID.fromString(offer.id())
                                                .toString()
                                                .equals(offer.id())
                                        || !story.equals(offer.binding().story())
                                        || !offer.arguments()
                                                .issues()
                                                .equals(offer.binding().issues())
                                        || !offer.arguments()
                                                .repository()
                                                .equals(offer.binding().repository())
                                        || !Set.of("OFFERED", "STARTED", "ENDED", "STOPPED", "VOID")
                                                .contains(offer.status())) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                final String effort = offer.arguments().effort();
                                final String used = offer.arguments().used();
                                if (effort != null && !WorkRule.sound(effort)
                                        || used != null && !WorkRule.sound(used)
                                        || offer.arguments().basis().length() > 4000
                                        || !givenFits(offer.arguments())
                                        || !offer.arguments().parameters().isEmpty()
                                                && offer.arguments().discussion()) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                final SaveFailure refusal = offer.refusal();
                                if (refusal != null) {
                                    checkedRefusal(refusal);
                                }
                                final StartRefusal startRefusal = offer.startRefusal();
                                if (startRefusal != null) {
                                    // A refusal stands on an offer never started, or on a started
                                    // one whose task is not stopped: it holds work, or Porelo has
                                    // not answered the stop.
                                    final boolean startedOk =
                                            offer.status().equals("STARTED")
                                                    && (startRefusal
                                                                    .name()
                                                                    .equals(WorkRun.HOLDS_WORK)
                                                            || startRefusal
                                                                    .name()
                                                                    .equals(WorkRun.STOP_PENDING));
                                    if (!startedOk
                                            && !offer.status().equals("OFFERED")
                                            && !offer.status().equals("VOID")) {
                                        throw new IllegalArgumentException(
                                                "an offer fails its check");
                                    }
                                    try {
                                        WorkInputs.checkedStartRefusal(startRefusal);
                                    } catch (final WorkRefusal invalid) {
                                        throw new IllegalArgumentException(
                                                "an offer fails its check", invalid);
                                    }
                                }
                                checkedJudged(offer.judged());
                                final org.fuin.porelo.planner.core.work.Claim claim = offer.claim();
                                if (claim != null
                                        && claim.marks().values().stream()
                                                .anyMatch(
                                                        kept ->
                                                                kept.isBlank()
                                                                        || kept.length() > 200)) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                if (claim != null
                                        && claim.from().entrySet().stream()
                                                .anyMatch(
                                                        taken ->
                                                                taken.getKey().isBlank()
                                                                        || taken.getKey().length()
                                                                                > 200
                                                                        || taken.getValue()
                                                                                .isBlank()
                                                                        || taken.getValue().length()
                                                                                > 200)) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                final NextStep.Settings rework = offer.rework();
                                if (rework != null) {
                                    present(rework.mode(), rework.agent(), rework.model());
                                    if (rework.mode().length() > 128
                                            || rework.agent().length() > 128
                                            || rework.model().length() > 128) {
                                        throw new IllegalArgumentException(
                                                "an offer fails its check");
                                    }
                                }
                                if (Set.of("STARTED", "ENDED", "STOPPED")
                                        .contains(offer.status())) {
                                    present(offer.task(), offer.containerId(), offer.since());
                                }
                                // A void offer keeps its end, if it had one, as a carried
                                // run does; every other bound offer has ended exactly when
                                // its status says so.
                                if (offer.task() != null
                                        && !offer.status().equals("VOID")
                                        && offer.status().equals("ENDED")
                                                != (offer.ended() != null)) {
                                    throw new IllegalArgumentException("an offer fails its check");
                                }
                                if (offer.task() != null) {
                                    WorkInputs.checkedReport(
                                            offer.task(),
                                            new Report(
                                                    offer.id(),
                                                    offer.ended() != null
                                                            ? Event.ENDED
                                                            : Event.STARTED,
                                                    String.valueOf(offer.containerId()),
                                                    machine == null ? "unknown" : machine,
                                                    offer.ended()));
                                }
                            }
                            run.places().forEach((id, place) -> checkedPlace(run, id, place));
                            checkedPlaceOffers(run);
                            checkedHeldBack(run);
                        });
    }

    /**
     * Refuses a kept place of an issue the run does not hold, one whose reviewed head is no commit,
     * one whose run started by hand started at no instant, or one whose author run is no ended or
     * void offer of the run owning the issue whose role pushes work, bound to the place's task in a
     * container; and one marked at work by hand whose start lies before its last author run's end.
     */
    private static void checkedPlace(final Run run, final String issue, final IssuePlace place) {
        Ids.issue(issue);
        if (!run.issues().containsKey(issue)) {
            throw new IllegalArgumentException("a place fails its check");
        }
        final String reviewed = place.reviewed();
        if (reviewed != null && !ReviewOpen.commit(reviewed)) {
            throw new IllegalArgumentException("a place fails its check");
        }
        final String again = place.again();
        java.time.Instant startedByHand = null;
        if (again != null) {
            try {
                startedByHand = java.time.Instant.parse(again);
            } catch (final java.time.format.DateTimeParseException noTime) {
                throw new IllegalArgumentException("a place fails its check", noTime);
            }
        }
        for (final String id : place.authorRuns()) {
            if (run.offers().stream()
                    .noneMatch(
                            o ->
                                    o.id().equals(id)
                                            && o.binding().issues().contains(issue)
                                            && o.binding().role().pushesWork()
                                            && Set.of("ENDED", "VOID").contains(o.status())
                                            && o.ended() != null
                                            && place.task().equals(o.task())
                                            && o.containerId() != null)) {
                throw new IllegalArgumentException("a place fails its check");
            }
        }
        if (startedByHand != null) {
            final String last = place.authorRuns().getLast();
            final Ended end =
                    run.offers().stream()
                            .filter(o -> o.id().equals(last))
                            .findFirst()
                            .map(Offer::ended)
                            .orElseThrow();
            try {
                if (startedByHand.isBefore(WorkInputs.reportedAt(end.at()))) {
                    throw new IllegalArgumentException("a place fails its check");
                }
            } catch (final java.time.format.DateTimeParseException noTime) {
                throw new IllegalArgumentException("a place fails its check", noTime);
            }
        }
    }

    /**
     * Refuses an offer a read of a kept place or a freed issue made that is named twice, or that is
     * neither an offer of the run sent back to its own work at a gate push or at its task's own
     * pull request, nor one that reads another task's work at a place, nor the building work at no
     * place of one issue of the run's, that hands back no result and reads nothing.
     */
    private static void checkedPlaceOffers(final Run run) {
        if (Set.copyOf(run.placeOffers()).size() != run.placeOffers().size()) {
            throw new IllegalArgumentException("a place's offer fails its check");
        }
        for (final String id : run.placeOffers()) {
            if (run.offers().stream()
                    .noneMatch(
                            o ->
                                    o.id().equals(id)
                                            && (o.arguments().place() != null
                                                            && (o.arguments().again()
                                                                            && (o.arguments()
                                                                                                    .place()
                                                                                                    .gatePush()
                                                                                            != null
                                                                                    || o.arguments()
                                                                                                    .place()
                                                                                                    .ownPullRequest()
                                                                                            != null)
                                                                    || o.arguments()
                                                                                    .atAnothersWork()
                                                                            && o.binding()
                                                                                    .reading())
                                                    || WorkRun.freedOffer(run, o)
                                                            && o.binding()
                                                                    .story()
                                                                    .equals(run.story())
                                                            && run.issues()
                                                                    .containsKey(
                                                                            o.binding()
                                                                                    .issues()
                                                                                    .getFirst())))) {
                throw new IllegalArgumentException("a place's offer fails its check");
            }
        }
    }

    /** Refuses a version an offer was judged on that names no item or no version. */
    private static void checkedJudged(final Map<String, String> judged) {
        judged.forEach(
                (id, version) -> {
                    Ids.issue(id);
                    if (version.isBlank()) {
                        throw new IllegalArgumentException("an offer fails its check");
                    }
                });
    }

    /** Refuses a note of marks of no plan, under no group as the planner draws them. */
    private static void checkedMarking(
            final String plan, final org.fuin.porelo.planner.core.work.Marking marking) {
        planId(plan);
        marking.issues().forEach(Ids::issue);
        if (marking.groups().isEmpty()) {
            throw new IllegalArgumentException("a note of marks fails its check");
        }
        marking.groups().forEach(group -> drawnId(group, "a note of marks"));
        checkedBlockers(marking.blockers());
        final org.fuin.porelo.planner.core.work.Marking.@Nullable Adding adding = marking.adding();
        if (adding != null) {
            checkedBlockers(adding.blockers());
            if (!marking.groups().contains(adding.group())) {
                throw new IllegalArgumentException("a note of marks fails its check");
            }
        }
        final org.fuin.porelo.planner.core.work.Marking.@Nullable Joining joins = marking.joins();
        if (joins != null) {
            Ids.story(joins.story());
            if (joins.issues().isEmpty() || !marking.issues().containsAll(joins.issues())) {
                throw new IllegalArgumentException("a note of marks fails its check");
            }
        }
    }

    private static void checkedBlockers(final Map<String, List<String>> blockers) {
        blockers.forEach(
                (issue, by) -> {
                    Ids.issue(issue);
                    by.forEach(Ids::issue);
                });
    }

    private static void drawnId(final String id, final String of) {
        if (!UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException(of + " fails its check");
        }
    }

    /** Refuses a split of no story or plan, and one that is done with an issue still unknown. */
    private static void split(final String id, final StorySplit split) {
        drawnId(id, "a story's split");
        planId(split.plan());
        Ids.story(split.story());
        for (final StorySplit.Part part : split.parts()) {
            drawnId(part.group(), "a split's issue");
            Ids.name(part.repository());
            final @Nullable String issue = part.issue();
            if (issue != null) {
                Ids.issue(issue);
            }
        }
        if (!id.equals(split.id())
                || split.revision() != null
                        && !split.parts().stream().allMatch(StorySplit.Part::known)) {
            throw new IllegalArgumentException("a story's split fails its check");
        }
    }

    /**
     * Refuses an issue held back, or the one a Start named, that is no issue's id, an analysis
     * named by no analysis's id, an issue held back named twice, and what one waited for that names
     * no issue or one twice.
     */
    private static void checkedHeldBack(final Run run) {
        final @Nullable String named = run.issue();
        if (named != null) {
            Ids.issue(named);
        }
        // An end that is no instant would be shown to the person as one.
        final @Nullable String end = run.lastReleaseEnd();
        if (end != null) {
            try {
                java.time.Instant.parse(end);
            } catch (final java.time.format.DateTimeParseException noTime) {
                throw new IllegalArgumentException("a run's release end fails its check", noTime);
            }
        }
        final @Nullable String analysis = run.analysis();
        if (analysis != null && !org.fuin.porelo.planner.analysis.Analyses.named(analysis)) {
            throw new IllegalArgumentException("a run's analysis fails its check");
        }
        run.heldBack().forEach(Ids::issue);
        if (Set.copyOf(run.heldBack()).size() != run.heldBack().size()) {
            throw new IllegalArgumentException("an issue held back fails its check");
        }
        run.seenDone().forEach(Ids::issue);
        if (Set.copyOf(run.seenDone()).size() != run.seenDone().size()) {
            throw new IllegalArgumentException("an issue seen done fails its check");
        }
        run.waitedFor()
                .forEach(
                        (issue, blockers) -> {
                            Ids.issue(issue);
                            blockers.forEach(Ids::issue);
                            if (blockers.isEmpty()
                                    || Set.copyOf(blockers).size() != blockers.size()) {
                                throw new IllegalArgumentException(
                                        "an issue held back fails its check");
                            }
                        });
    }

    /**
     * Refuses a kept refusal that could not be told again as it was made: the window offers a token
     * for the forge and right a missing access names, so neither may be other than the store's.
     */
    private static void checkedRefusal(final SaveFailure refusal) {
        final String group = refusal.group();
        if (group != null && !java.util.UUID.fromString(group).toString().equals(group)) {
            // A group is named as the planner made it: a lowercase UUID.
            throw new IllegalArgumentException("a refusal fails its check");
        }
        if (refusal.name().equals("NoForgeAccess")) {
            if (!new StoreException.NoForgeAccess(refusal.subject(), refusal.right())
                    .subject()
                    .equals(refusal.subject())) {
                throw new IllegalArgumentException("a refusal fails its check");
            }
        } else if (refusal.right() != null) {
            throw new IllegalArgumentException("a refusal fails its check");
        }
    }

    /**
     * Whether an offer's result and given files are what its role is served: none for a discussion,
     * which reports its idea back, a stage's file for its main or builder, then each owned issue at
     * most once by its id within the bounds a task is given, and no file for work that pushes.
     */
    private static boolean givenFits(final WorkOrder.Task task) {
        final String result = task.result();
        final boolean stage =
                result != null
                        && java.util.Arrays.stream(StageResult.Kind.values())
                                .anyMatch(kind -> kind.file().equals(result));
        if (result != null && (task.discussion() || !stage || task.reading())) {
            return false;
        }
        // An ended stage's offer is kept compacted, its result named and its files dropped.
        if (!stage && !task.given().isEmpty() || task.given().size() > StageOrder.MOST_FILES) {
            return false;
        }
        final java.util.Set<String> names = new java.util.HashSet<>();
        int all = 0;
        for (final WorkOrder.Given given : task.given()) {
            final int bytes = given.text().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            all += bytes;
            if (bytes > StageOrder.MOST_TEXT
                    || !names.add(given.name())
                    || task.issues().stream().noneMatch(id -> StageOrder.names(given.name(), id))) {
                return false;
            }
        }
        return all <= StageOrder.MOST_ALL;
    }

    /** The times and acts of a plan's task refuse what is no such thing themselves. */
    private static void planTasks(final Map<String, PlanDeputy> tasks) {
        tasks.forEach(
                (plan, task) -> {
                    planId(plan);
                    task.acts().forEach(act -> Ids.issue(act.issue()));
                });
    }
}
