package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/** Guards the release consumer's selection and refusal contract through HTTP. */
class FinishedStoriesHttpTest {

    /** The endpoint used by release consumers. */
    private static final String PATH = "/projects/project/stories/finished";

    /** Reads exactly the JSON a consumer receives. */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The scenario's store failure, kept behind the real store wrapper. */
    private @Nullable RuntimeException failure;

    /** One immutable board per scenario. */
    private Board board;

    /** The real controller, advice and access filter without a listening socket. */
    private MockMvc mvc;

    /** A credential independent of the workstation. */
    private final AccessToken token = AccessToken.random();

    /** Serves a store with deliberately misleading states and completion times. */
    @BeforeEach
    void serveTheReleaseThroughTheExistingBoardController() {
        board =
                new Board(
                        new Revision("release@1"),
                        new Workflow(
                                List.of("Backlog", "Done", "Rejected"),
                                List.of(),
                                List.of("Done", "Rejected")),
                        List.of(
                                story("ST9", "Done", "2026-01-04T12:00:00Z", true),
                                story("ST2", "Done", "2026-01-03T00:00:00Z", false),
                                story("ST1", "Done", "2026-01-02T23:59:59.999999999Z", true),
                                story("ST3", "Backlog", "2026-01-05T00:00:00Z", true),
                                story("ST4", "Rejected", "2026-01-05T00:00:00Z", true)),
                        List.of(),
                        new Work(Map.of(), List.of()));
        final PlanningStore store =
                new PlanningStore() {
                    /** Keeps an unavailable store from appearing as an empty release. */
                    @Override
                    public Board board() {
                        if (failure != null) {
                            throw failure;
                        }
                        return board;
                    }

                    /** Reads have no side effects in this fixture. */
                    @Override
                    public Board refresh() {
                        return board();
                    }
                };
        final Projects projects = new Projects((project, repository, branch) -> store);
        projects.put("project", "https://example.org/project.git", null);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects,
                                        new ChangesRegistry(
                                                projects,
                                                java.time.Duration.ofHours(1),
                                                java.util.concurrent.Executors
                                                        .newSingleThreadScheduledExecutor())))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new AccessFilter(token))
                        .build();
    }

    /** Release notes must contain only current completions beyond the excluded day. */
    @Test
    void theReleaseContainsOnlyCurrentCompletionsAfterTheWholeUtcDay() throws Exception {
        final MockHttpServletResponse response = call("2026-01-02");
        assertThat(response.getStatus()).as("the finished collection exists").isEqualTo(200);
        final var rows = JSON.readTree(response.getContentAsString());
        assertThat(rows.isArray()).as("the release is a JSON array").isTrue();
        assertThat(rows.size())
                .as("same-day, reopened and not-planned stories are excluded")
                .isEqualTo(2);
        assertThat(rows.get(0).propertyNames())
                .as("the public release fields")
                .containsExactlyInAnyOrder("id", "title", "link", "closedAt");
        assertThat(rows.get(0).get("id").asString())
                .as("earliest completion first")
                .isEqualTo("ST2");
        assertThat(rows.get(0).get("title").asString())
                .as("the story title")
                .isEqualTo("Story ST2");
        assertThat(rows.get(0).get("link").isNull()).as("an unknown link stays null").isTrue();
        assertThat(rows.get(0).get("closedAt").asString())
                .as("next midnight is included")
                .isEqualTo("2026-01-03T00:00:00Z");
        assertThat(rows.get(1).get("id").asString())
                .as("later completion follows")
                .isEqualTo("ST9");
        assertThat(rows.get(1).get("link").asString())
                .as("known links survive")
                .isEqualTo("https://example.org/ST9");
    }

    /** An empty release is a successful selection, not an unsupported-store refusal. */
    @Test
    void aKnownHistoryWithoutMatchingCompletionsIsAnEmptyArray() throws Exception {
        final var response = call("9999-12-31");
        assertThat(response.getStatus()).as("a known empty release succeeds").isEqualTo(200);
        final var rows = JSON.readTree(response.getContentAsString());
        assertThat(rows.isArray()).as("the empty response keeps its collection shape").isTrue();
        assertThat(rows.size()).as("no completion follows this day").isZero();
    }

    /** Invalid dates must not broaden a release selection. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "2026-02-30",
                "2026-1-02",
                "2026-01-02T00:00:00Z",
                " 2026-01-02",
                "+2026-01-02"
            })
    void anInvalidAfterDayIsAProblem(final String after) throws Exception {
        final MockHttpServletResponse response = call(after);
        assertThat(response.getStatus()).as("invalid day is refused").isEqualTo(400);
        assertThat(JSON.readTree(response.getContentAsString()).get("type").asString())
                .as("the caller can identify the repair")
                .isEqualTo("urn:porelo-planner:InvalidAfter");
    }

    /** A missing or ambiguous cut must never default to all history. */
    @Test
    void missingAndRepeatedDaysAreRefused() throws Exception {
        for (final String[] days :
                List.of(new String[0], new String[] {"2026-01-02", "2026-01-03"})) {
            final var request = get(PATH).with(Signing.mvc(token.text()));
            if (days.length > 0) {
                request.param("after", days);
            }
            final var response = mvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).as("exactly one day is required").isEqualTo(400);
            assertThat(JSON.readTree(response.getContentAsString()).get("type").asString())
                    .as("the documented refusal")
                    .isEqualTo("urn:porelo-planner:InvalidAfter");
        }
    }

    /** An unsupported query and a failed source must not look like an empty release. */
    @Test
    void unsupportedAndUnavailableStoresKeepTheirDistinctFailures() throws Exception {
        failure = new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
        final var unsupported = call("2026-01-02");
        assertThat(unsupported.getStatus()).as("unknown completion history").isEqualTo(501);
        assertThat(JSON.readTree(unsupported.getContentAsString()).get("type").asString())
                .as("unsupported history is explicit")
                .isEqualTo("urn:porelo-planner:NotOffered");
        failure = new StoreException.Unreachable("project", "The source is unavailable.");
        assertThat(call("2026-01-02").getStatus()).as("source failure is preserved").isEqualTo(504);
    }

    /** Routes must retain the normal project lookup and access checks. */
    @Test
    void missingProjectsAndMissingCredentialsAreRefused() throws Exception {
        assertThat(
                        mvc.perform(
                                        get("/projects/missing/stories/finished")
                                                .param("after", "2026-01-02")
                                                .with(Signing.mvc(token.text())))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .as("an unknown project")
                .isEqualTo(404);
        assertThat(
                        mvc.perform(get(PATH).param("after", "2026-01-02"))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .as("release history uses the access filter")
                .isEqualTo(401);
    }

    /** Calls the endpoint with the project's access token. */
    private MockHttpServletResponse call(final String after) throws Exception {
        return mvc.perform(get(PATH).param("after", after).with(Signing.mvc(token.text())))
                .andReturn()
                .getResponse();
    }

    /** Builds a story whose old completion time can survive a misleading current state. */
    private static Story story(
            final String id, final String state, final String at, final boolean linked) {
        return new Story(
                id,
                "Story " + id,
                state,
                true,
                "High",
                null,
                List.of(),
                "",
                linked ? URI.create("https://example.org/" + id) : null,
                true,
                Instant.parse(at),
                List.of());
    }
}
