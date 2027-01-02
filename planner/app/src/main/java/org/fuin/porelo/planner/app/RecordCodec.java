package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One project's record as JSON: bytes read into the tree of the form this planner writes, older
 * forms brought up to it, the tree bound to the record's document and checked, and a snapshot
 * written back as bytes within the record's bound. It knows no file.
 */
final class RecordCodec {

    private final WorkRecord owner;
    private final String project;
    private final String repository;
    private final @Nullable String branch;

    /**
     * Keeps the codec of one project's record.
     *
     * @param owner the work record, which words a refusal
     * @param project the project
     * @param repository the repository the record is of
     * @param branch the branch, or null for none
     */
    RecordCodec(
            final WorkRecord owner,
            final String project,
            final String repository,
            final @Nullable String branch) {
        this.owner = owner;
        this.project = project;
        this.repository = repository;
        this.branch = branch;
    }

    static Snapshot snapshot(final WorkRecord.Document doc) {
        return new Snapshot(
                doc.generation(),
                doc.runs(),
                doc.results(),
                doc.planEvents(),
                doc.markings(),
                doc.moves(),
                doc.builds(),
                doc.refusedStarts(),
                doc.deputy(),
                doc.deputies(),
                doc.assistants(),
                doc.reported(),
                doc.splits(),
                doc.boardAssistants());
    }

    // A parser's own words can quote the record's content, so they are never passed on.
    JsonNode tree(final byte[] bytes) {
        final JsonNode tree;
        try {
            tree = WorkRecord.JSON.readTree(bytes);
        } catch (final JacksonException invalid) {
            throw owner.unavailable(project, "The work record is not valid JSON.");
        }
        if (tree == null || tree.isMissingNode()) {
            throw owner.unavailable(project, "The work record is not valid JSON.");
        }
        // An older record names ideas taken from tasks' reports, which nothing reads any more. An
        // offer it followed was no assistant's, so it gives none the assistant's rights.
        if (tree instanceof ObjectNode root) {
            root.remove(List.of("ideas", "followed", "reports"));
            if (!root.has("boardAssistants")) {
                root.putObject("boardAssistants");
            }
            // One written before an assistant could be a story's names only when each started.
            if (root.path("boardAssistants") instanceof ObjectNode kept) {
                for (final String offer : List.copyOf(kept.propertyNames())) {
                    final tools.jackson.databind.JsonNode at = kept.get(offer);
                    if (at.isString()) {
                        kept.putObject(offer).putNull("story").set("at", at);
                    }
                }
            }
        }
        // A record written before the plan's events were committed by it carries none.
        if (tree instanceof ObjectNode root && !root.path("planEvents").isObject()) {
            root.putObject("planEvents");
        }
        // A record written before the marks of a release were noted notes none.
        if (tree instanceof ObjectNode root && !root.has("markings")) {
            root.putObject("markings");
        }
        // A note written before it kept the blockers of its release names none.
        for (final JsonNode marking : tree.path("markings")) {
            if (marking instanceof ObjectNode noted && !noted.has("blockers")) {
                noted.putObject("blockers");
            }
            // One written before it kept those of the release under way apart names none.
            if (marking instanceof ObjectNode noted && !noted.has("adding")) {
                noted.putNull("adding");
            }
        }
        // A record written before the runs read the ended saves says nothing of them.
        if (tree instanceof ObjectNode root && !root.has("moves")) {
            final ObjectNode moves = root.putObject("moves");
            moves.put("number", -1);
            moves.putObject("waiting");
        }
        // A record written before the issues' last builds were kept holds none.
        if (tree instanceof ObjectNode root && !root.has("builds")) {
            root.putObject("builds");
        }
        // A record written before refused starts were counted holds none.
        if (tree instanceof ObjectNode root && !root.has("refusedStarts")) {
            root.putObject("refusedStarts");
        }
        // A record written before a plan's deputy answered keeps no answer.
        if (tree instanceof ObjectNode root && !root.has("deputy")) {
            root.putObject("deputy");
        }
        // A record written before a plan had a deputy of its own holds none.
        if (tree instanceof ObjectNode root && !root.has("deputies")) {
            root.putObject("deputies");
        }
        // One written before the times a deputy or an assistant ran kept the key of its start.
        for (final String kind : List.of("deputies", "assistants")) {
            for (final JsonNode task : tree.path(kind)) {
                for (final JsonNode time : task.path("ran")) {
                    if (time instanceof ObjectNode kept && !kept.has("key")) {
                        kept.putNull("key");
                    }
                }
                // One written before a person switched a deputy reads as off.
                if (task instanceof ObjectNode kept && !kept.has("on")) {
                    kept.put("on", false);
                }
                if (task instanceof ObjectNode kept && !kept.has("switches")) {
                    kept.putArray("switches");
                }
            }
        }
        // A record written before a plan had an assistant of its own holds none.
        if (tree instanceof ObjectNode root && !root.has("assistants")) {
            root.putObject("assistants");
        }
        // A record written before a deputy could report a task holds no report.
        if (tree instanceof ObjectNode root && !root.has("reported")) {
            root.putObject("reported");
        }
        // A record written before a plan's assistant could split a story holds none.
        if (tree instanceof ObjectNode root && !root.has("splits")) {
            root.putObject("splits");
        }
        // A build kept before a new task could go on in its pull request awaits none.
        for (final JsonNode build : tree.path("builds")) {
            if (build instanceof ObjectNode kept && !kept.has("next")) {
                kept.putNull("next");
            }
        }
        // A record written before stages handed in their results holds none.
        if (tree instanceof ObjectNode root && !root.has("results")) {
            root.putObject("results");
        }
        // A result written before saves were named names none.
        for (final JsonNode result : tree.path("results")) {
            if (result instanceof ObjectNode handed && !handed.has("save")) {
                handed.put("save", "");
            }
            // One written before the parts were kept knows nothing of how they stood.
            if (result instanceof ObjectNode handed && !handed.has("stood")) {
                handed.putObject("stood");
            }
        }
        // A record written before a story ran in a plan beside other work keeps a plan's run under
        // its story alone, and what its moves wait for under the same.
        if (tree.path("runs") instanceof ObjectNode runs) {
            for (final String key : List.copyOf(runs.propertyNames())) {
                final JsonNode plan = runs.path(key).path("plan");
                if (!plan.isString() || key.indexOf('@') >= 0) {
                    continue;
                }
                final String keyed = RunKeys.key(key, plan.stringValue());
                if (runs.has(keyed)) {
                    throw owner.unavailable(project, "The work record holds a run twice.");
                }
                runs.set(keyed, runs.remove(key));
                if (tree.path("moves").path("waiting") instanceof ObjectNode waiting
                        && waiting.has(key)) {
                    waiting.set(keyed, waiting.remove(key));
                }
            }
        }
        // A role written before roles named tools names none; one whose tools are null stays
        // refused, so a list lost is never taken for none.
        for (final JsonNode role : tree.path("runs").findValues("role")) {
            if (role instanceof ObjectNode kept && !kept.has("tools")) {
                kept.putArray("tools");
            }
        }
        for (final JsonNode run : tree.path("runs")) {
            if (run instanceof ObjectNode object && !object.has("plan")) {
                object.putNull("plan");
            }
            // A run written before saves were named carries a bare mark: none, or one whose
            // save the repair at open halts.
            if (run instanceof ObjectNode marked && marked.path("pending").isBoolean()) {
                if (marked.path("pending").booleanValue()) {
                    final ObjectNode mark = marked.putObject("pending");
                    mark.put("id", "");
                    mark.putArray("items");
                } else {
                    marked.putNull("pending");
                }
            }
            // A mark written before a take was told apart from a run's other saves names none.
            if (run.path("pending") instanceof ObjectNode mark && !mark.has("take")) {
                mark.putNull("take");
            }
            // A run written before issues' places were kept keeps none.
            if (run instanceof ObjectNode placed && !placed.has("places")) {
                placed.putObject("places");
            }
            // A run written before reads of kept places offered work holds none of theirs.
            if (run instanceof ObjectNode placed && !placed.has("placeOffers")) {
                placed.putArray("placeOffers");
            }
            // A run written before Starts remembered the issues they held back holds none.
            if (run instanceof ObjectNode placed && !placed.has("heldBack")) {
                placed.putArray("heldBack");
            }
            // A run written before a plan's run kept what its held issues waited for names none.
            if (run instanceof ObjectNode placed && !placed.has("waitedFor")) {
                placed.putObject("waitedFor");
            }
            // A run written before it kept which of those it saw done saw none.
            if (run instanceof ObjectNode placed && !placed.has("seenDone")) {
                placed.putArray("seenDone");
            }
            // A run written before it kept the one issue its Start named is a story's work.
            if (run instanceof ObjectNode placed && !placed.has("issue")) {
                placed.putNull("issue");
            }
            // A run written before it kept the end of the release it saw has seen none.
            if (run instanceof ObjectNode placed && !placed.has("lastReleaseEnd")) {
                placed.putNull("lastReleaseEnd");
            }
            // A run written before a story's analysis was kept with it names none.
            if (run instanceof ObjectNode placed && !placed.has("analysis")) {
                placed.putNull("analysis");
            }
            // A run written before an analysis moved its issues with the Start moved none, and the
            // ask its issues carry for the analysis is answered by nothing.
            if (run instanceof ObjectNode placed && !placed.has("taken")) {
                placed.putNull("taken");
                for (final JsonNode progress : run.path("issues")) {
                    if (progress instanceof ObjectNode asking
                            && asking.path("reason").asString("").equals("ANALYSIS_WAITS")) {
                        asking.put("needsYou", false).put("reason", "NONE");
                    }
                }
            }
            // A run written before a failed Start was kept with it is none.
            if (run instanceof ObjectNode placed && !placed.has("failed")) {
                placed.putNull("failed");
            }
            // A place kept before reviewers ran there names no head a reviewer was offered at.
            for (final JsonNode place : run.path("places")) {
                if (place instanceof ObjectNode kept && !kept.has("reviewed")) {
                    kept.putNull("reviewed");
                }
                // A place kept before runs started by hand were taken there names none.
                if (place instanceof ObjectNode kept && !kept.has("again")) {
                    kept.putNull("again");
                }
            }
            for (final JsonNode repository : run.path("repositories")) {
                olderChoice(repository.path("main"));
                // A main recorded before the rule's offered agents were proposed names none.
                if (repository.path("main") instanceof ObjectNode main && !main.has("offered")) {
                    main.putArray("offered");
                }
                // A run kept from when an order chose sub-agents names them; the offer of one that
                // has a task goes on as that task's.
                if (repository instanceof ObjectNode kept) {
                    kept.remove("subAgents");
                }
            }
            for (final JsonNode offer : run.path("offers")) {
                // Only the newer fields may be absent in older records.
                for (final String newer : List.of("machine", "rework", "startRefusal", "claim")) {
                    if (offer instanceof ObjectNode object && !object.has(newer)) {
                        object.putNull(newer);
                    }
                }
                // An offer made before a Start kept what it was judged on names nothing.
                if (offer instanceof ObjectNode object && !object.has("judged")) {
                    object.putObject("judged");
                }
                // A take kept before its moves were marked has no marks.
                if (offer.path("claim") instanceof ObjectNode claim && !claim.has("marks")) {
                    claim.putObject("marks");
                }
                if (offer.path("ended") instanceof ObjectNode ended) {
                    if (!ended.has("landed")) {
                        ended.putArray("landed");
                    }
                    if (!ended.has("outcome")) {
                        ended.putNull("outcome");
                    }
                    // An end recorded before the gate was asked for its push says nothing of it.
                    if (!ended.has("nothingPushed")) {
                        ended.put("nothingPushed", false);
                    }
                }
                // A record written before runs named a place names none, so Start's default
                // holds for it.
                if (offer.path("arguments") instanceof ObjectNode arguments
                        && !arguments.has("place")) {
                    arguments.putNull("place");
                }
                // A record written before the risks names no effort and no rule's risks.
                if (offer.path("arguments") instanceof ObjectNode arguments
                        && !arguments.has("effort")) {
                    arguments.putNull("effort");
                }
                // A task recorded before the sub-agents was given no number, which is not 0.
                if (offer.path("arguments") instanceof ObjectNode arguments
                        && !arguments.has("subAgents")) {
                    arguments.putNull("subAgents");
                }
                // A record written before the effort was offered names no basis and no effort
                // used.
                if (offer.path("arguments") instanceof ObjectNode arguments) {
                    if (!arguments.has("basis")) {
                        arguments.put("basis", "");
                    }
                    if (!arguments.has("used")) {
                        arguments.putNull("used");
                    }
                }
                if (offer.path("binding").path("rule") instanceof ObjectNode rule
                        && !rule.has("risks")) {
                    rule.putObject("risks");
                }
                // A record written before stages handed back results names none and no files.
                if (offer.path("binding").path("rule") instanceof ObjectNode rule
                        && !rule.has("result")) {
                    rule.putNull("result");
                }
                // A refusal kept before a forge's missing right was told names no right.
                if (offer.path("refusal") instanceof ObjectNode refusal && !refusal.has("right")) {
                    refusal.putNull("right");
                }
                // One kept before a refused save's group was kept names none: it is not saved
                // again by the owner account, only by the task's repeated report.
                if (offer.path("refusal") instanceof ObjectNode refusal && !refusal.has("group")) {
                    refusal.putNull("group");
                }
                if (offer.path("arguments") instanceof ObjectNode arguments) {
                    if (!arguments.has("result")) {
                        arguments.putNull("result");
                    }
                    if (!arguments.has("given")) {
                        arguments.putArray("given");
                    }
                    // A task recorded before its parameters were handed to Start names none, and
                    // the work pair it was handed instead is not a parameter.
                    arguments.remove("work");
                    if (!arguments.has("parameters")) {
                        arguments.putObject("parameters");
                    }
                }
            }
        }
        return tree;
    }

    // A repository's main written before the risks names no effort and no basis.
    private static void olderChoice(final JsonNode main) {
        if (main instanceof ObjectNode object) {
            if (!object.has("effort")) {
                object.putNull("effort");
            }
            if (!object.has("basis")) {
                object.put("basis", "");
            }
        }
    }

    WorkRecord.Document document(final JsonNode tree) {
        // A story's analysis and estimate run in the analysis module: a stage task of one, kept
        // from before, is one nothing takes the result of any more. Told before the form is read,
        // so the person learns why whatever else of such a record no longer reads.
        if (stageAnalysis(tree)) {
            throw owner.unavailable(
                    project,
                    "The work record holds a stage task of a story's analysis or estimate, which"
                            + " this planner no longer runs: a story's analysis and estimate run in"
                            + " the analysis module.");
        }
        final WorkRecord.Document doc;
        try {
            doc = WorkRecord.JSON.treeToValue(tree, WorkRecord.Document.class);
        } catch (final JacksonException | IllegalArgumentException | NullPointerException e) {
            throw owner.unavailable(project, "The work record does not have the record's form.");
        }
        if (doc.version() != 1
                || !project.equals(doc.project())
                || doc.generation() < 0
                || doc.repository().isBlank()) {
            throw owner.unavailable(
                    project, "The work record is not a record of version 1 for " + project + ".");
        }
        try {
            RecordValidation.validate(doc);
        } catch (final JacksonException
                | IllegalArgumentException
                | NullPointerException
                | WorkRefusal invalid) {
            throw owner.unavailable(project, "The work record has a run that fails its check.");
        }
        return doc;
    }

    /**
     * Whether a run of the record holds an offer whose rule's result is an analysis or estimate.
     */
    private static boolean stageAnalysis(final JsonNode tree) {
        for (final JsonNode run : tree.path("runs")) {
            for (final JsonNode offer : run.path("offers")) {
                final JsonNode result = offer.path("binding").path("rule").path("result");
                if (result.isString()
                        && java.util.Set.of("ANALYSIS", "ESTIMATE").contains(result.asString())) {
                    return true;
                }
            }
        }
        return false;
    }

    byte[] bytes(final Snapshot snapshot) {
        try {
            final byte[] bytes =
                    WorkRecord.JSON.writeValueAsBytes(
                            new WorkRecord.Document(
                                    1,
                                    project,
                                    repository,
                                    branch,
                                    snapshot.generation(),
                                    snapshot.runs(),
                                    snapshot.results(),
                                    snapshot.planEvents(),
                                    snapshot.markings(),
                                    snapshot.moves(),
                                    snapshot.builds(),
                                    snapshot.refusedStarts(),
                                    snapshot.deputy(),
                                    snapshot.deputies(),
                                    snapshot.assistants(),
                                    snapshot.reported(),
                                    snapshot.splits(),
                                    snapshot.boardAssistants()));
            if (bytes.length > WorkRecord.MOST_RECORD) {
                throw WorkRefusal.recordUnavailable(project, "The work record is full.");
            }
            return bytes;
        } catch (final JacksonException failed) {
            throw owner.unavailable(project, "The work record cannot be written as JSON.");
        }
    }
}
