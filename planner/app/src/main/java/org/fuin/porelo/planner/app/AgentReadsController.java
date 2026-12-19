package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.Breaches;
import org.fuin.porelo.planner.app.answers.IssueParts;
import org.fuin.porelo.planner.app.answers.Outline;
import org.fuin.porelo.planner.app.answers.OutlineIssue;
import org.fuin.porelo.planner.app.answers.OutlineStory;
import org.fuin.porelo.planner.app.answers.SearchAnswer;
import org.fuin.porelo.planner.app.answers.SearchMatch;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the reads an agent asks of the board the planner holds as {@code openapi/planner.yaml}
 * describes them; each reads one board and asks the store for nothing anew.
 */
@RestController
public class AgentReadsController {

    /** The most words a search takes. */
    private static final int MOST_WORDS = 10;

    /** The longest word a search takes. */
    private static final int LONGEST_WORD = 100;

    private final BoardReads reads;

    private PageReads pages = PageReads.plain();

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     */
    public AgentReadsController(final BoardProjects projects) {
        this(projects, IssueTextSplit.INSTANCE);
    }

    /**
     * Makes the controller with a given text splitter for search indexing.
     *
     * @param projects the projects the planner plans
     * @param splitter splits an issue's text
     */
    AgentReadsController(final BoardProjects projects, final AgentReads.Splitter splitter) {
        this(new BoardReads(projects, splitter));
    }

    /** Makes the HTTP adapter with the application's board reads. */
    @Autowired
    public AgentReadsController(final BoardReads reads) {
        this.reads = reads;
    }

    /**
     * Answers the board in short.
     *
     * @param project the project's name
     * @param request the page and repeated filters
     * @return the stories with their issues, then the issues in no story
     */
    @GetMapping("/projects/{project}/outline")
    public Outline getOutline(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final AgentReads.Filters filters = PageReads.filters(request, true, name);
        PageReads.checkPage(request, name);
        final BoardReads.OutlineRead read = reads.outline(name, filters);
        final Board board = read.board();
        final List<Object> items = read.items();
        return pages.read(
                board,
                name,
                "outline",
                filters,
                List.of(),
                request,
                items,
                page ->
                        new Outline(
                                board.revision().value(),
                                page.items().stream()
                                        .filter(OutlineStory.class::isInstance)
                                        .map(OutlineStory.class::cast)
                                        .toList(),
                                page.items().stream()
                                        .filter(OutlineIssue.class::isInstance)
                                        .map(OutlineIssue.class::cast)
                                        .toList(),
                                page.next()));
    }

    /**
     * Answers one issue with its text by parts.
     *
     * @param project the project's name
     * @param id the issue's id
     * @return the issue
     */
    @GetMapping("/projects/{project}/issues/{issue}/parts")
    public IssueParts getIssueParts(
            @PathVariable("project") final String project, @PathVariable("issue") final String id) {
        final String name = BoardController.name(project);
        final String checked;
        try {
            checked = Ids.issue(id);
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The issue id is invalid.", Map.of("project", name));
        }
        return reads.issueParts(name, checked);
    }

    /**
     * Answers the breaches of the stories' rules.
     *
     * @param project the project's name
     * @return the breaches, none when the board breaks no rule
     */
    @GetMapping("/projects/{project}/breaches")
    public Breaches listBreaches(@PathVariable("project") final String project) {
        return reads.breaches(BoardController.name(project));
    }

    /**
     * Finds the stories and issues whose title or text holds the words.
     *
     * @param project the project's name
     * @param request the request, whose {@code words} query parameter repeats once per word
     * @return the matching items
     */
    @GetMapping("/projects/{project}/search")
    public SearchAnswer searchItems(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final List<String> words = words(request, name);
        PageReads.checkPage(request, name);
        final BoardReads.SearchRead read = reads.search(name, words);
        final Board board = read.board();
        final AgentReads.Filters filters = new AgentReads.Filters(List.of(), List.of(), List.of());
        final List<SearchMatch> matches = read.matches();
        return pages.read(
                board,
                name,
                "search",
                filters,
                words,
                request,
                matches,
                page ->
                        new SearchAnswer(
                                board.revision().value(),
                                page.items(),
                                page.next() != null,
                                page.next()));
    }

    // The query is read from the request, since a list parameter would split a word at a comma.
    private static List<String> words(final HttpServletRequest request, final String name) {
        final String @Nullable [] given = request.getParameterValues("words");
        if (given == null
                || given.length < 1
                || given.length > MOST_WORDS
                || java.util.Arrays.stream(given)
                        .anyMatch(
                                word ->
                                        word.isBlank()
                                                || word.codePointCount(0, word.length())
                                                        > LONGEST_WORD)) {
            throw Refusal.invalidName(
                    "The words query parameter takes 1 to "
                            + MOST_WORDS
                            + " words of 1 to "
                            + LONGEST_WORD
                            + " characters.",
                    Map.of("project", name));
        }
        return List.of(given);
    }
}
