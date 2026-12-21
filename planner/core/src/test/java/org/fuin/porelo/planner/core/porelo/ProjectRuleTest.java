package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.fuin.porelo.planner.core.porelo.ProjectRule.Standing;
import org.junit.jupiter.api.Test;

class ProjectRuleTest {

    private final List<String> told = new ArrayList<>();
    private final ProjectRule rule =
            new ProjectRule(
                    new ProjectRule.Plans() {
                        @Override
                        public void plan(
                                final String name,
                                final String repository,
                                final boolean hostedHere) {
                            told.add("plan " + name + " " + repository);
                        }

                        @Override
                        public void hosted(final String name, final boolean hostedHere) {
                            told.add("hosted " + name + " " + hostedHere);
                        }

                        @Override
                        public void drop(final String name) {
                            told.add("drop " + name);
                        }
                    });

    private static PoreloProject project(
            final String name, final Host host, final boolean here, final String repository) {
        return new PoreloProject(name, host, here, repository);
    }

    @Test
    void the_rule_has_not_answered_until_porelo_lists_even_an_empty_list() {
        assertThat(rule.answered()).as("nothing was listed yet").isFalse();

        rule.apply(List.of());

        assertThat(rule.answered()).as("an empty list is Porelo's answer").isTrue();
    }

    @Test
    void a_project_this_machine_hosts_is_planned_whatever_host_name_the_list_gives() {
        final List<Standing> standing =
                rule.apply(List.of(project("a", new Host.Named("box"), true, "https://x/a")));

        assertThat(standing)
                .as("hostedHere alone decides that this machine plans it")
                .containsExactly(new Standing.Planned("a", "https://x/a", true));
        assertThat(told).as("it is planned").containsExactly("plan a https://x/a");
    }

    @Test
    void a_project_another_host_carries_is_left_out_and_names_that_host() {
        final List<Standing> standing =
                rule.apply(List.of(project("a", new Host.Named("box"), false, "https://x/a")));

        assertThat(standing)
                .as("elsewhere, with the host's name")
                .containsExactly(new Standing.Elsewhere("a", "box"));
        assertThat(told).as("nothing is planned").isEmpty();
    }

    @Test
    void a_project_with_no_host_is_planned_here() {
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));

        assertThat(told)
                .as("no host carries it, so this machine does")
                .containsExactly("plan a https://x/a");
    }

    @Test
    void a_project_whose_host_is_not_said_yet_is_not_planned_until_it_is() {
        final List<Standing> first =
                rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a")));
        assertThat(first).as("unknown").containsExactly(new Standing.Unknown("a"));
        assertThat(told).as("not planned meanwhile").isEmpty();

        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));
        assertThat(told).as("planned once Porelo says").containsExactly("plan a https://x/a");
    }

    @Test
    void a_list_again_plans_nothing_twice() {
        final List<PoreloProject> list =
                List.of(project("a", new Host.None(), true, "https://x/a"));
        rule.apply(list);
        rule.apply(list);

        assertThat(told).as("the same list changes nothing").containsExactly("plan a https://x/a");
    }

    @Test
    void a_project_that_leaves_the_list_or_moves_to_a_host_is_dropped() {
        rule.apply(
                List.of(
                        project("a", new Host.None(), true, "https://x/a"),
                        project("b", new Host.None(), true, "https://x/b")));
        told.clear();
        rule.apply(List.of(project("a", new Host.Named("box"), false, "https://x/a")));

        assertThat(told)
                .as("a is dropped as a host carries it, b as it is no longer listed")
                .containsExactlyInAnyOrder("drop a", "drop b");
    }

    @Test
    void a_changed_repository_drops_the_project_and_plans_it_anew() {
        rule.apply(List.of(project("a", new Host.None(), true, "https://x/a")));
        told.clear();
        rule.apply(List.of(project("a", new Host.None(), true, "https://x/other")));

        assertThat(told)
                .as("the old repository goes before the new one is planned")
                .containsExactly("drop a", "plan a https://x/other");
    }

    @Test
    void the_standings_are_those_of_the_last_list() {
        rule.apply(List.of(project("a", new Host.None(), true, "https://x/a")));
        rule.apply(List.of());

        assertThat(rule.standings()).as("an empty list leaves none").isEmpty();
    }

    @Test
    void an_absent_host_keeps_a_project_planned_so_a_passing_unreadable_list_closes_nothing() {
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));
        told.clear();

        final List<Standing> standing =
                rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a")));

        assertThat(standing)
                .as("the last decision stands")
                .containsExactly(new Standing.Planned("a", "https://x/a", false));
        assertThat(told).as("nothing is dropped or planned again").isEmpty();
    }

    @Test
    void an_absent_host_keeps_a_project_elsewhere_with_the_host_last_named() {
        rule.apply(List.of(project("a", new Host.Named("box"), false, "https://x/a")));

        final List<Standing> standing =
                rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a")));

        assertThat(standing)
                .as("the host last named stays")
                .containsExactly(new Standing.Elsewhere("a", "box"));
        assertThat(told).as("nothing is planned").isEmpty();
    }

    @Test
    void an_absent_host_after_an_unknown_one_stays_unknown() {
        rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a")));

        assertThat(rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a"))))
                .as("still no decision")
                .containsExactly(new Standing.Unknown("a"));
        assertThat(told).as("not planned").isEmpty();
    }

    @Test
    void a_planned_project_with_an_absent_host_follows_its_changed_repository() {
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));
        told.clear();

        rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/other")));

        assertThat(told)
                .as("the repository Porelo names now is the one planned")
                .containsExactly("drop a", "plan a https://x/other");
    }

    @Test
    void the_host_named_default_is_none_and_the_project_is_planned_here() {
        final List<Standing> standing =
                rule.apply(List.of(project("a", new Host.Named("default"), false, "https://x/a")));

        assertThat(standing)
                .as("default names no host that carries it")
                .containsExactly(new Standing.Planned("a", "https://x/a", false));
        assertThat(told).as("planned").containsExactly("plan a https://x/a");
    }

    @Test
    void a_project_this_machine_comes_to_host_is_told_so_and_neither_dropped_nor_planned_again() {
        // Harm: the forge its running plan needs is taken out, or its board closes for a change of
        // its host alone.
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));
        told.clear();

        rule.apply(List.of(project("a", new Host.None(), true, "https://x/a")));
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));

        assertThat(told)
                .as("each change is told once, and nothing is opened anew")
                .containsExactly("hosted a true", "hosted a false");
    }

    @Test
    void a_project_listed_without_a_repository_is_not_planned_whatever_its_host_or_name() {
        final List<Standing> standing =
                rule.apply(
                        List.of(
                                project("default", new Host.None(), false, ""),
                                project("a", new Host.Named("default"), false, " "),
                                project("b", new Host.None(), true, "")));

        assertThat(standing)
                .as("each needs a repository, the one named default as well")
                .containsExactly(
                        new Standing.NoRepository("default"),
                        new Standing.NoRepository("a"),
                        new Standing.NoRepository("b"));
        assertThat(told).as("none is planned, so none is opened or tried again").isEmpty();
    }

    @Test
    void a_project_named_default_with_a_repository_is_planned_like_any_other() {
        final List<Standing> standing =
                rule.apply(
                        List.of(
                                project("default", new Host.None(), false, "https://x/default"),
                                project("x", new Host.None(), false, "https://x/x")));

        assertThat(standing)
                .as("the name makes no exception")
                .containsExactly(
                        new Standing.Planned("default", "https://x/default", false),
                        new Standing.Planned("x", "https://x/x", false));
        assertThat(told).containsExactly("plan default https://x/default", "plan x https://x/x");
    }

    @Test
    void a_project_whose_repository_goes_is_dropped_and_planned_again_once_it_comes_back() {
        rule.apply(List.of(project("a", new Host.None(), false, "https://x/a")));

        assertThat(rule.apply(List.of(project("a", new Host.None(), false, ""))))
                .as("no longer planned")
                .containsExactly(new Standing.NoRepository("a"));
        assertThat(rule.apply(List.of(project("a", new Host.Unknown(), false, "https://x/a"))))
                .as("an absent host keeps the decision to plan it here")
                .containsExactly(new Standing.Planned("a", "https://x/a", false));
        assertThat(told).containsExactly("plan a https://x/a", "drop a", "plan a https://x/a");
    }
}
