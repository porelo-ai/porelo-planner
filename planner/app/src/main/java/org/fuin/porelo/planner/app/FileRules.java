package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.store.DefaultFile;
import org.jspecify.annotations.Nullable;

/**
 * The work rules of a project as its own repository's default branch holds them, read anew whenever
 * the project's files are. A file that cannot be read is a fault of the rules: the project and its
 * board stand without them, and no work starts.
 */
final class FileRules implements ProjectRules {

    private final Supplier<@Nullable DefaultFile> file;

    private volatile @Nullable Read read;

    /**
     * Holds a project's rules.
     *
     * @param file answers {@value WorkReader#FILE} as it was last read
     */
    FileRules(final Supplier<@Nullable DefaultFile> file) {
        this.file = file;
    }

    /** The rules of one read of the file. */
    private record Read(DefaultFile file, Work work) {}

    @Override
    public Work current() {
        final @Nullable DefaultFile now = file.get();
        if (now == null) {
            return NONE.current();
        }
        final @Nullable Read before = read;
        if (before != null && before.file().equals(now)) {
            return before.work();
        }
        final Work work = of(now);
        read = new Read(now, work);
        return work;
    }

    /** The rules a read of the file gives, its failure among their faults. */
    static Work of(final DefaultFile file) {
        if (file.failure() != null) {
            return new Work(
                    Map.of(),
                    List.of(
                            file.checked()
                                    ? WorkReader.FILE
                                            + " could not be read from the default branch, so no"
                                            + " work can be started yet: "
                                            + file.failure()
                                    : UNCHECKED));
        }
        final Work work =
                WorkReader.read(file.text() == null ? CARRIED : file.text(), file.repositories());
        if (file.checked()) {
            return work;
        }
        final List<String> faults = new ArrayList<>(work.faults());
        faults.add(UNCHECKED);
        return new Work(
                work.rules(),
                faults,
                work.roles(),
                work.plan(),
                work.analysis(),
                work.deputy(),
                work.watch(),
                work.assistant(),
                work.preAnalysisWords());
    }

    /** The fault of work rules read from a default branch that could not be checked. */
    static final String UNCHECKED =
            WorkReader.FILE
                    + " counts from the default branch, which could not be checked while the vault"
                    + " is locked, so no work can be started yet";

    /**
     * The work rules of a tracked project whose own repository keeps no {@code stories/work.yml}:
     * the roles its tasks take, which states work starts from, where it leads, its modes, orders
     * and models. Its roles are defined here like any project's, so a rule names none it lacks.
     */
    static final String CARRIED =
            """
            roles:
              analyst: {end: result, workspace: readOnly, rights: [report]}
              author: {end: push, workspace: own, rights: [push, reply]}
              reader: {end: findings, workspace: own, readLanded: true, rights: [report]}
            work:
              In analysis:
                from: [Accepted]
                done: Analyzed
                per: repository
                modes: [UNATTENDED, AGENT]
                result: ANALYSIS
                role: analyst
                order: >-
                  Analyze the issue of {story} given below: read the code it names and give its plan, its acceptance, what is
                  still to be checked and what only the operator can decide, but no size and no minutes; then end with your
                  outcome.
                models: {claude: claude-opus-5-5, codex: gpt-6.1-sol}
              Under estimation:
                from: [Analyzed]
                done: Estimated
                per: repository
                modes: [UNATTENDED, AGENT]
                result: ESTIMATE
                role: analyst
                order: >-
                  Estimate the issue of {story} given below: read its plan and the code it names, give its size (XS to XL) against
                  the measured velocity, name what makes it uncertain; then end with your outcome.
                models: {claude: claude-opus-5-5, codex: gpt-6.1-sol}
              Backlog check:
                from: [Estimated]
                done: Backlog
                per: repository
                modes: [UNATTENDED, AGENT]
                result: READINESS
                role: analyst
                order: >-
                  Check whether each issue of {story} given below is ready for the backlog: whether it names a plan, a size
                  and its blockers, or that it has none; then end with your outcome.
                models: {claude: claude-opus-5-5, codex: gpt-6.1-sol}
              Implementing:
                from: [Backlog]
                done: Review
                then: Reading
                per: repository
                role: author
                modes: [UNATTENDED, AGENT]
                order: >-
                  Build {issues} of {story}, each issue in a sub-agent of its own where the task allows one, named by its id,
                  as the issue's plan says: each test red first, then green; review each, commit, and end with your outcome.
                models: {codex: gpt-6.1-sol, claude: claude-opus-5-5}
              Reading:
                from: [Implementing, Reworking, Review]
                done: Review
                blocked: Reworking
                per: repository
                role: reader
                modes: [UNATTENDED]
                order: >-
                  Read the changes {tasks} made for {issues} of {story}, change nothing, and end with one Findings: block, one
                  finding a line: <n>. <blocking|note> | <file or -> | <line or -> | <text>.
                models: {agy: gemini-4-argon-high}
              Reworking:
                from: [Reading, Review]
                done: Review
                then: Reading
                per: repository
                role: author
                modes: [UNATTENDED, AGENT]
                order: >-
                  Fix the blocking findings the reading or the person's review of {issues} of {story} gave, each issue's in a
                  sub-agent of its own where the task allows one, named by its id, each with a test seen to fail first;
                  commit, and end with your outcome.
                models: {codex: gpt-6.1-sol, claude: claude-opus-5-5}
            """;
}
