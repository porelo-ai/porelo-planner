package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.analysis.Answer;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.app.answers.Analysis;
import org.fuin.porelo.planner.app.answers.AnalysisMade;
import org.fuin.porelo.planner.app.answers.AnalysisStarted;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Serves a project's analyses of stories, as {@code openapi/planner.yaml} describes them. */
@RestController
public class AnalysisController {

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,38}");

    /** The most stories one analysis takes. */
    private static final int MOST_STORIES = 50;

    /** The most versions seen one request names. */
    private static final int MOST_SEEN = 3000;

    private final AnalysisService analyses;

    /**
     * Makes the controller.
     *
     * @param analyses the projects' analyses
     */
    public AnalysisController(final AnalysisService analyses) {
        this.analyses = analyses;
    }

    /**
     * Makes an analysis of stories, starting nothing.
     *
     * @param project the project's name
     * @param request the request, whose body names the stories and the versions seen
     * @return the analysis made with its release
     */
    @PostMapping("/projects/{project}/analyses")
    public AnalysisMade makeAnalysis(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = checked(project);
        final JsonNode body = RequestBodies.read(request);
        if (!body.isObject() || !only(body, Set.of("stories", "seen"))) {
            throw refused("An analysis names its stories and the versions seen alone.");
        }
        final JsonNode stories = body.path("stories");
        final JsonNode seen = body.path("seen");
        if (!stories.isArray()
                || stories.isEmpty()
                || stories.size() > MOST_STORIES
                || !seen.isObject()
                || seen.size() > MOST_SEEN) {
            throw refused("An analysis names 1 to 50 stories and at most 3000 versions seen.");
        }
        final List<String> ids = new ArrayList<>();
        final Set<String> named = new HashSet<>();
        for (final JsonNode story : stories) {
            final String id = story.isString() ? story.asString() : "";
            try {
                if (!named.add(Ids.story(id))) {
                    throw refused("An analysis names each story once.");
                }
            } catch (final IllegalArgumentException wrong) {
                throw refused("An analysis names stories by their ids.");
            }
            ids.add(id);
        }
        final Map<String, String> versions = new LinkedHashMap<>();
        for (final Map.Entry<String, JsonNode> each : seen.properties()) {
            if (!each.getValue().isString()) {
                throw refused("A version seen is a text.");
            }
            versions.put(each.getKey(), each.getValue().asString());
        }
        return analyses.make(name, ids, versions);
    }

    /**
     * Reads an analysis.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return the analysis
     */
    @GetMapping("/projects/{project}/analyses/{analysis}")
    public Analysis getAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.get(name, id(analysis, name));
    }

    /**
     * Starts an analysis's agents.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return each agent's task
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/start")
    public AnalysisStarted startAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.start(name, id(analysis, name));
    }

    /**
     * Answers one point of an analysis.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @param request the request, whose body names the point and the answer
     * @return the analysis after the answer
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/answer")
    public Analysis answerAnalysisPoint(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis,
            final HttpServletRequest request) {
        final String name = checked(project);
        final String id = id(analysis, name);
        final JsonNode body = RequestBodies.read(request);
        if (!body.isObject() || !only(body, Set.of("point", "answer", "reason"))) {
            throw refused("An answer names its point, the answer and a reason alone.");
        }
        final String point = text(body.get("point"), 200);
        final @Nullable String reason = body.has("reason") ? text(body.get("reason"), 2000) : null;
        final Answer answer =
                switch (body.path("answer").isString() ? body.path("answer").asString() : "") {
                    case "ACCEPT" -> new Answer.Accept();
                    case "DISCUSS" -> new Answer.Discuss();
                    case "REJECT" -> {
                        if (reason == null) {
                            throw refused("A rejection names its reason.");
                        }
                        yield new Answer.Reject(reason);
                    }
                    default -> throw refused("An answer is ACCEPT, REJECT or DISCUSS.");
                };
        return analyses.answer(name, id, point, answer);
    }

    /**
     * Answers a block of an analysis's questions.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @param request the request, whose body names the answers
     * @return the analysis after the answers
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/questions")
    public Analysis answerAnalysisQuestions(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis,
            final HttpServletRequest request) {
        final String name = checked(project);
        final String id = id(analysis, name);
        final JsonNode body = RequestBodies.read(request);
        final JsonNode answers = body.path("answers");
        if (!body.isObject()
                || !only(body, Set.of("answers"))
                || !answers.isArray()
                || answers.isEmpty()
                || answers.size() > 100) {
            throw refused("A block of answers names 1 to 100 answers alone.");
        }
        final List<QuestionAnswer> read = new ArrayList<>();
        for (final JsonNode answer : answers) {
            if (!answer.isObject() || !only(answer, Set.of("question", "choice", "words"))) {
                throw refused("An answer names its question, a choice and words alone.");
            }
            final @Nullable String choice =
                    answer.has("choice") ? text(answer.get("choice"), 200) : null;
            final @Nullable String words =
                    answer.has("words") ? text(answer.get("words"), 4000) : null;
            read.add(new QuestionAnswer(text(answer.get("question"), 200), choice, words));
        }
        return analyses.questions(name, id, read);
    }

    /**
     * Accepts every open point of an analysis.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return the analysis after the answers
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/accept-all")
    public Analysis acceptAllAnalysisPoints(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.acceptAll(name, id(analysis, name));
    }

    /**
     * Accepts an analysis.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return the analysis accepted
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/accept")
    public Analysis acceptAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.accept(name, id(analysis, name));
    }

    /**
     * Starts an analysis's agents anew at its current revision.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return each agent's new task
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/again")
    public AnalysisStarted analyzeAgain(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.again(name, id(analysis, name));
    }

    /**
     * Extends an analysis a bound stopped.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @param request the request, whose body names the hours and the tokens per issue
     * @return each agent's new task
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/extend")
    public AnalysisStarted extendAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis,
            final HttpServletRequest request) {
        final String name = checked(project);
        final String id = id(analysis, name);
        final JsonNode body = RequestBodies.read(request);
        final JsonNode hours = body.path("hours");
        final JsonNode tokens = body.path("tokensPerIssue");
        if (!body.isObject()
                || !only(body, Set.of("hours", "tokensPerIssue"))
                || !hours.isIntegralNumber()
                || !tokens.isIntegralNumber()
                || !tokens.canConvertToLong()) {
            throw refused("An extension names its hours and tokens per issue alone.");
        }
        // Hours past an int are out of range all the same, and refused as such by the analysis.
        final int asked = hours.canConvertToInt() ? hours.asInt() : 0;
        return analyses.extend(name, id, asked, tokens.asLong());
    }

    /** The project's checked name, once the homeserver the analyses need is there. */
    private String checked(final String project) {
        final String name = BoardController.name(project);
        analyses.requireChat(name);
        return name;
    }

    private static String id(final String analysis, final String project) {
        if (!ID.matcher(analysis).matches()) {
            throw Refusal.invalidName(
                    "An analysis's id is 1 to 39 lower-case letters, digits and hyphens.",
                    Map.of("project", project));
        }
        return analysis;
    }

    private static boolean only(final JsonNode node, final Set<String> names) {
        return node.propertyNames().stream().allMatch(names::contains);
    }

    private static String text(final @Nullable JsonNode node, final int most) {
        if (node == null || !node.isString() || node.asString().isEmpty()) {
            throw refused("A text that is missing or empty.");
        }
        final String text = node.asString();
        if (text.length() > most) {
            throw refused("A text longer than " + most + " characters.");
        }
        return text;
    }

    private static WorkRefusal refused(final String detail) {
        return WorkRefusal.invalidSettings(detail);
    }
}
