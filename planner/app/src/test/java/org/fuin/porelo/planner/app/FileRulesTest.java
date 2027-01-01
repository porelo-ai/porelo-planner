package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** A project's work rules as its default branch's file gives them. */
class FileRulesTest {

    private static final List<String> REPOSITORIES = List.of("alpha");

    private static final String FILE =
            """
            roles:
              author: {end: push, workspace: own, rights: [push, reply]}
            work:
              Building:
                from: [Backlog]
                done: Review
                per: repository
                role: author
                modes: [AGENT]
                order: Build {issues} of {story}.
                models: {codex: model-a}
            """;

    private final AtomicReference<DefaultFile> file = new AtomicReference<>(read(FILE));

    private final FileRules rules = new FileRules(file::get);

    @Test
    void anEditedFileGivesItsRulesAtTheNextAskAndAnUnchangedOneTheSame() {
        // Harm: work goes on by the rules of the planner's start, whatever a person let in since.
        final Work first = rules.current();
        file.set(read(FILE));
        assertThat(rules.current()).as("read again unchanged").isSameAs(first);

        file.set(read(FILE.replace("model-a", "model-b")));

        assertThat(rules.current().rules().get("Building").models())
                .as("the model the edit names")
                .containsEntry("codex", "model-b");
    }

    @Test
    void aDefaultBranchThatCannotBeReadIsAFaultAndLeavesNoRuleUntilItCan() {
        // Harm: work starts by rules nobody could read, or the planner's own in their place.
        file.set(new DefaultFile(REPOSITORIES, null, "the remote names no default branch", true));

        assertThat(rules.current().rules()).as("no rule").isEmpty();
        assertThat(rules.current().faults())
                .as("the file, the branch and why")
                .singleElement()
                .asString()
                .contains(
                        "stories/work.yml", "default branch", "the remote names no default branch");

        file.set(read(FILE));
        assertThat(rules.current().faults()).as("the fault gone once read").isEmpty();
        assertThat(rules.current().rules()).as("the rules back").containsOnlyKeys("Building");
    }

    @Test
    void aDefaultBranchNotCheckedWhileTheVaultIsLockedIsSaid() {
        // Harm: a start by rules the default branch may have changed since, with no word of it.
        file.set(new DefaultFile(REPOSITORIES, FILE, null, false));
        assertThat(rules.current().faults()).as("read").containsExactly(FileRules.UNCHECKED);

        file.set(new DefaultFile(REPOSITORIES, null, "never fetched", false));
        assertThat(rules.current().faults())
                .as("never fetched")
                .containsExactly(FileRules.UNCHECKED);
    }

    @Test
    void theDeputysRulesStayWhileTheVaultIsLocked() {
        // Harm: with a locked vault a plan's deputy gets a retry its project forbids.
        file.set(new DefaultFile(REPOSITORIES, FILE + "deputy: {retries: 0}\n", null, false));
        assertThat(rules.current().deputy().retries()).isZero();
    }

    @Test
    void theWatchsRulesStayWhileTheVaultIsLocked() {
        // Harm: with a locked vault a task is stopped before the factor its project gives.
        file.set(new DefaultFile(REPOSITORIES, FILE + "watch: {factor: 7}\n", null, false));
        assertThat(rules.current().watch().factor()).isEqualTo(7);
    }

    @Test
    void theWordsOfAPreAnalysisStayWhileTheVaultIsLocked() {
        // Harm: with a locked vault the assistant is asked something else than the project decided.
        file.set(
                new DefaultFile(
                        REPOSITORIES,
                        FILE + "pre-analysis-words: Talk of {story}.\n",
                        null,
                        false));
        assertThat(rules.current().preAnalysisWords()).isEqualTo("Talk of {story}.");
    }

    @Test
    void aProjectWithoutTheFileTakesTheRulesThePlannerCarriesWithoutAFault() {
        // Harm: a project that never wrote the file can start no work.
        file.set(new DefaultFile(REPOSITORIES, null, null, true));

        assertThat(rules.current().faults()).as("no fault").isEmpty();
        assertThat(rules.current().rules()).as("the carried rules").containsKey("Implementing");
        // Harm: a reader judges main, since a read-only workspace holds no landed work.
        assertThat(rules.current().rules().get("Reading").role())
                .as("its reader fetches the landed work and may not push")
                .isEqualTo(Roles.READER);
    }

    @Test
    void aStateMarkedWorkingWithoutARuleGetsNoWarning() {
        // Harm: a project is called faulty for a state a person works in by hand.
        final Workflow workflow =
                new Workflow(
                                List.of("Backlog", "Building", "By hand", "Review"),
                                List.of(),
                                List.of())
                        .marked(List.of("Building", "By hand"), "Review");

        final var answer = WorkViews.workRules(workflow, rules.current());

        assertThat(answer.faults()).as("nothing said of it").isEmpty();
        assertThat(answer.rules()).as("the one rule").hasSize(1);
        assertThat(BoardAnswers.kind(workflow, "By hand")).as("its kind").isEqualTo("WORKING");
    }

    private static DefaultFile read(final String text) {
        return new DefaultFile(REPOSITORIES, text, null, true);
    }
}
