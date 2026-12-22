package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/** A save the tracker limited is answered Busy with the time the planner sends it itself. */
class BusyUntilTest {

    /** When the planner sends the save the calls below answer for. */
    private static final Instant UNTIL = Instant.now().plus(Duration.ofSeconds(90));

    /** Calls answered Busy, with and without the time. */
    @Controller
    @ResponseBody
    static class Busy {

        @PutMapping("/projects/{project}/limited")
        String limited(@PathVariable("project") final String project) {
            throw new StoreException.Busy("porelo-store", UNTIL);
        }

        @PutMapping("/projects/{project}/busy")
        String busy(@PathVariable("project") final String project) {
            throw new StoreException.Busy("porelo-store");
        }
    }

    private final MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new Busy())
                    .setMessageConverters(AnswerMvc.converters())
                    .setControllerAdvice(
                            new Problems(
                                    TestProjects.of(
                                                    (project, repository, branch) -> {
                                                        throw new UnsupportedOperationException(
                                                                "No store here.");
                                                    })
                                            .tracker()))
                    .build();

    @Test
    void aSaveTheTrackerLimitedIsBusyUntilTheTimeThePlannerSendsIt() throws Exception {
        // Harm: the window told only to try again, so it sends the save a second time beside the
        // one the planner sends itself, or the person never learns when the save is made.
        final String until = UNTIL.truncatedTo(ChronoUnit.SECONDS).toString();
        final String retryAfter =
                mvc.perform(put("/projects/alpha/limited"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.title").value("Busy"))
                        .andExpect(jsonPath("$.parameters.repository").value("porelo-store"))
                        .andExpect(jsonPath("$.parameters.until").value(until))
                        .andExpect(
                                jsonPath("$.detail")
                                        .value(
                                                "The tracker limited this save; the planner sends"
                                                        + " it again after "
                                                        + until
                                                        + "."))
                        .andReturn()
                        .getResponse()
                        .getHeader("Retry-After");

        assertThat(Long.parseLong(String.valueOf(retryAfter)))
                .as("the whole seconds until then")
                .isBetween(80L, 91L);
    }

    @Test
    void aProjectBusyWithAnotherSaveNamesNoTimeAndNoWait() throws Exception {
        // Harm: a plain busy project told as a save the planner sends itself, so the window
        // never sends it again.
        mvc.perform(put("/projects/alpha/busy"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.parameters.until").doesNotExist())
                .andExpect(header().doesNotExist("Retry-After"));
    }
}
