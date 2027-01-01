package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The edits by hand as the window sends them: each answer and refusal mapped to HTTP. */
class EditsEndpointTest {

    private final List<Object> written = new ArrayList<>();

    private boolean offered = true;

    private @Nullable RuntimeException failure;

    /** Gives consecutive writes the changed issue and parent versions a tracker returns. */
    private boolean changingVersions;

    /** A remote write stands while the store's read-back fails and its held board stays old. */
    private boolean readBackFails;

    /** A write of a story's priority fails, as a store that cannot be reached for it would. */
    private @Nullable RuntimeException priorityFailure;

    private Board current =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1", "One", "Idea", "High", null, List.of("AB1"), "", null)),
                    List.of(
                            new Issue(
                                    "AB1",
                                    "porelo-store",
                                    "One",
                                    "Idea",
                                    null,
                                    List.of(),
                                    null,
                                    null,
                                    ""),
                            new Issue(
                                    "AB2",
                                    "porelo-store",
                                    "Two",
                                    "Idea",
                                    null,
                                    List.of(),
                                    null,
                                    null,
                                    "")),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")));

    private MockMvc mvc;

    private ChangesRegistry changes;

    private PlanningStore store;

    /** The records a test serves through a project's outbox, closed after it. */
    private final List<WorkRecord> durable = new ArrayList<>();

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path state;

    @BeforeEach
    void serve() {
        store =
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
                    public org.fuin.porelo.planner.store.Written writeAlone(
                            final org.fuin.porelo.planner.store.Command command) {
                        if (readBackFails) {
                            written.add(command);
                            return new org.fuin.porelo.planner.store.Written.Done(null, null);
                        }
                        return PlanningStore.super.writeAlone(command);
                    }

                    @Override
                    public Board readAfter(final Set<String> targets) {
                        if (readBackFails) {
                            throw new StoreException.Unreachable(
                                    "porelo-store", "read back failed");
                        }
                        return current;
                    }

                    @Override
                    public Board setFields(
                            final Revision revision, final String issue, final Fields fields) {
                        if (changingVersions) {
                            final String value = fields.toString();
                            current =
                                    new Board(
                                            current.revision(),
                                            current.workflow(),
                                            current.stories().stream()
                                                    .map(
                                                            story ->
                                                                    story.withVersion(
                                                                            Version.of(
                                                                                    "parent" + " "
                                                                                            + value)))
                                                    .toList(),
                                            current.issues().stream()
                                                    .map(
                                                            item ->
                                                                    item.id().equals(issue)
                                                                            ? item.withVersion(
                                                                                    Version.of(
                                                                                            value))
                                                                            : item)
                                                    .toList(),
                                            current.repositories());
                        }
                        return wrote(fields);
                    }

                    @Override
                    public Board save(
                            final Revision revision,
                            final org.fuin.porelo.planner.store.Writes writes) {
                        if (priorityFailure != null) {
                            throw priorityFailure;
                        }
                        return wrote(writes.priorities());
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision revision,
                            final String issue,
                            final List<String> blockedBy) {
                        return wrote(blockedBy);
                    }

                    @Override
                    public Board setStoryIssues(
                            final Revision revision,
                            final String story,
                            final List<String> issues) {
                        return wrote(issues);
                    }

                    @Override
                    public Board setText(
                            final Revision revision, final String id, final TextEdit edit) {
                        final String title =
                                current.issue(id)
                                        .map(Issue::title)
                                        .or(() -> current.story(id).map(Story::title))
                                        .orElse("");
                        if (title.equals(edit.title())
                                && edit.written().isEmpty()
                                && edit.removed().isEmpty()
                                && edit.labels() == null) {
                            return current;
                        }
                        return wrote(edit);
                    }

                    @Override
                    public void comment(final String issue, final String text) {
                        refuse();
                        // The board shows no comment, so its revision stays.
                        written.add(text);
                    }

                    @Override
                    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
                        return new NewIdea.Added("ST2", List.of("AB3"), wrote(idea.title()));
                    }

                    @Override
                    public boolean makesStoriesFromIssues() {
                        return offered;
                    }

                    @Override
                    public NewIdea.Added createStoryFromIssues(
                            final Revision revision, final StoryFromIssues story) {
                        if (changingVersions) {
                            final List<Story> stories = new ArrayList<>();
                            for (final Story held : current.stories()) {
                                stories.add(
                                        new Story(
                                                held.id(),
                                                held.title(),
                                                held.state(),
                                                held.priority(),
                                                null,
                                                held.issues().stream()
                                                        .filter(
                                                                id ->
                                                                        !story.existing()
                                                                                .contains(id))
                                                        .toList(),
                                                "",
                                                null));
                            }
                            stories.add(
                                    new Story(
                                            "ST2",
                                            story.title(),
                                            "Idea",
                                            "High",
                                            null,
                                            story.existing(),
                                            "",
                                            null));
                            current =
                                    new Board(
                                            current.revision(),
                                            current.workflow(),
                                            stories,
                                            current.issues(),
                                            current.repositories());
                        }
                        return new NewIdea.Added(
                                "ST2",
                                story.existing(),
                                wrote(story.title() + " " + story.existing()));
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new EditsController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
    }

    @AfterEach
    void close() {
        changes.close();
        durable.forEach(WorkRecord::close);
    }

    /**
     * Serves the project from a durable record, its saves handed to its queue and written through
     * its outbox, as the planner's configuration wires them.
     */
    private void throughTheOutbox() {
        changes.close();
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
        durable.add(records);
        final Projects projects = TestProjects.of((project, repository, branch) -> store, records);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new EditsController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                projects::queue,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
    }

    private void refuse() {
        if (!offered) {
            throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private Board wrote(final Object what) {
        refuse();
        written.add(what);
        current =
                new Board(
                        new Revision("r2"),
                        current.workflow(),
                        current.stories(),
                        current.issues(),
                        current.repositories());
        return current;
    }

    private ResultActions send(final String method, final String path, final String body)
            throws Exception {
        return mvc.perform(
                ("POST".equals(method)
                                ? post("/projects/alpha" + path)
                                : put("/projects/alpha" + path))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    @Test
    void aWrittenEditWhoseReadBackFailsNeverAnswersTheHeldBoardsOldVersions() throws Exception {
        // Harm: a caller trusts a pre-write version as fresh and its next edit is refused.
        throughTheOutbox();
        readBackFails = true;
        send("PUT", "/issues/AB1/fields", "{\"size\":\"M\",\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions").isEmpty());
        assertThat(written).as("the write stands despite the read-back failure").hasSize(1);
    }

    @Test
    void aStoryHoldingTheWrittenIssueIsAnsweredOnlyWhenTheCallerSawItAsItStands() throws Exception {
        // Harm: a caller sends its next write's versions seen with a story's version of a change
        // it never saw, and the write passes the check over content it never read.
        final String issue = current.issue("AB1").orElseThrow().version().value();
        final String story = current.story("ST1").orElseThrow().version().value();

        send("PUT", "/issues/AB1/fields", "{\"size\":\"M\",\"seen\":{\"AB1\":\"" + issue + "\"}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.AB1").exists())
                .andExpect(jsonPath("$.versions.ST1").doesNotExist());
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"size\":\"L\",\"seen\":{\"AB1\":\""
                                + issue
                                + "\",\"ST1\":\""
                                + "f".repeat(64)
                                + "\"}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.ST1").doesNotExist());
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"size\":\"S\",\"seen\":{\"AB1\":\""
                                + issue
                                + "\",\"ST1\":\""
                                + story
                                + "\"}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.ST1").value(story));
    }

    /** The versions an answer names, by item id. */
    private static Map<String, String> versions(final String answer) {
        final Map<String, String> versions = new java.util.TreeMap<>();
        JsonMapper.builder()
                .build()
                .readTree(answer)
                .path("versions")
                .properties()
                .forEach(each -> versions.put(each.getKey(), each.getValue().asString()));
        return versions;
    }

    @Test
    void aFieldChangeAndATextEditAnswerTheVersionsOfWhatTheyChangedAndOfNoOtherItem()
            throws Exception {
        // Harm: a version answered for an item the write never touched lets the caller's next
        // write pass the check over content it never read; a stale one refuses its next write.
        changingVersions = true;
        final String before = current.issue("AB1").orElseThrow().version().value();

        final String fields =
                send(
                                "PUT",
                                "/issues/AB1/fields",
                                "{\"size\":\"M\",\"seen\":" + Seens.of(current) + "}")
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        final String issue = current.issue("AB1").orElseThrow().version().value();
        assertThat(issue)
                .as("the field change gave the issue another version")
                .isNotEqualTo(before);
        assertThat(versions(fields))
                .as("the issue written and the story holding it that the caller saw, no other")
                .containsExactly(
                        Map.entry("AB1", issue),
                        Map.entry("ST1", current.story("ST1").orElseThrow().version().value()));

        final String text =
                send(
                                "PUT",
                                "/issues/AB1/text",
                                "{\"title\":\"A title\",\"seen\":{\"AB1\":\"" + issue + "\"}}")
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        assertThat(versions(text))
                .as("the issue written alone, its story's version not seen by the caller")
                .containsExactly(
                        Map.entry("AB1", current.issue("AB1").orElseThrow().version().value()));
    }

    @Test
    void aSecondWriteUsesTheFirstAnswersVersionsWithoutReadingTheIssue() throws Exception {
        // Harm: a caller must read the whole issue between writes or retry a false ItemChanged.
        changingVersions = true;
        final String before = current.issue("AB1").orElseThrow().version().value();
        final JsonNode first =
                JsonMapper.builder()
                        .build()
                        .readTree(
                                send(
                                                "PUT",
                                                "/issues/AB1/fields",
                                                "{\"size\":\"M\",\"seen\":"
                                                        + Seens.of(current)
                                                        + "}")
                                        .andExpect(status().isOk())
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString());
        assertThat(first.at("/versions/AB1").asText())
                .as("the saved issue's fresh version")
                .isEqualTo(current.issue("AB1").orElseThrow().version().value())
                .isNotEqualTo(before);
        assertThat(first.at("/versions/ST1").asText())
                .as("the holding story's fresh version")
                .isEqualTo(current.story("ST1").orElseThrow().version().value());
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"size\":\"L\",\"seen\":" + first.path("versions") + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.AB1")
                                .value(
                                        org.hamcrest.Matchers.not(
                                                first.at("/versions/AB1").asText())));
        assertThat(written).as("both field writes reached the store").hasSize(2);
    }

    @Test
    void aStoryFromIssuesUsesTheParentVersionAnsweredByThePreviousWrite() throws Exception {
        // Harm: moving an issue into a new story fails because its former parent's version is
        // stale.
        changingVersions = true;
        final JsonNode first =
                JsonMapper.builder()
                        .build()
                        .readTree(
                                send(
                                                "PUT",
                                                "/issues/AB1/fields",
                                                "{\"size\":\"M\",\"seen\":"
                                                        + Seens.of(current)
                                                        + "}")
                                        .andExpect(status().isOk())
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString());
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ",\"existing\":[\"AB1\"],\"seen\":"
                                + first.path("versions")
                                + "}")
                .andExpect(status().isCreated())
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()))
                .andExpect(jsonPath("$.versions.ST2").exists())
                .andExpect(jsonPath("$.versions.AB1").exists());
        assertThat(current.story("ST1").orElseThrow().issues())
                .as("the former parent releases the issue")
                .isEmpty();
        assertThat(current.story("ST2").orElseThrow().issues())
                .as("the new story holds the issue")
                .containsExactly("AB1");
    }

    @Test
    void equalListsAndTextAnswerTheirCurrentTargetVersionsWithoutWriting() throws Exception {
        // Harm: a no-op answer cannot serve as the basis for the caller's next edit.
        send(
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\":[\"AB1\"],\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()));
        send(
                        "PUT",
                        "/issues/AB1/blockedBy",
                        "{\"blockedBy\":[],\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.AB1")
                                .value(current.issue("AB1").orElseThrow().version().value()));
        send("PUT", "/issues/AB1/text", "{\"title\":\"One\",\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.AB1")
                                .value(current.issue("AB1").orElseThrow().version().value()));
        assertThat(written).as("equal lists and text write nothing").isEmpty();
    }

    @Test
    void fieldsAreReadIntoTheirRecordAndAnsweredWithTheNewRevision() throws Exception {
        // A member read into the wrong field would set a value the person never chose.
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"estimateMinutes\": 90, \"rank\": null, \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(written)
                .as("the fields written")
                .containsExactly(
                        new Fields(
                                java.util.Set.of(Fields.Field.ESTIMATE, Fields.Field.RANK),
                                null,
                                90,
                                null,
                                null));
    }

    @Test
    void aWholeNumberWrittenWithAZeroFractionIsTakenAndOneWithAFractionIsRefused()
            throws Exception {
        // Harm: a field update the contract's integer allows refused, or a fraction written.
        for (final String bad : List.of("\"estimateMinutes\": 1.5", "\"rank\": 2.5")) {
            send("PUT", "/issues/AB1/fields", "{" + bad + ", \"seen\": " + Seens.of(current) + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        }
        assertThat(written).as("nothing written for a fraction").isEmpty();

        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"estimateMinutes\": 90.0, \"rank\": 3.0, \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());

        assertThat(written)
                .as("90.0 and 3.0 written as the whole numbers 90 and 3")
                .containsExactly(
                        new Fields(
                                java.util.Set.of(Fields.Field.ESTIMATE, Fields.Field.RANK),
                                null,
                                90,
                                null,
                                3));
    }

    @Test
    void aStorysListIsAnsweredWithTheNewRevision() throws Exception {
        // A list the store saved answered as refused or without its revision leaves the window
        // offering the edit again.
        send(
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\": [\"AB1\", \"AB2\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(written).as("the list written").containsExactly(List.of("AB1", "AB2"));
    }

    @Test
    void aMalformedBodyOrAnInvalidIdIsRefusedBeforeTheStore() throws Exception {
        // A body read loosely, or a path id taken as it came, would write what nobody meant.
        send("PUT", "/issues/AB1/fields", "{\"size\": 3, \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        send(
                        "PUT",
                        "/issues/AB1/blockedBy",
                        "{\"blockedBy\": [\"AB2\"], \"extra\": 1, \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        send("PUT", "/issues/AB1/blockedBy", "{\"blockedBy\": [], \"seen\": {\"AB1\": \" \"}}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        send("POST", "/stories", "{\"idea\": {}, \"seen\": \"\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IdeaRefused"));
        send(
                        "PUT",
                        "/issues/-ab1/blockedBy",
                        "{\"blockedBy\": [], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isBadRequest());
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aChangedItemIsAConflictAndAnEditTheStoreDoesNotOfferIsNotOffered() throws Exception {
        // A missing feature told as a refused write, or a lost edit as a success, misleads the
        // window about what to do next.
        send(
                        "PUT",
                        "/issues/AB1/blockedBy",
                        "{\"blockedBy\": [\"AB2\"], \"seen\": " + Seens.stale(current) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("ItemChanged"));

        offered = false;
        send(
                        "PUT",
                        "/issues/AB1/blockedBy",
                        "{\"blockedBy\": [\"AB2\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        send(
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\": [\"AB1\", \"AB2\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        send("POST", "/issues/AB1/comments", "{\"text\": \"A note.\"}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aNewStoryNeedsNoIssueButItsListOfThem() throws Exception {
        // Harm: a story whose issues its analysis finds cannot be made, or a mistyped list makes a
        // story without the issues it was sent with.
        final String story =
                "{\"idea\":{\"story\":{\"title\":\"Tags\",\"gain\":\"G\",\"test\":\"T\","
                        + "\"priority\":\"High\"}%s},\"seen\":{}}";
        for (final String issues : List.of("", ",\"issues\":null", ",\"issues\":{}")) {
            send("POST", "/stories", story.formatted(issues))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("IdeaRefused"));
        }
        assertThat(written).as("nothing made without the list").isEmpty();
        send("POST", "/stories", story.formatted(",\"issues\":[]")).andExpect(status().isCreated());
        assertThat(written).as("the story alone").containsExactly("Tags");
    }

    @Test
    void aNewStoryWithItsIdeaTakesItsBoundAndRefusesOneByteMore() throws Exception {
        // Harm: a new story's idea is refused although a forge accepts its size.
        final String body =
                "{\"idea\":{\"story\":{\"title\":\""
                        + "T".repeat(256)
                        + "\",\"gain\":\"G\",\"test\":\"T\",\"priority\":\"High\"},"
                        + "\"issues\":[{\"repository\":\"porelo-store\",\"title\":\"I\","
                        + "\"mustBeTrue\":\"W\",\"worker\":\"Agent\"}]},\"seen\": "
                        + Seens.of(current)
                        + "}";
        final String bounded = body + " ".repeat(1056672 - body.length());
        send("POST", "/stories", bounded + " ")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IdeaRefused"));
        assertThat(written).as("the oversized request writes nothing").isEmpty();
        send("POST", "/stories", bounded).andExpect(status().isCreated());
        assertThat(written)
                .as("the full story title reaches the store")
                .containsExactly("T".repeat(256));
    }

    @Test
    void aCommentIsAnsweredWithNoContentAndAStoryAsCreated() throws Exception {
        // A comment answered with a revision, or a story without its ids, leaves the window
        // waiting for a board change that never comes or unable to show what it made.
        send("POST", "/issues/AB1/comments", "{\"text\": \"A note.\"}")
                .andExpect(status().isNoContent());
        send(
                        "POST",
                        "/stories",
                        "{\"idea\": {\"story\": {\"title\": \"A story\", \"gain\": \"A gain.\","
                                + " \"test\": \"A test.\", \"priority\": \"High\"}, \"issues\":"
                                + " [{\"repository\": \"porelo-store\", \"title\": \"An issue\","
                                + " \"mustBeTrue\": \"It works.\", \"worker\": \"Agent\"}]},"
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("ST2"))
                .andExpect(jsonPath("$.issues[0]").value("AB3"))
                .andExpect(jsonPath("$.revision").value("r2"));
        assertThat(written).as("the writes").containsExactly("A note.", "A story");
    }

    @Test
    void aTextIsReadIntoItsPartsANullRemovingOneAndAMemberLeftOutLeavingIt() throws Exception {
        // A member read into the wrong part would overwrite a section the person did not name; a
        // null read as a text would leave a section the person removed.
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\": \"A title\", \"plan\": \"- step\", \"findings\": null,"
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"))
                .andExpect(
                        jsonPath("$.versions.AB1")
                                .value(current.issue("AB1").orElseThrow().version().value()))
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()));
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"gain\": \"More.\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()));

        assertThat(written)
                .as("the texts written")
                .containsExactly(
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                "A title",
                                Map.of(TextEdit.Part.PLAN, "- step"),
                                java.util.Set.of(TextEdit.Part.FINDINGS)),
                        new TextEdit(
                                TextEdit.Kind.STORY,
                                null,
                                Map.of(TextEdit.Part.GAIN, "More."),
                                java.util.Set.of()));
    }

    @Test
    void aFieldSentAsNullIsClearedThroughTheOutbox() throws Exception {
        // Harm: an estimate, size or rank set once can never be taken away again.
        throughTheOutbox();
        final Map<String, Fields.Field> members =
                Map.of(
                        "size", Fields.Field.SIZE,
                        "estimateMinutes", Fields.Field.ESTIMATE,
                        "rank", Fields.Field.RANK);
        for (final Map.Entry<String, Fields.Field> member : members.entrySet()) {
            written.clear();
            send(
                            "PUT",
                            "/issues/AB1/fields",
                            "{\""
                                    + member.getKey()
                                    + "\": null, \"seen\": "
                                    + Seens.of(current)
                                    + "}")
                    .andExpect(status().isOk());
            assertThat(written)
                    .as("%s named and without a value", member.getKey())
                    .containsExactly(
                            new Fields(
                                    java.util.Set.of(member.getValue()), null, null, null, null));
        }
    }

    @Test
    void aTitleAloneIsSavedThroughTheOutbox() throws Exception {
        // Harm: a rename that can never be saved, answered as a fault of the planner.
        throughTheOutbox();

        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\": \"A title\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(written)
                .as("the title written alone")
                .containsExactly(
                        new TextEdit(TextEdit.Kind.ISSUE, "A title", Map.of(), java.util.Set.of()));
    }

    @Test
    void aTextWhoseSeenNamesMoreThan2000ItemsIsRefusedWithFixedWordsAndWritesNothing()
            throws Exception {
        // Harm: a caller makes the planner hold and walk an unbounded map of versions per write.
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\": \"A title\", \"seen\": " + Seens.padded(current, 2001) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                .andExpect(
                        jsonPath("$.detail")
                                .value(
                                        "The body names no versions seen by item id, or more"
                                                + " than 2000."));
        assertThat(written).as("nothing written").isEmpty();

        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\": \"A title\", \"seen\": " + Seens.padded(current, 2000) + "}")
                .andExpect(status().isOk());
        assertThat(written).as("2000 versions are taken").hasSize(1);
    }

    @Test
    void aTextNamingWhatItMayNotWriteOrRemoveIsRefusedBeforeTheStore() throws Exception {
        // Also needs written through the text would change a story's issues unchecked; a removed
        // goal or a title broken over lines would leave an item nobody can read.
        for (final String[] call :
                List.of(
                        new String[] {
                            "/issues/AB1/text", "{\"title\": \"A title\", \"alsoNeeds\": \"- AB2\""
                        },
                        new String[] {
                            "/issues/AB1/text", "{\"title\": \"A title\", \"whatMustBeTrue\": null"
                        },
                        new String[] {
                            "/issues/AB1/text", "{\"title\": \"A title\", \"covers\": null"
                        },
                        new String[] {"/issues/AB1/text", "{\"title\": null"},
                        new String[] {"/issues/AB1/text", "{\"title\": \"One\\nTwo\""},
                        new String[] {"/issues/AB1/text", "{\"title\": \"A title\", \"plan\": 3"},
                        new String[] {
                            "/issues/AB1/text", "{\"title\": \"A title\", \"gain\": \"More.\""
                        },
                        new String[] {
                            "/stories/ST1/text",
                            "{\"title\": \"A title\", \"findings\": \"A find.\""
                        },
                        new String[] {"/issues/AB1/text", "{"})) {
            send(
                            "PUT",
                            call[0],
                            call[1]
                                    + (call[1].equals("{") ? "" : ",")
                                    + " \"seen\": "
                                    + Seens.of(current)
                                    + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        }
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aNumberForAPartNeverRemovedIsRefusedWithoutOfferingNull() throws Exception {
        // Harm: a refusal that says "a text or null" for a member that never takes null sends the
        // caller to a removal the planner refuses next.
        send("PUT", "/stories/ST1/text", "{\"covers\": 123, \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                .andExpect(
                        jsonPath("$.detail")
                                .value("The member covers must be a text; it is never removed."));
        send("PUT", "/stories/ST1/text", "{\"gain\": 123, \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("The member gain must be a text or null."));
    }

    @Test
    void aStorysTextTakesWhatItCoversAndWhatMustBeTrueAndRemovesNeither() throws Exception {
        // Harm: a story's opening paragraph and its goal can only be written by hand on the
        // tracker, or a null sent for either removes the goal the story is judged by.
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"covers\": \"What it is about.\", \"whatMustBeTrue\": \"It works.\","
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()));

        assertThat(written)
                .as("the story's edit as the store receives it")
                .containsExactly(
                        new TextEdit(
                                TextEdit.Kind.STORY,
                                null,
                                Map.of(
                                        TextEdit.Part.COVERS,
                                        "What it is about.",
                                        TextEdit.Part.WHAT_MUST_BE_TRUE,
                                        "It works."),
                                java.util.Set.of()));
        written.clear();

        for (final String member : List.of("covers", "whatMustBeTrue")) {
            send(
                            "PUT",
                            "/stories/ST1/text",
                            "{\"" + member + "\": null, \"seen\": " + Seens.of(current) + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value(member));
        }
        assertThat(written).as("nothing written by a removal").isEmpty();
    }

    @Test
    void aStorysCoversAndWhatMustBeTrueAreCheckedForDatesAndForWhoAsked() throws Exception {
        // Harm: a story's goal carries history or who asked, which no write checked.
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"whatMustBeTrue\": \"It works since 2026-11-26.\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(jsonPath("$.parameters.part").value("What must be true"))
                .andExpect(jsonPath("$.parameters.line").value(1));
        assertThat(written).as("nothing written with a dated line").isEmpty();

        final String body =
                "{\"covers\": \"The export, at the request of a reviewer.\", \"seen\": "
                        + Seens.of(current);
        send("PUT", "/stories/ST1/text", body + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(
                        jsonPath("$.parameters.warnings[0]")
                                .value("covers line 1: The export, at the request of a reviewer."));
        assertThat(written).as("nothing written unconfirmed").isEmpty();
        send("PUT", "/stories/ST1/text", body + ", \"confirm\": true}").andExpect(status().isOk());
        assertThat(written).as("the confirmed text written").hasSize(1);
    }

    @Test
    void anIssueSetAboveItsStoryRaisesTheStoryInTheSameEditAndAnswersItsVersion() throws Exception {
        // Harm: a story left below an issue raised through the planner, shown as a breach.
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"priority\":\"Highest\",\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.ST1").isString());

        assertThat(written)
                .as("the issue's priority, then the story raised to it")
                .hasSize(2)
                .last()
                .isEqualTo(Map.of("ST1", "Highest"));
    }

    @Test
    void anIssueRaisingItsStoryAnswersTheStoryEvenWhenTheCallerSawOnlyTheIssue() throws Exception {
        // Harm: the answer leaves out the raised story's version when seen holds the issue alone,
        // so the next edit reads the board again.
        final String issue = current.issue("AB1").orElseThrow().version().value();

        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"priority\":\"Highest\",\"seen\":{\"AB1\":\"" + issue + "\"}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.AB1").exists())
                .andExpect(jsonPath("$.versions.ST1").exists());
    }

    @Test
    void aStoryTheBoardHoldsBackRefusesTheIssuePriorityThatWouldRaiseIt() throws Exception {
        // Harm: an issue saved above a story the planner cannot write, leaving a breach.
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(
                                current.stories()
                                        .getFirst()
                                        .withWarnings(
                                                List.of(
                                                        org.fuin.porelo.planner.store.Warning
                                                                .wrongParent()))),
                        current.issues(),
                        current.repositories());

        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"priority\":\"Highest\",\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"));
        assertThat(written).as("neither the issue nor the story is written").isEmpty();
    }

    @Test
    void aRaiseThatFailsAfterTheListStandsIsPartlySavedNamingTheStoryAndTheListStays()
            throws Exception {
        // Harm: the raw failure of the second write answered while the list already stands, with
        // the story left below its issue and no word of it.
        for (final boolean outbox : List.of(false, true)) {
            written.clear();
            current = withHighIssue();
            if (outbox) {
                throughTheOutbox();
            }
            priorityFailure = new StoreException.Unreachable("porelo-store", "no answer");

            send(
                            "PUT",
                            "/stories/ST1/issues",
                            "{\"issues\":[\"AB1\",\"AB2\"],\"seen\":" + Seens.of(current) + "}")
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.title").value("PartlySaved"));

            assertThat(written)
                    .as("the list stands (outbox %s)", outbox)
                    .containsExactly(List.of("AB1", "AB2"));
            priorityFailure = null;
        }
    }

    @Test
    void aRaiseIsWrittenInTheSameGroupThroughTheOutbox() throws Exception {
        // Harm: a held or resumed list that never raises its story.
        current = withHighIssue();
        throughTheOutbox();

        send(
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\":[\"AB1\",\"AB2\"],\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.ST1").isString());

        assertThat(written).containsExactly(List.of("AB1", "AB2"), Map.of("ST1", "Highest"));
    }

    /** AB2 stands at the highest priority, outside ST1, whose list is to take it in. */
    private Board withHighIssue() {
        return new Board(
                new Revision("r1"),
                current.workflow(),
                current.stories(),
                current.issues().stream()
                        .map(item -> item.id().equals("AB2") ? item.withPriority("Highest") : item)
                        .toList(),
                current.repositories());
    }

    @Test
    void anIssueSetAtOrBelowItsStoryRaisesNothing() throws Exception {
        // Harm: a story rewritten by an edit that leaves it above its issues.
        send(
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"priority\":\"High\",\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk());

        assertThat(written).as("only the issue's own write").hasSize(1);
    }

    @Test
    void anIssueJoiningALowerStoryRaisesItAfterTheListIsWritten() throws Exception {
        // Harm: an issue hung under a story that ranks below it, which then builds it late.
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        current.stories(),
                        current.issues().stream()
                                .map(
                                        item ->
                                                item.id().equals("AB2")
                                                        ? item.withPriority("Highest")
                                                        : item)
                                .toList(),
                        current.repositories());

        send(
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\":[\"AB1\",\"AB2\"],\"seen\":" + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions.ST1").isString());

        assertThat(written)
                .as("the list, then the story raised to the issue's priority")
                .containsExactly(List.of("AB1", "AB2"), Map.of("ST1", "Highest"));
    }

    @Test
    void aStorysPartsAndSectionsOfAPersonsOwnHeadingsAreReadInTheOrderSent() throws Exception {
        // Harm: a section dropped, reordered or taken for a part, so the story's text is rewritten
        // differently from what the window or an agent asked.
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"acceptance\": null, \"toBeChecked\": null, \"plan\": \"- p\","
                                + " \"openQuestions\": \"- q\", \"sections\": ["
                                + "{\"heading\": \"Why\", \"text\": null},"
                                + "{\"heading\": \"The shape\", \"text\": \"One window.\"}],"
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());

        assertThat(written)
                .as("the story's parts and sections as sent")
                .containsExactly(
                        new TextEdit(
                                TextEdit.Kind.STORY,
                                null,
                                Map.of(
                                        TextEdit.Part.PLAN,
                                        "- p",
                                        TextEdit.Part.OPEN_QUESTIONS,
                                        "- q"),
                                java.util.Set.of(
                                        TextEdit.Part.ACCEPTANCE, TextEdit.Part.TO_BE_CHECKED),
                                null,
                                List.of(
                                        new TextEdit.Section("Why", null),
                                        new TextEdit.Section("The shape", "One window."))));
    }

    @Test
    void aMalformedSectionListIsRefusedBeforeAnythingIsWritten() throws Exception {
        // Harm: a heading that is no heading, or a section named twice, written as it came.
        for (final String call :
                List.of(
                        "\"sections\": {}",
                        "\"sections\": [3]",
                        "\"sections\": [{\"heading\": \"Why\"}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": 3}]",
                        "\"sections\": [{\"heading\": \"\", \"text\": null}]",
                        "\"sections\": [{\"heading\": \"# Why\", \"text\": null}]",
                        "\"sections\": [{\"heading\": \"Why\\nIt\", \"text\": null}]",
                        "\"sections\": [{\"heading\": \" Why\", \"text\": null}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": null, \"x\": 1}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": null},"
                                + "{\"heading\": \"Why\", \"text\": \"A.\"}]")) {
            send("PUT", "/stories/ST1/text", "{" + call + ", \"seen\": " + Seens.of(current) + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("sections"));
        }
        assertThat(written).as("nothing refused is written").isEmpty();
    }

    @Test
    void anIssuesOwnSectionAndLooseParagraphAreTakenTogether() throws Exception {
        // Harm: an agent cannot repair a decision and a loose sentence through the planner.
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"sections\": [{\"heading\": \"Decided by the operator\","
                                + "\"as\": \"Decided\", \"text\": \"Chosen.\"}],"
                                + "\"paragraphs\": [{\"text\": \"Filed for later.\", \"now\": null}],"
                                + "\"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written).as("one combined edit reaches the store").hasSize(1);
        final JsonNode sent = JsonMapper.builder().build().valueToTree(written.getFirst());
        assertThat(sent.path("kind").asString()).as("an issue edit").isEqualTo("ISSUE");
        assertThat(sent.path("sections").size()).as("one section").isEqualTo(1);
        assertThat(sent.at("/sections/0/heading").asString())
                .as("the original heading")
                .isEqualTo("Decided by the operator");
        assertThat(sent.at("/sections/0/as").asString()).as("the new heading").isEqualTo("Decided");
        assertThat(sent.at("/sections/0/text").asString())
                .as("the section text")
                .isEqualTo("Chosen.");
        assertThat(sent.path("paragraphs").size()).as("one loose paragraph").isEqualTo(1);
        assertThat(sent.at("/paragraphs/0/text").asString())
                .as("the exact target")
                .isEqualTo("Filed for later.");
        assertThat(sent.at("/paragraphs/0/now").isNull()).as("the removal").isTrue();
    }

    @Test
    void aStorySectionRenameKeepsItsNewHeadingThroughTheRequest() throws Exception {
        // Harm: the story's rename is refused or silently turned into a body-only edit.
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"sections\": [{\"heading\": \"Why\","
                                + "\"as\": \"Decided\", \"text\": \"Chosen.\"}], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written).as("one story edit reaches the store").hasSize(1);
        final JsonNode sent = JsonMapper.builder().build().valueToTree(written.getFirst());
        assertThat(sent.at("/sections/0/as").asString())
                .as("the new heading is kept")
                .isEqualTo("Decided");
    }

    @Test
    void malformedParagraphsAndRenameTargetsAreRefusedBeforeWriting() throws Exception {
        // Harm: malformed edits reach the store or a duplicate target is changed twice.
        for (final String call :
                List.of(
                        "\"paragraphs\": null",
                        "\"paragraphs\": {}",
                        "\"paragraphs\": [3]",
                        "\"paragraphs\": [{\"text\": \"Filed.\"}]",
                        "\"paragraphs\": [{\"text\": null, \"now\": null}]",
                        "\"paragraphs\": [{\"text\": \"Filed.\", \"now\": 3}]",
                        "\"paragraphs\": [{\"text\": \"Filed.\", \"now\": null, \"x\": 1}]",
                        "\"paragraphs\": [{\"text\": \"Filed.\", \"now\": null},"
                                + "{\"text\": \"Filed.\", \"now\": \"New.\"}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": \"Chosen.\", \"as\": null}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": \"Chosen.\", \"as\": \"# Bad\"}]",
                        "\"sections\": [{\"heading\": \"Why\", \"text\": null, \"as\": \"Decided\"}]")) {
            send("PUT", "/issues/AB1/text", "{" + call + ", \"seen\": " + Seens.of(current) + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"));
        }
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"paragraphs\": [], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent());
        assertThat(written).as("no malformed edit is written").isEmpty();
    }

    @Test
    void anIssuesOwnTextEditChecksTheVersionSeenBeforeWriting() throws Exception {
        // Harm: an agent's cleanup overwrites an issue that changed since its read.
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"paragraphs\": [{\"text\": \"Filed.\", \"now\": null}],"
                                + "\"seen\": "
                                + Seens.stale(current)
                                + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("ItemChanged"));
        assertThat(written).as("the stale edit is refused before the store").isEmpty();
    }

    @Test
    void labelsAreReadAsTopicLabelsAndOneOutsideThemIsRefusedNamingItOnlyWhenWellFormed()
            throws Exception {
        // Harm: a label the planner never sets written to the tracker, a refusal that repeats a
        // malformed name back, or labels GitHub dropped answered as saved.
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"labels\": [\"usability\", \"tests\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written)
                .as("the topic labels in their fixed order, nothing else of the text")
                .containsExactly(
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                null,
                                Map.of(),
                                java.util.Set.of(),
                                List.of("tests", "usability")));
        written.clear();
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"labels\": [\"windows\", \"tests\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written)
                .as("a platform label set as a topic label is, after the topics")
                .containsExactly(
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                null,
                                Map.of(),
                                java.util.Set.of(),
                                List.of("tests", "windows")));
        written.clear();
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"labels\": [\"linux\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("LabelNotAllowed"))
                .andExpect(jsonPath("$.parameters.label").value("linux"));
        written.clear();
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"labels\": [\"bug\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("LabelNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(jsonPath("$.parameters.label").value("bug"));
        for (final String hidden : List.of("a\\u0007b", "a\\u0085b", "a\\u202Eb", "a\\u2028b")) {
            send(
                            "PUT",
                            "/issues/AB1/text",
                            "{\"labels\": [\""
                                    + hidden
                                    + "\"], \"seen\": "
                                    + Seens.of(current)
                                    + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("LabelNotAllowed"))
                    .andExpect(jsonPath("$.parameters.label").value(""));
        }
        for (final String labels : List.of("[\"tests\", \"tests\"]", "\"tests\"", "[3]")) {
            send(
                            "PUT",
                            "/issues/AB1/text",
                            "{\"labels\": " + labels + ", \"seen\": " + Seens.of(current) + "}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("labels"));
        }
        assertThat(written).as("nothing refused is written").isEmpty();

        failure = new StoreException.LabelsNotKept("porelo-store", "AB1");
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"labels\": [\"tests\"], \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.title").value("LabelsNotKept"))
                .andExpect(jsonPath("$.parameters.repository").value("porelo-store"))
                .andExpect(jsonPath("$.parameters.item").value("AB1"));
    }

    @Test
    void bothTextEndpointsAnswerThePartFaultAndOffendingLine() throws Exception {
        // Harm: the window cannot direct a correction when HTTP drops the store's fault.
        for (final boolean story : List.of(false, true)) {
            final String id = story ? "ST1" : "AB1";
            final TextEdit.Part part = story ? TextEdit.Part.GAIN : TextEdit.Part.PLAN;
            failure =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () ->
                                    BodySections.edited(
                                            id,
                                            "",
                                            new TextEdit(
                                                    story
                                                            ? TextEdit.Kind.STORY
                                                            : TextEdit.Kind.ISSUE,
                                                    null,
                                                    Map.of(part, "First line.\n## Unexpected"),
                                                    Set.of())));
            assertThat(failure).as("the real store parser refuses the heading").isNotNull();
            final String answer =
                    send(
                                    "PUT",
                                    (story ? "/stories/" : "/issues/") + id + "/text",
                                    "{\""
                                            + (story ? "gain" : "plan")
                                            + "\": \"First line.\\n## Unexpected\", \"seen\": "
                                            + Seens.of(current)
                                            + "}")
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            final JsonNode problem = JsonMapper.builder().build().readTree(answer);
            assertThat(problem.path("status").asInt()).as("the HTTP refusal status").isEqualTo(422);
            assertThat(problem.path("title").asText())
                    .as("the contract refusal name")
                    .isEqualTo("EditNotAllowed");
            final JsonNode parameters = problem.path("parameters");
            final String heading = story ? "What a user gains" : "Plan";
            assertThat(parameters.path("part").asText())
                    .as("the affected heading")
                    .isEqualTo(heading);
            assertThat(parameters.path("fault").asText())
                    .as("the machine-readable fault")
                    .isEqualTo("HEADING");
            assertThat(parameters.path("found").asText())
                    .as("the offending line")
                    .isEqualTo("## Unexpected");
            assertThat(problem.path("detail").asText())
                    .as("the refusal's repair words")
                    .contains(heading, "heading", "## Unexpected");
        }
        assertThat(written).as("neither refused edit is saved").isEmpty();
    }

    @Test
    void aStorysSectionRefusalsAreAnsweredEditNotAllowedWithTheHeadingAndFault() throws Exception {
        // Harm: a repeated, reserved or injected heading that the window or an agent cannot
        // correct, since HTTP drops the store's refusal.
        final String twice = "Words.\n\n## Notes\n\nOne.\n\n## Notes\n\nTwo.\n";
        final Map<String, String[]> cases = new java.util.LinkedHashMap<>();
        // Each case: held body, heading, text as JSON, expected fault.
        cases.put("repeated", new String[] {twice, "Notes", "\"A.\"", "SECTIONS"});
        cases.put("reserved", new String[] {twice, "Plan", "\"A.\"", "HEADING"});
        cases.put("setext", new String[] {"Words.\n", "Why", "\"Injected\\n---\"", "HEADING"});
        cases.put("tag", new String[] {"Words.\n", "Why", "\"<h2>x</h2>\"", "HEADING"});
        for (final Map.Entry<String, String[]> each : cases.entrySet()) {
            final String[] c = each.getValue();
            final JsonNode text = JsonMapper.builder().build().readTree(c[2]);
            failure =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () ->
                                    BodySections.edited(
                                            "ST1",
                                            c[0],
                                            new TextEdit(
                                                    TextEdit.Kind.STORY,
                                                    null,
                                                    Map.of(),
                                                    Set.of(),
                                                    null,
                                                    List.of(
                                                            new TextEdit.Section(
                                                                    c[1], text.asText())))));
            assertThat(failure).as("the real parser refuses %s", each.getKey()).isNotNull();
            final JsonNode problem =
                    JsonMapper.builder()
                            .build()
                            .readTree(
                                    send(
                                                    "PUT",
                                                    "/stories/ST1/text",
                                                    "{\"sections\": [{\"heading\": \""
                                                            + c[1]
                                                            + "\", \"text\": "
                                                            + c[2]
                                                            + "}], \"seen\": "
                                                            + Seens.of(current)
                                                            + "}")
                                            .andReturn()
                                            .getResponse()
                                            .getContentAsString());
            assertThat(problem.path("status").asInt()).as(each.getKey()).isEqualTo(422);
            assertThat(problem.path("title").asText()).isEqualTo("EditNotAllowed");
            assertThat(problem.path("parameters").path("part").asText()).isEqualTo(c[1]);
            assertThat(problem.path("parameters").path("fault").asText()).isEqualTo(c[3]);
        }
        assertThat(written).as("no refused section is saved").isEmpty();
    }

    @Test
    void aTextOnAChangedItemIsAConflictNamingItAndOneNotOfferedIsNotOffered() throws Exception {
        // A person's change on the tracker answered as a success would be lost unseen; a missing
        // feature told as a refused write misleads the window.
        failure = new StoreException.Changed(List.of("AB1"));
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\": \"A title\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("ItemChanged"))
                .andExpect(jsonPath("$.parameters.changed[0]").value("AB1"));
        failure = new TextEdit.Refused("AB1", "A part of the body holds a heading.");
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"plan\": \"## Plan\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("EditNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("AB1"));
        failure = null;
        offered = false;
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"title\": \"A title\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aStoryTheStoreCannotWriteIsAnIdeaRefused() throws Exception {
        // A refused story answered as a server fault gives the window no reason to show.
        failure = new StoreException.NotSavable("ST2", "the repository is archived");
        send(
                        "POST",
                        "/stories",
                        "{\"idea\": {\"story\": {\"title\": \"A story\", \"gain\": \"A gain.\","
                                + " \"test\": \"A test.\", \"priority\": \"High\"}, \"issues\":"
                                + " [{\"repository\": \"porelo-store\", \"title\": \"An issue\","
                                + " \"mustBeTrue\": \"It works.\", \"worker\": \"Agent\"}]},"
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IdeaRefused"));
    }

    private static final String HEAD =
            "\"story\": {\"title\": \"A story\", \"gain\": \"A gain.\", \"test\": \"A test.\","
                    + " \"priority\": \"High\"}";

    @Test
    void aStoryFromIssuesIsAnsweredAsCreatedWithTheIssuesInTheOrderNamed() throws Exception {
        // Harm: the second body the description names served unlike it, or answered without the
        // ids the window shows the new story by.
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("ST2"))
                .andExpect(jsonPath("$.issues[0]").value("AB2"))
                .andExpect(jsonPath("$.revision").value("r2"));
        assertThat(written).as("the story the store was given").containsExactly("A story [AB2]");
    }

    @Test
    void aStoryFromIssuesWhoseBodyBreaksItsShapeOrNamesATakenIssueIsRefusedBeforeTheStore()
            throws Exception {
        // Harm: a body mixing new and existing issues, an unknown member, a list out of bounds or
        // an issue another story holds that makes a story anyway, or a refusal that repeats a
        // text sent as an id.
        final String idea =
                "\"idea\": {"
                        + HEAD
                        + ", \"issues\": [{\"repository\": \"porelo-store\","
                        + " \"title\": \"An issue\", \"mustBeTrue\": \"It works.\","
                        + " \"worker\": \"Agent\"}]}";
        final String tooMany = String.join(", ", java.util.Collections.nCopies(1_001, "\"AB2\""));
        final Map<String, String> bodies = new java.util.LinkedHashMap<>();
        bodies.put(
                "{" + idea + ", \"existing\": [\"AB2\"], \"seen\": " + Seens.of(current) + "}",
                "body: ");
        bodies.put(
                "{"
                        + HEAD
                        + ", \"existing\": [\"AB2\"], \"seen\": "
                        + Seens.of(current)
                        + ", \"more\": 1}",
                "body: ");
        bodies.put(
                "{" + HEAD + ", \"existing\": [], \"seen\": " + Seens.of(current) + "}",
                "existing: ");
        bodies.put(
                "{"
                        + HEAD
                        + ", \"existing\": ["
                        + tooMany
                        + "], \"seen\": "
                        + Seens.of(current)
                        + "}",
                "existing: ");
        bodies.put(
                "{"
                        + HEAD
                        + ", \"existing\": [\"AB2\", \"<b>x</b>\"], \"seen\": "
                        + Seens.of(current)
                        + "}",
                "existing[1]: The id must be an issue's id.");
        for (final Map.Entry<String, String> body : bodies.entrySet()) {
            final String answer =
                    send("POST", "/stories", body.getKey())
                            .andExpect(status().isUnprocessableContent())
                            .andExpect(jsonPath("$.title").value("IdeaRefused"))
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            assertThat(answer).as("the refusal of %s", body.getKey()).contains(body.getValue());
            assertThat(answer).as("nothing sent repeated").doesNotContain("<b>x</b>", "more");
        }
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aStoryFromIssuesOnAMovedBoardIsAConflictAndOneTheStoreDoesNotMakeIsNotOffered()
            throws Exception {
        // Harm: a story made over a board the caller never saw, or a store that makes none,
        // answered as a refused write the window would show as the person's.
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.stale(current)
                                + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("ItemChanged"));
        offered = false;
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        send("POST", "/stories", "{" + HEAD + ", \"existing\": [], \"more\": 1}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void anIssueTheStoreFindsUnderAnotherParentIsAConflictNamingTheIssueTheParentAndItsField()
            throws Exception {
        // Harm: an issue hung under an issue on the tracker answered as a malformed request, so
        // the window's conflict path never runs; one another story holds moves instead.
        failure = new StoreException.InStory("AB2", "porelo-store#9", "existing[0]");
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("IssueInStory"))
                .andExpect(jsonPath("$.parameters.issue").value("AB2"))
                .andExpect(jsonPath("$.parameters.story").value("porelo-store#9"))
                .andExpect(jsonPath("$.parameters.field").value("existing[0]"));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aStoryFromIssuesTheStoreCannotWriteOrOnlyPartlyWroteIsAnsweredAsTheContractSays()
            throws Exception {
        // Harm: a store's refusal of one issue answered without the field naming it, or a save
        // cut off midway answered as a success or a server fault.
        failure = new StoreException.NotSavable("AB2", "the issue AB2 is closed");
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IdeaRefused"))
                .andExpect(
                        jsonPath("$.parameters.faults[0]")
                                .value("existing[0]: the issue AB2 is closed"));
        failure =
                new StoreException.PartlySaved(
                        "porelo-store", List.of("porelo-store"), "GitHub refused a link");
        send(
                        "POST",
                        "/stories",
                        "{"
                                + HEAD
                                + ", \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.title").value("PartlySaved"))
                .andExpect(jsonPath("$.parameters.failed").value("porelo-store"))
                .andExpect(jsonPath("$.parameters.pushed").value("porelo-store"));
        assertThat(written).as("nothing written").isEmpty();
    }

    /** An issue's text whose plan holds a dated line already, as a board cleanup left it. */
    private static final String DATED_ISSUE_TEXT =
            "It covers the cache.\n\n**What must be true.** The cache is warm.\n\n"
                    + "## Plan\n\nMeasured on 2026-11-26.\n";

    /** A story's text whose gain holds a dated line already. */
    private static final String DATED_STORY_TEXT =
            "**What a user gains.** Faster since 2026-11-26.\n\n**The test.** Open it.\n";

    /** Gives AB1 and ST1 texts that hold a dated line already. */
    private void datedTexts() {
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "One",
                                        "Idea",
                                        "High",
                                        null,
                                        List.of("AB1"),
                                        DATED_STORY_TEXT,
                                        null)),
                        List.of(
                                new Issue(
                                        "AB1",
                                        "porelo-store",
                                        "One",
                                        "Idea",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        DATED_ISSUE_TEXT),
                                current.issue("AB2").orElseThrow()),
                        current.repositories());
    }

    @Test
    void anIssueTextAddingADatedLineIsRefusedNamingItAndAnUnchangedDatedLineIsWritten()
            throws Exception {
        // Harm: a dated line reaches the board's prose, or an old one blocks every later edit.
        datedTexts();
        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"plan\": \"Measured on 2026-11-26.\\nChecked on November 27.\","
                                + " \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.item").value("AB1"))
                .andExpect(jsonPath("$.parameters.part").value("Plan"))
                .andExpect(jsonPath("$.parameters.line").value(2))
                .andExpect(jsonPath("$.parameters.text").value("Checked on November 27."));
        assertThat(written).as("nothing written").isEmpty();

        send(
                        "PUT",
                        "/issues/AB1/text",
                        "{\"plan\": \"Measured on 2026-11-26.\\nRefill nightly.\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written).as("the unchanged dated line written beside the new one").hasSize(1);
    }

    @Test
    void anIssueTextNamingWhoAskedIsRefusedUntilConfirmedAndThenWritten() throws Exception {
        // Harm: a line naming who asked reaches the board without the caller seeing the warning.
        final String body =
                "{\"title\": \"Retry asked for by a reviewer\", \"plan\": \"Built at the"
                        + " request of a reviewer.\", \"seen\": "
                        + Seens.of(current);
        send("PUT", "/issues/AB1/text", body + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"))
                .andExpect(jsonPath("$.parameters.item").value("AB1"))
                .andExpect(
                        jsonPath("$.parameters.warnings[0]")
                                .value("title line 1: Retry asked for by a reviewer"))
                .andExpect(
                        jsonPath("$.parameters.warnings[1]")
                                .value("Plan line 1: Built at the request of a reviewer."));
        assertThat(written).as("nothing written unconfirmed").isEmpty();

        send("PUT", "/issues/AB1/text", body + ", \"confirm\": true}").andExpect(status().isOk());
        assertThat(written).as("the confirmed text written").hasSize(1);
    }

    @Test
    void aStoryTextAddingADatedLineIsRefusedAndAWhoAskedLineIsWrittenOnlyConfirmed()
            throws Exception {
        // Harm: a story's prose carries history or who asked, which no write checked.
        datedTexts();
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"title\": \"Report of 2026-11-26\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(jsonPath("$.parameters.part").value("title"))
                .andExpect(jsonPath("$.parameters.line").value(1));
        send(
                        "PUT",
                        "/stories/ST1/text",
                        "{\"gain\": \"Faster since 2026-11-26.\\nKept warm.\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isOk());
        assertThat(written).as("only the unchanged dated line written").hasSize(1);

        final String body =
                "{\"test\": \"Open it, at the request of a reviewer.\", \"seen\": "
                        + Seens.of(current);
        send("PUT", "/stories/ST1/text", body + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"))
                .andExpect(
                        jsonPath("$.parameters.warnings[0]")
                                .value("The test line 1: Open it, at the request of a reviewer."));
        assertThat(written).as("nothing more written unconfirmed").hasSize(1);
        send("PUT", "/stories/ST1/text", body + ", \"confirm\": true}").andExpect(status().isOk());
        assertThat(written).as("the confirmed text written").hasSize(2);
    }

    @Test
    void aNewStoryWithADatedLineIsRefusedAndOneNamingWhoAskedIsMadeOnlyConfirmed()
            throws Exception {
        // Harm: a new story or issue carries history or who asked from its first save.
        final String dated =
                "{\"idea\": {\"story\": {\"title\": \"A story\", \"gain\": \"A gain.\","
                        + " \"test\": \"A test.\", \"priority\": \"High\"}, \"issues\":"
                        + " [{\"repository\": \"porelo-store\", \"title\": \"An issue\","
                        + " \"mustBeTrue\": \"It works since 2026-11-26.\", \"worker\":"
                        + " \"Agent\"}]}, \"seen\": "
                        + Seens.of(current)
                        + "}";
        send("POST", "/stories", dated)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.item").value("new"))
                .andExpect(jsonPath("$.parameters.part").value("What must be true"))
                .andExpect(jsonPath("$.parameters.text").value("It works since 2026-11-26."));

        final String asked =
                "{\"idea\": {\"story\": {\"title\": \"A story\", \"gain\": \"A gain"
                        + " asked for by a reviewer.\", \"test\": \"A test.\", \"priority\":"
                        + " \"High\"}, \"issues\": [{\"repository\": \"porelo-store\","
                        + " \"title\": \"An issue\", \"mustBeTrue\": \"It works.\","
                        + " \"worker\": \"Agent\"}]}, \"seen\": "
                        + Seens.of(current);
        send("POST", "/stories", asked + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"))
                .andExpect(jsonPath("$.parameters.item").value("new"))
                .andExpect(
                        jsonPath("$.parameters.warnings[0]")
                                .value(
                                        "What a user gains line 1: A gain asked for by a reviewer."));
        assertThat(written).as("nothing made").isEmpty();
        send("POST", "/stories", asked + ", \"confirm\": true}").andExpect(status().isCreated());
        assertThat(written).as("the confirmed story made").containsExactly("A story");
    }

    @Test
    void aStoryFromIssuesWithADatedTitleIsRefusedAndOneNamingWhoAskedIsMadeOnlyConfirmed()
            throws Exception {
        // Harm: a story over standing issues carries history or who asked in its own texts.
        send(
                        "POST",
                        "/stories",
                        "{\"story\": {\"title\": \"Cleanup of November 26\", \"gain\": \"A"
                                + " gain.\", \"test\": \"A test.\", \"priority\": \"High\"},"
                                + " \"existing\": [\"AB2\"], \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.part").value("title"))
                .andExpect(jsonPath("$.parameters.text").value("Cleanup of November 26"));
        final String asked =
                "{\"story\": {\"title\": \"Cleanup\", \"gain\": \"A gain.\", \"test\":"
                        + " \"Checked on behalf of Agent Planner.\", \"priority\": \"High\"},"
                        + " \"existing\": [\"AB2\"], \"seen\": "
                        + Seens.of(current);
        send("POST", "/stories", asked + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"));
        assertThat(written).as("nothing made").isEmpty();
        send("POST", "/stories", asked + ", \"confirm\": true}").andExpect(status().isCreated());
        assertThat(written).as("the confirmed story made").hasSize(1);
    }
}
