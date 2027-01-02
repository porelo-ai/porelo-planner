package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.BodiesRig.FREE;
import static org.fuin.porelo.planner.app.BodiesRig.ISSUE;
import static org.fuin.porelo.planner.app.BodiesRig.OTHER_FREE;
import static org.fuin.porelo.planner.app.BodiesRig.STORY;
import static org.fuin.porelo.planner.app.BodiesRig.TWO_ISSUES;
import static org.fuin.porelo.planner.app.BodiesRig.UNPRIORITIZED;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Function;
import org.fuin.porelo.planner.app.RequestBodiesCorpusTest.Calls;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The good body of every operation that takes one, with every member it can hold. */
final class RequestBodiesCorpus {

    static final String GOOD = "the good body";

    private static final String MARKER = RequestBodiesCorpusTest.MARKER;

    private static final JsonMapper JSON = BodiesRig.JSON;

    private static final String LANDED =
            "[{\"branch\":\"porelo/build\",\"ref\":\"refs/landed/build/porelo/build\","
                    + "\"remote\":\"origin/landed/build/porelo/build\","
                    + "\"commit\":\"0123456789abcdef0123456789abcdef01234567\"}]";

    private RequestBodiesCorpus() {}

    /** Makes ready what a body needs in a project of its own. */
    @FunctionalInterface
    interface Prepare {
        Prepared of(Calls calls) throws Exception;
    }

    /**
     * A call ready to be sent.
     *
     * @param path its path
     * @param body its good body
     * @param after reads what a success wrote, or null where the body writes no item
     */
    record Prepared(String path, ObjectNode body, @Nullable Callable<JsonNode> after) {}

    /**
     * A call made from the good one.
     *
     * @param name what is other in it
     * @param sent the bytes sent, from a copy of the good body
     * @param type the content type named, or null for none
     * @param project another project named in the path, or null for the prepared one
     */
    record Variant(
            String name,
            Function<ObjectNode, byte[]> sent,
            @Nullable String type,
            @Nullable String project) {

        /** The body of a text, sent as JSON to the prepared project. */
        Variant(final String name, final Function<ObjectNode, String> text) {
            this(
                    name,
                    body -> text.apply(body).getBytes(StandardCharsets.UTF_8),
                    "application/json",
                    null);
        }
    }

    /**
     * One form of an operation's body.
     *
     * @param name the form's name, its file's too
     * @param method the method
     * @param operation the operation's path
     * @param local whether the project's items lie in a directory on this computer
     * @param prepare makes the good body
     * @param more bodies beside those every form gets
     */
    record Form(
            String name,
            String method,
            String operation,
            boolean local,
            Prepare prepare,
            List<Variant> more) {

        @Override
        public String toString() {
            return name;
        }
    }

    static final List<Form> FORMS = forms();

    private static Form form(
            final String name, final String call, final Prepare prepare, final Variant... more) {
        final String[] parts = call.split(" ");
        return new Form(name, parts[0], parts[1], false, prepare, List.of(more));
    }

    /** The node at a place of a body. */
    static JsonNode at(final JsonNode body, final List<Object> place) {
        JsonNode node = body;
        for (final Object step : place) {
            node = step instanceof final Integer index ? node.get(index) : node.get((String) step);
        }
        return node;
    }

    /** A place's words before a fault's. */
    static String where(final List<Object> place) {
        return place.isEmpty()
                ? ""
                : String.join("/", place.stream().map(String::valueOf).toList()) + ": ";
    }

    private static Variant with(final String name, final Consumer<ObjectNode> edit) {
        return new Variant(
                name,
                body -> {
                    edit.accept(body);
                    return JSON.writeValueAsString(body);
                });
    }

    private static ObjectNode json(final String text) {
        return (ObjectNode) JSON.readTree(text.replace('\'', '"'));
    }

    private static ObjectNode member(final ObjectNode body, final Object... place) {
        return (ObjectNode) at(body, Arrays.asList(place));
    }

    private static ArrayNode list(final ObjectNode body, final Object... place) {
        return (ArrayNode) at(body, Arrays.asList(place));
    }

    private static Callable<JsonNode> issue(final Calls calls, final String id) {
        return () -> calls.read(calls.path("/issues/{}", id)).path("issue");
    }

    private static Callable<JsonNode> story(final Calls calls, final String id) {
        return () -> calls.read(calls.path("/stories/{}", id)).path("story");
    }

    private static Callable<JsonNode> board(final Calls calls) {
        return () -> {
            final ObjectNode board = JSON.createObjectNode();
            board.set("stories", calls.read(calls.path("/stories")).path("stories"));
            board.set("others", calls.read(calls.path("/issues?story=none")).path("issues"));
            return board;
        };
    }

    // ---- two faults ----

    /** The member's elements 0 and 1 with one fault each, in both orders. */
    private static List<Variant> twoFaults(
            final Object[] place,
            final String one,
            final Consumer<ObjectNode> first,
            final String two,
            final Consumer<ObjectNode> second) {
        final List<Variant> variants = new ArrayList<>();
        final String the = where(Arrays.asList(place));
        variants.add(
                with(
                        the + one + ", then " + two,
                        body -> {
                            first.accept((ObjectNode) list(body, place).get(0));
                            second.accept((ObjectNode) list(body, place).get(1));
                        }));
        variants.add(
                with(
                        the + two + ", then " + one,
                        body -> {
                            second.accept((ObjectNode) list(body, place).get(0));
                            first.accept((ObjectNode) list(body, place).get(1));
                        }));
        return variants;
    }

    private static Consumer<ObjectNode> text(final String name, final String value) {
        return item -> item.put(name, value);
    }

    private static Consumer<ObjectNode> number(final String name) {
        return item -> item.put(name, 7);
    }

    private static Variant[] all(final List<Variant> some, final Variant... more) {
        final List<Variant> all = new ArrayList<>(some);
        all.addAll(List.of(more));
        return all.toArray(Variant[]::new);
    }

    // ---- the forms ----

    private static List<Form> forms() {
        final List<Form> forms = new ArrayList<>();
        forms.add(
                form(
                        "putLogLevel",
                        "PUT /log/level",
                        calls -> new Prepared("/log/level", json("{'level':'DEBUG'}"), null)));
        stories(forms);
        issues(forms);
        moves(forms);
        many(forms);
        runs(forms);
        plans(forms);
        analyses(forms);
        return List.copyOf(forms);
    }

    private static void stories(final List<Form> forms) {
        final String stories = "POST /projects/{project}/stories";
        forms.add(
                form(
                        "createStory",
                        stories,
                        calls ->
                                new Prepared(
                                        calls.path("/stories"),
                                        json(
                                                "{'idea':{'story':{'title':'Tag stories',"
                                                        + "'gain':'People find them.','test':'Tag one.',"
                                                        + "'priority':'High'},'issues':["
                                                        + "{'repository':'example-app','title':'Tags',"
                                                        + "'mustBeTrue':'It can be tagged.','size':'S',"
                                                        + "'worker':'Manual'},"
                                                        + "{'repository':'example-lib','title':'Search',"
                                                        + "'mustBeTrue':'Tags are found.','size':'M',"
                                                        + "'worker':'Agent'}]},"
                                                        + "'seen':{},'confirm':true}"),
                                        board(calls)),
                        all(
                                twoFaults(
                                        new Object[] {"idea", "issues"},
                                        "no title",
                                        item -> item.remove("title"),
                                        "no repository of the project",
                                        text("repository", "elsewhere")),
                                with(
                                        "idea/issues: a title of a wrong type, then no repository"
                                                + " of the project",
                                        body -> {
                                            member(body, "idea", "issues", 0).put("title", 7);
                                            member(body, "idea", "issues", 1)
                                                    .put("repository", "elsewhere");
                                        }),
                                with(
                                        "idea/issues: no repository of the project, then a title of"
                                                + " a wrong type",
                                        body -> {
                                            member(body, "idea", "issues", 0)
                                                    .put("repository", "elsewhere");
                                            member(body, "idea", "issues", 1).put("title", 7);
                                        }),
                                with(
                                        "a story and existing issues too",
                                        body -> {
                                            body.set("story", member(body, "idea", "story"));
                                            body.putArray("existing").add(FREE);
                                        }))));
        forms.add(
                form(
                        "createStory-existing",
                        stories,
                        calls -> {
                            final ObjectNode body =
                                    json(
                                            "{'story':{'title':'Tag stories',"
                                                    + "'gain':'People find them.','test':'Tag one.',"
                                                    + "'priority':'High'},'existing':[]}");
                            list(body, "existing").add(FREE).add(OTHER_FREE);
                            body.set("seen", calls.world.seen(FREE, OTHER_FREE));
                            body.put("confirm", true);
                            return new Prepared(calls.path("/stories"), body, board(calls));
                        }));
        forms.add(
                form(
                        "setStoryIssues",
                        "PUT /projects/{project}/stories/{story}/issues",
                        calls -> {
                            final ObjectNode body = json("{'issues':[]}");
                            list(body, "issues").add(FREE).add(ISSUE);
                            body.set("seen", calls.world.seen(STORY, FREE, ISSUE));
                            return new Prepared(
                                    calls.path("/stories/{}/issues", STORY),
                                    body,
                                    story(calls, STORY));
                        }));
        forms.add(
                form(
                        "setStoryText",
                        "PUT /projects/{project}/stories/{story}/text",
                        calls -> {
                            final ObjectNode body =
                                    json(
                                            "{'title':'Another','covers':'Covers more.',"
                                                    + "'whatMustBeTrue':'More holds.','gain':'Money.',"
                                                    + "'test':'Try both.','plan':'Do it.',"
                                                    + "'acceptance':'Both seen.','openQuestions':'One.',"
                                                    + "'toBeChecked':'Some.','labels':['tests'],"
                                                    + "'sections':[{'heading':'Notes','text':'Others.',"
                                                    + "'as':'Remarks'}]}");
                            body.set("seen", calls.world.seen(STORY));
                            body.put("confirm", true);
                            return new Prepared(
                                    calls.path("/stories/{}/text", STORY),
                                    body,
                                    story(calls, STORY));
                        },
                        sections()));
        forms.add(
                form(
                        "setPriority",
                        "PUT /projects/{project}/stories/{story}/priority",
                        calls -> {
                            final ObjectNode body = json("{'priority':'High'}");
                            body.set("seen", calls.world.seen(STORY));
                            return new Prepared(
                                    calls.path("/stories/{}/priority", STORY),
                                    body,
                                    story(calls, STORY));
                        }));
        forms.add(
                form(
                        "startAssistant",
                        "POST /projects/{project}/assistant",
                        calls ->
                                new Prepared(
                                        calls.path("/assistant"),
                                        json(
                                                "{'words':'Tag stories','confirm':true,"
                                                        + "'agent':'codex','model':'model'}"),
                                        null)));
    }

    private static Variant[] sections() {
        return new Variant[] {
            with(
                    "sections: no heading, then a text of a wrong type",
                    body -> {
                        list(body, "sections").removeAll();
                        list(body, "sections").addObject().put("heading", "").put("text", "a");
                        list(body, "sections").addObject().put("heading", "Notes").put("text", 7);
                    }),
            with(
                    "sections: a text of a wrong type, then no heading",
                    body -> {
                        list(body, "sections").removeAll();
                        list(body, "sections").addObject().put("heading", "Notes").put("text", 7);
                        list(body, "sections").addObject().put("heading", "").put("text", "a");
                    }),
            with(
                    "sections/0: its text null and no rename",
                    body -> {
                        member(body, "sections", 0).remove("as");
                        member(body, "sections", 0).putNull("text");
                    }),
            with(
                    "labels: a label the planner does not set",
                    body -> body.putArray("labels").add("question"))
        };
    }

    private static void issues(final List<Form> forms) {
        forms.add(
                form(
                        "createIssue",
                        "POST /projects/{project}/issues",
                        calls -> {
                            final ObjectNode body =
                                    json(
                                            "{'repository':'example-app','title':'Tags',"
                                                    + "'mustBeTrue':'It can be tagged.','size':'S',"
                                                    + "'estimateMinutes':90,'worker':'MANUAL',"
                                                    + "'proposedBy':'a-task','priority':'High',"
                                                    + "'state':'Backlog','confirm':true,"
                                                    + "'labels':['tests']}");
                            body.put("story", STORY);
                            body.set("seen", calls.world.seen(STORY));
                            return new Prepared(
                                    calls.path("/issues"),
                                    body,
                                    () ->
                                            calls.read(calls.path("/stories/{}/issues", STORY))
                                                    .path("issues")
                                                    .path(1));
                        }));
        forms.add(
                form(
                        "addUnlistedIssue",
                        "POST /projects/{project}/items",
                        calls -> {
                            final String id = calls.world.unlisted();
                            final ObjectNode body = JSON.createObjectNode().put("issue", id);
                            body.set("seen", calls.world.seen(id));
                            return new Prepared(calls.path("/items"), body, issue(calls, id));
                        }));
        forms.add(
                form(
                        "setWorker",
                        "PUT /projects/{project}/issues/{issue}/worker",
                        calls -> {
                            final ObjectNode body = json("{'worker':'MANUAL'}");
                            body.set("seen", calls.world.seen(ISSUE));
                            return new Prepared(
                                    calls.path("/issues/{}/worker", ISSUE),
                                    body,
                                    issue(calls, ISSUE));
                        }));
        forms.add(
                form(
                        "setIssueFields",
                        "PUT /projects/{project}/issues/{issue}/fields",
                        calls -> {
                            // Every field has a value first, so a cleared one is told from a kept.
                            final ObjectNode first =
                                    json(
                                            "{'size':'M','estimateMinutes':30,'priority':'Low',"
                                                    + "'rank':1}");
                            first.set("seen", calls.world.seen(ISSUE));
                            final String path = calls.path("/issues/{}/fields", ISSUE);
                            calls.ok("PUT", path, first);
                            final ObjectNode body =
                                    json(
                                            "{'size':'L','estimateMinutes':90,'priority':'High',"
                                                    + "'rank':3}");
                            body.set("seen", calls.world.seen(ISSUE));
                            return new Prepared(path, body, issue(calls, ISSUE));
                        }));
        forms.add(
                form(
                        "setBlockedBy",
                        "PUT /projects/{project}/issues/{issue}/blockedBy",
                        calls -> {
                            final ObjectNode body = json("{'blockedBy':[]}");
                            list(body, "blockedBy").add(FREE).add(OTHER_FREE);
                            body.set("seen", calls.world.seen(ISSUE));
                            return new Prepared(
                                    calls.path("/issues/{}/blockedBy", ISSUE),
                                    body,
                                    issue(calls, ISSUE));
                        }));
        forms.add(
                form(
                        "setIssueText",
                        "PUT /projects/{project}/issues/{issue}/text",
                        calls -> {
                            final ObjectNode body =
                                    json(
                                            "{'title':'Another','covers':'Covers more.',"
                                                    + "'whyThisSize':'It grew.',"
                                                    + "'whatMustBeTrue':'More works.','plan':'Do it.',"
                                                    + "'acceptance':'Both seen.','openQuestions':'One.',"
                                                    + "'toBeChecked':'Some.','findings':'A few.',"
                                                    + "'labels':['tests'],"
                                                    + "'sections':[{'heading':'Notes','text':'Others.',"
                                                    + "'as':'Remarks'}],"
                                                    + "'paragraphs':[{'text':'A loose one.',"
                                                    + "'now':'A firm one.'}]}");
                            body.set("seen", calls.world.seen(ISSUE));
                            body.put("confirm", true);
                            return new Prepared(
                                    calls.path("/issues/{}/text", ISSUE),
                                    body,
                                    issue(calls, ISSUE));
                        },
                        sections()));
        forms.add(
                form(
                        "comment",
                        "POST /projects/{project}/issues/{issue}/comments",
                        calls ->
                                new Prepared(
                                        calls.path("/issues/{}/comments", ISSUE),
                                        json("{'text':'A note.'}"),
                                        null)));
        forms.add(
                new Form(
                        "setItemsDirectory",
                        "PUT",
                        "/projects/{project}/tracker/items",
                        true,
                        calls -> {
                            final ObjectNode body = JSON.createObjectNode();
                            body.put("directory", RequestBodiesCorpusTest.items());
                            body.putObject("seen");
                            return new Prepared(calls.path("/tracker/items"), body, null);
                        },
                        List.of()));
    }

    private static ObjectNode twoMoves() {
        final ObjectNode body = json("{'moves':[]}");
        list(body, "moves")
                .addObject()
                .put("issue", FREE)
                .put("to", "Finished")
                .put("reason", "Done elsewhere.");
        list(body, "moves").addObject().put("story", UNPRIORITIZED).put("to", "Idea");
        return body;
    }

    private static Variant[] faultyMoves() {
        return all(
                twoFaults(
                        new Object[] {"moves"},
                        "no state's name",
                        text("to", "!"),
                        "a state of a wrong type",
                        item -> item.putObject("to").put(MARKER, MARKER)),
                with("moves/1/story: null", body -> member(body, "moves", 1).putNull("story")),
                with(
                        "moves/1/story: another text",
                        body -> member(body, "moves", 1).put("story", MARKER)),
                with("moves/1/story: a number", body -> member(body, "moves", 1).put("story", 7)));
    }

    /** A batch of moves as it is saved after its preview. */
    private static ObjectNode previewed(final Calls calls) throws Exception {
        final ObjectNode moves = twoMoves();
        final JsonNode preview = calls.ok("POST", calls.path("/moves/preview"), moves);
        final ObjectNode body = JSON.createObjectNode();
        body.set("seen", Previewed.seen(preview));
        body.set("moves", moves.get("moves"));
        body.put("digest", preview.path("digest").asString());
        return body.put("confirm", true);
    }

    private static void moves(final List<Form> forms) {
        forms.add(
                form(
                        "previewMoves",
                        "POST /projects/{project}/moves/preview",
                        calls -> new Prepared(calls.path("/moves/preview"), twoMoves(), null),
                        faultyMoves()));
        forms.add(
                form(
                        "movesOverWork",
                        "POST /projects/{project}/work/moves",
                        calls -> new Prepared(calls.path("/work/moves"), twoMoves(), null),
                        faultyMoves()));
        forms.add(
                form(
                        "saveMoves",
                        "POST /projects/{project}/moves",
                        calls -> new Prepared(calls.path("/moves"), previewed(calls), null),
                        faultyMoves()));
        final String preview = "POST /projects/{project}/corrections/preview";
        final String save = "POST /projects/{project}/corrections";
        for (final String asked :
                List.of(
                        "{'story':'" + UNPRIORITIZED + "','warning':'NoPriority','choice':'High'}",
                        "{'repository':'example-app','warning':'TopicLabels'}")) {
            final boolean labels = asked.contains("repository");
            final String form = labels ? "-labels" : "";
            forms.add(
                    form(
                            "previewCorrection" + form,
                            preview,
                            calls ->
                                    new Prepared(
                                            calls.path("/corrections/preview"),
                                            json(asked),
                                            null)));
            forms.add(
                    form(
                            "saveCorrection" + form,
                            save,
                            calls -> {
                                final ObjectNode body = json(asked);
                                final JsonNode shown =
                                        calls.ok("POST", calls.path("/corrections/preview"), body);
                                body.set("seen", Previewed.seen(shown));
                                body.put("digest", shown.path("digest").asString());
                                return new Prepared(calls.path("/corrections"), body, null);
                            }));
        }
    }

    private static void many(final List<Form> forms) {
        forms.add(
                form(
                        "moveIssues",
                        "POST /projects/{project}/states",
                        calls -> {
                            final ObjectNode body = json("{'moves':[]}");
                            for (final String id : List.of(FREE, OTHER_FREE)) {
                                final ObjectNode move = list(body, "moves").addObject();
                                move.put("issue", id).put("to", "Idea");
                                move.putArray("through").add("Analyzed");
                            }
                            return new Prepared(calls.path("/states"), body, null);
                        },
                        all(
                                twoFaults(
                                        new Object[] {"moves"},
                                        "no issue's id",
                                        text("issue", MARKER),
                                        "a state of a wrong type",
                                        number("to")),
                                with(
                                        "moves: a state of no name, then an issue of a wrong type",
                                        body -> {
                                            member(body, "moves", 0).put("to", "!");
                                            member(body, "moves", 1).put("issue", 7);
                                        }))));
        forms.add(
                form(
                        "applyBoardChange",
                        "POST /projects/{project}/changes",
                        RequestBodiesCorpus::change,
                        all(
                                join(
                                        twoFaults(
                                                new Object[] {"creates"},
                                                "no key",
                                                text("key", "!"),
                                                "a title of a wrong type",
                                                number("title")),
                                        twoFaults(
                                                new Object[] {"updates"},
                                                "no size",
                                                text("size", MARKER),
                                                "a title of a wrong type",
                                                number("title"))),
                                with(
                                        "creates: no key, and updates: a title of a wrong type",
                                        body -> {
                                            member(body, "creates", 0).put("key", "!");
                                            member(body, "updates", 0).put("title", 7);
                                        }),
                                with(
                                        "creates: a title of a wrong type, and updates: no size",
                                        body -> {
                                            member(body, "creates", 0).put("title", 7);
                                            member(body, "updates", 0).put("size", MARKER);
                                        }))));
        forms.add(
                form(
                        "setFieldsOfMany",
                        "PUT /projects/{project}/fields",
                        calls -> {
                            final ObjectNode body = json("{'issues':[],'stories':[]}");
                            list(body, "issues")
                                    .addObject()
                                    .put("issue", FREE)
                                    .put("priority", "High")
                                    .put("size", "L")
                                    .put("story", TWO_ISSUES);
                            list(body, "issues")
                                    .addObject()
                                    .put("issue", OTHER_FREE)
                                    .put("size", "S");
                            for (final String id : List.of(STORY, UNPRIORITIZED)) {
                                list(body, "stories")
                                        .addObject()
                                        .put("story", id)
                                        .put("priority", "High");
                            }
                            return new Prepared(calls.path("/fields"), body, issue(calls, FREE));
                        },
                        all(
                                join(
                                        twoFaults(
                                                new Object[] {"issues"},
                                                "no size",
                                                text("size", MARKER),
                                                "a priority of a wrong type",
                                                number("priority")),
                                        twoFaults(
                                                new Object[] {"stories"},
                                                "no story's id",
                                                text("story", MARKER),
                                                "a priority of a wrong type",
                                                number("priority"))))));
    }

    private static List<Variant> join(final List<Variant> some, final List<Variant> others) {
        final List<Variant> all = new ArrayList<>(some);
        all.addAll(others);
        return all;
    }

    private static Prepared change(final Calls calls) {
        final ObjectNode body = json("{'creates':[],'updates':[]}");
        for (final String key : List.of("new-1", "new-2")) {
            final ObjectNode made = list(body, "creates").addObject();
            made.put("key", key).put("repository", "example-app").put("title", "Made");
            parts(made.putObject("parts"));
            made.put("size", "S").put("estimateMinutes", 90).put("state", "Backlog");
            made.put("priority", "High").put("worker", "MANUAL").put("story", STORY);
            made.putArray("blockedBy").add(FREE);
        }
        for (final String id : List.of(ISSUE, OTHER_FREE)) {
            final ObjectNode update = list(body, "updates").addObject();
            update.put("issue", id).put("title", "Another");
            parts(update.putObject("parts"));
            update.put("size", "L").put("estimateMinutes", 90);
            update.putArray("through").add("Analyzed");
            update.put("state", "Idea").put("priority", "High").put("worker", "MANUAL");
            update.put("story", TWO_ISSUES);
            update.putArray("blockedBy").add(FREE);
        }
        body.put("confirm", true);
        return new Prepared(calls.path("/changes"), body, issue(calls, ISSUE));
    }

    private static void parts(final ObjectNode parts) {
        parts.put("covers", "Covers more.").put("whyThisSize", "It grew.");
        parts.put("whatMustBeTrue", "More works.").put("plan", "Do it.");
        parts.put("acceptance", "Both seen.").put("openQuestions", "One.");
        parts.put("toBeChecked", "Some.").put("findings", "A few.");
    }

    // ---- runs ----

    private static ObjectNode order(final Calls calls, final String story) {
        final ObjectNode body = JSON.createObjectNode();
        body.put("project", calls.world.project).put("story", story);
        body.put("to", "Building").put("mode", "AGENT");
        body.set("seen", calls.world.seenAll());
        return body.put("readingRounds", 1);
    }

    /** Orders the story's work and answers its one task's offer. */
    private static String offered(final Calls calls) throws Exception {
        return calls.ok("POST", calls.path("/stories/{}/work", STORY), order(calls, STORY))
                .at("/tasks/0/offer")
                .asString();
    }

    private static ObjectNode event(final String offer, final String event) {
        return JSON.createObjectNode()
                .put("offer", offer)
                .put("event", event)
                .put("container", "box-" + offer)
                .put("machine", "workstation");
    }

    private static ObjectNode ended(final String offer, final String answer) {
        final ObjectNode body = event(offer, "ENDED");
        final ObjectNode ended = body.putObject("ended");
        ended.put("at", "2026-01-05T08:00:00Z").put("finished", true).put("why", "");
        ended.put("answer", answer).put("unpushed", 0);
        ended.set("landed", JSON.readTree(LANDED));
        ended.put("outcome", "DONE");
        return body;
    }

    /** A task of the story's work at work. */
    private static String started(final Calls calls) throws Exception {
        final String offer = offered(calls);
        calls.ok("POST", calls.path("/tasks/build/events"), event(offer, "STARTED"));
        return offer;
    }

    private static Prepared event(final Calls calls, final ObjectNode body) {
        return new Prepared(calls.path("/tasks/build/events"), body, null);
    }

    private static void runs(final List<Form> forms) {
        forms.add(
                form(
                        "proposeStoryWork",
                        "POST /projects/{project}/stories/{story}/proposal",
                        calls -> {
                            final ObjectNode body = json("{'to':'Building'}");
                            body.putArray("issues").add(ISSUE);
                            return new Prepared(
                                    calls.path("/stories/{}/proposal", STORY), body, null);
                        }));
        forms.add(
                form(
                        "orderStoryWork",
                        "POST /projects/{project}/stories/{story}/work",
                        RequestBodiesCorpus::whole,
                        with(
                                "replaces: a run",
                                body ->
                                        body.put(
                                                "replaces",
                                                "00000000-0000-4000-8000-000000000001")),
                        with("passOver: a run", body -> passOver(body)),
                        with(
                                "passOver/reason: another text",
                                body -> passOver(body).put("reason", MARKER)),
                        with("passOver/run: a number", body -> passOver(body).put("run", 7)),
                        with("passOver/issue: null", body -> passOver(body).putNull("issue")),
                        with("passOver/reason: null", body -> passOver(body).putNull("reason")),
                        with("passOver/run: null", body -> passOver(body).putNull("run")),
                        with("passOver: an unknown member", body -> passOver(body).put(MARKER, 1)),
                        with("findings: a text", body -> body.put("findings", "It is off."))));
        forms.add(
                form(
                        "orderStoryWork-analysis",
                        "POST /projects/{project}/stories/{story}/work",
                        RequestBodiesCorpus::analyzed));
        final String events = "POST /projects/{project}/tasks/{task}/events";
        forms.add(
                form(
                        "taskEvent-started",
                        events,
                        calls -> event(calls, event(offered(calls), "STARTED"))));
        forms.add(
                form(
                        "taskEvent-ended",
                        events,
                        calls -> event(calls, ended(started(calls), "Built"))));
        forms.add(
                form(
                        "taskEvent-landed",
                        events,
                        calls -> {
                            final String offer = started(calls);
                            final ObjectNode end = ended(offer, "Built");
                            member(end, "ended").remove("landed");
                            calls.ok("POST", calls.path("/tasks/build/events"), end);
                            final ObjectNode body = event(offer, "LANDED");
                            body.set("landed", JSON.readTree(LANDED));
                            return event(calls, body);
                        }));
        forms.add(
                form(
                        "taskEvent-refused",
                        events,
                        calls -> {
                            final ObjectNode body = event(offered(calls), "REFUSED");
                            body.remove("container");
                            body.set(
                                    "refusal",
                                    json(
                                            "{'name':'Refused','parameters':{'why':'full'},"
                                                    + "'detail':'no'}"));
                            return event(calls, body);
                        }));
        forms.add(
                form(
                        "stopStoryWork",
                        "POST /projects/{project}/stories/{story}/work/stop",
                        calls -> {
                            final String offer = offered(calls);
                            final ObjectNode body = JSON.createObjectNode();
                            body.put("run", calls.world.run(STORY).id());
                            body.putArray("tasks");
                            body.putArray("offers").add(offer);
                            body.set("move", previewed(calls));
                            return new Prepared(
                                    calls.path("/stories/{}/work/stop", STORY), body, null);
                        },
                        with("no member", ObjectNode::removeAll),
                        with("tasks/0: a number", body -> body.putArray("tasks").add(7)),
                        with(
                                "move/requestKey: a number",
                                body -> member(body, "move").put("requestKey", 7))));
        forms.add(
                form(
                        "resaveWork",
                        "POST /projects/{project}/stories/{story}/work/resave",
                        calls -> {
                            final String offer = started(calls);
                            calls.world.refusesWrites(true);
                            calls.send(
                                    "POST",
                                    calls.path("/tasks/build/events"),
                                    ended(offer, "Built").toString());
                            calls.world.refusesWrites(false);
                            return new Prepared(
                                    calls.path("/stories/{}/work/resave", STORY),
                                    JSON.createObjectNode().put("save", calls.world.heldSave()),
                                    null);
                        }));
        forms.add(
                form(
                        "chooseReading",
                        "POST /projects/{project}/issues/{issue}/reading",
                        RequestBodiesCorpus::reading));
        for (final String[] query :
                new String[][] {
                    {"queryTracker", "/query", "select id from issues"},
                    {"queryPlans", "/query/plans", "select id from runs"}
                }) {
            forms.add(
                    form(
                            query[0],
                            "POST /projects/{project}" + query[1],
                            calls ->
                                    new Prepared(
                                            calls.path(query[1]),
                                            JSON.createObjectNode().put("text", query[2]),
                                            null),
                            with("text: empty", body -> body.put("text", ""))));
        }
    }

    private static ObjectNode passOver(final ObjectNode body) {
        return body.putObject("passOver")
                .put("issue", ISSUE)
                .put("reason", "STOPPED")
                .put("run", "00000000-0000-4000-8000-000000000001");
    }

    /** An order with every member the window sends back of a proposal. */
    private static Prepared whole(final Calls calls) throws Exception {
        final JsonNode proposal =
                calls.ok(
                        "POST",
                        calls.path("/stories/{}/proposal", TWO_ISSUES),
                        "{\"to\":\"Building\"}");
        final ObjectNode body = order(calls, TWO_ISSUES);
        body.set("repositories", proposal.path("repositories"));
        body.put("comment", "Keep it small.");
        body.putArray("issueReadingRounds")
                .addObject()
                .put("issue", "example-app#2")
                .put("rounds", 1);
        return new Prepared(calls.path("/stories/{}/work", TWO_ISSUES), body, null);
    }

    /** An order into the state whose rule asks for the story's analysis, its agents chosen. */
    private static Prepared analyzed(final Calls calls) throws Exception {
        calls.world.analyzes();
        final JsonNode proposed =
                calls.ok(
                                "POST",
                                calls.path("/stories/{}/proposal", TWO_ISSUES),
                                "{\"to\":\"In analysis\"}")
                        .path("analysis");
        final ObjectNode body = order(calls, TWO_ISSUES).put("to", "In analysis");
        final ObjectNode analysis = body.putObject("analysis");
        final ArrayNode agents = analysis.putArray("agents");
        for (final JsonNode agent : proposed.path("agents")) {
            agents.addObject()
                    .put("name", agent.path("name").asString())
                    .put("agent", agent.path("agent").asString())
                    .put("model", agent.path("model").asString())
                    .put("effort", "high");
        }
        analysis.put("hours", 2).put("tokensPerIssue", 5000);
        return new Prepared(calls.path("/stories/{}/work", TWO_ISSUES), body, null);
    }

    /** A reading stopped with a blocking finding, which asks the person. */
    private static Prepared reading(final Calls calls) throws Exception {
        final String offer = started(calls);
        final JsonNode readers =
                calls.ok("POST", calls.path("/tasks/build/events"), ended(offer, "Built"))
                        .path("tasks");
        final String reading = readers.path(0).path("offer").asString();
        calls.ok("POST", calls.path("/tasks/read/events"), event(reading, "STARTED"));
        final ObjectNode end = ended(reading, "Findings:\n1. blocking | - | - | Keep it");
        member(end, "ended").remove("outcome");
        calls.ok("POST", calls.path("/tasks/read/events"), end);
        final ObjectNode body = JSON.createObjectNode().put("story", STORY).put("round", 1);
        body.put("choice", "REWORK").put("comment", "Keep it small.");
        body.set("seen", calls.world.seen(ISSUE));
        body.put("mode", "AGENT").put("agent", "codex").put("model", "model");
        return new Prepared(calls.path("/issues/{}/reading", ISSUE), body, null);
    }

    // ---- plans ----

    private static ObjectNode scope(final String... idsAndStories) {
        final ObjectNode body = json("{'issues':[]}");
        for (int at = 0; at < idsAndStories.length; at += 2) {
            list(body, "issues")
                    .addObject()
                    .put("issue", idsAndStories[at])
                    .put("story", idsAndStories[at + 1]);
        }
        return body;
    }

    private static ObjectNode seen(final ObjectNode body, final JsonNode plan) {
        body.putObject("seen").put("revision", plan.path("revision").asLong());
        return body;
    }

    private static JsonNode draft(final Calls calls) throws Exception {
        return calls.ok("POST", calls.path("/plans"), scope(ISSUE, STORY));
    }

    private static ObjectNode release(final JsonNode draft) {
        return seen(JSON.createObjectNode(), draft)
                .put("end", PlanEnds.END.toString())
                .put("tokens", 600000000)
                .put("deputy", false);
    }

    /**
     * Why the planner holds a plan whose porelod it does not reach, each written soon after the
     * release and each a new revision, which the bodies name.
     */
    private static final Set<String> HOLDS =
            Set.of("STARTS_HELD", "USAGE_REACHED", "RECORDS_UNREAD");

    /** A running plan. */
    private static JsonNode plan(final Calls calls) throws Exception {
        final JsonNode draft = draft(calls);
        final String id = draft.path("id").asString();
        calls.ok("POST", calls.path("/plans/{}/release", id), release(draft));
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            final List<String> codes =
                    calls.read(calls.path("/plans/{}/events", id) + "?since=1")
                            .path("events")
                            .valueStream()
                            .map(event -> event.at("/reason/code").asString())
                            .toList();
            if (codes.containsAll(HOLDS)) {
                return calls.read(calls.path("/plans/{}", id));
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("the plan's holds are not there: " + codes);
            }
            Thread.sleep(5);
        }
    }

    /**
     * An answer sent again: this computer runs no porelod, so its plans are held and take no first
     * one.
     */
    private static Prepared answered(final Calls calls) throws Exception {
        final String plan = plan(calls).path("id").asString();
        final String offer = calls.world.planned(plan).offers().getFirst().id();
        calls.ok("POST", calls.path("/tasks/build/events"), event(offer, "STARTED"));
        final ObjectNode end = ended(offer, "Stuck");
        member(end, "ended").put("finished", false).put("why", "echo marker").remove("outcome");
        calls.ok("POST", calls.path("/tasks/build/events"), end);
        final JsonNode need =
                calls.read(calls.path("/plans/{}/work", plan)).path("needsYou").path(0);
        final DeputyAnswers.Asked asked =
                new DeputyAnswers.Asked(
                        DeputyAnswer.LEAVE,
                        "The person knows this.",
                        need.at("/versions/issue").asString(),
                        need.at("/versions/item").asString());
        calls.world.answers(plan, ISSUE, asked);
        return new Prepared(
                calls.path("/plans/{}/issues/{}/needs-you", plan, ISSUE),
                WritePathRig.needAnswer(asked),
                null);
    }

    private static ObjectNode inputs() {
        final ObjectNode inputs = JSON.createObjectNode();
        inputs.putArray("issueOrder").add(ISSUE);
        inputs.putObject("subAgents").put("example-app", 1);
        inputs.put("wip", 2).put("end", PlanEnds.LATER.toString());
        final ObjectNode usage = inputs.putObject("usage").put("tokens", 700000000);
        usage.putObject("perModel").put("model", 600000000);
        inputs.putObject("storyBounds").putObject(STORY).put("issues", 2).put("minutes", 90);
        return inputs;
    }

    private static Form plan(
            final String name, final String call, final Function<JsonNode, ObjectNode> body) {
        final String last = call.substring(call.indexOf("{plan}") + "{plan}".length());
        return form(
                name,
                call,
                calls -> {
                    final JsonNode plan = plan(calls);
                    return new Prepared(
                            calls.path("/plans/{}" + last, plan.path("id").asString()),
                            body.apply(plan),
                            null);
                });
    }

    private static void plans(final List<Form> forms) {
        final String plans = "/projects/{project}/plans";
        forms.add(
                form(
                        "createDraft",
                        "POST " + plans,
                        calls -> new Prepared(calls.path("/plans"), scope(ISSUE, STORY), null)));
        forms.add(
                form(
                        "putDraft",
                        "PUT " + plans + "/{plan}/draft",
                        calls -> {
                            final JsonNode draft = draft(calls);
                            final ObjectNode body =
                                    scope(ISSUE, STORY, "example-app#4", TWO_ISSUES);
                            body.putArray("modes")
                                    .addObject()
                                    .put("run", STORY)
                                    .put("mode", "AGENT");
                            return new Prepared(
                                    calls.path("/plans/{}/draft", draft.path("id").asString()),
                                    seen(body, draft),
                                    null);
                        }));
        forms.add(
                form(
                        "releasePlan",
                        "POST " + plans + "/{plan}/release",
                        calls -> {
                            final JsonNode draft = draft(calls);
                            return new Prepared(
                                    calls.path("/plans/{}/release", draft.path("id").asString()),
                                    release(draft),
                                    null);
                        }));
        forms.add(
                plan(
                        "endPlan",
                        "POST " + plans + "/{plan}/end",
                        plan -> seen(JSON.createObjectNode(), plan)));
        forms.add(
                plan(
                        "setPlanInputs",
                        "PATCH " + plans + "/{plan}/inputs",
                        plan -> seen(inputs(), plan)));
        forms.add(
                plan(
                        "previewPlan",
                        "POST " + plans + "/{plan}/preview",
                        plan -> {
                            final ObjectNode body = JSON.createObjectNode();
                            body.set("inputs", inputs());
                            return seen(body.put("story", TWO_ISSUES), plan);
                        }));
        forms.add(
                plan(
                        "switchDeputy",
                        "PUT " + plans + "/{plan}/deputy",
                        plan -> json("{'on':false}")));
        forms.add(
                plan(
                        "renamePlan",
                        "PUT " + plans + "/{plan}/name",
                        plan -> seen(json("{'name':'The first'}"), plan)));
        forms.add(
                plan(
                        "putVariant",
                        "PUT " + plans + "/{plan}/variants",
                        plan -> {
                            final ObjectNode body = json("{'name':'Friday'}");
                            body.set("inputs", inputs());
                            return seen(body, plan);
                        }));
        forms.add(
                form(
                        "answerNeedsYou",
                        "POST " + plans + "/{plan}/issues/{issue}/needs-you",
                        RequestBodiesCorpus::answered));
        forms.add(
                form(
                        "takeVariant",
                        "POST " + plans + "/{plan}/variants/take",
                        calls -> {
                            final JsonNode plan = plan(calls);
                            final String variants =
                                    calls.path("/plans/{}/variants", plan.path("id").asString());
                            final ObjectNode kept = json("{'name':'Friday'}");
                            kept.set("inputs", inputs());
                            calls.ok("PUT", variants, seen(kept, plan));
                            return new Prepared(
                                    variants + "/take",
                                    seen(json("{'name':'Friday'}"), plan),
                                    null);
                        }));
        forms.add(
                plan(
                        "markPlanRead",
                        "PUT " + plans + "/{plan}/report/read",
                        plan -> json("{'revision':1}")));
    }

    // ---- analyses ----

    private static ObjectNode stories(final Calls calls) {
        final ObjectNode body = JSON.createObjectNode();
        body.putArray("stories").add(STORY).add(TWO_ISSUES);
        body.set(
                "seen",
                calls.world.seen(STORY, TWO_ISSUES, ISSUE, "example-app#2", "example-app#4"));
        return body;
    }

    /** An analysis whose agents are at work. */
    private static JsonNode analysis(final Calls calls) throws Exception {
        final String id =
                calls.ok("POST", calls.path("/analyses"), stories(calls))
                        .path("analysis")
                        .asString();
        calls.ok("POST", calls.path("/analyses/{}/start", id), "");
        return calls.read(calls.path("/analyses/{}", id));
    }

    private static JsonNode after(final Calls calls, final JsonNode analysis) throws Exception {
        return calls.read(calls.path("/analyses/{}", analysis.path("analysis").asString()));
    }

    private static void analyses(final List<Form> forms) {
        final String analyses = "POST /projects/{project}/analyses";
        forms.add(
                form(
                        "makeAnalysis",
                        analyses,
                        calls -> new Prepared(calls.path("/analyses"), stories(calls), null)));
        forms.add(
                form(
                        "answerAnalysisPoint",
                        analyses + "/{analysis}/answer",
                        calls -> {
                            final JsonNode analysis = analysis(calls);
                            calls.world.handsIn(
                                    analysis,
                                    "\"findings\":[{\"id\":\"f1\",\"kind\":\"CONTRACT\","
                                            + "\"issues\":[\""
                                            + ISSUE
                                            + "\"],\"text\":\"They disagree.\",\"blocks\":false}]");
                            final ObjectNode body = JSON.createObjectNode();
                            body.put(
                                    "point", after(calls, analysis).at("/points/0/key").asString());
                            body.put("answer", "REJECT").put("reason", "It does not.");
                            return new Prepared(
                                    calls.path(
                                            "/analyses/{}/answer",
                                            analysis.path("analysis").asString()),
                                    body,
                                    null);
                        },
                        with(
                                "answer: accepted without a reason",
                                body -> body.put("answer", "ACCEPT").remove("reason")),
                        with(
                                "answer: accepted, its reason null",
                                body -> body.put("answer", "ACCEPT").putNull("reason"))));
        forms.add(
                form(
                        "answerAnalysisQuestions",
                        analyses + "/{analysis}/questions",
                        calls -> {
                            final JsonNode analysis = analysis(calls);
                            calls.world.handsIn(
                                    analysis,
                                    "\"questions\":[{\"id\":\"q1\",\"text\":\"Which?\","
                                            + "\"example\":\"Like this.\",\"issues\":[\""
                                            + ISSUE
                                            + "\"],\"choices\":[{\"id\":\"a\",\"text\":\"A\","
                                            + "\"line\":\"First.\",\"recommended\":true},"
                                            + "{\"id\":\"b\",\"text\":\"B\",\"line\":\"Second.\"}]}]");
                            final ObjectNode body = json("{'answers':[]}");
                            list(body, "answers")
                                    .addObject()
                                    .put(
                                            "question",
                                            after(calls, analysis)
                                                    .at("/questions/0/key")
                                                    .asString())
                                    .put("choice", "a")
                                    .put("words", "The first.");
                            return new Prepared(
                                    calls.path(
                                            "/analyses/{}/questions",
                                            analysis.path("analysis").asString()),
                                    body,
                                    null);
                        }));
        forms.add(
                form(
                        "acceptAnalysis",
                        analyses + "/{analysis}/accept",
                        calls -> {
                            final JsonNode analysis = analysis(calls);
                            final List<String> plans = new ArrayList<>();
                            for (final String issue :
                                    List.of(ISSUE, "example-app#2", "example-app#4")) {
                                plans.add(
                                        "{\"id\":\"i"
                                                + (plans.size() + 1)
                                                + "\",\"issue\":\""
                                                + issue
                                                + "\",\"plan\":\"Do it.\",\"size\":\"S\","
                                                + "\"estimate\":30,\"toCheck\":[]}");
                            }
                            calls.world.handsIn(
                                    analysis, "\"issues\":[" + String.join(",", plans) + "]");
                            final ObjectNode body = json("{'undecided':[]}");
                            after(calls, analysis)
                                    .path("points")
                                    .forEach(
                                            point ->
                                                    list(body, "undecided")
                                                            .add(point.path("key").asString()));
                            return new Prepared(
                                    calls.path(
                                            "/analyses/{}/accept",
                                            analysis.path("analysis").asString()),
                                    body,
                                    null);
                        }));
        forms.add(
                form(
                        "extendAnalysis",
                        analyses + "/{analysis}/extend",
                        calls -> {
                            final JsonNode analysis = analysis(calls);
                            calls.world.spends(analysis);
                            return new Prepared(
                                    calls.path(
                                            "/analyses/{}/extend",
                                            analysis.path("analysis").asString()),
                                    json("{'hours':2,'tokensPerIssue':90000000000}"),
                                    null);
                        },
                        with("hours: 90.0", body -> body.put("hours", new BigDecimal("90.0"))),
                        with("hours: 90.5", body -> body.put("hours", new BigDecimal("90.5")))));
    }
}
