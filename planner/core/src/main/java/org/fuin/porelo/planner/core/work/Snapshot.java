package org.fuin.porelo.planner.core.work;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.HandedIdeas;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.ReportTaking;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.PlanStore;

/**
 * The current runs, the ideas taken from reports by task and number, the stage offers whose results
 * were handed in, the offers whose tasks' reports are read and the last report taken of each task's
 * name, with a monotonically increasing local generation.
 *
 * @param generation the record's generation
 * @param runs the runs, by story
 * @param ideas the ideas saved or being saved, by {@link HandedIdeas#key}
 * @param results the stages' results, by offer
 * @param followed the offers whose tasks' reports are read, by offer
 * @param reports the last report taken, by the task's container name
 * @param planEvents the events this generation commits by plan id, each list in revision order; the
 *     replacement of the record is their commit
 * @param markings the marks being written of drafts whose release is tried, by plan id
 * @param moves how far the runs have read the ended saves
 * @param builds the last build of each issue, by issue, whatever became of the run that offered it
 * @param refusedStarts how often the starts of an issue were refused in its plan since one
 *     succeeded, by issue
 * @param deputy what is kept of each plan's issues for its deputy, by {@link DeputyItem#key}
 * @param deputies the deputy of each plan that started one, by plan id
 * @param assistants the assistant of each plan that started one, by plan id
 * @param reported what the plans' deputies reported of a task, by the offer of that task
 * @param splits the splits of the plans' stories under way, and the ended ones whose call may come
 *     again, by the split's id
 */
public record Snapshot(
        long generation,
        Map<String, Run> runs,
        Map<String, HandedIdeas.Handed> ideas,
        Map<String, HandedResults.Handed> results,
        Map<String, ReportTaking.Followed> followed,
        Map<String, ReportTaking.Mark> reports,
        Map<String, List<PlanStore.Line>> planEvents,
        Map<String, Marking> markings,
        MovesRead moves,
        Map<String, IssueBuild> builds,
        Map<String, RefusedStarts> refusedStarts,
        Map<String, DeputyItem> deputy,
        Map<String, PlanDeputy> deputies,
        Map<String, PlanDeputy> assistants,
        Map<String, ReportedTask> reported,
        Map<String, StorySplit> splits) {
    /** Prevents actions from mutating an already published generation. */
    public Snapshot {
        if (generation < 0) {
            throw WorkRefusal.invalidSettings();
        }
        runs = Map.copyOf(runs);
        ideas = Map.copyOf(ideas);
        results = Map.copyOf(results);
        followed = Map.copyOf(followed);
        reports = Map.copyOf(reports);
        final Map<String, List<PlanStore.Line>> kept = new java.util.LinkedHashMap<>();
        planEvents.forEach((id, lines) -> kept.put(id, List.copyOf(lines)));
        planEvents = Map.copyOf(kept);
        markings = Map.copyOf(markings);
        builds = Map.copyOf(builds);
        refusedStarts = Map.copyOf(refusedStarts);
        deputy = Map.copyOf(deputy);
        deputies = Map.copyOf(deputies);
        assistants = Map.copyOf(assistants);
        reported = Map.copyOf(reported);
        splits = Map.copyOf(splits);
        java.util.Objects.requireNonNull(moves);
    }

    /** A snapshot that commits no event of the plan. */
    public Snapshot(
            final long generation,
            final Map<String, Run> runs,
            final Map<String, HandedIdeas.Handed> ideas,
            final Map<String, HandedResults.Handed> results,
            final Map<String, ReportTaking.Followed> followed,
            final Map<String, ReportTaking.Mark> reports) {
        this(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                Map.of(),
                Map.of(),
                MovesRead.NONE,
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of());
    }

    /**
     * This record with other pending events of the plan, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param planEvents the plan's events this generation commits
     * @return the record
     */
    public Snapshot withPlanEvents(final Map<String, List<PlanStore.Line>> planEvents) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /** A snapshot that follows no offer's reports and has taken none. */
    public Snapshot(
            final long generation,
            final Map<String, Run> runs,
            final Map<String, HandedIdeas.Handed> ideas,
            final Map<String, HandedResults.Handed> results) {
        this(generation, runs, ideas, results, Map.of(), Map.of());
    }

    /**
     * This record at another generation with other runs, all else kept.
     *
     * @param generation the generation
     * @param runs the runs
     * @return the record
     */
    public Snapshot withRuns(final long generation, final Map<String, Run> runs) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation with other ideas, all else kept.
     *
     * @param generation the generation
     * @param ideas the ideas
     * @return the record
     */
    public Snapshot withIdeas(final long generation, final Map<String, HandedIdeas.Handed> ideas) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation with other results, all else kept.
     *
     * @param generation the generation
     * @param results the results
     * @return the record
     */
    public Snapshot withResults(
            final long generation, final Map<String, HandedResults.Handed> results) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation with other followed offers and report marks.
     *
     * @param generation the generation
     * @param followed the followed offers
     * @param reports the report marks
     * @return the record
     */
    public Snapshot withReading(
            final long generation,
            final Map<String, ReportTaking.Followed> followed,
            final Map<String, ReportTaking.Mark> reports) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation, all else kept.
     *
     * @param generation the generation
     * @return the record
     */
    public Snapshot withGeneration(final long generation) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation with other marks being written, all else kept.
     *
     * @param generation the generation
     * @param markings the marks, by plan id
     * @return the record
     */
    public Snapshot withMarkings(final long generation, final Map<String, Marking> markings) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /** A snapshot of runs and handed-in ideas without a handed-in result. */
    public Snapshot(
            final long generation,
            final Map<String, Run> runs,
            final Map<String, HandedIdeas.Handed> ideas) {
        this(generation, runs, ideas, Map.of());
    }

    /** A snapshot of runs without a handed-in idea or result. */
    public Snapshot(final long generation, final Map<String, Run> runs) {
        this(generation, runs, Map.of());
    }

    /**
     * This record with another count of the saves read, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param moves how far the ended saves were read
     * @return the record
     */
    public Snapshot withMoves(final MovesRead moves) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record with other last builds of its issues, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param builds the last build of each issue, by issue
     * @return the record
     */
    public Snapshot withBuilds(final Map<String, IssueBuild> builds) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record with other counts of refused starts, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param refusedStarts the refused starts of each issue, by issue
     * @return the record
     */
    public Snapshot withRefusedStarts(final Map<String, RefusedStarts> refusedStarts) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record with other items of the plans' deputies, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param deputy the items, by {@link DeputyItem#key}
     * @return the record
     */
    public Snapshot withDeputy(final Map<String, DeputyItem> deputy) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record with other deputies of its plans, all else kept; the generation is the caller's
     * to raise as for every write.
     *
     * @param deputies the deputy of each plan, by plan id
     * @return the record
     */
    public Snapshot withDeputies(final Map<String, PlanDeputy> deputies) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record with other assistants of its plans, all else kept; the generation is the caller's
     * to raise as for every write.
     *
     * @param assistants the assistant of each plan, by plan id
     * @return the record
     */
    public Snapshot withAssistants(final Map<String, PlanDeputy> assistants) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * The standing tasks of the plans, of each kind: their deputies and their assistants.
     *
     * @return each with its plan's id
     */
    public List<Map.Entry<String, PlanDeputy>> planTasks() {
        return Stream.concat(deputies.entrySet().stream(), assistants.entrySet().stream()).toList();
    }

    /**
     * This record with other reports of the plans' deputies, all else kept; the generation is the
     * caller's to raise as for every write.
     *
     * @param reported the reports, by the offer of the task reported
     * @return the record
     */
    public Snapshot withReported(final Map<String, ReportedTask> reported) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }

    /**
     * This record at another generation with other splits, all else kept.
     *
     * @param generation the generation
     * @param splits the splits, by their ids
     * @return the record
     */
    public Snapshot withSplits(final long generation, final Map<String, StorySplit> splits) {
        return new Snapshot(
                generation,
                runs,
                ideas,
                results,
                followed,
                reports,
                planEvents,
                markings,
                moves,
                builds,
                refusedStarts,
                deputy,
                deputies,
                assistants,
                reported,
                splits);
    }
}
