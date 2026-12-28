package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.PlaceRead;
import org.fuin.porelo.planner.core.ReportTaking;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskReport;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.Scope;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Every write path: each operation of the API that is not a read and each user of the work record's
 * lock, with how the test drives it, or why it cannot reach GitHub.
 */
final class WritePaths {

    /** Makes ready what a path needs and answers the call to measure. */
    @FunctionalInterface
    interface Drive {
        WritePathRig.Call prepare(WritePathRig rig, int items) throws Exception;
    }

    /**
     * A write path.
     *
     * @param name its name, the row's in the expected counts
     * @param operations the operations of the API it covers
     * @param lockUsers the methods of the planner that take the record's lock it covers
     * @param drive drives it, or null for a path that is not driven
     * @param reason why it is not driven, or empty
     */
    record Entry(
            String name,
            Set<String> operations,
            Set<String> lockUsers,
            @Nullable Drive drive,
            String reason) {

        @Override
        public String toString() {
            return name;
        }
    }

    /** Every entry. */
    static final List<Entry> ALL = List.copyOf(all());

    private static final String LANDING =
            "{\"branch\":\"porelo/build\",\"ref\":\"refs/landed/build/porelo/build\","
                    + "\"remote\":\"origin/landed/build/porelo/build\","
                    + "\"commit\":\"0123456789abcdef0123456789abcdef01234567\"}";

    private WritePaths() {}

    private static List<Entry> all() {
        final List<Entry> all = new ArrayList<>();
        all.add(
                path(
                        "saveMoves",
                        "saveMoves",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(
                                            id ->
                                                    body.withArray("moves")
                                                            .addObject()
                                                            .put("issue", id)
                                                            .put("to", "Analyzed"));
                            final JsonNode preview =
                                    rig.call("POST", "/moves/preview", List.of(), body.toString());
                            final String save =
                                    Previewed.moves(body.toString(), preview.toString());
                            // Its save is queued: the worker's write is counted with the call.
                            return () -> rig.ended(rig.call("POST", "/moves", List.of(), save));
                        }));
        all.add(
                path(
                        "saveMoves, as many closed beside them",
                        "saveMoves",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            for (int at = 0; at < n; at++) {
                                for (final String to : List.of("Analyzed", "Finished")) {
                                    final ObjectNode move = body.withArray("moves").addObject();
                                    move.put(
                                            "issue",
                                            WritePathRig.free(
                                                    to.equals("Finished") ? 10 + at : at));
                                    move.put("to", to);
                                }
                            }
                            final JsonNode preview =
                                    rig.call("POST", "/moves/preview", List.of(), body.toString());
                            final String save =
                                    Previewed.moves(body.toString(), preview.toString());
                            // Its save is queued: the worker's write is counted with the call.
                            return () -> rig.ended(rig.call("POST", "/moves", List.of(), save));
                        }));
        all.add(
                path(
                        "saveMoves, into a closed state the tracker answers as unchanged",
                        "saveMoves",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(
                                            id ->
                                                    body.withArray("moves")
                                                            .addObject()
                                                            .put("issue", id)
                                                            .put("to", "Finished"));
                            final JsonNode preview =
                                    rig.call("POST", "/moves/preview", List.of(), body.toString());
                            final String save =
                                    Previewed.moves(body.toString(), preview.toString());
                            rig.tracker.tellUnchanged();
                            // Its save is queued: the worker's write is counted with the call.
                            return () -> rig.ended(rig.call("POST", "/moves", List.of(), save));
                        }));
        all.add(
                path(
                        "saveMoves, queued behind another of the same window",
                        "saveMoves",
                        "",
                        (rig, n) -> {
                            final List<String> ids = frees(n);
                            final String first = moves(ids);
                            final JsonNode preview =
                                    rig.call("POST", "/moves/preview", List.of(), first);
                            final String save = Previewed.moves(first, preview.toString());
                            return () -> {
                                final JsonNode ahead = rig.call("POST", "/moves", List.of(), save);
                                // Judged on the board the first leaves, its moves laid on it.
                                final ObjectNode back = WritePathRig.JSON.createObjectNode();
                                ids.forEach(
                                        id ->
                                                back.withArray("moves")
                                                        .addObject()
                                                        .put("issue", id)
                                                        .put("to", "Backlog"));
                                final JsonNode again =
                                        rig.call(
                                                "POST",
                                                "/moves/preview",
                                                List.of(),
                                                back.toString());
                                final JsonNode behind =
                                        rig.call(
                                                "POST",
                                                "/moves",
                                                List.of(),
                                                Previewed.moves(back.toString(), again.toString()));
                                for (final JsonNode each : List.of(ahead, behind)) {
                                    final JsonNode ended = rig.ended(each);
                                    if (!ended.path("state").asString().equals("SAVED")) {
                                        throw new AssertionError("expected saved, ended " + ended);
                                    }
                                }
                            };
                        }));
        all.add(
                path(
                        "moveIssues",
                        "moveIssues",
                        "",
                        (rig, n) -> {
                            final String body = moves(frees(n));
                            return () -> rig.ended(rig.call("POST", "/states", List.of(), body));
                        }));
        all.add(
                path(
                        "moveIssues, one the store cannot hold",
                        "moveIssues",
                        "",
                        (rig, n) -> {
                            final List<String> asked = frees(n);
                            // The first: the store writes each alone after a refusal before
                            // writing, so a later one would find the earlier ones written.
                            final String refused = asked.getFirst();
                            rig.tracker.refuseCommands(
                                    command -> command.startsWith("MoveTo " + refused + " "));
                            final String body = moves(asked);
                            return () ->
                                    heldWhole(rig, rig.call("POST", "/states", List.of(), body));
                        }));
        all.add(
                path(
                        "applyBoardChange, creates",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            for (int at = 0; at < n; at++) {
                                final ObjectNode made = body.withArray("creates").addObject();
                                made.put("key", "new" + at).put("repository", "example-app");
                                made.put("title", "Made " + at).put("size", "S");
                                made.putObject("parts").put("whatMustBeTrue", "It works.");
                            }
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, creates of every part in a story, each blocked by the first",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            for (int at = 0; at < n; at++) {
                                final ObjectNode made = body.withArray("creates").addObject();
                                made.put("key", "new" + at).put("repository", "example-app");
                                made.put("title", "Made " + at).put("size", "S");
                                made.put("worker", "MANUAL").put("estimateMinutes", 30);
                                made.put("story", WritePathRig.story(9));
                                made.putObject("parts")
                                        .put("covers", "All of it.")
                                        .put("whatMustBeTrue", "It works.")
                                        .put("plan", "1. Build it.")
                                        .put("acceptance", "- It is seen.");
                                if (at > 0) {
                                    made.withArray("blockedBy").add("new0");
                                }
                            }
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, sizes",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(
                                            id ->
                                                    body.withArray("updates")
                                                            .addObject()
                                                            .put("issue", id)
                                                            .put("size", "L"));
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, sizes of issues that join a story",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(
                                            id ->
                                                    body.withArray("updates")
                                                            .addObject()
                                                            .put("issue", id)
                                                            .put("size", "L")
                                                            .put("story", WritePathRig.story(9)));
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, size and state",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(
                                            id ->
                                                    body.withArray("updates")
                                                            .addObject()
                                                            .put("issue", id)
                                                            .put("size", "L")
                                                            .put("state", "Analyzed"));
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, at its target",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            for (int at = 0; at < n; at++) {
                                final String id = rig.issuesOf(9).get(at);
                                final ObjectNode update = body.withArray("updates").addObject();
                                update.put("issue", id)
                                        .put("title", "Issue")
                                        .put("size", "M")
                                        .put("worker", "AGENT")
                                        .put("story", WritePathRig.story(9));
                                update.putArray("blockedBy");
                            }
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "applyBoardChange, title, worker, blockers, story and state",
                        "applyBoardChange",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            for (final String id : frees(n)) {
                                final ObjectNode update = body.withArray("updates").addObject();
                                update.put("issue", id)
                                        .put("title", "Another")
                                        .put("worker", "MANUAL");
                                update.putArray("blockedBy").add(WritePathRig.free(20));
                                update.put("story", WritePathRig.story(9));
                                update.put("state", "Analyzed");
                            }
                            return () -> rig.call("POST", "/changes", List.of(), body.toString());
                        }));
        all.add(
                path(
                        "setFieldsOfMany",
                        "setFieldsOfMany",
                        "",
                        (rig, n) -> {
                            final String body = sizes(frees(n));
                            return () -> rig.call("PUT", "/fields", List.of(), body);
                        }));
        all.add(
                each(
                        "createIssue",
                        "createIssue",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/issues",
                                                List.of(),
                                                "{\"repository\":\"example-app\",\"title\":\"Made\",\"mustBeTrue\":"
                                                        + "\"It works.\",\"size\":\"S\",\"seen\":{}}");
                                    }
                                }));
        all.add(
                path(
                        "createStory, with new issues",
                        "createStory",
                        "",
                        (rig, n) -> {
                            final ObjectNode idea = WritePathRig.JSON.createObjectNode();
                            story(idea.putObject("story"));
                            for (int at = 0; at < n; at++) {
                                final ObjectNode issue = idea.withArray("issues").addObject();
                                issue.put("repository", WritePathRig.REPOSITORIES.get(at))
                                        .put("title", "Made " + at);
                                issue.put("mustBeTrue", "It works.")
                                        .put("size", "S")
                                        .put("worker", "Agent");
                            }
                            final String body = "{\"idea\":" + idea + ",\"seen\":{}}";
                            return () -> rig.call("POST", "/stories", List.of(), body);
                        }));
        all.add(
                path(
                        "createStory, from issues",
                        "createStory",
                        "",
                        (rig, n) -> {
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            story(body.putObject("story"));
                            frees(n).forEach(body.putArray("existing")::add);
                            body.set("seen", WritePathRig.JSON.readTree(rig.seen(frees(n))));
                            return () -> rig.call("POST", "/stories", List.of(), body.toString());
                        }));
        all.add(
                each(
                        "createIssue, its issue left out of the answer",
                        "createIssue",
                        "",
                        (rig, n) -> {
                            // As the GitHub adapter answers: the made issue is read by name.
                            rig.tracker.leaveMadeOut();
                            return () -> {
                                for (int at = 0; at < n; at++) {
                                    rig.call(
                                            "POST",
                                            "/issues",
                                            List.of(),
                                            "{\"repository\":\"example-app\",\"title\":\"Made\",\"mustBeTrue\":"
                                                    + "\"It works.\",\"size\":\"S\",\"seen\":{}}");
                                }
                            };
                        }));
        all.add(
                path(
                        "createStory, with new issues left out of the answer",
                        "createStory",
                        "",
                        (rig, n) -> {
                            rig.tracker.leaveMadeOut();
                            final ObjectNode idea = WritePathRig.JSON.createObjectNode();
                            story(idea.putObject("story"));
                            for (int at = 0; at < n; at++) {
                                final ObjectNode issue = idea.withArray("issues").addObject();
                                issue.put("repository", WritePathRig.REPOSITORIES.get(at))
                                        .put("title", "Made " + at);
                                issue.put("mustBeTrue", "It works.")
                                        .put("size", "S")
                                        .put("worker", "Agent");
                            }
                            final String body = "{\"idea\":" + idea + ",\"seen\":{}}";
                            return () -> rig.call("POST", "/stories", List.of(), body);
                        }));
        all.add(
                path(
                        "setStoryIssues",
                        "setStoryIssues",
                        "",
                        (rig, n) -> {
                            final String story = WritePathRig.story(9);
                            final List<String> issues = new ArrayList<>(rig.issuesOf(9));
                            issues.addAll(frees(n));
                            final List<String> seen = new ArrayList<>(issues);
                            seen.add(story);
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            issues.forEach(body.putArray("issues")::add);
                            body.set("seen", WritePathRig.JSON.readTree(rig.seen(seen)));
                            return () ->
                                    rig.call(
                                            "PUT",
                                            "/stories/{id}/issues",
                                            List.of(story),
                                            body.toString());
                        }));
        all.add(item("setStoryText", "", "/stories/{id}/text", true, "\"title\":\"Another\""));
        all.add(item("setIssueText", "", "/issues/{id}/text", false, "\"title\":\"Another\""));
        all.add(item("setIssueFields", "", "/issues/{id}/fields", false, "\"size\":\"L\""));
        all.add(item("setPriority", "", "/stories/{id}/priority", true, "\"priority\":\"High\""));
        all.add(item("setWorker", "", "/issues/{id}/worker", false, "\"worker\":\"MANUAL\""));
        all.add(
                path(
                        "setBlockedBy",
                        "setBlockedBy",
                        "",
                        (rig, n) -> {
                            final String id = WritePathRig.free(20);
                            final ObjectNode body = WritePathRig.JSON.createObjectNode();
                            frees(n).forEach(body.putArray("blockedBy")::add);
                            body.set("seen", WritePathRig.JSON.readTree(rig.seen(List.of(id))));
                            return () ->
                                    rig.call(
                                            "PUT",
                                            "/issues/{id}/blockedBy",
                                            List.of(id),
                                            body.toString());
                        }));
        all.add(
                each(
                        "attachFile",
                        "attachFile",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (final String id : frees(n)) {
                                        rig.attach(id, "shot.png");
                                    }
                                }));
        all.add(
                each(
                        "removeAttachment",
                        "removeAttachment",
                        "",
                        (rig, n) -> {
                            final Map<String, String> held = new LinkedHashMap<>();
                            for (final String id : frees(n)) {
                                held.put(
                                        id,
                                        rig.attach(id, "shot.png")
                                                .path("attachment")
                                                .path("id")
                                                .asString());
                            }
                            return () -> {
                                for (final Map.Entry<String, String> each : held.entrySet()) {
                                    rig.call(
                                            "DELETE",
                                            "/items/{item}/attachments/{attachment}?version="
                                                    + rig.version(each.getKey()),
                                            List.of(each.getKey(), each.getValue()),
                                            "");
                                }
                            };
                        }));
        all.add(
                each(
                        "comment",
                        "comment",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (final String id : frees(n)) {
                                        rig.call(
                                                "POST",
                                                "/issues/{id}/comments",
                                                List.of(id),
                                                "{\"text\":\"A note.\"}");
                                    }
                                }));
        all.add(
                each(
                        "addUnlistedIssue",
                        "addUnlistedIssue",
                        "",
                        (rig, n) -> {
                            final List<String> ids = new ArrayList<>();
                            final List<String> bodies = new ArrayList<>();
                            for (int at = 0; at < n; at++) {
                                final String id = rig.unlisted(at);
                                ids.add(id);
                                bodies.add(
                                        "{\"issue\":\""
                                                + id
                                                + "\",\"seen\":"
                                                + rig.seen(List.of(id))
                                                + "}");
                            }
                            return () -> {
                                for (final String body : bodies) {
                                    rig.call("POST", "/items", List.of(), body);
                                }
                            };
                        }));
        all.add(
                each(
                        "saveCorrection, a priority",
                        "saveCorrection",
                        "",
                        (rig, n) -> {
                            final List<String> bodies = new ArrayList<>();
                            for (int at = 0; at < n; at++) {
                                bodies.add(corrected(rig, unprioritized(at)));
                            }
                            return () -> {
                                for (final String body : bodies) {
                                    rig.call("POST", "/corrections", List.of(), body);
                                }
                            };
                        }));
        all.add(
                each(
                        "saveCorrection, labels",
                        "saveCorrection",
                        "",
                        (rig, n) -> {
                            final List<String> bodies = new ArrayList<>();
                            for (int at = 0; at < n; at++) {
                                bodies.add(corrected(rig, unlabeled(at)));
                            }
                            return () -> {
                                for (final String body : bodies) {
                                    rig.call("POST", "/corrections", List.of(), body);
                                }
                            };
                        }));
        all.add(
                path(
                        "resendSave",
                        "resendSave",
                        "",
                        (rig, n) -> {
                            final String save = heldSave(rig, n);
                            return () -> rig.call("POST", "/saves/{id}/resend", List.of(save), "");
                        }));
        all.add(
                path(
                        "resaveWork",
                        "resaveWork",
                        "ReportIntake.resave ReportIntake.keptUnder",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            rig.tracker.gate(WritePaths::refusedUnsent);
                            rig.send(
                                    "POST",
                                    "/tasks/build/events",
                                    List.of(),
                                    event(offer, "ENDED", "Built"),
                                    null);
                            rig.tracker.gate(null);
                            final String save = rig.heldSaves().getFirst();
                            return () ->
                                    rig.call(
                                            "POST",
                                            "/stories/{id}/work/resave",
                                            List.of(WritePathRig.story(storyOf(n))),
                                            "{\"save\":\"" + save + "\"}");
                        }));
        all.add(
                path(
                        "taskEvent STARTED",
                        "taskEvent",
                        "ReportIntake.report",
                        (rig, n) -> {
                            final String offer = taken(rig, n);
                            return () -> report(rig, "build", event(offer, "STARTED", ""));
                        }));
        all.add(
                path(
                        "taskEvent STARTED, of a task started by hand",
                        "taskEvent",
                        "ReportIntake.report",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            return () -> report(rig, "build", event(offer, "STARTED", ""));
                        }));
        all.add(
                path(
                        "taskEvent ENDED",
                        "taskEvent",
                        "ReportIntake.report",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            return () -> report(rig, "build", event(offer, "ENDED", "Built"));
                        }));
        all.add(
                path(
                        "taskEvent STOPPED",
                        "taskEvent",
                        "ReportIntake.report",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            return () -> report(rig, "build", event(offer, "STOPPED", ""));
                        }));
        all.add(
                path(
                        "taskEvent REFUSED",
                        "taskEvent",
                        "ReportIntake.report",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            return () ->
                                    report(
                                            rig,
                                            "build",
                                            "{\"offer\":\""
                                                    + offer
                                                    + "\",\"event\":\"REFUSED\","
                                                    + "\"machine\":\"workstation\",\"refusal\":"
                                                    + "{\"name\":\"Refused\",\"parameters\":{},"
                                                    + "\"detail\":\"no\"}}");
                        }));
        all.add(
                path(
                        "taskEvent LANDED",
                        "taskEvent",
                        "RunSaves.landed",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            report(rig, "build", unlanded(offer));
                            return () -> report(rig, "build", event(offer, "LANDED", ""));
                        }));
        all.add(
                each(
                        "chooseReading",
                        "chooseReading",
                        "ReadingChoices.choose",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            final JsonNode readers =
                                    report(rig, "build", event(offer, "ENDED", "Built"))
                                            .path("tasks");
                            for (final JsonNode reader : readers) {
                                final String reading = reader.path("offer").asString();
                                final String task = "read" + reading.substring(0, 8);
                                report(rig, task, event(reading, "STARTED", ""));
                                report(
                                        rig,
                                        task,
                                        event(
                                                reading,
                                                "ENDED",
                                                "Findings:\\n1. blocking | - | - | Keep it"));
                            }
                            final List<String> issues = rig.issuesOf(storyOf(n));
                            return () -> {
                                for (final String id : issues) {
                                    rig.call(
                                            "POST",
                                            "/issues/{id}/reading",
                                            List.of(id),
                                            "{\"story\":\""
                                                    + WritePathRig.story(storyOf(n))
                                                    + "\",\"round\":1,\"choice\":\"REVIEW_ANYWAY\",\"comment\":\"\","
                                                    + "\"seen\":"
                                                    + rig.seen(List.of(id))
                                                    + "}");
                                }
                            };
                        }));
        all.add(
                path(
                        "takeStageResult",
                        "",
                        "StageResults.result",
                        (rig, n) -> stageResult(rig, "build", n)));
        all.add(
                path(
                        "orderStoryWork",
                        "orderStoryWork",
                        "StartOrders.ordered",
                        (rig, n) -> {
                            final String body = order(rig, "Building", n);
                            return () ->
                                    rig.call(
                                            "POST",
                                            "/stories/{id}/work",
                                            List.of(WritePathRig.story(storyOf(n))),
                                            body);
                        }));
        all.add(
                path(
                        "orderStoryWork, a rework from Review with findings",
                        "orderStoryWork",
                        "StartOrders.reworkedFromOutside StartOrders.ordered",
                        (rig, n) -> {
                            rig.issuesOf(storyOf(n)).forEach(id -> rig.tracker.moves(id, "Review"));
                            rig.projects.store(WritePathRig.PROJECT).refresh();
                            final ObjectNode body =
                                    (ObjectNode)
                                            WritePathRig.JSON.readTree(order(rig, "Reworking", n));
                            body.put("findings", "The total is off by one.");
                            return () ->
                                    rig.call(
                                            "POST",
                                            "/stories/{id}/work",
                                            List.of(WritePathRig.story(storyOf(n))),
                                            body.toString());
                        }));
        // The marks, noted in the record before they are written as one save, the plan's start in
        // its log, and then the order of the plan's one story, as orderStoryWork makes it.
        all.add(
                path(
                        "releasePlan, of one story",
                        "releasePlan",
                        "PlanMarks.noted PlanMarks.forget",
                        (rig, n) -> {
                            final String story = WritePathRig.story(storyOf(n));
                            rig.issuesOf(storyOf(n)).forEach(id -> rig.tracker.estimated(id, 30));
                            rig.givePlannable();
                            final Plan draft =
                                    rig.work()
                                            .releases()
                                            .create(
                                                    new Scope(
                                                            rig.issuesOf(storyOf(n)).stream()
                                                                    .map(
                                                                            id ->
                                                                                    new Scope.Entry(
                                                                                            id,
                                                                                            story))
                                                                    .toList()),
                                                    WritePathRig.PROJECT)
                                            .plan();
                            return () -> {
                                final JsonNode released =
                                        rig.call(
                                                "POST",
                                                "/plans/{plan}/release",
                                                List.of(draft.id()),
                                                "{\"seen\":{\"revision\":"
                                                        + draft.revision()
                                                        + "},\"end\":\""
                                                        + PlanEnds.END
                                                        + "\","
                                                        + "\"tokens\":600000000}");
                                if (rig.work().work(story) == null) {
                                    throw new AssertionError(
                                            "The story is ordered, but: " + released);
                                }
                            };
                        }));
        // An answer in the person's place to a refused start of a plan, an offer at a time: it
        // writes the work record alone, and the plan's next pass starts what is tried again.
        all.add(
                path(
                        "answerNeedsYou",
                        "answerNeedsYou",
                        "DeputyAnswers.answer",
                        (rig, n) -> {
                            final String plan = refusedPlan(rig, n);
                            final var served =
                                    rig.planAnswers(
                                            new PlanCallers((project, task) -> null),
                                            project -> null);
                            if (!asks(rig, plan, rig.issuesOf(storyOf(n)).getFirst())) {
                                throw new AssertionError("No issue of the plan asks.");
                            }
                            return () -> {
                                for (final String id : rig.issuesOf(storyOf(n))) {
                                    if (asks(rig, plan, id)) {
                                        rig.answered(served, plan, id, retry(rig, plan, id));
                                    }
                                }
                            };
                        }));
        // A report of a plan's deputy that stops a task: the work record alone is written, and
        // Porelo
        // is asked for the stop between two holds of it.
        all.add(
                path(
                        "reportTask",
                        "reportTask",
                        "DeputyReports.noted DeputyReports.changed DeputyReports.given",
                        (rig, n) -> {
                            final String plan = watchedPlan(rig, n);
                            final var reports = rig.reports();
                            return () -> {
                                final String given = rig.brokenRule(reports, plan);
                                if (!given.contains("\"STOPPED\"")) {
                                    throw new AssertionError("The task was not stopped: " + given);
                                }
                            };
                        }));
        // A change of a plan's assistant for each issue of the plan: the plan's log alone is
        // written, with the placements the change gives, in one hold of the record.
        all.add(
                each(
                        "changePlanInputs",
                        "changePlanInputs",
                        "",
                        (rig, n) -> {
                            final String plan = watchedPlan(rig, n);
                            rig.joinedByItsAssistant(plan);
                            final var assistant = rig.reports();
                            return () -> {
                                for (final String id : rig.issuesOf(storyOf(n))) {
                                    rig.remaining(assistant, plan, id);
                                }
                            };
                        }));
        // A split of the plan's story by its assistant: each new issue is a save of its own,
        // followed by the worker's comments that name the task on it. Four are four calls: a
        // second issue of one call waits for the comment on the first, which the worker here writes
        // only between calls.
        all.add(
                each(
                        "splitStory",
                        "splitStory",
                        "PlanSplits.split PlanSplits.kept",
                        (rig, n) -> {
                            final String plan = watchedPlan(rig, n);
                            rig.joinedByItsAssistant(plan);
                            rig.allowed(plan, storyOf(n), 4, 400);
                            final var assistant = rig.reports();
                            return () -> {
                                for (int at = 0; at < n; at++) {
                                    rig.splitOff(assistant, plan, storyOf(n), "Part " + at);
                                }
                            };
                        }));
        // As above, each issue of the story blocked by an issue of another story in the draft, as
        // its analysis's agents set it: the blockers are written as one group after the marks.
        all.add(
                path(
                        "releasePlan, with the blockers its analysis set",
                        "releasePlan",
                        "PlanMarks.noted PlanMarks.forget",
                        (rig, n) -> {
                            final String story = WritePathRig.story(storyOf(n));
                            final String other = WritePathRig.story(3);
                            final String blocker = rig.issuesOf(3).getFirst();
                            rig.issuesOf(storyOf(n)).forEach(id -> rig.tracker.estimated(id, 30));
                            rig.tracker.estimated(blocker, 30);
                            rig.givePlannable();
                            final List<Scope.Entry> entries = new ArrayList<>();
                            entries.add(new Scope.Entry(blocker, other));
                            final Map<String, List<String>> blockers = new LinkedHashMap<>();
                            for (final String id : rig.issuesOf(storyOf(n))) {
                                entries.add(new Scope.Entry(id, story));
                                blockers.put(id, List.of(blocker));
                            }
                            final Plan made =
                                    rig.work()
                                            .releases()
                                            .create(new Scope(entries), WritePathRig.PROJECT)
                                            .plan();
                            final org.fuin.porelo.planner.core.Plans plans =
                                    java.util.Objects.requireNonNull(rig.work().plans(made.id()));
                            if (!plans.orderDraft(
                                    "a1", 1, made.revision(), "analyst", made.scope(), blockers)) {
                                throw new AssertionError("The draft is not ordered.");
                            }
                            final Plan draft = java.util.Objects.requireNonNull(plans.plan());
                            return () -> {
                                final JsonNode released =
                                        rig.call(
                                                "POST",
                                                "/plans/{plan}/release",
                                                List.of(draft.id()),
                                                "{\"seen\":{\"revision\":"
                                                        + draft.revision()
                                                        + "},\"end\":\""
                                                        + PlanEnds.END
                                                        + "\","
                                                        + "\"tokens\":600000000}");
                                if (rig.work().work(story) == null) {
                                    throw new AssertionError(
                                            "The story is ordered, but: " + released);
                                }
                            };
                        }));
        // The moves of a draft's accepted analysis: its issues that stand where the analysis
        // takes from move to its done state, as one group, holding no lock. The acceptance makes
        // them, and the analyses' poll again for moves that failed; neither is an HTTP call of its
        // own.
        all.add(
                path(
                        "the moves of a draft's accepted analysis",
                        "",
                        "",
                        (rig, n) -> {
                            rig.rules = StandInBoard.analyzing();
                            final List<String> issues = rig.issuesOf(storyOf(n));
                            return () -> {
                                if (!rig.work().draftAnalysisAccepted("a1", issues)) {
                                    throw new AssertionError("The moves were not written.");
                                }
                            };
                        }));
        all.add(
                path(
                        "stopStoryWork",
                        "stopStoryWork",
                        "RunSaves.stop RunSaves.stopHeld",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            return () ->
                                    rig.call(
                                            "POST",
                                            "/stories/{id}/work/stop",
                                            List.of(WritePathRig.story(storyOf(n))),
                                            "{}");
                        }));
        all.add(
                path(
                        "the ask for a missing key",
                        "",
                        "RunSaves.keyMissing",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            return () ->
                                    rig.work()
                                            .keyMissing(
                                                    WritePathRig.story(storyOf(n)),
                                                    offer,
                                                    WorkRun.NO_CERTIFIED_KEY);
                        }));
        all.add(
                path(
                        "the take of an offer's issues before its Start",
                        "",
                        "",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            return () -> rig.work().take(offer);
                        }));
        all.add(
                path(
                        "the Start of a taken offer kept as sent",
                        "",
                        "StartTakes.sent",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            rig.work().take(offer);
                            return () -> rig.work().startSent(offer, null);
                        }));
        all.add(
                path(
                        "the release end a pass read for a waiting offer",
                        "",
                        "StartTakes.releaseSeen",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            return () ->
                                    rig.work()
                                            .releaseSeen(
                                                    offer,
                                                    java.time.Instant.parse(
                                                            "2026-12-21T18:00:00Z"));
                        }));
        all.add(
                path(
                        "the Start of a taken offer kept as having made no task",
                        "",
                        "StartTakes.unsent",
                        (rig, n) -> {
                            final String offer = taken(rig, n);
                            return () -> rig.work().startUnsent(offer);
                        }));
        all.add(
                new Entry(
                        "the void of an offer whose take was moved since",
                        Set.of(),
                        Set.of("StartTakes.voidOwing"),
                        null,
                        "It writes the work record alone, after the board read the take makes"
                                + " anyway, which the take's own row counts."));
        all.add(
                path(
                        "the take of an offer owed back",
                        "",
                        "StartTakes.owe",
                        (rig, n) -> {
                            final String offer = taken(rig, n);
                            return () -> rig.work().oweTake(offer);
                        }));
        all.add(
                new Entry(
                        "the void of an offer whose issues another planner took",
                        Set.of(),
                        Set.of("StartTakes.lose"),
                        null,
                        "It writes the work record alone, after the board read the take makes"
                                + " anyway, which the take's own row counts."));
        all.add(
                path(
                        "the settling of an offer whose work never lands",
                        "",
                        "RunSaves.neverLands",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            report(rig, "build", unlanded(offer));
                            return () ->
                                    rig.work()
                                            .neverLands(
                                                    WritePathRig.story(storyOf(n)),
                                                    offer,
                                                    "Its task ended failed.");
                        }));
        all.add(
                path(
                        "proposeStoryWork",
                        "proposeStoryWork",
                        "StartOrders.proposed",
                        (rig, n) ->
                                () ->
                                        rig.call(
                                                "POST",
                                                "/stories/{id}/proposal",
                                                List.of(WritePathRig.story(storyOf(n))),
                                                "{\"to\":\"Building\"}")));
        all.add(
                each(
                        "discussIdea",
                        "discussIdea",
                        "IdeaReports.discussed",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/ideas/discussion",
                                                List.of(),
                                                "{\"idea\":\"Tag stories\"}");
                                    }
                                }));
        all.add(
                each(
                        "previewCorrection, a priority",
                        "previewCorrection",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/corrections/preview",
                                                List.of(),
                                                unprioritized(at));
                                    }
                                }));
        all.add(
                each(
                        "previewCorrection, labels",
                        "previewCorrection",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/corrections/preview",
                                                List.of(),
                                                unlabeled(at));
                                    }
                                }));
        all.add(
                path(
                        "previewMoves",
                        "previewMoves",
                        "",
                        (rig, n) -> {
                            final String body = moves(frees(n));
                            return () -> rig.call("POST", "/moves/preview", List.of(), body);
                        }));
        all.add(
                path(
                        "movesOverWork",
                        "movesOverWork",
                        "",
                        (rig, n) -> {
                            final String body = moves(frees(n));
                            return () -> rig.call("POST", "/work/moves", List.of(), body);
                        }));
        all.add(
                each(
                        "queryTracker",
                        "queryTracker",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/query",
                                                List.of(),
                                                "{\"text\":\"select id from issues\"}");
                                    }
                                }));
        all.add(
                each(
                        "queryPlans",
                        "queryPlans",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.call(
                                                "POST",
                                                "/query/plans",
                                                List.of(),
                                                "{\"text\":\"select id from runs\"}");
                                    }
                                }));
        all.add(
                path(
                        "dropSave",
                        "dropSave",
                        "",
                        (rig, n) -> {
                            final String save = heldSave(rig, n);
                            return () -> rig.call("DELETE", "/saves/{id}", List.of(save), "");
                        }));
        // The call answers the board held at once and reads on a thread of its own, so what it
        // reads
        // is driven without it.
        all.add(
                each(
                        "refreshProject, the read it starts",
                        "refreshProject",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (int at = 0; at < n; at++) {
                                        rig.projects.store(WritePathRig.PROJECT).refresh();
                                    }
                                }));
        all.add(
                each(
                        "refreshItem",
                        "refreshItem",
                        "",
                        (rig, n) ->
                                () -> {
                                    for (final String id : frees(n)) {
                                        rig.call("POST", "/items/{id}/refresh", List.of(id), "");
                                    }
                                }));
        all.add(
                path(
                        "opening, nothing waits, and the first read",
                        "",
                        "Projects.opened RunSaves.repair",
                        (rig, n) -> rig::giveAnew));
        all.add(
                path(
                        "opening, a group waits",
                        "",
                        "",
                        (rig, n) -> {
                            stopped(rig, n, StandInTracker.Request::write, null);
                            return rig::reopen;
                        }));
        all.add(
                path(
                        "opening, a task's group stopped at the record of its caller",
                        "",
                        "",
                        (rig, n) -> {
                            stoppedNaming(rig, n);
                            return rig::reopen;
                        }));
        all.add(
                path(
                        "the place watch, a place read",
                        "",
                        "ReadingPlaces.placeRead",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            report(rig, "build", unlanded(offer));
                            return () -> placesUnread(rig, n);
                        }));
        all.add(
                path(
                        "the place watch, a place left",
                        "",
                        "ReadingPlaces.placesLeft",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            report(rig, "build", unlanded(offer));
                            placesUnread(rig, n);
                            return () -> rig.work().placesLeft();
                        }));
        all.add(
                path(
                        "the place watch, the address of a build's pull request",
                        "",
                        "BuildStarts.addressed",
                        (rig, n) -> {
                            final String offer = started(rig, "Building", n);
                            report(rig, "build", event(offer, "ENDED", "Built"));
                            return () -> {
                                rig.work().addressed("build", "https://forge.example/shop/pulls/7");
                                for (final String id : rig.issuesOf(storyOf(n))) {
                                    if (rig.work().snapshot().builds().get(id).pullRequest()
                                            == null) {
                                        throw new AssertionError(id + " keeps no address");
                                    }
                                }
                            };
                        }));
        all.add(
                new Entry(
                        "where the author of a built issue starts",
                        Set.of(),
                        Set.of("BuildStarts.decided", "BuildStarts.ends"),
                        null,
                        "It writes the work record alone, after Porelo was asked with no lock"
                                + " held."));
        all.add(
                path(
                        "the place watch, an issue freed",
                        "",
                        "ReadingPlaces.freed",
                        (rig, n) -> {
                            final List<String> held = rig.issuesOf(9).subList(0, n);
                            for (final String id : held) {
                                blocked(rig, id, List.of(WritePathRig.free(20)));
                            }
                            rig.call(
                                    "POST",
                                    "/stories/{id}/work",
                                    List.of(WritePathRig.story(9)),
                                    order(rig, "Building", 9));
                            for (final String id : held) {
                                blocked(rig, id, List.of());
                            }
                            return () -> rig.work().freed();
                        }));
        // The marks noted, then written as one group, then one hold that joins the issues; the
        // tracker is asked their waits before it. A join a stop cut off ends the same way.
        all.add(
                path(
                        "issues a split made join a running plan",
                        "",
                        "PlanMarks.noted PlanJoins.complete",
                        (rig, n) -> {
                            final List<String> its = rig.issuesOf(9).subList(0, n + 1);
                            final String plan = planOf(rig, its.getFirst(), 9);
                            final var made = new java.util.LinkedHashSet<>(its.subList(1, n + 1));
                            final var joins = java.util.Objects.requireNonNull(rig.work().joins());
                            return () -> {
                                final var joined = joins.join(plan, WritePathRig.story(9), made);
                                if (!joined.outside().isEmpty()) {
                                    throw new AssertionError("Not joined: " + joined.outside());
                                }
                            };
                        }));
        all.add(
                path(
                        "the place watch, a take given back",
                        "",
                        "GiveBacks.giveBack",
                        (rig, n) -> {
                            final String offer = ordered(rig, "Building", n);
                            rig.takenAndOwed(WritePathRig.story(storyOf(n)), offer);
                            return () -> {
                                rig.work().giveBack();
                                for (final String id : rig.issuesOf(storyOf(n))) {
                                    if (rig.board()
                                            .issue(id)
                                            .orElseThrow()
                                            .state()
                                            .equals("Building")) {
                                        throw new AssertionError(id + " was not given back");
                                    }
                                }
                            };
                        }));
        all.add(
                path(
                        "the report reader, an idea",
                        "",
                        "ReportTaking.take ReportTaking.mark HandedIdeas.save HandedIdeas.ended",
                        (rig, n) -> {
                            final Reports reports = new Reports();
                            for (int at = 0; at < n; at++) {
                                reports.add(
                                        "porelo-planner_idea" + at,
                                        rig.call(
                                                        "POST",
                                                        "/ideas/discussion",
                                                        List.of(),
                                                        "{\"idea\":\"Tag stories\"}")
                                                .path("task")
                                                .path("offer")
                                                .asString());
                            }
                            return () ->
                                    rig.work()
                                            .takeReports(
                                                    WritePathRig.PROJECT,
                                                    reports,
                                                    reports,
                                                    text -> idea());
                        }));
        all.add(
                each(
                        "setIssueFields, of an issue read off the project right after it was made",
                        "setIssueFields",
                        "",
                        (rig, n) -> {
                            // As a project that holds a made issue a moment after: the board shows
                            // it with what its save wrote, under a version that holds none of it,
                            // so the write reads it first.
                            rig.tracker.giveMadeOffProjectOnce();
                            final List<String> ids = new ArrayList<>();
                            final List<String> bodies = new ArrayList<>();
                            for (int at = 0; at < n; at++) {
                                final String id =
                                        rig.call(
                                                        "POST",
                                                        "/issues",
                                                        List.of(),
                                                        "{\"repository\":\"example-app\",\"title\":"
                                                                + "\"Made "
                                                                + at
                                                                + "\",\"mustBeTrue\":\"It works.\","
                                                                + "\"size\":\"S\",\"seen\":{}}")
                                                .path("id")
                                                .asText();
                                ids.add(id);
                                bodies.add(
                                        "{\"size\":\"L\",\"seen\":" + rig.seen(List.of(id)) + "}");
                            }
                            return () -> {
                                for (int at = 0; at < n; at++) {
                                    rig.call(
                                            "PUT",
                                            "/issues/{id}/fields",
                                            List.of(ids.get(at)),
                                            bodies.get(at));
                                }
                            };
                        }));
        all.add(
                path(
                        "setIssueFields, its look runs inside the save",
                        "setIssueFields",
                        "",
                        (rig, n) -> {
                            final List<String> bodies = new ArrayList<>();
                            for (final String id : frees(n)) {
                                bodies.add(
                                        "{\"size\":\"L\",\"seen\":" + rig.seen(List.of(id)) + "}");
                            }
                            return () -> {
                                for (int at = 0; at < n; at++) {
                                    rig.call(
                                            "PUT",
                                            "/issues/{id}/fields",
                                            List.of(WritePathRig.free(at)),
                                            bodies.get(at));
                                }
                            };
                        }));
        all.add(
                undriven(
                        "setItemsDirectory",
                        "Only a project whose items lie in a directory on this computer"
                                + " has one; a GitHub project's is refused before anything is opened."));
        all.add(undriven("putLogLevel", "It sets a logger of the running planner."));
        all.add(
                new Entry(
                        "the starts, signs and ends of a plan's deputy and of its assistant",
                        Set.of(),
                        Set.of("DeputyWrites.change"),
                        null,
                        "It writes the plan's task in the work record alone, with the plan's event"
                                + " of it, and asks no store or tracker."));
        all.add(
                new Entry(
                        "the moves of a story's accepted analysis",
                        Set.of(),
                        Set.of("StartOrders.movedOnAccepted", "StartOrders.recordedMovedOn"),
                        null,
                        "The person's acceptance of a story's analysis makes it, through"
                                + " acceptAnalysis, which names why it is not driven; the analyses'"
                                + " poll and a project's opening make it again for moves that"
                                + " failed or a stop cut off. It reads the record under its lock"
                                + " and asks the analysis module whether each waiting run's"
                                + " analysis is accepted, from its journal and with no call of the"
                                + " tracker; then, holding no lock, it writes one group of moves of"
                                + " the run's waiting issues to their rule's done state, one write"
                                + " per issue as saveMoves writes a move, leaving out an issue that"
                                + " stands there already, and none at all when every one does;"
                                + " then it records under the lock, with no call of the tracker,"
                                + " that the issues ask nothing more. Its cost is saveMoves' rows"
                                + " for as many issues, and no call while the lock is held."));
        all.add(
                new Entry(
                        "a held save leaving on its own",
                        Set.of(),
                        Set.of(),
                        null,
                        "The planner drops a window's held save whose every change the board it"
                                + " read already holds: a write of the outbox alone, which asks no"
                                + " store or tracker and takes no lock of the work record."));
        all.add(
                new Entry(
                        "a held save of an untold write sent again on its own",
                        Set.of(),
                        Set.of(),
                        null,
                        "No operation makes it: a board read past the tracker's lag after a window's"
                                + " save held untold sends that save again once, as resendSave"
                                + " sends it, through the same runner; its counts are"
                                + " that entry's. Keeping such a save written when the board shows it"
                                + " is a write of the outbox alone, as a held save leaving on its own"
                                + " is."));
        all.add(
                new Entry(
                        "plan results retained and calibration read",
                        Set.of(),
                        Set.of(),
                        null,
                        "No separate API operation makes it: an ending journal write and recovery"
                                + " keep a project result once under the record's mutex; a start or"
                                + " draft preview reads those local results under the same mutex."
                                + " Atomic replacement trims the latest fifty plans. The board and"
                                + " tracker are never asked, so there are no tracker count rows."));
        all.add(
                new Entry(
                        "first review reached for each plan owner",
                        Set.of(),
                        Set.of(),
                        null,
                        "No separate API operation makes it: Plans.noted writes one guarded"
                                + " event per story or issue of no story to its own journal under"
                                + " the record's mutex, using the board already read. It asks no"
                                + " store or tracker, so there are no tracker count rows."));
        all.add(
                undriven(
                        "endPlan",
                        "It writes the plan's log alone, under the record's lock; then, holding"
                                + " no lock, it clears the Plan field this planner wrote on each"
                                + " issue not built of every plan that ended: one group checked"
                                + " against the board as last read, one write per issue, as"
                                + " setIssueFields writes a field, and nothing while no such field"
                                + " stands. That group is written as releasePlan writes its marks, whose"
                                + " row counts it."));
        all.add(
                new Entry(
                        "the Plan field cleared of ended plans, at each pass over the offers",
                        Set.of(),
                        Set.of(),
                        null,
                        "No call makes it: each pass over a project's offers reads the project's"
                                + " plans as last computed, looks up each ended plan's own issues"
                                + " on the board as last read and, holding no lock, clears the"
                                + " Plan field this planner wrote on each one not built: one group"
                                + " checked against that board, one write per issue, as"
                                + " setIssueFields writes a field. While no such field stands it"
                                + " writes nothing and asks no tracker, so the driven paths, whose"
                                + " rig keeps no plan, cost what they did."));
        all.add(
                undriven(
                        "previewPlan",
                        "It writes nothing: it computes the plan over copied inputs, reads the"
                                + " plan and the board as last read, takes no lock of the work"
                                + " record and asks no store or tracker."));
        all.add(
                undriven(
                        "setPlanInputs",
                        "It writes the plan's log alone, under the record's lock, reads the board"
                                + " as last read and asks no store or tracker."));
        all.add(
                undriven(
                        "putVariant",
                        "It writes the plan's file alone, under the record's lock, reads the board"
                                + " as last read before it and asks no store or tracker."));
        all.add(
                undriven(
                        "removeVariant",
                        "It writes the plan's file alone, under the record's lock, reads no board"
                                + " and asks no store or tracker."));
        all.add(
                undriven(
                        "takeVariant",
                        "It writes the plan's log alone, under the record's lock, as setPlanInputs"
                                + " writes it, and asks no store or tracker."));
        all.add(
                undriven(
                        "renamePlan",
                        "It writes one event to the plan's log alone, under the record's lock, reads"
                                + " no board and asks no store or tracker."));
        all.add(
                undriven(
                        "markPlanRead",
                        "It replaces the plan's own file alone, under the record's lock and only"
                                + " where the mark moves on, writes no event, reads no board and asks no"
                                + " store or tracker."));
        all.add(
                new Entry(
                        "the time the planner was away, told to each plan that ran then",
                        Set.of(),
                        Set.of(),
                        null,
                        "No call makes it: as a project opens after a start, it writes one event"
                                + " to the log of each plan that ran while the planner did not,"
                                + " once per start and under the record's lock. It reads no board"
                                + " and asks no store or tracker."));
        all.add(
                undriven(
                        "createDraft",
                        "It writes one event to a new plan's log alone, under the record's lock,"
                                + " reads the board as last read for the draft's checks and its"
                                + " placement and asks no store or tracker. Where the work rules"
                                + " ask for an analysis it makes the draft's analysis, as"
                                + " makeAnalysis writes it, outside the lock."));
        all.add(
                undriven(
                        "putDraft",
                        "It writes one event to the plan's log alone, under the record's lock, reads"
                                + " the board as last read for the draft's checks and its placement"
                                + " and the work rules for the modes each story may take, and asks"
                                + " no store or tracker. Where its stories changed it ends"
                                + " the draft's analysis and makes a new one, as makeAnalysis"
                                + " writes it, outside the lock."));
        all.add(
                new Entry(
                        "reorderDraft, the draft's order an analysis's agent gives",
                        Set.of(),
                        Set.of(),
                        null,
                        "No call makes it: a poll that takes an agent's result with an order"
                                + " writes one event to the draft's log alone, under the record's"
                                + " lock, as putDraft writes its event, and asks no store or"
                                + " tracker; its blockers reach the"
                                + " board at releasePlan, whose rows count them."));
        all.add(
                undriven(
                        "deleteDraft",
                        "It writes one event to the plan's log alone, under the record's lock, reads"
                                + " no board and asks no store or tracker."));
        all.add(
                new Entry(
                        "the marks of a release that did not come to be",
                        Set.of(),
                        Set.of(),
                        null,
                        "No call makes it: once the saves waiting at a start ended and at each pass"
                                + " over the offers, and only while the work record notes marks of"
                                + " a release that did not end, it clears the Plan field this"
                                + " planner wrote on each noted issue, holding no lock: one group,"
                                + " one write per issue, as setIssueFields writes a field, after"
                                + " one reading of the board anew. It drops the note through"
                                + " PlanMarks.forget, as releasePlan does."));
        all.add(
                new Entry(
                        "the start's plan events of saves kept due",
                        Set.of(),
                        Set.of(),
                        null,
                        "No call makes it: at a start, for each save the outbox kept due, it writes"
                                + " the plan's log alone under the record's lock and asks no store"
                                + " or tracker; while no plan runs it reads neither the plan nor the"
                                + " board."));
        all.add(
                undriven(
                        "resetMock",
                        "It is served only in the mock mode, which reaches no store."));
        all.add(
                undriven(
                        "offerMockReviewer",
                        "It is served only in the mock mode, which reaches no store."));
        all.add(
                undriven(
                        "holdMockSave",
                        "It is served only in the mock mode, which reaches no store."));
        final String journalAlone =
                " the analysis's journal alone, takes no lock of the work record and asks no store"
                        + " or tracker; Porelo is asked as AnalysisHttpTest shows.";
        all.add(
                undriven(
                        "makeAnalysis",
                        "It reads the board as last read for the versions seen and writes"
                                + journalAlone));
        all.add(undriven("startAnalysis", "It starts the agents' tasks and writes" + journalAlone));
        all.add(
                undriven(
                        "answerAnalysisQuestions",
                        "It leaves out a question answered already, tells the agents the other"
                                + " answers and writes"
                                + journalAlone));
        all.add(
                undriven(
                        "acceptAllAnalysisPoints",
                        "It writes"
                                + journalAlone
                                + " An accepted proposal is written at accept."));
        all.add(undriven("analyzeAgain", "It starts the agents anew and writes" + journalAlone));
        all.add(undriven("extendAnalysis", "It starts the agents anew and writes" + journalAlone));
        all.add(
                undriven(
                        "answerAnalysisPoint",
                        "It writes the analysis's journal alone and takes no lock of the work"
                                + " record; an accepted proposal of a size, an estimate or a"
                                + " blocker is written as setIssueFields and setBlockedBy write,"
                                + " one write of one issue, whose rows count it, and a new issue as"
                                + " createIssue writes, whose rows count it."));
        all.add(
                undriven(
                        "acceptAnalysis",
                        "The board's own judgment of all it writes comes first, on the board"
                                + " as last read and with no call of the tracker, so what the"
                                + " board is known to refuse is refused before the first write."
                                + " Then it writes each accepted issue analysis as two writes of"
                                + " that issue, its sections as setIssueText writes them and its"
                                + " size and estimate as setIssueFields writes them, at the"
                                + " version the first answered, whose rows count each; then the"
                                + " analysis's journal, and ends the analysis's key stock with one"
                                + " call of Porelo. Where a story run's working state asked for the"
                                + " analysis it then takes the work record's lock, through the"
                                + " moves of a story's accepted analysis, whose entry says what"
                                + " that costs: one group of moves of the run's waiting issues,"
                                + " written holding no lock. Where the analysis is a draft's, it"
                                + " then writes the moves of a draft's accepted analysis, whose"
                                + " rows count them."));
        all.add(
                new Entry(
                        "orderStoryWork, into a state whose rule asks for the story's analysis",
                        Set.of(),
                        Set.of(),
                        null,
                        "The rig runs no analysis module, so a Start into such a state is refused"
                                + " there as one with no analysis is. Under the work record's lock,"
                                + " in StartOrders.ordered, it reads the installation as the planner"
                                + " keeps it, which asks Porelo once only where the kept answer"
                                + " refused plans and is old; reads the story and its issues from"
                                + " the board in memory; and writes the analysis's first event to"
                                + " its journal on this computer. One item or four add no call of"
                                + " the tracker and no helper to orderStoryWork's rows, and no"
                                + " tracker write, since the issues stay where they stand until"
                                + " the acceptance."));
        return all;
    }

    /** The planner stopped, which nothing on the way catches. */
    private static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** Porelo's records and reports: each task reported one idea. */
    private static final class Reports implements TaskRecords, TaskReports {

        private final Map<String, String> offers = new LinkedHashMap<>();

        private void add(final String task, final String offer) {
            offers.put(task, offer);
        }

        @Override
        public List<TaskRecord> since(final String project, final Instant from) {
            return offers.entrySet().stream()
                    .map(
                            each ->
                                    new TaskRecord(
                                            each.getKey(),
                                            each.getKey(),
                                            project,
                                            null,
                                            List.of(),
                                            Instant.now(),
                                            null,
                                            null,
                                            List.of(),
                                            each.getValue()))
                    .toList();
        }

        @Override
        public Page after(final String container, final long after) {
            return new Page(
                    after > 0
                            ? List.of()
                            : List.of(new TaskReport(1, "idea", "An idea", "2026-01-05T08:00:00Z")),
                    1,
                    false);
        }
    }

    private static ReportTaking.Read idea() {
        return new ReportTaking.Read(
                new NewIdeas.Idea(
                        new NewIdeas.Story("Tag stories", "People find them.", "Tag one.", "High"),
                        List.of(
                                new NewIdeas.Issue(
                                        "example-app",
                                        "Tags",
                                        "It can be tagged.",
                                        "S",
                                        "Manual"))),
                List.of());
    }

    // ---- entries ----

    private static Set<String> names(final String all) {
        return all.isEmpty() ? Set.of() : Set.of(all.split(" "));
    }

    private static Entry path(
            final String name, final String operations, final String lockUsers, final Drive drive) {
        return new Entry(name, names(operations), names(lockUsers), drive, "");
    }

    /** A path that takes one item, so four of them are four calls. */
    private static Entry each(
            final String name, final String operations, final String lockUsers, final Drive drive) {
        return path(name + " (four: 4 calls)", operations, lockUsers, drive);
    }

    private static Entry undriven(final String operation, final String reason) {
        return new Entry(operation, Set.of(operation), Set.of(), null, reason);
    }

    private static Entry item(
            final String operation,
            final String lockUsers,
            final String path,
            final boolean story,
            final String member) {
        return each(
                operation,
                operation,
                lockUsers,
                (rig, n) -> {
                    final Map<String, String> bodies = new LinkedHashMap<>();
                    for (int at = 0; at < n; at++) {
                        final String id =
                                story ? WritePathRig.story(50 + at) : WritePathRig.free(at);
                        bodies.put(id, "{" + member + ",\"seen\":" + rig.seen(List.of(id)) + "}");
                    }
                    return () -> {
                        for (final Map.Entry<String, String> each : bodies.entrySet()) {
                            rig.call("PUT", path, List.of(each.getKey()), each.getValue());
                        }
                    };
                });
    }

    // ---- bodies ----

    /**
     * Checks that a queued batch with a move the store cannot hold ends held whole, with that
     * reason: the worker writes the batch as one save, so none of it stands.
     */
    private static void heldWhole(final WritePathRig rig, final JsonNode answer) throws Exception {
        final JsonNode ended = rig.ended(answer);
        if (!ended.path("state").asString().equals("HELD")) {
            throw new AssertionError("expected the save held, it ended " + ended);
        }
    }

    static List<String> frees(final int n) {
        final List<String> ids = new ArrayList<>();
        for (int at = 0; at < n; at++) {
            ids.add(WritePathRig.free(at));
        }
        return ids;
    }

    static String moves(final List<String> ids) {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        ids.forEach(
                id -> body.withArray("moves").addObject().put("issue", id).put("to", "Analyzed"));
        return body.toString();
    }

    static String sizes(final List<String> ids) {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        ids.forEach(id -> body.withArray("issues").addObject().put("issue", id).put("size", "L"));
        return body.toString();
    }

    static void story(final ObjectNode story) {
        story.put("title", "Tag stories").put("gain", "People find them.");
        story.put("test", "Tag one.").put("priority", "High");
    }

    static String unprioritized(final int at) {
        return "{\"story\":\""
                + WritePathRig.story(100 + at)
                + "\",\"warning\":\"NoPriority\",\"choice\":\"High\"}";
    }

    private static String unlabeled(final int at) {
        return "{\"repository\":\""
                + WritePathRig.REPOSITORIES.get(at)
                + "\",\"warning\":\"TopicLabels\"}";
    }

    /** The correction as it is saved after its preview. */
    static String corrected(final WritePathRig rig, final String asked) throws Exception {
        final JsonNode preview = rig.call("POST", "/corrections/preview", List.of(), asked);
        final ObjectNode body = (ObjectNode) WritePathRig.JSON.readTree(asked);
        body.put("digest", preview.path("digest").asString());
        body.set("seen", Previewed.seen(preview));
        return body.toString();
    }

    private static void blocked(
            final WritePathRig rig, final String id, final List<String> blockers) throws Exception {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        blockers.forEach(body.putArray("blockedBy")::add);
        body.set("seen", WritePathRig.JSON.readTree(rig.seen(List.of(id))));
        rig.call("PUT", "/issues/{id}/blockedBy", List.of(id), body.toString());
    }

    private static void busy(final StandInTracker.Request request) {
        if (request.write()) {
            throw new org.fuin.porelo.issues.api.TrackerException(
                    new org.fuin.porelo.issues.api.Failure.Unreachable("No answer came"));
        }
    }

    /**
     * The tracker refuses a write before sending anything: a run's event refused so stays kept with
     * its refusal, where one that may have written halts the run.
     */
    private static void refusedUnsent(final StandInTracker.Request request) {
        if (request.write()) {
            throw new org.fuin.porelo.issues.api.TrackerException(
                    new org.fuin.porelo.issues.api.Failure.Invalid(null, "Not sent"));
        }
    }

    /** A save GitHub answered nothing to before its first write, held for the person. */
    private static String heldSave(final WritePathRig rig, final int n) throws Exception {
        rig.tracker.gate(WritePaths::busy);
        rig.send("PUT", "/fields", List.of(), sizes(frees(n)), null);
        rig.tracker.gate(null);
        return rig.heldSaves().getFirst();
    }

    /** A save during which the planner stopped, at the request named. */
    private static void stopped(
            final WritePathRig rig,
            final int n,
            final java.util.function.Predicate<StandInTracker.Request> at,
            final @Nullable Caller caller)
            throws Exception {
        rig.tracker.gate(
                request -> {
                    if (at.test(request)) {
                        throw new Stopped();
                    }
                });
        try {
            rig.send("PUT", "/fields", List.of(), sizes(frees(n)), caller);
        } catch (final jakarta.servlet.ServletException | Stopped stopped) {
            rig.tracker.gate(null);
            return;
        }
        throw new AssertionError("The planner was not stopped");
    }

    /** Sends a task's save, whose planner stops once its worker sends the comment naming it. */
    private static void stoppedNaming(final WritePathRig rig, final int n) throws Exception {
        final java.util.concurrent.CompletableFuture<Thread> names =
                new java.util.concurrent.CompletableFuture<>();
        rig.tracker.gate(
                request -> {
                    if (request.sends("AddComment")) {
                        final Thread writes = Thread.currentThread();
                        // It dies of the stop, which is told nowhere.
                        writes.setUncaughtExceptionHandler((thread, stopped) -> {});
                        names.complete(writes);
                        throw new Stopped();
                    }
                });
        rig.send("PUT", "/fields", List.of(), sizes(frees(n)), new Caller("task:walk:coord"));
        final Thread writes = names.get(30, java.util.concurrent.TimeUnit.SECONDS);
        if (!writes.join(java.time.Duration.ofSeconds(30))) {
            throw new AssertionError("The planner was not stopped");
        }
        rig.tracker.gate(null);
    }

    // ---- a run ----

    /** The story of one issue or of four, or the one of that number. */
    static int storyOf(final int items) {
        return items == 1 ? 1 : items == 4 ? 2 : items;
    }

    /** Releases a plan of one issue of a story and answers the plan's id. */
    private static String planOf(final WritePathRig rig, final String issue, final int story)
            throws Exception {
        rig.tracker.estimated(issue, 30);
        rig.givePlannable();
        final Plan draft =
                rig.work()
                        .releases()
                        .create(
                                new Scope(
                                        List.of(new Scope.Entry(issue, WritePathRig.story(story)))),
                                WritePathRig.PROJECT)
                        .plan();
        rig.call(
                "POST",
                "/plans/{plan}/release",
                List.of(draft.id()),
                "{\"seen\":{\"revision\":"
                        + draft.revision()
                        + "},\"end\":\""
                        + PlanEnds.END
                        + "\",\"tokens\":600000000}");
        return draft.id();
    }

    /**
     * Releases a plan of each story given and has Porelo refuse each start; answers the plan's id.
     */
    static String refusedPlan(final WritePathRig rig, final int... items) throws Exception {
        rig.rules = StandInBoard.unattended(rig.rules);
        final List<Scope.Entry> scope = new ArrayList<>();
        for (final int n : items) {
            for (final String id : rig.issuesOf(storyOf(n))) {
                rig.tracker.estimated(id, 30);
                scope.add(new Scope.Entry(id, WritePathRig.story(storyOf(n))));
            }
        }
        rig.givePlannable();
        final Plan draft =
                rig.work()
                        .releases()
                        .create(new Scope(List.copyOf(scope)), WritePathRig.PROJECT)
                        .plan();
        rig.call(
                "POST",
                "/plans/{plan}/release",
                List.of(draft.id()),
                "{\"seen\":{\"revision\":"
                        + draft.revision()
                        + "},\"end\":\""
                        + PlanEnds.END
                        + "\",\"tokens\":600000000}");
        for (final var run : rig.work().snapshot().runs().values()) {
            if (!draft.id().equals(run.plan())) {
                continue;
            }
            for (final var offer : run.offers()) {
                rig.work()
                        .report(
                                "task-" + offer.id().substring(0, 8),
                                org.fuin.porelo.planner.core.work.Report.refused(
                                        offer.id(),
                                        "workstation",
                                        new org.fuin.porelo.planner.core.work.StartRefusal(
                                                "ProviderUnreachable", Map.of(), "No answer.")));
            }
        }
        return draft.id();
    }

    /** Whether an issue of a plan asks the person. */
    static boolean asks(final WritePathRig rig, final String plan, final String issue) {
        return rig.work().snapshot().runs().values().stream()
                .filter(run -> plan.equals(run.plan()))
                .map(run -> run.issues().get(issue))
                .anyMatch(progress -> progress != null && progress.needsYou());
    }

    /** The answer that tries an issue's refused start again, on what stands now. */
    static org.fuin.porelo.planner.core.DeputyAnswers.Asked retry(
            final WritePathRig rig, final String plan, final String issue) {
        return new org.fuin.porelo.planner.core.DeputyAnswers.Asked(
                org.fuin.porelo.planner.core.DeputyAnswer.RETRY_START,
                "The provider answers again.",
                rig.board().issue(issue).orElseThrow().version().value(),
                rig.work()
                        .snapshot()
                        .deputy()
                        .getOrDefault(
                                org.fuin.porelo.planner.core.work.DeputyItem.key(plan, issue),
                                org.fuin.porelo.planner.core.work.DeputyItem.NONE)
                        .mark());
    }

    private static String order(final WritePathRig rig, final String to, final int n) {
        final String story = WritePathRig.story(storyOf(n));
        final List<String> seen = new ArrayList<>(rig.issuesOf(storyOf(n)));
        seen.add(story);
        return order(story, to, rig.seen(seen));
    }

    /** The order of a story's work by an agent, with the versions seen. */
    static String order(final String story, final String to, final String seen) {
        return "{\"project\":\""
                + WritePathRig.PROJECT
                + "\",\"story\":\""
                + story
                + "\",\"to\":\""
                + to
                + "\",\"mode\":\"AGENT\",\"readingRounds\":1,\"seen\":"
                + seen
                + "}";
    }

    static String ordered(final WritePathRig rig, final String to, final int n) throws Exception {
        return ordered(rig, to, n, true);
    }

    private static String ordered(
            final WritePathRig rig, final String to, final int n, final boolean offered)
            throws Exception {
        final JsonNode answer =
                rig.call(
                        "POST",
                        "/stories/{id}/work",
                        List.of(WritePathRig.story(storyOf(n))),
                        order(rig, to, n));
        if (offered && answer.path("tasks").size() != 1) {
            throw new AssertionError("One task holds every issue, but: " + answer);
        }
        return answer.at("/tasks/0/offer").asString("");
    }

    /** An offer to Building whose take stands with its Start kept as sent. */
    private static String taken(final WritePathRig rig, final int n) throws Exception {
        final String offer = ordered(rig, "Building", n);
        rig.work().take(offer);
        rig.work().startSent(offer, null);
        return offer;
    }

    /**
     * The result a task hands back for every issue of the story of that many issues or that number.
     */
    static WritePathRig.Call stageResult(final WritePathRig rig, final String task, final int n)
            throws Exception {
        final String offer = started(rig, task, "In analysis", n);
        final byte[] bytes = resultOf(rig, n).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return () -> rig.takeResult(task, offer, bytes);
    }

    /** The result of {@link #stageResult}. */
    static String resultOf(final WritePathRig rig, final int n) {
        return resultOf(rig.issuesOf(storyOf(n)));
    }

    /** The result of a readiness check that finds each of the issues given ready. */
    static String resultOf(final List<String> issues) {
        final ObjectNode result = WritePathRig.JSON.createObjectNode();
        result.put("format", "porelo-stage-result-1").put("kind", "READINESS");
        for (final String id : issues) {
            result.withArray("issues").addObject().put("id", id).put("ready", true);
        }
        return result.toString();
    }

    static String started(final WritePathRig rig, final String to, final int n) throws Exception {
        return started(rig, "build", to, n);
    }

    static String started(final WritePathRig rig, final String task, final String to, final int n)
            throws Exception {
        final String offer = ordered(rig, to, n);
        report(rig, task, event(offer, "STARTED", ""));
        return offer;
    }

    static JsonNode report(final WritePathRig rig, final String task, final String event)
            throws Exception {
        return rig.call("POST", "/tasks/" + task + "/events", List.of(), event);
    }

    static String event(final String offer, final String event, final String answer) {
        return "{\"offer\":\""
                + offer
                + "\",\"event\":\""
                + event
                + "\",\"container\":\"box-"
                + offer
                + "\",\"machine\":\"workstation\""
                + (event.equals("ENDED")
                        ? ",\"ended\":{\"at\":\"2026-01-05T08:00:00Z\",\"finished\":true,\"why\":\"\","
                                + "\"answer\":\""
                                + answer
                                + "\",\"unpushed\":0,\"landed\":["
                                + LANDING
                                + "]}"
                        : "")
                + (event.equals("LANDED") ? ",\"landed\":[" + LANDING + "]" : "")
                + "}";
    }

    /** An end whose work waits at the gate. */
    private static String unlanded(final String offer) {
        return event(offer, "ENDED", "Built").replace(",\"landed\":[" + LANDING + "]", "");
    }

    private static void placesUnread(final WritePathRig rig, final int n) {
        for (final String id : rig.issuesOf(storyOf(n))) {
            final WorkRun.PlaceOutcome outcome =
                    rig.work()
                            .placeRead(
                                    WritePathRig.story(storyOf(n)),
                                    id,
                                    new PlaceRead.Unread(
                                            RunPlace.gate(null, "build"),
                                            "build",
                                            "It did not answer."));
            if (outcome != WorkRun.PlaceOutcome.NEEDS_YOU) {
                throw new AssertionError("The place's read was not kept: " + outcome);
            }
        }
    }

    /** Releases a plan of a story with its task at work beside the plan's deputy; its id. */
    private static String watchedPlan(final WritePathRig rig, final int n) throws Exception {
        final String story = WritePathRig.story(storyOf(n));
        rig.issuesOf(storyOf(n)).forEach(id -> rig.tracker.estimated(id, 30));
        rig.givePlannable();
        final Plan draft =
                rig.work()
                        .releases()
                        .create(
                                new Scope(
                                        rig.issuesOf(storyOf(n)).stream()
                                                .map(id -> new Scope.Entry(id, story))
                                                .toList()),
                                WritePathRig.PROJECT)
                        .plan();
        rig.call(
                "POST",
                "/plans/{plan}/release",
                List.of(draft.id()),
                "{\"seen\":{\"revision\":"
                        + draft.revision()
                        + "},\"end\":\""
                        + PlanEnds.END
                        + "\",\"tokens\":600000000}");
        rig.atWorkBesideItsDeputy(draft.id());
        return draft.id();
    }
}
