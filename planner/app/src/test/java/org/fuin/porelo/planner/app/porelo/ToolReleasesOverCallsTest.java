package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** How Porelo is asked whether a project releases a role's tools, and its answer read. */
class ToolReleasesOverCallsTest {

    private static ToolReleases.Answer judged(
            final String version, final Function<String, Map<String, Object>> canStart) {
        return new ToolReleasesOverCalls(
                        new FakeCalls(
                                method ->
                                        method.equals("Info")
                                                ? Tools.info(version)
                                                : canStart.apply(method)))
                .judged("example", Tools.NAMED);
    }

    // Harm: Porelo judges other tools than the start will name, or a repository nobody chose.
    @Test
    void theProjectAndExactlyTheRolesToolsAreAsked() {
        final Map<String, Object> asked = new java.util.concurrent.ConcurrentHashMap<>();
        final ScriptedPorelo calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        asked.put(method, parameters);
                        return method.equals("Info")
                                ? Tools.info("1.3")
                                : Map.of("ready", true, "outcome", "READY");
                    }
                };

        assertThat(new ToolReleasesOverCalls(calls).judged("example", Tools.NAMED))
                .isEqualTo(new ToolReleases.Answer.Released());
        assertThat(asked.get("CanStart"))
                .isEqualTo(Map.of("project", "example", "toolGrants", Tools.SENT));
    }

    // Harm: the person is told a wrong server or half an entry, and releases something else.
    @ParameterizedTest
    @CsvSource({
        "serverNotListed, tracker, tracker,",
        "toolNotReleased, tracker tools getStory, tracker, tools getStory",
        "toolNotReleased, tracker resources.names a b, tracker, resources.names a b",
    })
    void whatIsNotReleasedIsNamedByItsServerAndTheWholeEntry(
            final String rule, final String detail, final String server, final String entry) {
        assertThat(
                        judged(
                                "1.3",
                                method -> {
                                    throw ScriptedPorelo.refusal(
                                            method,
                                            "StartRuleBroken",
                                            Map.of("rule", rule, "detail", detail));
                                }))
                .isEqualTo(new ToolReleases.Answer.NotReleased(server, entry));
    }

    // Harm: work is refused as if its tools were not released, since a credential is missing or no
    // repository was named, both of which come after the tools.
    @ParameterizedTest
    @ValueSource(strings = {"CREDENTIAL_MISSING", "NO_REPOSITORY_CHOSEN", "VAULT_LOCKED"})
    void whatElseStandsAgainstAStartIsNotJudgedHere(final String outcome) {
        assertThat(judged("1.3", method -> Map.of("ready", false, "outcome", outcome)))
                .isEqualTo(new ToolReleases.Answer.Released());
    }

    // Harm: a file nobody could read, another error or a broken connection is taken for a yes.
    @Test
    void whatPoreloDidNotJudgeIsNeverAYes() {
        final Map<String, Function<String, Map<String, Object>>> unjudged =
                new java.util.LinkedHashMap<>();
        unjudged.put(
                "no project file",
                method ->
                        method.equals("Info")
                                ? Tools.info("1.3")
                                : Map.of("ready", false, "outcome", "NO_PROJECT_FILE"));
        unjudged.put(
                "a host file that cannot be read, answered before anything else",
                method ->
                        method.equals("Info")
                                ? Tools.info("1.3")
                                : Map.of("ready", false, "outcome", "HOST_UNREAD"));
        unjudged.put(
                "another rule",
                method -> {
                    if (method.equals("Info")) {
                        return Tools.info("1.3");
                    }
                    throw ScriptedPorelo.refusal(
                            method,
                            "StartRuleBroken",
                            Map.of("rule", "another", "detail", "echo marker"));
                });
        unjudged.put(
                "no answer of CanStart",
                method -> {
                    if (method.equals("Info")) {
                        return Tools.info("1.3");
                    }
                    throw new TaskRecords.Unanswered("echo marker");
                });
        unjudged.put(
                "no answer at all",
                method -> {
                    throw new TaskRecords.Unanswered("echo marker");
                });
        unjudged.put("no such contract", method -> Map.of("outcome", "READY"));
        unjudged.put(
                "an error of Info",
                method -> {
                    if (method.equals("Info")) {
                        throw ScriptedPorelo.refusal(method, "Unavailable", Map.of());
                    }
                    return Map.of("outcome", "READY");
                });

        unjudged.forEach(
                (what, answers) ->
                        assertThat(
                                        new ToolReleasesOverCalls(new FakeCalls(answers))
                                                .judged("example", Tools.NAMED))
                                .as(what)
                                .isInstanceOf(ToolReleases.Answer.NotJudged.class));
    }

    // Harm: an older Porelo drops the tools and answers that work can start, which is taken for a
    // yes though nothing was judged.
    @ParameterizedTest
    @CsvSource({
        "1.2, false",
        "0.9, false",
        "1, false",
        "one.three, false",
        "1.3, true",
        "1.10, true",
        "2.0, true",
    })
    void onlyAPoreloWhoseContractKnowsToolsIsBelieved(final String version, final boolean judges) {
        assertThat(judged(version, method -> Map.of("ready", true, "outcome", "READY")))
                .isInstanceOf(
                        judges
                                ? ToolReleases.Answer.Released.class
                                : ToolReleases.Answer.NotJudged.class);
    }
}
