package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IdsTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "XY03",
                "XY03.2",
                "ST1",
                "porelo-planner#1",
                "porelo-ai.github.io#123456789",
                "NOMBA-123456",
                "a_b",
                "7",
                "ends-in-a-dot."
            })
    void anIdOfAnyTrackerIsTakenAsAStoryIdAndAnIssueId(final String id) {
        assertThat(Ids.issue(id)).as("the issue id passes unchanged").isEqualTo(id);
        assertThat(Ids.story(id)).as("the story id passes unchanged").isEqualTo(id);
        assertThat(Ids.isIssue(id)).as("the id is one").isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "../XY03",
                "XY03/..",
                "other/repo#12",
                "a..b#1",
                ".repo#1",
                "-XY03",
                "#1",
                "XY03\n",
                "repo #1",
                "repo#1 ",
                "repo\t#1",
                "re\u0000po#1",
                "a:b",
                "a@b",
                "a,b",
                "a=b",
                "\u00c4B-1",
                "https://host/repo#1"
            })
    void anIdThatCouldReachAnotherPathOrReadAsTwoIsRefused(final String id) {
        // Harm: an id reaches a file's name, an option and the keys the planner joins; one that
        // leaves its place reads or writes someone else's item.
        assertThat(Ids.isIssue(id)).as("'%s' is no id", id).isFalse();
        assertThatThrownBy(() -> Ids.issue(id))
                .as("'%s' is no issue id", id)
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Ids.story(id))
                .as("'%s' is no story id", id)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anIdIsTakenUpToItsLongestAndNoLonger() {
        // Harm: a longer id makes a file's name the disk refuses, so the work cannot start.
        assertThat(Ids.isIssue("a".repeat(Ids.MOST))).as("the longest").isTrue();
        assertThat(Ids.isIssue("a".repeat(Ids.MOST + 1))).as("one longer").isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"porelo-planner", "porelo-ai.github.io", "a"})
    void aRepositoryNameIsTaken(final String name) {
        assertThat(Ids.name(name)).as("a real repository name passes unchanged").isEqualTo(name);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "..",
                "a..b",
                "../x",
                "a/b",
                "-upload-pack=x",
                ".hidden",
                "Porelo",
                "user:secret@host",
                "a b",
                "a\u0000b"
            })
    void aNameThatCouldLeaveTheCacheOrReadAsAnOptionIsRefused(final String name) {
        // A name becomes a directory under the cache and an argument to git.
        assertThatThrownBy(() -> Ids.name(name))
                .as("'%s' is no name", name)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://user:secret@host/r.git", "ssh://git@host/secret"})
    void aRefusedNameIsNeverShown(final String name) {
        // What is passed as a name may be a clone URL, and its user info a password.
        assertThatThrownBy(() -> Ids.name(name))
                .as("the refusal does not repeat what it refused")
                .hasMessageNotContaining("secret")
                .hasMessageNotContaining("host");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " t1",
                "t1 ",
                "a b",
                "t`1",
                "t1\n## Forged",
                "t1\u2028x",
                "t1\u0085x",
                "t1\u202ex",
                "*t1*",
                "-t1",
            })
    void aTaskNameThatCouldBreakOrMarkUpALineOfAnIssueFileIsRefused(final String task) {
        // A task's name is written into a committed issue file; a break or a mark there forges a
        // line.
        assertThat(Ids.isTask(task)).as("'%s' is no task name", task).isFalse();
        assertThatThrownBy(() -> new NewIssue("porelo-other", "T", "W", null, Worker.AGENT, task))
                .as("no issue is made naming '%s'", task)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRefusedTaskNameIsNeverRepeated() {
        // A forged name repeated into a log or an answer reads there as the planner's own words.
        assertThatThrownBy(() -> Ids.task("t1\u202eclaimed\u2028line"))
                .as("the refusal does not repeat what it refused")
                .hasMessageNotContaining("claimed")
                .hasMessageNotContaining("\u202e")
                .hasMessageNotContaining("\u2028");
    }

    @ParameterizedTest
    @ValueSource(strings = {"t1", "porelo-planner-task_7.2", "A"})
    void aTaskNameOfPorelosShapeIsTaken(final String task) {
        assertThat(new NewIssue("porelo-other", "T", "W", null, Worker.AGENT, task).proposedBy())
                .as("a real task name passes unchanged")
                .isEqualTo(task);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"ghp secret0123456789", "https://user:secret@host/r#1", "XY\u001b[2Jsecret"})
    void aRefusedIdIsNeverShown(final String id) {
        // Harm: what a caller passed as an id may be a token, and a refusal reaches a log and an
        // answer.
        assertThatThrownBy(() -> Ids.issue(id))
                .as("the issue id's refusal does not repeat what it refused")
                .hasMessageNotContaining("secret")
                .hasMessageNotContaining("\u001b");
        assertThatThrownBy(() -> Ids.story(id))
                .as("the story id's refusal does not repeat what it refused")
                .hasMessageNotContaining("secret");
    }
}
