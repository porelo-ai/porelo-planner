package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.analysis.Task;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes and reads one event of an analysis's journal as one line of JSON, field by field, so no
 * type of the analysis is bound by reflection.
 */
final class AnalysisCodec {

    private static final JsonMapper JSON =
            JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private AnalysisCodec() {}

    /**
     * Writes an event.
     *
     * @param event the event
     * @return its line, without the line break
     */
    static String write(final Event event) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("at", event.at().toString());
        switch (event) {
            case Event.Made made -> {
                node.put("kind", "made");
                final ArrayNode stories = node.putArray("stories");
                made.stories().forEach(story -> story(stories.addObject(), story));
                final ObjectNode seen = node.putObject("seen");
                made.seen().forEach(seen::put);
                final ArrayNode agents = node.putArray("agents");
                made.agents().forEach(agent -> agent(agents.addObject(), agent));
                node.put("chat", made.chat());
                putIf(node, "extension", made.extension());
                node.put("sized", made.sized());
                node.put("planned", made.planned());
                final Event.@Nullable Order order = made.order();
                if (order != null) {
                    final ObjectNode of = node.putObject("order");
                    if (order.hours() != null) {
                        of.put("hours", order.hours());
                    }
                    if (order.tokensPerIssue() != null) {
                        of.put("tokensPerIssue", order.tokensPerIssue());
                    }
                    of.put("comment", order.comment());
                }
            }
            case Event.Starting starting -> {
                node.put("kind", "starting");
                node.put("agent", starting.agent());
                node.put("key", starting.key());
            }
            case Event.AgentStarted came -> {
                node.put("kind", "agentStarted");
                node.put("key", came.key());
                if (came.task() != null) {
                    task(node.putObject("task"), came.task());
                }
            }
            case Event.Started started -> {
                node.put("kind", "started");
                node.put("why", started.why().name());
                final ObjectNode tasks = node.putObject("tasks");
                started.tasks().forEach((agent, task) -> task(tasks.putObject(agent), task));
                node.put("end", started.end().toString());
                node.put("bound", started.bound());
                node.put("base", started.base());
                tasks(node.putArray("replaced"), started.replaced());
            }
            case Event.ResultTaken taken -> {
                node.put("kind", "result");
                node.put("agent", taken.agent());
                node.put("content", taken.content());
                strings(node.putArray("faults"), taken.faults());
            }
            case Event.Answered answered -> {
                node.put("kind", "answered");
                node.put("key", answered.key());
                node.put("answer", answered.kind().name());
                putIf(node, "reason", answered.reason());
                if (answered.revision() != null) {
                    node.put("revision", answered.revision());
                }
                putIf(node, "filed", answered.filed());
                final Result.@Nullable Point point = answered.point();
                if (point != null) {
                    point(node.putObject("point"), point);
                }
            }
            case Event.QuestionsAnswered answered -> {
                node.put("kind", "questions");
                final ArrayNode answers = node.putArray("answers");
                for (final QuestionAnswer answer : answered.answers()) {
                    final ObjectNode each = answers.addObject();
                    each.put("question", answer.question());
                    putIf(each, "choice", answer.choice());
                    putIf(each, "words", answer.words());
                }
            }
            case Event.Revised revised -> {
                node.put("kind", "revised");
                node.put("revision", revised.revision());
                strings(node.putArray("lines"), revised.lines());
                node.put("byPerson", revised.byPerson());
            }
            case Event.BoundReached reached -> {
                node.put("kind", "bound");
                node.put("bound", reached.bound().name());
                node.put("usage", reached.usage());
                tasks(node.putArray("unstopped"), reached.unstopped());
            }
            case Event.Accepted accepted -> {
                node.put("kind", "accepted");
                final ArrayNode unstopped = node.putArray("unstopped");
                accepted.unstopped().forEach(task -> task(unstopped.addObject(), task));
                strings(node.putArray("kept"), accepted.kept());
                final ObjectNode moves = node.putObject("moves");
                accepted.moves().forEach(moves::put);
            }
            case Event.Saving saving -> {
                node.put("kind", "saving");
                node.put("save", saving.save());
                node.put("forming", saving.forming());
                final ArrayNode writes = node.putArray("writes");
                for (final Event.Sent sent : saving.writes()) {
                    final ObjectNode each = writes.addObject();
                    each.put("id", sent.id());
                    each.put("part", sent.part().name());
                    each.put("target", sent.target());
                    each.put("mark", sent.mark());
                }
                final ArrayNode points = node.putArray("points");
                for (final Event.Taken taken : saving.points()) {
                    final ObjectNode each = points.addObject();
                    each.put("key", taken.key());
                    point(each.putObject("point"), taken.point());
                }
            }
            case Event.Settled settled -> {
                node.put("kind", "settled");
                node.put("save", settled.save());
                final ArrayNode outcomes = node.putArray("outcomes");
                for (final IssueWrites.Outcome outcome : settled.outcomes()) {
                    final ObjectNode each = outcomes.addObject();
                    each.put("write", outcome.write());
                    each.put("fate", outcome.fate().name());
                    putIf(each, "filed", outcome.filed());
                    putIf(each, "words", outcome.words());
                }
            }
            case Event.EndAsked asked -> node.put("kind", "endAsked");
            case Event.Stopped stopped -> {
                node.put("kind", "stopped");
                final ArrayNode tasks = node.putArray("tasks");
                stopped.tasks().forEach(task -> task(tasks.addObject(), task));
            }
            case Event.Ended ended -> {
                node.put("kind", "ended");
                final ArrayNode tasks = node.putArray("unstopped");
                ended.unstopped().forEach(task -> task(tasks.addObject(), task));
            }
        }
        return JSON.writeValueAsString(node);
    }

    /**
     * Reads an event.
     *
     * @param line its line
     * @return the event
     * @throws IllegalArgumentException where the line is no event this codec wrote
     */
    static Event read(final String line) {
        final JsonNode node;
        try {
            node = JSON.readTree(line);
        } catch (final JacksonException unread) {
            throw new IllegalArgumentException("An analysis's event is no JSON.", unread);
        }
        try {
            final Instant at = Instant.parse(text(node, "at"));
            return switch (text(node, "kind")) {
                case "made" -> {
                    final List<Story> stories = new ArrayList<>();
                    node.path("stories").forEach(story -> stories.add(story(story)));
                    final Map<String, String> seen = new LinkedHashMap<>();
                    node.path("seen")
                            .properties()
                            .forEach(
                                    entry -> seen.put(entry.getKey(), entry.getValue().asString()));
                    final List<Agent> agents = new ArrayList<>();
                    node.path("agents").forEach(agent -> agents.add(agent(agent)));
                    yield new Event.Made(
                            at,
                            stories,
                            seen,
                            agents,
                            text(node, "chat"),
                            optional(node, "extension"),
                            order(node.path("order")),
                            // One kept from before gave both, whatever asked for it.
                            node.path("sized").asBoolean(true),
                            node.path("planned").asBoolean(true));
                }
                case "starting" -> new Event.Starting(at, text(node, "agent"), text(node, "key"));
                case "agentStarted" ->
                        new Event.AgentStarted(
                                at,
                                text(node, "key"),
                                node.has("task") ? task(node.get("task")) : null);
                case "started" -> {
                    final Map<String, Task> tasks = new LinkedHashMap<>();
                    node.path("tasks")
                            .properties()
                            .forEach(entry -> tasks.put(entry.getKey(), task(entry.getValue())));
                    yield new Event.Started(
                            at,
                            Event.Why.valueOf(text(node, "why")),
                            tasks,
                            Instant.parse(text(node, "end")),
                            number(node, "bound"),
                            number(node, "base"),
                            tasks(node.path("replaced")));
                }
                case "result" ->
                        new Event.ResultTaken(
                                at,
                                text(node, "agent"),
                                text(node, "content"),
                                strings(node.path("faults")));
                case "answered" ->
                        new Event.Answered(
                                at,
                                text(node, "key"),
                                Event.Kind.valueOf(text(node, "answer")),
                                optional(node, "reason"),
                                node.has("revision") ? node.get("revision").asInt() : null,
                                optional(node, "filed"),
                                node.has("point") ? point(node.get("point")) : null);
                case "questions" -> {
                    final List<QuestionAnswer> answers = new ArrayList<>();
                    node.path("answers")
                            .forEach(
                                    answer ->
                                            answers.add(
                                                    new QuestionAnswer(
                                                            text(answer, "question"),
                                                            optional(answer, "choice"),
                                                            optional(answer, "words"))));
                    yield new Event.QuestionsAnswered(at, answers);
                }
                case "revised" ->
                        new Event.Revised(
                                at,
                                node.path("revision").asInt(),
                                strings(node.path("lines")),
                                node.path("byPerson").asBoolean());
                case "bound" ->
                        new Event.BoundReached(
                                at,
                                Event.Bound.valueOf(text(node, "bound")),
                                number(node, "usage"),
                                tasks(node.path("unstopped")));
                case "accepted" ->
                        new Event.Accepted(
                                at,
                                tasks(node.path("unstopped")),
                                strings(node.path("kept")),
                                moves(node.path("moves")));
                case "saving" -> saving(at, node);
                case "settled" -> settled(at, node);
                case "endAsked" -> new Event.EndAsked(at);
                case "stopped" -> new Event.Stopped(at, tasks(node.path("tasks")));
                case "ended" -> new Event.Ended(at, tasks(node.path("unstopped")));
                default ->
                        throw new IllegalArgumentException(
                                "An analysis's event is of no known kind.");
            };
        } catch (final RuntimeException unread) {
            throw new IllegalArgumentException(
                    "An analysis's event cannot be read: " + unread.getMessage(), unread);
        }
    }

    private static Map<String, String> moves(final JsonNode node) {
        final Map<String, String> moves = new LinkedHashMap<>();
        node.properties().forEach(each -> moves.put(each.getKey(), each.getValue().asString()));
        return moves;
    }

    private static Event.Saving saving(final Instant at, final JsonNode node) {
        final List<Event.Sent> writes = new ArrayList<>();
        node.path("writes")
                .forEach(
                        each ->
                                writes.add(
                                        new Event.Sent(
                                                text(each, "id"),
                                                Event.Part.valueOf(text(each, "part")),
                                                text(each, "target"),
                                                text(each, "mark"))));
        final List<Event.Taken> points = new ArrayList<>();
        node.path("points")
                .forEach(
                        each ->
                                points.add(
                                        new Event.Taken(
                                                text(each, "key"), point(each.path("point")))));
        return new Event.Saving(
                at, text(node, "save"), node.path("forming").asBoolean(), writes, points);
    }

    private static Event.Settled settled(final Instant at, final JsonNode node) {
        final List<IssueWrites.Outcome> outcomes = new ArrayList<>();
        node.path("outcomes")
                .forEach(
                        each ->
                                outcomes.add(
                                        new IssueWrites.Outcome(
                                                text(each, "write"),
                                                IssueWrites.Fate.valueOf(text(each, "fate")),
                                                optional(each, "filed"),
                                                optional(each, "words"))));
        return new Event.Settled(at, text(node, "save"), outcomes);
    }

    /** A point's content as an event holds it. */
    static String text(final Result.Point point) {
        final ObjectNode node = JSON.createObjectNode();
        point(node, point);
        return JSON.writeValueAsString(node);
    }

    /** A question's content, each member an answer is given to. */
    static String text(final Result.Question question) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("id", question.id());
        node.put("text", question.text());
        node.put("example", question.example());
        strings(node.putArray("issues"), question.issues());
        final ArrayNode choices = node.putArray("choices");
        for (final Result.Choice choice : question.choices()) {
            final ObjectNode each = choices.addObject();
            each.put("id", choice.id());
            each.put("text", choice.text());
            each.put("line", choice.line());
            each.put("recommended", choice.recommended());
        }
        putIf(node, "finding", question.finding());
        if (!question.open().isEmpty()) {
            final ArrayNode open = node.putArray("open");
            question.open()
                    .forEach(
                            entry ->
                                    open.addObject()
                                            .put("issue", entry.issue())
                                            .put("words", entry.words()));
        }
        return JSON.writeValueAsString(node);
    }

    private static void story(final ObjectNode node, final Story story) {
        node.put("id", story.id());
        node.put("title", story.title());
        node.put("version", story.version());
        final ArrayNode issues = node.putArray("issues");
        for (final Story.Issue issue : story.issues()) {
            final ObjectNode each = issues.addObject();
            each.put("id", issue.id());
            each.put("title", issue.title());
            each.put("repository", issue.repository());
            each.put("text", issue.text());
            putIf(each, "size", issue.size());
            if (issue.estimate() != null) {
                each.put("estimate", issue.estimate());
            }
            each.put("version", issue.version());
            if (issue.exact() != null) {
                each.put("exact", issue.exact());
            }
        }
    }

    private static Story story(final JsonNode node) {
        final List<Story.Issue> issues = new ArrayList<>();
        node.path("issues")
                .forEach(
                        issue ->
                                issues.add(
                                        new Story.Issue(
                                                text(issue, "id"),
                                                text(issue, "title"),
                                                text(issue, "repository"),
                                                text(issue, "text"),
                                                optional(issue, "size"),
                                                issue.has("estimate")
                                                        ? issue.get("estimate").asInt()
                                                        : null,
                                                text(issue, "version"),
                                                issue.has("exact")
                                                        ? issue.get("exact").asDouble()
                                                        : null)));
        return new Story(text(node, "id"), text(node, "title"), text(node, "version"), issues);
    }

    private static void agent(final ObjectNode node, final Agent agent) {
        node.put("name", agent.name());
        node.put("kind", agent.kind().name());
        strings(node.putArray("repositories"), agent.repositories());
        node.put("wholeProject", agent.wholeProject());
        node.put("role", agent.role());
        node.put("agent", agent.agent());
        node.put("model", agent.model());
        putIf(node, "effort", agent.effort());
    }

    /** The order of the run an analysis was made for, or null for one no run has. */
    private static Event.@Nullable Order order(final JsonNode node) {
        return node.isObject()
                ? new Event.Order(
                        node.has("hours") ? (int) number(node, "hours") : null,
                        node.has("tokensPerIssue") ? number(node, "tokensPerIssue") : null,
                        text(node, "comment"))
                : null;
    }

    private static Agent agent(final JsonNode node) {
        return new Agent(
                text(node, "name"),
                Agent.Kind.valueOf(text(node, "kind")),
                strings(node.path("repositories")),
                node.path("wholeProject").asBoolean(),
                text(node, "role"),
                text(node, "agent"),
                text(node, "model"),
                optional(node, "effort"));
    }

    private static void task(final ObjectNode node, final Task task) {
        node.put("machine", task.machine());
        node.put("project", task.project());
        node.put("name", task.name());
    }

    private static Task task(final JsonNode node) {
        return new Task(text(node, "machine"), text(node, "project"), text(node, "name"));
    }

    private static void tasks(final ArrayNode array, final List<Task> tasks) {
        tasks.forEach(task -> task(array.addObject(), task));
    }

    private static List<Task> tasks(final JsonNode array) {
        final List<Task> tasks = new ArrayList<>();
        array.forEach(task -> tasks.add(task(task)));
        return tasks;
    }

    private static void point(final ObjectNode node, final Result.Point point) {
        node.put("id", point.id());
        switch (point) {
            case Result.IssueAnalysis analysis -> {
                node.put("kind", "issue");
                node.put("issue", analysis.issue());
                putIf(node, "plan", analysis.plan());
                putIf(node, "size", analysis.size());
                if (analysis.estimate() != null) {
                    node.put("estimate", analysis.estimate());
                }
                strings(node.putArray("toCheck"), analysis.toCheck());
                putIf(node, "acceptance", analysis.acceptance());
            }
            case Result.Finding finding -> {
                node.put("kind", "finding");
                node.put("findingKind", finding.kind().name());
                strings(node.putArray("issues"), finding.issues());
                node.put("text", finding.text());
                node.put("blocks", finding.blocks());
            }
            case Result.Proposal proposal -> {
                node.put("kind", "proposal");
                node.put("proposalKind", proposal.kind().name());
                putIf(node, "issue", proposal.issue());
                putIf(node, "story", proposal.story());
                putIf(node, "repository", proposal.repository());
                putIf(node, "title", proposal.title());
                node.put("text", proposal.text());
                putIf(node, "size", proposal.size());
                if (proposal.estimate() != null) {
                    node.put("estimate", proposal.estimate());
                }
                putIf(node, "blocker", proposal.blocker());
            }
        }
    }

    private static Result.Point point(final JsonNode node) {
        return switch (text(node, "kind")) {
            case "issue" ->
                    new Result.IssueAnalysis(
                            text(node, "id"),
                            text(node, "issue"),
                            optional(node, "plan"),
                            optional(node, "size"),
                            node.has("estimate") ? node.get("estimate").asInt() : null,
                            strings(node.path("toCheck")),
                            optional(node, "acceptance"));
            case "finding" ->
                    new Result.Finding(
                            text(node, "id"),
                            Result.FindingKind.valueOf(text(node, "findingKind")),
                            strings(node.path("issues")),
                            text(node, "text"),
                            node.path("blocks").asBoolean());
            case "proposal" ->
                    new Result.Proposal(
                            text(node, "id"),
                            Result.ProposalKind.valueOf(text(node, "proposalKind")),
                            optional(node, "issue"),
                            optional(node, "story"),
                            optional(node, "repository"),
                            optional(node, "title"),
                            text(node, "text"),
                            optional(node, "size"),
                            node.has("estimate") ? node.get("estimate").asInt() : null,
                            optional(node, "blocker"));
            default -> throw new IllegalArgumentException("A point is of no known kind.");
        };
    }

    private static void strings(final ArrayNode array, final List<String> values) {
        values.forEach(array::add);
    }

    private static List<String> strings(final JsonNode array) {
        final List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static void putIf(
            final ObjectNode node, final String name, final @Nullable String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static String text(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        if (value == null || !value.isString()) {
            throw new IllegalArgumentException("The member " + name + " is missing.");
        }
        return value.asString();
    }

    private static @Nullable String optional(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static long number(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        if (value == null || !value.isIntegralNumber()) {
            throw new IllegalArgumentException("The member " + name + " is missing.");
        }
        return value.asLong();
    }
}
