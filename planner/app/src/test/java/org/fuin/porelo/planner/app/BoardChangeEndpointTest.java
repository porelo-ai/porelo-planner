package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BoardChangeEndpointTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    /** The issues the store holds, by id, in the order made. */
    private final Map<String, Issue> issues = new LinkedHashMap<>();

    private final List<NewIssue> made = new ArrayList<>();

    private final List<Story> stories = new ArrayList<>();

    /** What the store throws for a write of an issue, by the issue's id. */
    private final Map<String, RuntimeException> fieldsFailures = new LinkedHashMap<>();

    private final Map<String, RuntimeException> blockersFailures = new LinkedHashMap<>();

    /** What the store throws for the making of a new issue, by the new issue's title. */
    private final Map<String, RuntimeException> createFailures = new LinkedHashMap<>();

    /** The fields each issue's last field write named, by the issue's id. */
    private final Map<String, Fields> fieldsWritten = new LinkedHashMap<>();

    /** The lists a story was written with, by its id. */
    private final Map<String, List<String>> storyWrites = new LinkedHashMap<>();

    /** What the store throws for the next writes of a story's issues, one for each write. */
    private final List<RuntimeException> storyFailures = new ArrayList<>();

    /** The states each save of a move wrote for an issue, in the order the store received them. */
    private final List<String> stateSaves = new ArrayList<>();

    /** The save of a move, counted from 1, that the store fails as unreadable; 0 for none. */
    private int failingStateSave;

    private int stateSaveCalls;

    /** The state a person sets on AB1 right after the next write of fields stood; null for none. */
    private @org.jspecify.annotations.Nullable String personAfterFields;

    /** The state a person sets on AB1 right before the next save of a move; null for none. */
    private @org.jspecify.annotations.Nullable String personBeforeSave;

    /** What the failing save throws; unreadable when none is set. */
    private @org.jspecify.annotations.Nullable StoreException stateSaveFailure;

    private int revision = 1;

    /** Whether the store writes texts, each text write kept in the order received. */
    private boolean textOffered;

    private final List<TextEdit> textWrites = new ArrayList<>();

    /** Whether every read of the board finds it moved, as another call's saves would leave it. */
    private boolean moving;

    /** Whether every read of the board finds issue AB1 rewritten, as another writer's saves do. */
    private boolean rewriting;

    private int rewrites;

    /**
     * The text another writer saves for issue AB1 right after the next read of the board, so that
     * read still shows the text before it and every later read the text after it.
     */
    private @org.jspecify.annotations.Nullable String rewriteAfterNextRead;

    /** A per-item read-back may retain older cached values for the other items. */
    private @org.jspecify.annotations.Nullable Board snapshotBase;

    private MockMvc mvc;

    private ChangesRegistry changes;

    private Board board() {
        return new Board(
                new Revision("r" + revision),
                new Workflow(
                                List.of("Idea", "Backlog", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of(), "Review"),
                List.copyOf(stories),
                List.copyOf(issues.values()),
                ProjectRepository.named(List.of("porelo-store")));
    }

    /** The board as the change reads it, moved by each read while another call saves. */
    private Board read() {
        if (moving) {
            revision++;
        }
        if (rewriting) {
            rewrites++;
            issues.put("AB1", stored("AB1", "Rewritten " + rewrites, "M", List.of()));
        }
        final Board read = board();
        final String text = rewriteAfterNextRead;
        if (text != null) {
            rewriteAfterNextRead = null;
            issues.put("AB1", withText(issues.get("AB1"), text));
            revision++;
        }
        return read;
    }

    private static Issue withText(final Issue issue, final String text) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                null,
                null,
                text,
                issue.worker(),
                issue.risk());
    }

    private static Issue stored(
            final String id,
            final String title,
            final @org.jspecify.annotations.Nullable String size,
            final List<String> blockedBy) {
        return new Issue(
                id,
                "porelo-store",
                title,
                "Idea",
                size,
                blockedBy,
                null,
                null,
                "Text.",
                Worker.AGENT,
                Risk.ORDINARY);
    }

    @BeforeEach
    void serve() throws Exception {
        issues.put("AB1", stored("AB1", "Existing", null, List.of()));
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return read();
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public NewIssue.Added createIssue(final Revision seen, final NewIssue issue) {
                        if (createFailures.containsKey(issue.title())) {
                            throw createFailures.get(issue.title());
                        }
                        made.add(issue);
                        final String id = "AB" + (issues.size() + 1);
                        final Issue kept = stored(id, issue.title(), issue.size(), List.of());
                        issues.put(
                                id,
                                new Issue(
                                        id,
                                        kept.repository(),
                                        kept.title(),
                                        kept.state(),
                                        kept.size(),
                                        kept.blockedBy(),
                                        null,
                                        null,
                                        kept.text(),
                                        kept.worker(),
                                        kept.risk(),
                                        issue.estimateMinutes() == null
                                                ? null
                                                : issue.estimateMinutes().doubleValue(),
                                        null,
                                        kept.priority(),
                                        List.of(),
                                        List.of()));
                        revision++;
                        return new NewIssue.Added(id, board());
                    }

                    @Override
                    public Board setFields(
                            final Revision seen, final String id, final Fields fields) {
                        if (fieldsFailures.containsKey(id)) {
                            throw fieldsFailures.get(id);
                        }
                        fieldsWritten.put(id, fields);
                        final Issue now = issues.get(id);
                        final String size =
                                fields.named().contains(Fields.Field.SIZE)
                                        ? fields.size()
                                        : now.size();
                        final Issue kept = stored(id, now.title(), size, now.blockedBy());
                        final Double estimate =
                                fields.named().contains(Fields.Field.ESTIMATE)
                                        ? (fields.estimateMinutes() == null
                                                ? null
                                                : fields.estimateMinutes().doubleValue())
                                        : now.estimate();
                        final String priority =
                                fields.named().contains(Fields.Field.PRIORITY)
                                        ? fields.priority()
                                        : now.priority();
                        issues.put(
                                id,
                                new Issue(
                                        id,
                                        kept.repository(),
                                        kept.title(),
                                        kept.state(),
                                        kept.size(),
                                        kept.blockedBy(),
                                        null,
                                        null,
                                        kept.text(),
                                        now.worker(),
                                        kept.risk(),
                                        estimate,
                                        null,
                                        priority,
                                        List.of(),
                                        List.of()));
                        final String person = personAfterFields;
                        if (person != null) {
                            personAfterFields = null;
                            issues.put("AB1", issues.get("AB1").withState(person));
                        }
                        revision++;
                        final Board base = snapshotBase;
                        if (base != null) {
                            final Board after = board();
                            return new Board(
                                    after.revision(),
                                    after.workflow(),
                                    after.stories(),
                                    base.issues().stream()
                                            .map(
                                                    issue ->
                                                            issue.id().equals(id)
                                                                    ? issues.get(id)
                                                                    : issue)
                                            .toList(),
                                    after.repositories());
                        }
                        return board();
                    }

                    @Override
                    public Board save(final Revision seen, final Writes writes) {
                        if (++stateSaveCalls == failingStateSave) {
                            throw stateSaveFailure != null
                                    ? stateSaveFailure
                                    : new StoreException.Unreadable("porelo-store", "gone");
                        }
                        final String person = personBeforeSave;
                        if (person != null) {
                            personBeforeSave = null;
                            issues.put("AB1", issues.get("AB1").withState(person));
                            revision++;
                            throw new StoreException.Changed(List.of("AB1"));
                        }
                        writes.issues()
                                .forEach(
                                        (id, state) -> {
                                            issues.put(id, issues.get(id).withState(state));
                                            if (id.equals("AB1")) {
                                                stateSaves.add(state);
                                            }
                                        });
                        writes.workers()
                                .forEach(
                                        (id, worker) ->
                                                issues.put(
                                                        id,
                                                        issues.get(id)
                                                                .withWorkerAndRisk(
                                                                        worker,
                                                                        issues.get(id).risk())));
                        revision++;
                        return board();
                    }

                    @Override
                    public Board setText(
                            final Revision seen, final String id, final TextEdit edit) {
                        if (!textOffered) {
                            throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
                        }
                        textWrites.add(edit);
                        final Issue now = issues.get(id);
                        final String title = edit.title();
                        issues.put(
                                id,
                                stored(
                                        id,
                                        title == null ? now.title() : title,
                                        now.size(),
                                        now.blockedBy()));
                        revision++;
                        return board();
                    }

                    @Override
                    public Board setStoryIssues(
                            final Revision seen, final String id, final List<String> list) {
                        if (!storyFailures.isEmpty()) {
                            throw storyFailures.removeFirst();
                        }
                        storyWrites.put(id, list);
                        revision++;
                        return board();
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision seen, final String id, final List<String> blockedBy) {
                        if (blockersFailures.containsKey(id)) {
                            throw blockersFailures.get(id);
                        }
                        final Issue now = issues.get(id);
                        issues.put(id, stored(id, now.title(), now.size(), blockedBy));
                        revision++;
                        return board();
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final BoardController window = new BoardController(projects.tracker(), changes);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                window,
                                new BoardChangeController(
                                        projects.tracker(),
                                        changes,
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    private ResultActions change(final String body) throws Exception {
        return mvc.perform(
                post("/projects/alpha/changes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private static String create(final String key, final String blockedBy) {
        return "{\"key\": \""
                + key
                + "\", \"repository\": \"porelo-store\", \"title\": \"Title "
                + key
                + "\", \"parts\": {\"whatMustBeTrue\": \"It works.\"}"
                + (blockedBy.isEmpty() ? "" : ", \"blockedBy\": [" + blockedBy + "]")
                + "}";
    }

    @Test
    void completedItemsKeepTheirVersionsWhenALaterItemIsPartlySaved() throws Exception {
        // Harm: the last step's cached board replaces versions known from earlier read-backs, or
        // the partly saved item's version is answered although a step of it failed after writing.
        issues.put("AB2", stored("AB2", "Second", null, List.of()));
        snapshotBase = board();
        blockersFailures.put("AB2", new StoreException.Unreadable("porelo-store", "gone"));
        change(
                        "{\"updates\":[{\"issue\":\"AB1\",\"size\":\"M\"},"
                                + "{\"issue\":\"AB2\",\"size\":\"S\",\"blockedBy\":[\"AB1\"]}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[1].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.versions.AB1").value(issues.get("AB1").version().value()))
                .andExpect(jsonPath("$.versions.AB2").doesNotExist())
                .andExpect(
                        jsonPath("$.results[0].version").value(issues.get("AB1").version().value()))
                .andExpect(jsonPath("$.results[1].version").doesNotExist());
    }

    @Test
    void aNewOpenIssueAboveItsStoryRaisesTheStoryAndItsItemNamesIt() throws Exception {
        // Harm: a story left below an issue made in it by a change, or a raise the answer does not
        // tell, so the caller reads the story as it was.
        stories.add(new Story("ST1", "Story", "Idea", "Low", null, List.of("AB1"), "", null));

        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"story\": \"ST1\", \"priority\": \"High\","
                                + " \"parts\": {\"whatMustBeTrue\": \"X.\"}}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[0].raised[0]").value("ST1"));
    }

    @Test
    void aRefusedBoardChangeItemValidatesAgainstThePublishedSchema() throws Exception {
        // Harm: a schema error conceals the rule that refused an item of an agent's change.
        final String answer =
                change("{\"updates\":[{\"issue\":\"AB1\",\"state\":\"Nowhere\"}]}")
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        ItemResultSchema.matches(answer, 0);
    }

    @Test
    void threeNewIssuesOneBlockingAnotherByKeyAndOneUpdateApplyInOneCallWithIdsAnsweredByKey()
            throws Exception {
        // Harm: an agent's plan of new issues written without the blocker it named by key, or its
        // ids lost, so it cannot tell which new issue is which.
        change(
                        "{\"creates\": ["
                                + create("first", "")
                                + ","
                                + create("second", "\"first\"")
                                + ","
                                + create("third", "")
                                + "], \"updates\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(4))
                .andExpect(jsonPath("$.results[0].key").value("first"))
                .andExpect(jsonPath("$.results[0].item").value("AB2"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].key").value("second"))
                .andExpect(jsonPath("$.results[1].item").value("AB3"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[2].item").value("AB4"))
                .andExpect(jsonPath("$.results[3].item").value("AB1"))
                .andExpect(jsonPath("$.results[3].key").doesNotExist())
                .andExpect(jsonPath("$.results[3].outcome").value("SAVED"))
                .andExpect(jsonPath("$.revision").value("r" + revision));

        assertThat(made)
                .as("the new issues, made in the order sent")
                .extracting(NewIssue::title)
                .containsExactly("Title first", "Title second", "Title third");
        assertThat(issues.get("AB3").blockedBy())
                .as("the blocker named by key, written as the id made for it")
                .containsExactly("AB2");
        assertThat(issues.get("AB1").size()).as("the existing issue's new size").isEqualTo("M");
    }

    @Test
    void aNewIssueNamingALaterNewIssueTheStoreRefusesIsNotMadeAndAnswersKeyRefused()
            throws Exception {
        // Harm: a new issue made without the blocker the agent planned, because the new issue it
        // names by a forward key was refused by the store only after it was made.
        createFailures.put("Title first", new StoreException.Unreadable("porelo-store", "gone"));

        change("{\"creates\": [" + create("second", "\"first\"") + "," + create("first", "") + "]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(2))
                .andExpect(jsonPath("$.results[0].key").value("second"))
                .andExpect(jsonPath("$.results[0].item").doesNotExist())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("KeyRefused"))
                .andExpect(jsonPath("$.results[0].refusal.parameters.key").value("first"))
                .andExpect(jsonPath("$.results[1].key").value("first"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("Unreadable"));

        assertThat(made).as("no new issue made").isEmpty();
        assertThat(issues.keySet()).as("the board's issues").containsExactly("AB1");
    }

    @Test
    void aNewIssueNamingALaterNewIssueThatStandsIsMadeAfterItWithItsBlocker() throws Exception {
        // Harm: a new issue made before the new issue it waits on, so a refusal of that one at
        // write time would leave it standing without its blocker.
        change("{\"creates\": [" + create("second", "\"first\"") + "," + create("first", "") + "]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].key").value("second"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].key").value("first"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(made)
                .as("the new issues, each made after the new issue it waits on")
                .extracting(NewIssue::title)
                .containsExactly("Title first", "Title second");
        assertThat(issues.get("AB3").blockedBy())
                .as("the blocker named by a forward key, written as the id made for it")
                .containsExactly("AB2");
    }

    @Test
    void aBlockerKeyNamingNothingIsRefusedNamingTheKeyWhileTheOthersStand() throws Exception {
        // Harm: a mistyped key failing the whole plan, or a new issue made without the blocker
        // the agent meant and no word of it.
        change("{\"creates\": [" + create("first", "\"frist\"") + "," + create("second", "") + "]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].key").value("first"))
                .andExpect(jsonPath("$.results[0].item").doesNotExist())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("NoSuchKey"))
                .andExpect(jsonPath("$.results[0].refusal.parameters.key").value("frist"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(made)
                .as("only the new issue whose references all name something")
                .extracting(NewIssue::title)
                .containsExactly("Title second");
    }

    @Test
    void aNewIssueWhoseBlockerWasRefusedIsRefusedNamingThatKeyAndIsNotMade() throws Exception {
        // Harm: a new issue made without the blocker the agent planned for it.
        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-elsewhere\","
                                + " \"title\": \"Nowhere\", \"parts\": {\"whatMustBeTrue\": \"X.\"}},"
                                + create("second", "\"first\"")
                                + "]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("IssueNotAllowed"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("KeyRefused"))
                .andExpect(jsonPath("$.results[1].refusal.parameters.key").value("first"));

        assertThat(made).as("nothing made").isEmpty();
    }

    @Test
    void anUpdateARuleRefusesIsNamedWithItsReasonWhileTheOthersAreSaved() throws Exception {
        // Harm: one bad update holding back the agent's whole change, or dropped without a word.
        change(
                        "{\"updates\": [{\"issue\": \"AB9\", \"size\": \"S\"},"
                                + " {\"issue\": \"AB1\", \"size\": \"S\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].item").value("AB9"))
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.detail").isNotEmpty())
                .andExpect(jsonPath("$.results[1].item").value("AB1"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(issues.get("AB1").size()).as("the other update saved").isEqualTo("S");
    }

    @Test
    void anUpdateOfWhatTheIssueHoldsAlreadyIsUnchanged() throws Exception {
        // Harm: an agent told it changed what it did not, and a save made for nothing.
        issues.put("AB1", stored("AB1", "Existing", "M", List.of()));
        final int before = revision;

        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"));

        assertThat(revision).as("no save").isEqualTo(before);
    }

    @Test
    void aMalformedChangeIsRefusedWholeBeforeAnythingIsMade() throws Exception {
        // Harm: half of a malformed change written before its fault is found.
        for (final String body :
                List.of(
                        "{\"creates\": [" + create("same", "") + "," + create("same", "") + "]}",
                        "{\"creates\": [" + create("first", "") + "], \"deletes\": []}",
                        "{\"creates\": [{\"key\": \"no spaces\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"parts\": {\"whatMustBeTrue\": \"X.\"}}]}",
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"parts\": {\"plan\": \"X.\"}}]}",
                        "{}")) {
            change(body)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        }

        assertThat(made).as("nothing made").isEmpty();
    }

    @Test
    void aBadTextPartOrAForwardKeyOfARefusedNewIssueRefusesTheItemBeforeAnyNewIssueIsMade()
            throws Exception {
        // Harm: a new issue made and left without the text part or blocker the agent planned.
        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"parts\": {\"whatMustBeTrue\": \"X.\","
                                + " \"plan\": \" \"}},"
                                + create("second", "\"third\"")
                                + ", {\"key\": \"third\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"state\": \"Nowhere\","
                                + " \"parts\": {\"whatMustBeTrue\": \"X.\"}}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].item").doesNotExist())
                .andExpect(jsonPath("$.results[0].refusal.title").value("EditNotAllowed"))
                .andExpect(jsonPath("$.results[0].refusal.parameters.part").value("Plan"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("KeyRefused"))
                .andExpect(jsonPath("$.results[1].refusal.parameters.key").value("third"))
                .andExpect(jsonPath("$.results[2].refusal.title").value("StateNotAllowed"));

        assertThat(made).as("nothing made, the forward key included").isEmpty();
    }

    @Test
    void anItemAddingADatedLineIsRefusedNamingItWhileAnUnchangedDatedLineIsWritten()
            throws Exception {
        // Harm: an agent's change writes history into the board, or an old dated line blocks it.
        textOffered = true;
        issues.put(
                "AB1",
                new Issue(
                        "AB1",
                        "porelo-store",
                        "Existing",
                        "Idea",
                        null,
                        List.of(),
                        null,
                        null,
                        "Covers it.\n\n## Plan\n\nMeasured on 2026-11-26.\n",
                        Worker.AGENT,
                        Risk.ORDINARY));
        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"parts\": {\"whatMustBeTrue\": \"X since"
                                + " 2026-11-26.\"}}], \"updates\": [{\"issue\": \"AB1\", \"parts\":"
                                + " {\"plan\": \"Measured on 2026-11-26.\\nRefill nightly.\"}}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("TextDated"))
                .andExpect(jsonPath("$.results[0].refusal.parameters.item").value("new"))
                .andExpect(
                        jsonPath("$.results[0].refusal.parameters.part").value("What must be true"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(made).as("the dated new issue not made").isEmpty();
        assertThat(textWrites).as("the unchanged dated line written").hasSize(1);
    }

    @Test
    void anItemNamingWhoAskedIsRefusedUntilTheBodyConfirmsIt() throws Exception {
        // Harm: an agent's change writes who asked into the board without seeing the warning.
        textOffered = true;
        final String items =
                "\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                        + " \"title\": \"T\", \"parts\": {\"whatMustBeTrue\": \"X, at the"
                        + " request of a reviewer.\"}}], \"updates\": [{\"issue\": \"AB1\","
                        + " \"title\": \"Existing, on behalf of Agent Planner\"}]";
        change("{" + items + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].refusal.title").value("TextNeedsConfirm"))
                .andExpect(
                        jsonPath("$.results[0].refusal.parameters.warnings[0]")
                                .value(
                                        "What must be true line 1: X, at the request of a reviewer."))
                .andExpect(jsonPath("$.results[1].refusal.title").value("TextNeedsConfirm"))
                .andExpect(jsonPath("$.results[1].refusal.parameters.item").value("AB1"));
        assertThat(made).as("nothing made unconfirmed").isEmpty();
        assertThat(issues.get("AB1").title()).as("nothing renamed").isEqualTo("Existing");

        change("{" + items + ", \"confirm\": true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));
        assertThat(made).as("the confirmed issue made").hasSize(1);
    }

    @Test
    void aDatedLineAnotherWriterRemovedSinceTheReadIsRefusedWhenTheChangeWritesItAgain()
            throws Exception {
        // Harm: a change judged against its stale read writes a dated line back over another
        // writer's removal of it, unjudged.
        textOffered = true;
        issues.put(
                "AB1",
                withText(issues.get("AB1"), "Covers it.\n\n## Plan\n\nMeasured on 2026-11-26.\n"));
        final String removed = "Covers it.\n\n## Plan\n\nRefill nightly.\n";
        rewriteAfterNextRead = removed;

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"parts\": {\"plan\":"
                                + " \"Measured on 2026-11-26.\\nRefill nightly.\"}}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("TextDated"));

        assertThat(rewriteAfterNextRead).as("the other write came after the read").isNull();
        assertThat(textWrites).as("nothing written over the other write").isEmpty();
        assertThat(issues.get("AB1").text()).as("the plan the other write left").isEqualTo(removed);
    }

    @Test
    void aWhoAskedLineAnotherWriterRemovedSinceTheReadNeedsTheBodysConfirmToBeWrittenAgain()
            throws Exception {
        // Harm: a change judged against its stale read writes who asked back over another
        // writer's removal of it without the agent seeing the warning.
        textOffered = true;
        final String held =
                "Covers it.\n\n## Plan\n\nRefill nightly, at the request of a reviewer.\n";
        final String removed = "Covers it.\n\n## Plan\n\nRefill nightly.\n";
        final String items =
                "\"updates\": [{\"issue\": \"AB1\", \"parts\": {\"plan\":"
                        + " \"Refill nightly, at the request of a reviewer.\"}}]";
        issues.put("AB1", withText(issues.get("AB1"), held));
        rewriteAfterNextRead = removed;

        change("{" + items + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("TextNeedsConfirm"));
        assertThat(rewriteAfterNextRead).as("the other write came after the read").isNull();
        assertThat(textWrites).as("nothing written unconfirmed").isEmpty();
        assertThat(issues.get("AB1").text()).as("the plan the other write left").isEqualTo(removed);

        issues.put("AB1", withText(issues.get("AB1"), held));
        rewriteAfterNextRead = removed;
        change("{" + items + ", \"confirm\": true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));
        assertThat(textWrites).as("the confirmed line written").hasSize(1);
    }

    @Test
    void anUpdateTheJudgmentRefusesWritesNoneOfItsSteps() throws Exception {
        // Harm: a size written and then the blocker, story or state refused, so the agent's
        // change stands half done.
        issues.put("AB2", stored("AB2", "Second", null, List.of()));
        issues.put("AB3", stored("AB3", "Third", null, List.of()));

        change(
                        "{\"updates\": ["
                                + "{\"issue\": \"AB1\", \"size\": \"S\", \"blockedBy\": [\"AB1\"]},"
                                + " {\"issue\": \"AB2\", \"size\": \"S\", \"story\": \"AB1\"},"
                                + " {\"issue\": \"AB3\", \"size\": \"S\","
                                + " \"state\": \"Nowhere\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].refusal.title").value("EditNotAllowed"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("NoSuchStory"))
                .andExpect(jsonPath("$.results[2].refusal.title").value("StateNotAllowed"));

        assertThat(issues.values())
                .as("no size written for an item refused")
                .extracting(Issue::size)
                .containsOnlyNulls();
    }

    @Test
    void eachIssueRefusedFromAStorysSaveOverSeveralTriesIsAnsweredWithItsOwnReason()
            throws Exception {
        // Harm: an issue a rule refused answered with another issue's ItemChanged, or one refused
        // as changed answered with the rule's words, so the agent fixes the wrong issue.
        stories.add(new Story("ST1", "Story", "Idea", "Low", null, List.of("AB1"), "", null));
        issues.put(
                "AB1.1",
                new Issue(
                        "AB1.1",
                        "porelo-store",
                        "Sub",
                        "Idea",
                        null,
                        List.of(),
                        "AB1",
                        null,
                        "Text.",
                        Worker.AGENT,
                        Risk.ORDINARY));
        issues.put("AB3", stored("AB3", "Third", null, List.of()));
        issues.put("AB4", stored("AB4", "Fourth", null, List.of()));
        storyFailures.add(new StoreException.Changed(List.of("AB4")));
        storyFailures.add(new StoreException.Changed(List.of("AB3")));

        change(
                        "{\"updates\": [{\"issue\": \"AB1.1\", \"story\": \"ST1\"},"
                                + " {\"issue\": \"AB3\", \"story\": \"ST1\"},"
                                + " {\"issue\": \"AB4\", \"story\": \"ST1\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("EditNotAllowed"))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail").value(containsString("sub-issue")))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("ItemChanged"))
                .andExpect(jsonPath("$.results[1].refusal.parameters.changed[0]").value("AB3"))
                .andExpect(jsonPath("$.results[2].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[2].refusal.title").value("ItemChanged"))
                .andExpect(jsonPath("$.results[2].refusal.parameters.changed[0]").value("AB4"));

        assertThat(storyFailures).as("both tries made").isEmpty();
        assertThat(storyWrites).as("no story written").isEmpty();
    }

    @Test
    void aKeyThatIsAnIdOfTheBoardOrAnIssueChangedTwiceRefusesTheWholeBody() throws Exception {
        // Harm: a key that shadows an id, so a blocker meant for the issue lands on the new one,
        // and an answer that names one item twice.
        stories.add(new Story("ST1", "A story", "Idea", "High", null, List.of(), "", null));
        for (final String body :
                List.of(
                        "{\"creates\": [" + create("AB1", "") + "]}",
                        "{\"creates\": [" + create("ST1", "") + "]}",
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\"},"
                                + " {\"issue\": \"AB1\", \"size\": \"M\"}]}")) {
            change(body)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        }

        assertThat(made).as("nothing made").isEmpty();
        assertThat(issues.get("AB1").size()).as("nothing written").isNull();
    }

    @Test
    void aStoreFailureAnswersItsItemAndEveryOtherItemWhileAnUnreachableStoreIsNotAskedAgain()
            throws Exception {
        // Harm: the ids of the issues already made lost in an error answer, and later items
        // written against a store that cannot be reached.
        blockersFailures.put("AB3", new StoreException.Unreachable("porelo-store", "timed out"));

        change(
                        "{\"creates\": ["
                                + create("first", "")
                                + ","
                                + create("second", "\"first\"")
                                + ","
                                + create("third", "")
                                + "], \"updates\": [{\"issue\": \"AB1\", \"size\": \"S\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(4))
                .andExpect(jsonPath("$.results[0].item").value("AB2"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].item").value("AB3"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("Unreachable"))
                .andExpect(jsonPath("$.results[2].item").value("AB4"))
                .andExpect(jsonPath("$.results[2].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[3].item").value("AB1"))
                .andExpect(jsonPath("$.results[3].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[3].refusal.title").value("Unreachable"));

        assertThat(issues.get("AB1").size()).as("the item after it was not tried").isNull();
    }

    @Test
    void aRefusalOfTheStoreForOneItemNeverStopsTheOthers() throws Exception {
        // Harm: one item whose issue changed under it holding back the agent's whole change.
        issues.put("AB2", stored("AB2", "Second", null, List.of()));
        fieldsFailures.put("AB1", new StoreException.Changed(List.of("AB1")));

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\"},"
                                + " {\"issue\": \"AB2\", \"size\": \"S\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("ItemChanged"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(issues.get("AB2").size()).as("the other update saved").isEqualTo("S");
    }

    @Test
    void aBlockerTheStoreRefusesStopsItsIssueAloneAndAnswersTheIdAlreadyMade() throws Exception {
        // Harm: the ids of the issues made lost in an error, and the agent writing them twice; or
        // one refused issue keeping the others from their blockers.
        blockersFailures.put("AB3", new StoreException.Changed(List.of("AB3")));

        change(
                        "{\"creates\": ["
                                + create("first", "")
                                + ", "
                                + create("second", "\"first\"")
                                + ", "
                                + create("third", "\"first\"")
                                + "], \"updates\": [{\"issue\": \"AB1\", \"size\": \"S\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].item").value("AB3"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("ItemChanged"))
                .andExpect(jsonPath("$.results[2].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[3].outcome").value("SAVED"));

        assertThat(issues.get("AB4").blockedBy()).as("the other's blocker").containsExactly("AB2");
    }

    @Test
    void anUpdateWhoseLaterStepFailsAfterAnEarlierOneWroteIsRefusedAsPartlySavedNamingIt()
            throws Exception {
        // Harm: a size written and the blockers lost, with the item answered as a plain refusal,
        // or its targets answered with the version of the step that wrote before the failure.
        issues.put("AB2", stored("AB2", "Second", null, List.of()));
        blockersFailures.put("AB1", new StoreException.Unreadable("porelo-store", "gone"));

        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\", \"blockedBy\": [\"AB2\"]}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.results[0].refusal.parameters.issues").value("AB1"))
                .andExpect(jsonPath("$.results[0].version").doesNotExist())
                .andExpect(jsonPath("$.versions.AB1").doesNotExist())
                .andExpect(jsonPath("$.results[0].refusal.detail").value(containsString("fields")))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail")
                                .value(containsString("Unreadable")));

        assertThat(issues.get("AB1").size()).as("the step that wrote stands").isEqualTo("S");
    }

    @Test
    void aChangeAnswersNewItemsWithTheirFinalVersionsAndAnUnchangedOneWithNone() throws Exception {
        // Harm: the ids made by a change cannot be edited using that change's answer, or an item
        // no step wrote is answered with a version read before any lock.
        change("{\"creates\":[" + create("new", "") + "],\"updates\":[{\"issue\":\"AB1\"}]}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.results[0].version").value(issues.get("AB2").version().value()))
                .andExpect(jsonPath("$.results[1].outcome").value("UNCHANGED"))
                .andExpect(jsonPath("$.results[1].version").doesNotExist())
                .andExpect(jsonPath("$.versions.AB1").doesNotExist())
                .andExpect(jsonPath("$.versions.AB2").value(issues.get("AB2").version().value()));
    }

    @Test
    void anUnchangedItemAnotherWriterChangedMeanwhileIsNotAnsweredWithAVersion() throws Exception {
        // Harm: an agent sends its next write's versions seen with a version of content another
        // writer saved after the change read the board, and the write passes over it unread.
        issues.put("AB1", stored("AB1", "Existing", "M", List.of()));
        rewriting = true;

        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"))
                .andExpect(jsonPath("$.results[0].version").doesNotExist())
                .andExpect(jsonPath("$.versions.AB1").doesNotExist());
    }

    @Test
    void aMovedStateTheRulesRefuseKeepsTheVersionAnEarlierStepOfTheUpdateGave() throws Exception {
        // Harm: the refused move answers no version of an issue whose size it did write, so the
        // agent reads it again, or the move's empty answer erases what the fields step gave.
        issues.put(
                "AB1.1",
                new Issue(
                        "AB1.1",
                        "porelo-store",
                        "Sub",
                        "Idea",
                        null,
                        List.of(),
                        "AB1",
                        null,
                        "Text.",
                        Worker.AGENT,
                        Risk.ORDINARY));

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                + " \"state\": \"Finished\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.versions.AB1").value(issues.get("AB1").version().value()));
    }

    @Test
    void aStoryHoldingAChangedIssueIsAnsweredOnlyWhenItIsATarget() throws Exception {
        // Harm: the answer carries the story's version of a change the agent never saw, and its
        // next write passes the story's check against content it never read.
        stories.add(new Story("ST1", "A story", "Idea", "High", null, List.of("AB1"), "", null));

        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.AB1").value(issues.get("AB1").version().value()))
                .andExpect(jsonPath("$.versions.ST1").doesNotExist());
    }

    @Test
    void anUpdateThatWritesNothingIsUnchangedWhateverOtherCallsSaveMeanwhile() throws Exception {
        // Harm: an agent told it changed what it did not, as another call moved the revision.
        issues.put("AB1", stored("AB1", "Existing", "M", List.of()));
        moving = true;

        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"));
    }

    @Test
    void aNewIssueWithAnEstimateIsMadeWithItInOneSaveAndTheBoardShowsIt() throws Exception {
        // Harm: an estimate of a new issue needing a field write of its own after the create, so a
        // failure between the two leaves an issue without it, or the estimate dropped unseen.
        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"size\": \"S\", \"estimateMinutes\": 42,"
                                + " \"parts\": {\"whatMustBeTrue\": \"X.\"}}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(made).extracting(NewIssue::estimateMinutes).containsExactly(42);
        assertThat(fieldsWritten).as("no field write after the create").isEmpty();
        assertThat(issues.values().stream().filter(i -> i.title().equals("T")))
                .extracting(Issue::estimate)
                .containsExactly(42.0);
    }

    @Test
    void anEstimateWrittenWithAZeroFractionIsTakenAsItsWholeNumberInACreateAndAnUpdate()
            throws Exception {
        // Harm: a board change the contract's integer allows refused whole, so nothing is made.
        change(
                        "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                + " \"title\": \"T\", \"size\": \"S\", \"estimateMinutes\": 90.0,"
                                + " \"parts\": {\"whatMustBeTrue\": \"X.\"}}],"
                                + " \"updates\": [{\"issue\": \"AB1\", \"estimateMinutes\": 45.0}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].outcome").value("SAVED"));

        assertThat(made)
                .as("the new issue made with 90 minutes")
                .extracting(NewIssue::estimateMinutes)
                .containsExactly(90);
        assertThat(fieldsWritten.get("AB1").estimateMinutes())
                .as("the update written with 45 minutes")
                .isEqualTo(45);
    }

    @Test
    void aNewIssueWithoutAnEstimateIsMadeAsBefore() throws Exception {
        // Harm: an estimate invented for an issue that names none.
        change("{\"creates\": [" + create("first", "") + "]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(made).extracting(NewIssue::estimateMinutes).containsExactly((Integer) null);
        assertThat(fieldsWritten).isEmpty();
    }

    @Test
    void aNewIssueWhoseEstimateIsOutOfBoundsOrNoWholeNumberRefusesTheBodyBeforeAnythingIsMade()
            throws Exception {
        // Harm: an estimate of no meaning written to the board, or the change half applied.
        for (final String estimate : List.of("0", "100001", "4.5", "\"42\"", "null")) {
            change(
                            "{\"creates\": [{\"key\": \"first\", \"repository\": \"porelo-store\","
                                    + " \"title\": \"T\", \"estimateMinutes\": "
                                    + estimate
                                    + ", \"parts\": {\"whatMustBeTrue\": \"X.\"}}]}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("estimateMinutes"));
        }

        assertThat(made).as("nothing made").isEmpty();
    }

    @Test
    void anUpdateWritesTheIssuesEstimateBesideItsSizeAndANullEstimateClearsIt() throws Exception {
        // Harm: an agent's estimate needing a field write of its own, or dropped without a word.
        change("{\"updates\": [{\"issue\": \"AB1\", \"size\": \"M\", \"estimateMinutes\": 42}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(fieldsWritten.get("AB1").named())
                .as("the size and the estimate, written in one field write")
                .containsExactlyInAnyOrder(Fields.Field.SIZE, Fields.Field.ESTIMATE);
        assertThat(fieldsWritten.get("AB1").estimateMinutes()).isEqualTo(42);
        assertThat(issues.get("AB1").size()).isEqualTo("M");

        change("{\"updates\": [{\"issue\": \"AB1\", \"estimateMinutes\": null}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(fieldsWritten.get("AB1").named())
                .as("only the estimate named, so the size stays")
                .containsExactly(Fields.Field.ESTIMATE);
        assertThat(fieldsWritten.get("AB1").estimateMinutes()).as("the estimate cleared").isNull();
        assertThat(issues.get("AB1").size()).isEqualTo("M");
    }

    @Test
    void anUpdateNamingSizeEstimatePriorityAndWorkerStoresAllFour() throws Exception {
        // Harm: one of an agent's four fields dropped without a word while the item is answered
        // saved, so the board keeps the old value the agent believes it replaced.
        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"M\","
                                + " \"estimateMinutes\": 42, \"priority\": \"High\","
                                + " \"worker\": \"MANUAL\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.versions.AB1").value(issues.get("AB1").version().value()));

        assertThat(fieldsWritten.get("AB1").named())
                .as("the size, the estimate and the priority, written in one field write")
                .containsExactlyInAnyOrder(
                        Fields.Field.SIZE, Fields.Field.ESTIMATE, Fields.Field.PRIORITY);
        final Issue after = issues.get("AB1");
        assertThat(after.size()).as("the size the store holds").isEqualTo("M");
        assertThat(after.estimate()).as("the estimate the store holds").isEqualTo(42.0);
        assertThat(after.priority()).as("the priority the store holds").isEqualTo("High");
        assertThat(after.worker()).as("the worker the store holds").isEqualTo(Worker.MANUAL);
    }

    @Test
    void anEstimateAStoreKeepsNoneOfIsRefusedAsTheStoreRefusesItAndNothingIsWritten()
            throws Exception {
        // Harm: an estimate the store cannot keep answered as saved or as a server fault, so the
        // agent plans on a figure the board never held or cannot tell why its change failed.
        issues.put("AB2", stored("AB2", "Second", null, List.of()));
        final @org.jspecify.annotations.Nullable String sizeBefore = issues.get("AB1").size();
        fieldsFailures.put("AB1", new UnsupportedOperationException(PlanningStore.NOT_OFFERED));
        fieldsFailures.put(
                "AB2", new StoreException.NotSavable("AB2", "the project has no field Estimate"));

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"L\","
                                + " \"estimateMinutes\": 42},"
                                + " {\"issue\": \"AB2\", \"estimateMinutes\": 42}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("NotOffered"))
                .andExpect(jsonPath("$.results[0].version").doesNotExist())
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("EditNotAllowed"))
                .andExpect(
                        jsonPath("$.results[1].refusal.detail").value(containsString("Estimate")))
                .andExpect(jsonPath("$.versions.AB1").doesNotExist())
                .andExpect(jsonPath("$.versions.AB2").doesNotExist());

        assertThat(fieldsWritten).as("nothing written").isEmpty();
        assertThat(issues.get("AB1").size())
                .as("the first issue's size, named beside the estimate, stays")
                .isEqualTo(sizeBefore);
        assertThat(issues.get("AB1").estimate()).as("the first issue's estimate").isNull();
        assertThat(issues.get("AB2").estimate()).as("the second issue's estimate").isNull();
    }

    @Test
    void anEstimateOutOfItsBoundsOrNoWholeNumberRefusesTheWholeBodyBeforeAnythingIsWritten()
            throws Exception {
        // Harm: an estimate of no meaning written to the board, or the change half applied.
        for (final String estimate : List.of("0", "100001", "4.5", "\"42\"")) {
            change(
                            "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                    + " \"estimateMinutes\": "
                                    + estimate
                                    + "}]}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("estimateMinutes"));
        }

        assertThat(fieldsWritten).as("nothing written").isEmpty();
    }

    @Test
    void anEstimateAtEitherBoundIsWrittenAndTheEstimateTheIssueHoldsWritesNothing()
            throws Exception {
        // Harm: a bound shifted by one refusing a sound estimate, or a save made for nothing.
        for (final int minutes : List.of(1, 100000)) {
            change("{\"updates\": [{\"issue\": \"AB1\", \"estimateMinutes\": " + minutes + "}]}")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

            assertThat(fieldsWritten.get("AB1").estimateMinutes()).isEqualTo(minutes);
        }
        final int before = revision;

        change("{\"updates\": [{\"issue\": \"AB1\", \"estimateMinutes\": 100000}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"));

        assertThat(revision).as("no save").isEqualTo(before);
    }

    @Test
    void anUpdateWithStatesPassedSavesEachStageThenTheTargetInOrder() throws Exception {
        // Harm: stages dropped from an agent's change, or the target saved before them.
        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"through\": [\"Backlog\"],"
                                + " \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[0].state").value("Review"));

        assertThat(stateSaves)
                .as("the stage, then the target")
                .containsExactly("Backlog", "Review");
        assertThat(issues.get("AB1").state()).as("the target stands").isEqualTo("Review");
    }

    @Test
    void anIssueAPersonMovedSinceTheReadIsAnsweredAsChangedAndTheOtherItemIsSaved()
            throws Exception {
        // Harm: the agent is told its way is wrong, not that a person moved the issue, or loses
        // the version of the item that was saved.
        issues.put("AB2", stored("AB2", "Other", null, List.of()));
        personAfterFields = "Backlog";

        change(
                        "{\"updates\": [{\"issue\": \"AB2\", \"size\": \"S\"},"
                                + " {\"issue\": \"AB1\", \"through\": [\"Backlog\"],"
                                + " \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(
                        jsonPath("$.results[0].version").value(issues.get("AB2").version().value()))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[1].refusal.title").value("ItemChanged"))
                .andExpect(
                        jsonPath("$.results[1].refusal.parameters.items[0].issue.state")
                                .value("Backlog"));

        assertThat(stateSaves).as("nothing saved over the person's state").isEmpty();
    }

    @Test
    void aMoveRefusedAsChangedKeepsTheVersionsOfWhatTheUpdateWroteBeforeIt() throws Exception {
        // Harm: the agent is not told the version of the story its update changed, so its next
        // write of the story is made on none.
        stories.add(new Story("ST1", "Story", "Idea", "Low", null, List.of(), "", null));
        personAfterFields = "Finished";

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                + " \"story\": \"ST1\", \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail")
                                .value(containsString("ItemChanged")))
                .andExpect(jsonPath("$.versions.ST1").exists())
                .andExpect(jsonPath("$.versions.AB1").value(issues.get("AB1").version().value()));

        assertThat(stateSaves).as("the person's state stands").isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Backlog", "Review", "Finished"})
    void anIssueAPersonMovesRightBeforeItsFirstStageIsNotMovedOverIt(final String person)
            throws Exception {
        // Harm: the stage is judged again on the state the person set and the issue is carried on
        // to the target, over the person's move.
        personBeforeSave = person;

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"through\": [\"Backlog\"],"
                                + " \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("ItemChanged"))
                .andExpect(
                        jsonPath("$.results[0].refusal.parameters.items[0].issue.state")
                                .value(person));

        assertThat(stateSaves).as("no stage and no target saved").isEmpty();
        assertThat(issues.get("AB1").state()).as("the person's state stands").isEqualTo(person);
    }

    @Test
    void aStageFailingAfterTheUpdatesFieldsWroteNamesTheFieldsAndTheStagesThatStood()
            throws Exception {
        // Harm: the agent told only of the stages that stood, so it does not look at the size the
        // same update wrote before the move failed.
        failingStateSave = 2;

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                + " \"through\": [\"Backlog\"], \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.results[0].refusal.detail").value(containsString("fields")))
                .andExpect(jsonPath("$.results[0].refusal.detail").value(containsString("Backlog")))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail")
                                .value(containsString("Unreadable")));

        assertThat(issues.get("AB1").size()).as("the size stands").isEqualTo("S");
        assertThat(stateSaves).as("the stage stands, the target not").containsExactly("Backlog");
    }

    @Test
    void aStageFailingAfterAnEarlierOneStoodAnswersNoVersionOfTheIssueOrItsStory()
            throws Exception {
        // Harm: the version the update's field step gave answered although the stage that stood
        // changed the issue and the story that holds it since.
        stories.add(new Story("ST1", "Story", "Idea", "Low", null, List.of("AB1"), "", null));
        failingStateSave = 2;

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                + " \"story\": \"ST1\","
                                + " \"through\": [\"Backlog\"], \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.versions.AB1").doesNotExist())
                .andExpect(jsonPath("$.versions.ST1").doesNotExist());
    }

    @Test
    void aStageFailingAsPartlySavedStillNamesTheFieldsAndTheStagesThatStoodAndItsOwnWords()
            throws Exception {
        // Harm: the agent told only of the store's own partial save, not of the size the update
        // wrote and the stage that stood before it.
        failingStateSave = 2;
        stateSaveFailure =
                new StoreException.PartlySaved("porelo-store", List.of("other-repo"), "link down");

        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"size\": \"S\","
                                + " \"through\": [\"Backlog\"], \"state\": \"Review\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.results[0].refusal.detail").value(containsString("fields")))
                .andExpect(jsonPath("$.results[0].refusal.detail").value(containsString("Backlog")))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail").value(containsString("link down")));
    }

    @Test
    void anUpdateWithStatesPassedButNoStateIsRefusedWholeBeforeAnythingIsSaved() throws Exception {
        // Harm: stages saved for an update that names no target to reach.
        change("{\"updates\": [{\"issue\": \"AB1\", \"through\": [\"Backlog\"]}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        change(
                        "{\"updates\": [{\"issue\": \"AB1\", \"through\": \"Backlog\","
                                + " \"state\": \"Review\"}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"));

        assertThat(stateSaves).as("nothing saved").isEmpty();
        assertThat(issues.get("AB1").state()).as("the issue stays").isEqualTo("Idea");
    }
}
