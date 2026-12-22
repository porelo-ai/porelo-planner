package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.junit.jupiter.api.Test;

class ProjectsOverCallsTest {

    private final List<String> methods = new ArrayList<>();
    private Map<String, Object> answer = Map.of("projects", List.of());

    private final PoreloCalls calls =
            new ScriptedPorelo() {
                @Override
                public Map<String, Object> call(
                        final String method,
                        final Map<String, Object> parameters,
                        final Duration limit) {
                    methods.add(method);
                    return answer;
                }

                @Override
                public void follow(
                        final String method,
                        final Map<String, Object> parameters,
                        final Predicate<Map<String, Object>> reply) {
                    methods.add(method);
                    reply.test(answer);
                }
            };

    private final ProjectsOverCalls projects = new ProjectsOverCalls(calls);

    private static Map<String, Object> row(
            final String name, final Object host, final Object here) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        if (host != null) {
            row.put("host", host);
        }
        row.put("hostedHere", here);
        row.put(
                "repositories",
                List.of(
                        Map.of("name", "other", "own", false, "upstream", "https://x/other"),
                        Map.of("name", name, "own", true, "upstream", "https://x/" + name)));
        return row;
    }

    @Test
    void a_host_that_is_absent_is_unknown_and_an_empty_one_is_none_never_confused() {
        answer =
                Map.of(
                        "projects",
                        List.of(
                                row("a", null, false),
                                row("b", "", false),
                                row("c", "box", false)));

        assertThat(projects.list())
                .as("absent, empty and named are three states")
                .extracting(PoreloProject::host)
                .containsExactly(new Host.Unknown(), new Host.None(), new Host.Named("box"));
        assertThat(methods).as("the list is one call").containsExactly("Projects");
    }

    @Test
    void the_own_repository_is_the_one_marked_own_and_hosted_here_is_read_as_given() {
        answer = Map.of("projects", List.of(row("a", "", true)));

        assertThat(projects.list())
                .as("the clone URL is the own repository's upstream")
                .containsExactly(new PoreloProject("a", new Host.None(), true, "https://x/a"));
    }

    @Test
    void a_row_without_hosted_here_is_no_answer_since_the_planner_would_guess() {
        answer = Map.of("projects", List.of(row("a", "", null)));

        assertThatThrownBy(projects::list)
                .as("a row the contract requires a field of, without it")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }

    @Test
    void an_answer_without_projects_is_no_answer() {
        answer = Map.of("projects", "none");

        assertThatThrownBy(projects::list)
                .as("no list is not an empty list")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }

    @Test
    void the_watch_hands_each_whole_list_of_the_stream_to_the_taker() {
        answer = Map.of("projects", List.of(row("a", "", true)));
        final List<List<PoreloProject>> seen = new ArrayList<>();

        projects.watch(
                list -> {
                    seen.add(list);
                    return false;
                });

        assertThat(methods).as("the stream is WatchProjects").containsExactly("WatchProjects");
        assertThat(seen).as("one list").hasSize(1);
    }

    @Test
    void a_blank_host_is_no_answer_not_a_crash() {
        answer = Map.of("projects", List.of(row("a", "  ", false)));

        assertThatThrownBy(projects::list)
                .as("a host of spaces names no host and is read as an answer porelod cannot give")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }
}
