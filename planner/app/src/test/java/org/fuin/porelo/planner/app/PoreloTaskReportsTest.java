package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.core.TaskReports;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Porelo's reports of a task's name, read over porelod's socket and checked field by field. */
class PoreloTaskReportsTest {

    private static final String TASK = "porelo-uc-work";

    private static final String SECRET = "ghp_SECRET123";

    private static final String AT = "2026-11-25T07:43:09.209888029Z";

    private final FakePorelo porelo = new FakePorelo(true);

    private static byte[] recorded(final String name) throws IOException {
        try (InputStream in = PoreloTaskReportsTest.class.getResourceAsStream("/porelo/" + name)) {
            return Objects.requireNonNull(in, name).readAllBytes();
        }
    }

    private PoreloTaskReports reports() {
        return new PoreloTaskReports(porelo);
    }

    private String refusal(final long after) {
        final Unanswered refused =
                catchThrowableOfType(Unanswered.class, () -> reports().after(TASK, after));
        assertThat(refused).as("the answer refused").isNotNull();
        return refused.getMessage();
    }

    // Harm: a page as Porelo writes it, a text at its bound of tag characters among it, refused,
    // so no task's report is ever taken.
    @Test
    void recordedAnswersAreReadWithEveryValue() throws Exception {
        porelo.answer(new String(recorded("task-reports-more.json"), StandardCharsets.UTF_8));

        final TaskReports.Page page = reports().after(TASK, 0);

        assertThat(page.last()).isEqualTo(3);
        assertThat(page.more()).isTrue();
        assertThat(page.reports())
                .singleElement()
                .satisfies(
                        report -> {
                            assertThat(report.seq()).isEqualTo(1);
                            assertThat(report.kind()).isEqualTo("status");
                            assertThat(report.text().codePointCount(0, report.text().length()))
                                    .isEqualTo(65536);
                        });

        porelo.answer(new String(recorded("task-reports-empty.json"), StandardCharsets.UTF_8));
        assertThat(reports().after(TASK, 0)).isEqualTo(new TaskReports.Page(List.of(), 0, false));
    }

    // Harm: Porelo answers from another number than the mark.
    @Test
    void porelodIsAskedForTheTaskFromTheNumber() {
        porelo.answer("{\"reports\":[],\"last\":41,\"more\":false}");
        reports().after(TASK, 41);

        assertThat(porelo.asked)
                .as("the one call")
                .containsExactly(
                        new FakePorelo.Asked("Reports", Map.of("task", TASK, "after", 41L)));
    }

    // Harm: a name read as an option by Porelo, or a number it refuses, run at all.
    @Test
    void aNameThatIsNoTaskOrANumberBelowZeroIsRefusedBeforePoreloRuns() {
        for (final String name : List.of("--json", "", "a b", "../x")) {
            assertThat(catchThrowable(() -> reports().after(name, 0)))
                    .as("the name %s", name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(catchThrowable(() -> reports().after(TASK, -1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(porelo.asked).as("nothing asked").isEmpty();
    }

    // Harm: an answer that skips, repeats or forges reports taken, so an idea is saved twice or
    // lost; a refusal quotes a task's text.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"reports\":[],\"last\":0}",
                "{\"reports\":[{\"seq\":1,\"kind\":\"idea\",\"text\":\"secret\"}],\"last\":1,"
                        + "\"more\":false}",
                "{\"reports\":[{\"seq\":2,\"kind\":\"idea\",\"text\":\"secret\",\"at\":\""
                        + AT
                        + "\"},{\"seq\":1,\"kind\":\"idea\",\"text\":\"secret\",\"at\":\""
                        + AT
                        + "\"}],\"last\":2,\"more\":false}",
                "{\"reports\":[{\"seq\":3,\"kind\":\"idea\",\"text\":\"secret\",\"at\":\""
                        + AT
                        + "\"}],\"last\":2,\"more\":false}",
                "{\"reports\":[],\"last\":4,\"more\":true}",
                "{\"reports\":[],\"last\":5,\"more\":false}",
                "{\"reports\":[{\"seq\":1,\"kind\":\"idea\",\"text\":\"secret\",\"at\":"
                        + "\"2026-11-25T07:43:09+01:00\"}],\"last\":1,\"more\":false}",
                "{\"reports\":[{\"seq\":1,\"kind\":\"idea\",\"text\":\"secret\\ud800\",\"at\":\""
                        + AT
                        + "\"}],\"last\":1,\"more\":false}",
                "{\"reports\":[{\"seq\":1,\"kind\":\"idea\",\"text\":\"secret\\u202e\",\"at\":\""
                        + AT
                        + "\"}],\"last\":1,\"more\":false}",
                "{\"reports\":[{\"seq\":1.5,\"kind\":\"idea\",\"text\":\"secret\",\"at\":\""
                        + AT
                        + "\"}],\"last\":1,\"more\":false}",
                "{\"reports\":[{\"seq\":\"1\",\"kind\":\"idea\",\"text\":\"secret\",\"at\":\""
                        + AT
                        + "\"}],\"last\":1,\"more\":false}",
                "{\"reports\":[],\"last\":-1,\"more\":false}",
                "{\"reports\":[],\"last\":99999999999999999999,\"more\":false}",
                "{\"reports\":[],\"last\":0,\"more\":\"false\"}",
                "{\"reports\":{},\"last\":0,\"more\":false}"
            })
    void anAnswerThatBreaksTheContractFailsWithoutQuotingIt(final String text) {
        porelo.answer(text);

        assertThat(refusal(0)).doesNotContain("secret");
    }

    // Harm: Porelo answering from before the mark makes the planner take a report twice.
    @Test
    void aFirstReportNotAfterTheNumberAskedFails() {
        porelo.answer(
                "{\"reports\":[{\"seq\":5,\"kind\":\"status\",\"text\":\"t\",\"at\":\""
                        + AT
                        + "\"}],\"last\":5,\"more\":false}");

        assertThat(refusal(5)).contains("reports[0].seq");
        assertThat(reports().after(TASK, 4).through()).isEqualTo(5);
    }
}
