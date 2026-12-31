package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.Analysis;
import org.fuin.porelo.contracts.planner.AnalysisAcceptRequest;
import org.fuin.porelo.contracts.planner.AnalysisAnswerRequest;
import org.fuin.porelo.contracts.planner.AnalysisAnswered;
import org.fuin.porelo.contracts.planner.AnalysisExtendRequest;
import org.fuin.porelo.contracts.planner.AnalysisMade;
import org.fuin.porelo.contracts.planner.AnalysisQuestionAnswer;
import org.fuin.porelo.contracts.planner.AnalysisQuestionsRequest;
import org.fuin.porelo.contracts.planner.AnalysisRequest;
import org.fuin.porelo.contracts.planner.AnalysisStarted;
import org.fuin.porelo.planner.analysis.Answer;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves a project's analyses of stories, as the contract describes them. */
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
        final SentBody.Draft<AnalysisRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(AnalysisRequest::readDraft);
        if (body.unknown("")) {
            throw refused("An analysis names its stories and the versions seen alone.");
        }
        final List<@Nullable String> stories = body.read().stories();
        final Map<String, @Nullable String> seen = body.read().seen();
        if (stories == null
                || stories.isEmpty()
                || stories.size() > MOST_STORIES
                || seen == null
                || seen.size() > MOST_SEEN) {
            throw refused("An analysis names 1 to 50 stories and at most 3000 versions seen.");
        }
        final List<String> ids = new ArrayList<>();
        final Set<String> named = new HashSet<>();
        for (final @Nullable String story : stories) {
            final String id = story == null ? "" : story;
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
        for (final Map.Entry<String, @Nullable String> each : seen.entrySet()) {
            final String version = each.getValue();
            if (version == null) {
                throw refused("A version seen is a text.");
            }
            versions.put(each.getKey(), version);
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
        final SentBody.Draft<AnalysisAnswerRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(AnalysisAnswerRequest::readDraft);
        if (body.unknown("")) {
            throw refused("An answer names its point, the answer and a reason alone.");
        }
        final AnalysisAnswerRequest.Draft read = body.read();
        final String point = text(read.point(), 200);
        final @Nullable String reason = body.holds("reason") ? text(read.reason(), 2000) : null;
        final Answer answer =
                switch (read.answer()) {
                    case ACCEPT -> new Answer.Accept();
                    case DISCUSS -> new Answer.Discuss();
                    case REJECT -> {
                        if (reason == null) {
                            throw refused("A rejection names its reason.");
                        }
                        yield new Answer.Reject(reason);
                    }
                    case null -> throw refused("An answer is ACCEPT, REJECT or DISCUSS.");
                };
        return analyses.answer(name, id, point, answer);
    }

    /**
     * Answers a block of an analysis's questions.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @param request the request, whose body names the answers
     * @return the analysis after the answers, and the questions answered already
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/questions")
    public AnalysisAnswered answerAnalysisQuestions(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis,
            final HttpServletRequest request) {
        final String name = checked(project);
        final String id = id(analysis, name);
        final SentBody.Draft<AnalysisQuestionsRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(AnalysisQuestionsRequest::readDraft);
        final List<AnalysisQuestionAnswer.@Nullable Draft> answers = body.read().answers();
        if (body.unknown("") || answers == null || answers.isEmpty() || answers.size() > 100) {
            throw refused("A block of answers names 1 to 100 answers alone.");
        }
        final List<QuestionAnswer> read = new ArrayList<>();
        for (final AnalysisQuestionAnswer.@Nullable Draft answer : answers) {
            final String at = "answers[" + read.size() + "]";
            if (answer == null || body.unknown(at)) {
                throw refused("An answer names its question, a choice and words alone.");
            }
            final @Nullable String choice =
                    body.holds(at + ".choice") ? text(answer.choice(), 200) : null;
            final @Nullable String words =
                    body.holds(at + ".words") ? text(answer.words(), 4000) : null;
            read.add(new QuestionAnswer(text(answer.question(), 200), choice, words));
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
     * @param request the request, whose body names the points the person had not decided and the
     *     changed parts it said yes to write over
     * @return the analysis accepted
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/accept")
    public Analysis acceptAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis,
            final HttpServletRequest request) {
        final String name = checked(project);
        final String id = id(analysis, name);
        final SentBody.Draft<AnalysisAcceptRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(AnalysisAcceptRequest::readDraft);
        final @Nullable List<String> undecided = body.read().undecided();
        final @Nullable List<String> changed = body.read().changed();
        if (!body.whole()
                || undecided == null
                || undecided.stream().anyMatch(java.util.Objects::isNull)
                || changed != null && changed.stream().anyMatch(java.util.Objects::isNull)) {
            throw refused("An acceptance names the undecided points and the changed parts alone.");
        }
        return analyses.accept(name, id, undecided, changed == null ? List.of() : changed);
    }

    /**
     * Ends an analysis without accepting it.
     *
     * @param project the project's name
     * @param analysis the analysis's id
     * @return the analysis ended
     */
    @PostMapping("/projects/{project}/analyses/{analysis}/end")
    public Analysis endAnalysis(
            @PathVariable("project") final String project,
            @PathVariable("analysis") final String analysis) {
        final String name = checked(project);
        return analyses.endByPerson(name, id(analysis, name));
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
        final SentBody.Draft<AnalysisExtendRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(AnalysisExtendRequest::readDraft);
        final Long hours = body.read().hours();
        final Long tokens = body.read().tokensPerIssue();
        // Hours past any number held are whole all the same, unlike a fraction or a text.
        final boolean past =
                body.sent("hours") instanceof final Double sent && sent == Math.rint(sent);
        if (body.unknown("") || hours == null && !past || tokens == null) {
            throw refused("An extension names its hours and tokens per issue alone.");
        }
        // Hours past an int are out of range all the same, and refused as such by the analysis.
        final int asked = hours != null && hours.intValue() == hours ? hours.intValue() : 0;
        return analyses.extend(name, id, asked, tokens);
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

    private static String text(final @Nullable String text, final int most) {
        if (text == null || text.isEmpty()) {
            throw refused("A text that is missing or empty.");
        }
        if (text.length() > most) {
            throw refused("A text longer than " + most + " characters.");
        }
        return text;
    }

    private static WorkRefusal refused(final String detail) {
        return WorkRefusal.invalidSettings(detail);
    }
}
