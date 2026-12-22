package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The fields of many issues and the priorities of stories set in one call, as an agent puts it. */
class FieldsOfManyEndpointTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private final Map<String, String> sizes = new LinkedHashMap<>();

    private final Map<String, String> priorities = new LinkedHashMap<>();

    private final Map<String, String> storyPriorities = new LinkedHashMap<>();

    private final Map<String, List<String>> storyIssues = new LinkedHashMap<>();

    private final List<String> written = new ArrayList<>();

    private int revision = 1;

    private int writeCalls;

    /** The write of a story's priority fails, as a store that cannot be reached would. */
    private boolean failSaves;

    private int changedWrites;

    /**
     * The size another writer gives an issue right before the first write of it, which is refused
     * as changed; null: none.
     */
    private @org.jspecify.annotations.Nullable String sizedUnderneath;

    private Board current;

    private MockMvc mvc;

    private ChangesRegistry changes;

    FieldsOfManyEndpointTest() {
        for (int i = 1; i <= 10; i++) {
            sizes.put("AB" + i, "S");
            priorities.put("AB" + i, "Low");
        }
        priorities.put("AB1", "Highest");
        priorities.put("AB2", "High");
        priorities.put("AB3", "Medium");
        storyPriorities.put("ST1", "Highest");
        storyIssues.put("ST1", List.of("AB1", "AB2", "AB3"));
        storyPriorities.put("ST2", "Low");
        storyIssues.put("ST2", List.of("AB4"));
        current = FieldsOfManyEndpointTest.this.board();
    }

    private Board board() {
        final List<Issue> issues = new ArrayList<>();
        sizes.forEach(
                (id, size) ->
                        issues.add(
                                new Issue(
                                                id,
                                                "porelo-store",
                                                "An issue",
                                                "Backlog",
                                                size,
                                                List.of(),
                                                null,
                                                null,
                                                "")
                                        .withPriority(priorities.getOrDefault(id, "Low"))
                                        .withVersion(issueVersion(id, size))));
        final List<Story> stories = new ArrayList<>();
        storyPriorities.forEach(
                (id, priority) ->
                        stories.add(
                                new Story(
                                        id,
                                        "A story",
                                        "Backlog",
                                        priority,
                                        null,
                                        storyIssues.getOrDefault(id, List.of()),
                                        "",
                                        null)));
        return new Board(
                new Revision("r" + revision),
                new Workflow(
                        List.of("Idea", "Backlog", "Finished"), List.of(), List.of("Finished")),
                stories,
                issues);
    }

    /**
     * An issue's version over its own values and the story that holds it, as GitHub's covers its
     * parent: a change of its story moves it.
     */
    private Version issueVersion(final String id, final @Nullable String size) {
        final String story =
                storyIssues.entrySet().stream()
                        .filter(entry -> entry.getValue().contains(id))
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse(null);
        return Version.of("issue", id, size, priorities.getOrDefault(id, "Low"), story);
    }

    @BeforeEach
    void serve() throws Exception {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public Board setFields(
                            final Revision revision, final String issue, final Fields fields) {
                        writeCalls++;
                        if (changedWrites > 0) {
                            // Another change reached the issue between the judging and the save.
                            changedWrites--;
                            sizes.put("AB1", "XL");
                            current = FieldsOfManyEndpointTest.this.board();
                            throw new StoreException.Changed(List.of(issue));
                        }
                        final String other = sizedUnderneath;
                        if (other != null) {
                            sizedUnderneath = null;
                            sizes.put(issue, other);
                            current = FieldsOfManyEndpointTest.this.board();
                            throw new StoreException.Changed(List.of(issue));
                        }
                        if (fields.named().contains(Fields.Field.SIZE)) {
                            sizes.put(issue, fields.size());
                            written.add(issue + " size " + fields.size());
                        }
                        if (fields.named().contains(Fields.Field.PRIORITY)) {
                            priorities.put(issue, fields.priority());
                            written.add(issue + " priority " + fields.priority());
                        }
                        return next();
                    }

                    @Override
                    public Board setStoryIssues(
                            final Revision revision,
                            final String story,
                            final List<String> issues) {
                        writeCalls++;
                        // An issue has one parent, so joining a story takes it out of the other.
                        storyIssues.replaceAll(
                                (other, held) ->
                                        held.stream().filter(id -> !issues.contains(id)).toList());
                        storyIssues.put(story, issues);
                        written.add(story + " issues " + issues);
                        return next();
                    }

                    @Override
                    public Board save(final Revision revision, final Writes writes) {
                        writeCalls++;
                        if (failSaves) {
                            throw new StoreException.Unreachable("porelo-store", "no answer");
                        }
                        writes.priorities()
                                .forEach(
                                        (story, priority) -> {
                                            storyPriorities.put(story, priority);
                                            written.add(story + " priority " + priority);
                                        });
                        return next();
                    }

                    private Board next() {
                        FieldsOfManyEndpointTest.this.revision++;
                        current = FieldsOfManyEndpointTest.this.board();
                        return current;
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                new FieldsOfManyController(projects.tracker(), changes))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    private ResultActions setFields(final String body) throws Exception {
        return mvc.perform(
                put("/projects/alpha/fields")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    @Test
    void aRefusedFieldsItemValidatesAgainstThePublishedSchema() throws Exception {
        // Harm: an invalid refusal hides why one item of a batch could not be saved.
        final String answer =
                setFields("{\"issues\":[{\"issue\":\"CD9\",\"size\":\"M\"}]}")
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        ItemResultSchema.matches(answer, 0);
    }

    @Test
    void tenSizesAreSetInOneCallAndEachIsAnsweredSaved() throws Exception {
        // Harm: a call that saves only some of the sizes, or answers them out of order.
        final StringBuilder body = new StringBuilder("{\"issues\": [");
        for (int i = 1; i <= 10; i++) {
            body.append(i > 1 ? "," : "").append("{\"issue\": \"AB" + i + "\", \"size\": \"M\"}");
        }

        setFields(body.append("]}").toString())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r11"))
                .andExpect(jsonPath("$.results.length()").value(10))
                .andExpect(jsonPath("$.results[0].item").value("AB1"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[9].item").value("AB10")) // not-a-citation
                .andExpect(jsonPath("$.results[9].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[9].refusal").doesNotExist())
                .andExpect(jsonPath("$.results[9].raised").doesNotExist());

        assertThat(sizes.values()).as("every issue's size is written").containsOnly("M");
        assertThat(writeCalls).as("one write per issue").isEqualTo(10);
    }

    @Test
    void membershipChangesAnswerTheIssueAndBothParentsAndEachItemsFinalVersion() throws Exception {
        // Harm: a follow-up membership edit uses a stale version of the story the issue left.
        setFields("{\"issues\":[{\"issue\":\"AB1\",\"story\":\"ST2\",\"size\":\"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.AB1")
                                .value(current.issue("AB1").orElseThrow().version().value()))
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()))
                .andExpect(
                        jsonPath("$.versions.ST2")
                                .value(current.story("ST2").orElseThrow().version().value()))
                .andExpect(jsonPath("$.results[0].raised[0]").value("ST2"))
                .andExpect(
                        jsonPath("$.results[0].version")
                                .value(current.issue("AB1").orElseThrow().version().value()));
        setFields("{\"issues\":[{\"issue\":\"AB1\",\"size\":\"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"))
                .andExpect(
                        jsonPath("$.results[0].version")
                                .value(current.issue("AB1").orElseThrow().version().value()));
    }

    @Test
    void aStoryGivenAPriorityBelowItsOpenIssuesIsRefusedAndNothingIsWritten() throws Exception {
        // Harm: a story saved below its issues, or its issues rewritten to match it.
        setFields("{\"stories\": [{\"story\": \"ST1\", \"priority\": \"Medium\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.results[0].item").value("ST1"))
                .andExpect(jsonPath("$.results[0].outcome").value("REFUSED"))
                .andExpect(
                        jsonPath("$.results[0].refusal.type")
                                .value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(
                        jsonPath("$.results[0].refusal.detail")
                                .value(org.hamcrest.Matchers.containsString("AB1")));

        assertThat(written).as("nothing is written").isEmpty();
        assertThat(writeCalls).as("the store is not asked").isZero();
    }

    @Test
    void anIssueSetAboveItsStoryRaisesTheStoryInTheSameCallAndNamesIt() throws Exception {
        // Harm: a story left below an issue the call raised.
        setFields("{\"issues\": [{\"issue\": \"AB4\", \"priority\": \"High\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[0].raised.length()").value(1))
                .andExpect(jsonPath("$.results[0].raised[0]").value("ST2"))
                .andExpect(jsonPath("$.versions.ST2").exists());

        assertThat(written)
                .as("the issue's priority, then the story raised to it")
                .containsExactly("AB4 priority High", "ST2 priority High");
    }

    @Test
    void aStoryLoweredBesideAHigherPriorityOfItsIssueIsRefusedAndRaisedWithTheIssue()
            throws Exception {
        // Harm: a story saved below an issue whose priority the same call set.
        setFields(
                        "{\"issues\": [{\"issue\": \"AB4\", \"priority\": \"Medium\"}],"
                                + " \"stories\": ["
                                + "{\"story\": \"ST2\", \"priority\": \"Lowest\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].item").value("AB4"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[0].raised[0]").value("ST2"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"));

        assertThat(written)
                .as("the issue's priority, then the story raised to it, not lowered")
                .containsExactly("AB4 priority Medium", "ST2 priority Medium");
    }

    @Test
    void aRaiseThatFailsAfterTheJoinIsPartlySavedAndTheJoinIsNeverJudgedAgainAsUnchanged()
            throws Exception {
        // Harm: the join answered 200 UNCHANGED on a second look while the story stays below the
        // issue that joined it.
        failSaves = true;

        setFields("{\"issues\":[{\"issue\":\"AB1\",\"story\":\"ST2\"}]}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.title").value("PartlySaved"))
                // Harm: the answer names a command's inner id, so the caller cannot tell what
                // stands.
                .andExpect(jsonPath("$.parameters.issues").value("ST2"))
                .andExpect(
                        jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("ST2 saved;")));

        assertThat(storyIssues.get("ST2")).as("the join stands").contains("AB1");
        assertThat(writeCalls).as("the list, then the raise once, no judging again").isEqualTo(2);
    }

    @Test
    void theRefusalOfALoweredStoryAndTheRaisedStoriesMatchTheContract() throws Exception {
        // Harm: a refusal without the item, state and reason the window reads, or a raised list
        // the schema does not take.
        final String refused =
                setFields("{\"stories\": [{\"story\": \"ST1\", \"priority\": \"Medium\"}]}")
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.results[0].refusal.parameters.item").value("ST1"))
                        .andExpect(
                                jsonPath("$.results[0].refusal.parameters.from").value("Backlog"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        ItemResultSchema.matches(refused, 0);

        final String raised =
                setFields("{\"issues\": [{\"issue\": \"AB4\", \"priority\": \"High\"}]}")
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.results[0].raised[0]").value("ST2"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        ItemResultSchema.conforms(raised, 0);
    }

    @Test
    void anIssueTheRulesRefuseIsNamedWithItsRefusalWhileTheOthersAreSaved() throws Exception {
        // Harm: one refused issue holding back the others, or dropped without its refusal.
        setFields(
                        "{\"issues\": ["
                                + "{\"issue\": \"AB1\", \"size\": \"M\"},"
                                + "{\"issue\": \"CD9\", \"size\": \"M\"},"
                                + "{\"issue\": \"AB2\", \"size\": \"L\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(3))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(jsonPath("$.results[1].item").value("CD9"))
                .andExpect(jsonPath("$.results[1].outcome").value("REFUSED"))
                .andExpect(
                        jsonPath("$.results[1].refusal.type")
                                .value("urn:porelo-planner:NoSuchIssue"))
                .andExpect(jsonPath("$.results[1].refusal.status").value(404))
                .andExpect(jsonPath("$.results[2].outcome").value("SAVED"));

        assertThat(written)
                .as("the two allowed issues, and no other")
                .containsExactly("AB1 size M", "AB2 size L");
    }

    @Test
    void anIssueGivenAStoryJoinsItAndTheStoriesListIsWrittenWhole() throws Exception {
        // Harm: an issue left in the story that held it.
        setFields("{\"issues\": [{\"issue\": \"AB4\", \"story\": \"ST1\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(storyIssues.get("ST1"))
                .as("the story's list with the issue after its own")
                .containsExactly("AB1", "AB2", "AB3", "AB4");
    }

    @Test
    void anIssuesStoryAndPriorityNamedInOneItemAreBothSaved() throws Exception {
        // Harm: the priority of an issue moved to a story in the same item is refused as changed by
        // the call's own first write, so half the item stands and the call answers PartlySaved.
        setFields(
                        "{\"issues\": [{\"issue\": \"AB4\", \"story\": \"ST1\", \"priority\": \"High\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].item").value("AB4"))
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"))
                .andExpect(
                        jsonPath("$.versions.AB4")
                                .value(current.issue("AB4").orElseThrow().version().value()));

        assertThat(storyIssues.get("ST1"))
                .as("the issue joined the story")
                .containsExactly("AB1", "AB2", "AB3", "AB4");
        assertThat(priorities).as("the issue's priority is written").containsEntry("AB4", "High");
    }

    @Test
    void aValueAnIssueHoldsAlreadyIsUnchangedAndNothingIsWritten() throws Exception {
        // Harm: a commit for a change that changes nothing.
        setFields(
                        "{\"issues\": [{\"issue\": \"AB1\", \"size\": \"S\"}],"
                                + " \"stories\": ["
                                + "{\"story\": \"ST1\", \"priority\": \"Highest\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r1"))
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"))
                .andExpect(jsonPath("$.results[1].outcome").value("UNCHANGED"))
                .andExpect(jsonPath("$.results[1].raised").doesNotExist());

        assertThat(writeCalls).as("the store is not asked").isZero();
    }

    @Test
    void aBoardChangedBetweenTheJudgingAndTheSaveIsJudgedAgainOnceAndSaved() throws Exception {
        // Harm: a change saved over an issue as it no longer stands, or refused for a change a
        // second look finds harmless.
        changedWrites = 1;

        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(writeCalls).as("one write refused as changed, one that stands").isEqualTo(2);
        assertThat(written).as("the size written once").containsExactly("AB1 size M");
    }

    @Test
    void aSizeAnotherWriterSetBeforeTheSaveIsFoundInPlaceByTheSecondJudging() throws Exception {
        // Harm: the second judging is made on the board read before the other writer's change, so
        // a call that change fulfilled already is refused as changed instead of answered unchanged.
        sizedUnderneath = "M";

        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].item").value("AB1"))
                .andExpect(jsonPath("$.results[0].outcome").value("UNCHANGED"));

        assertThat(writeCalls).as("the one write refused as changed, and no second").isEqualTo(1);
        assertThat(written).as("nothing written over the other writer's change").isEmpty();
    }

    @Test
    void aBoardChangedAgainWritesNothingAndAnswersItemChanged() throws Exception {
        // Harm: a call that keeps trying against a board that keeps moving.
        changedWrites = 2;

        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"));

        assertThat(writeCalls).as("the write tried twice and no more").isEqualTo(2);
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aBodyThatIsNoSuchCallIsRefusedBeforeAnythingIsJudged() throws Exception {
        // Harm: a member the planner does not take, or too many items, read as a smaller call.
        setFields("{}").andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [], \"stories\": []}").andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"M\"}], \"other\": 1}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:EditNotAllowed"));
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"M\", \"other\": 1}]}")
                .andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": \"XXL\"}]}")
                .andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"priority\": \"Urgent\"}]}")
                .andExpect(status().isUnprocessableContent());
        setFields("{\"stories\": [{\"story\": \"ST1\"}]}")
                .andExpect(status().isUnprocessableContent());
        setFields(
                        "{\"issues\": ["
                                + "{\"issue\": \"AB1\", \"size\": \"M\"},".repeat(200)
                                + "{\"issue\": \"AB1\", \"size\": \"M\"}]}")
                .andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [{\"size\": \"M\"}]}").andExpect(status().isUnprocessableContent());
        setFields("{\"issues\": [{\"issue\": \"../x\", \"size\": \"M\"}]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:InvalidName"));
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"story\": \"../x\"}]}")
                .andExpect(status().isBadRequest());

        assertThat(writeCalls).as("the store is not asked").isZero();
    }

    @Test
    void aSizeSentAsNullClearsTheSizeOfTheIssue() throws Exception {
        // Harm: a null size read as a size left out, so a clear never happens.
        setFields("{\"issues\": [{\"issue\": \"AB1\", \"size\": null}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("SAVED"));

        assertThat(sizes).as("the size is cleared").containsEntry("AB1", null);
    }
}
