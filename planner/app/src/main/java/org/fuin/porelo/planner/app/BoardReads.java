package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.fuin.porelo.planner.app.answers.Breach;
import org.fuin.porelo.planner.app.answers.Breaches;
import org.fuin.porelo.planner.app.answers.IssueParts;
import org.fuin.porelo.planner.app.answers.OutlineIssue;
import org.fuin.porelo.planner.app.answers.OutlineStory;
import org.fuin.porelo.planner.app.answers.SearchMatch;
import org.fuin.porelo.planner.app.answers.TextParts;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.SearchIndex;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Query;
import org.fuin.porelo.planner.core.views.Caller;
import org.fuin.porelo.planner.core.views.ModelViews;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Reads agent answers and model queries from the project's held board without HTTP. */
@Service
public class BoardReads {
    private static final Caller CALLER = new Caller("planner-person", true);
    private final Projects projects;
    private final AgentReads.Splitter splitter;
    private final TaskHelds helds;
    private final QueryRecords records;
    private final ConcurrentMap<String, SearchIndex> indexes = new ConcurrentHashMap<>();

    /** Makes the reads with the application's task context. */
    @Autowired
    public BoardReads(final Projects projects, final TaskHelds helds, final QueryRecords records) {
        this(projects, helds, records, IssueTextSplit.INSTANCE);
    }

    /** Makes agent reads with the supplied search splitter. */
    BoardReads(final Projects projects, final AgentReads.Splitter splitter) {
        this(projects, new TaskHelds(), QueryRecords.none(), splitter);
    }

    private BoardReads(
            final Projects projects,
            final TaskHelds helds,
            final QueryRecords records,
            final AgentReads.Splitter splitter) {
        this.projects = projects;
        this.helds = helds;
        this.records = records;
        this.splitter = splitter;
    }

    /** The outline's rows and the board against which a continuation is checked. */
    public record OutlineRead(Board board, List<Object> items) {}

    /** Reads an outline without fetching the store anew. */
    public OutlineRead outline(final String project, final AgentReads.Filters filters) {
        final Board board = projects.store(project).board();
        final AgentReads.Outline outline = AgentReads.outline(board, filters);
        final List<Object> items =
                new ArrayList<>(outline.stories().stream().map(BoardReads::story).toList());
        items.addAll(outline.issues().stream().map(BoardReads::issue).toList());
        return new OutlineRead(board, items);
    }

    /** Reads one issue and its parsed text parts. */
    public IssueParts issueParts(final String project, final String checked) {
        final Board board = projects.store(project).board();
        final AgentReads.IssueParts read =
                AgentReads.parts(board, checked, IssueTextSplit.INSTANCE);
        final var issue = read.issue();
        final Map<String, String> held = read.split().parts();
        return new IssueParts(
                board.revision().value(),
                issue.version().value(),
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.priority(),
                issue.worker().name(),
                read.story(),
                issue.blockedBy(),
                held == null ? null : textParts(held),
                held == null ? null : IssueTextSplit.ownSections(issue.text()),
                held == null ? null : IssueTextSplit.paragraphs(issue.text()),
                held == null ? issue.text() : null,
                held == null ? read.split().fault() : null);
    }

    /** Reads every breach on the held board. */
    public Breaches breaches(final String project) {
        final Board board = projects.store(project).board();
        return new Breaches(
                board.revision().value(),
                AgentReads.breaches(board).stream()
                        .map(
                                breach ->
                                        new Breach(
                                                Breach.RuleEnum.fromValue(breach.rule().spelled()),
                                                breach.story(),
                                                breach.issues(),
                                                breach.words()))
                        .toList());
    }

    /** Search matches and the board whose text the cached index contains. */
    public record SearchRead(Board board, List<SearchMatch> matches) {}

    /** Searches the project index, updating it only when its board revision changes. */
    public SearchRead search(final String project, final List<String> words) {
        final Board board = projects.store(project).board();
        final SearchIndex index = index(project, board);
        final List<SearchMatch> matches =
                AgentReads.searchAll(index, words).stream()
                        .map(
                                match ->
                                        new SearchMatch(
                                                match.id(),
                                                SearchMatch.KindEnum.valueOf(match.kind().name()),
                                                match.title(),
                                                match.state(),
                                                match.found()))
                        .toList();
        return new SearchRead(board, matches);
    }

    /** The query answer and the two generations that bind its continuation. */
    public record QueryRead(String revision, long generation, Answer answer) {}

    /** Answers a model query from one board and run snapshot with its task context. */
    public QueryRead query(final String project, final String text) {
        return projects.work(project)
                .view(
                        (board, snapshot) ->
                                new QueryRead(
                                        board.revision().value(),
                                        snapshot.generation(),
                                        Query.answer(
                                                text,
                                                ModelViews.of(
                                                        board,
                                                        snapshot,
                                                        CALLER,
                                                        run -> CALLER.person(),
                                                        helds.in(project)::of,
                                                        records.of(project)))));
    }

    private SearchIndex index(final String project, final Board board) {
        final @Nullable SearchIndex held = indexes.get(project);
        if (held != null && held.revision().equals(board.revision())) {
            return held;
        }
        return Objects.requireNonNull(
                indexes.compute(
                        project,
                        (key, current) -> {
                            if (current != null && current.revision().equals(board.revision())) {
                                return current;
                            }
                            return current == null
                                    ? SearchIndex.of(board, splitter)
                                    : current.update(board, splitter);
                        }));
    }

    private static OutlineStory story(final AgentReads.OutlineStory story) {
        return new OutlineStory(
                story.id(),
                story.title(),
                story.state(),
                story.priority(),
                story.issues().stream().map(BoardReads::issue).toList());
    }

    private static OutlineIssue issue(final AgentReads.OutlineIssue issue) {
        return new OutlineIssue(
                issue.id(), issue.title(), issue.state(), issue.size(), issue.priority());
    }

    private static TextParts textParts(final Map<String, String> parts) {
        return new TextParts(
                parts.get("covers"),
                parts.get("whyThisSize"),
                parts.get("whatMustBeTrue"),
                parts.get("plan"),
                parts.get("acceptance"),
                parts.get("openQuestions"),
                parts.get("toBeChecked"),
                parts.get("findings"));
    }
}
