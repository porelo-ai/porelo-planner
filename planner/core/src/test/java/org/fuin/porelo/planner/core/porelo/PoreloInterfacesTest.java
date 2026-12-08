package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.junit.jupiter.api.Test;

class PoreloInterfacesTest {

    @Test
    void a_hold_that_cannot_be_read_blocks_starts_like_one_that_stands() {
        assertThat(new StartsHolds.Held.NotReadable().blocksStarts())
                .as("an unreadable answer must never let a start through")
                .isTrue();
        assertThat(new StartsHolds.Held.None().blocksStarts())
                .as("no hold lets starts go on")
                .isFalse();
    }

    @Test
    void an_empty_list_of_holds_is_refused_since_it_is_none() {
        assertThatThrownBy(() -> new StartsHolds.Held.Standing(List.of()))
                .as("none is its own state")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_host_with_a_blank_name_is_refused_so_none_is_never_an_empty_name() {
        assertThatThrownBy(() -> new Host.Named(" "))
                .as("a blank name would read as none")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_fake_gives_its_scripted_answers_in_order_then_its_fallback_and_records_calls() {
        final FakeTaskStops stops = new FakeTaskStops();
        stops.script().then(new TaskStops.Outcome.Stopped());

        assertThat(stops.stop("p", "c1"))
                .as("the scripted answer comes first")
                .isInstanceOf(TaskStops.Outcome.Stopped.class);
        assertThat(stops.stop("p", "c2"))
                .as("then the fallback, no answer")
                .isInstanceOf(TaskStops.Outcome.NoAnswer.class);
        assertThat(stops.script().calls())
                .as("every call is recorded in order")
                .containsExactly(List.of("p", "c1"), List.of("p", "c2"));
    }

    @Test
    void a_result_hands_a_copy_of_its_bytes() {
        final byte[] given = {1, 2};
        final TaskResults.Result.Handed handed = new TaskResults.Result.Handed(given);
        given[0] = 9;
        handed.bytes()[1] = 9;

        assertThat(handed.bytes())
                .as("neither side can change what was handed")
                .containsExactly(1, 2);
    }

    @Test
    void the_project_fake_pushes_each_change_to_a_watcher_until_it_stops() {
        final FakePoreloProjects projects = new FakePoreloProjects();
        final List<List<PoreloProject>> seen = new ArrayList<>();
        projects.watch(
                list -> {
                    seen.add(list);
                    return seen.size() < 2;
                });
        projects.set(List.of(new PoreloProject("a", new Host.None(), true)));
        projects.set(List.of());

        assertThat(seen).as("the current list, then one change").hasSize(2);
        assertThat(projects.watchers()).as("a watcher that answered false is dropped").isZero();
    }

    @Test
    void the_project_fake_throws_unanswered_when_it_does_not_answer() {
        final FakePoreloProjects projects = new FakePoreloProjects();
        projects.answering(false);

        assertThatThrownBy(projects::list)
                .as("a read with no answer is Unanswered")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }
}
