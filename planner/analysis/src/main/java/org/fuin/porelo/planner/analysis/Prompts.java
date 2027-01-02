package org.fuin.porelo.planner.analysis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The words an analysis gives its agents: the first turn and the given files. */
final class Prompts {

    /** How the result format is written, with a mark where an estimation's part may stand. */
    private static final String FORMAT_GUIDE =
            """
            # The result format porelo-analysis-result-1

            Write your result as one JSON object to the result file, whole, by writing a new file and
            renaming it over the old one; at most 1 MiB of UTF-8 text. Write a new result whenever it
            changes; the newest one counts. A member not named here is refused, and so is your whole
            result then: the planner tells you why.

            - `format`: "porelo-analysis-result-1".
            - `revision`: the revision of the stories you read (a whole number).
            - `state`: "RUNNING" while you work, "ASKING" while a question of yours to the person is
              open, "ANSWERING" while you answer another agent, "DONE" once every issue is analyzed and
              no question of yours to the person or to another agent is open. Only a "DONE" to the
              current revision, given after the person's last answer to you, finishes your part.
            @issues@
            - `findings`: across issues, `{"id", "kind", "issues", "text", "blocks"}`, kind one of
              CONTRACT, OVERLAP, SCOPE, TIME; `blocks` true where the analysis cannot be accepted while
              it stands.
            - `proposals`: `{"id", "kind", ...}`: @proposals@
              BLOCKER_ADDED or BLOCKER_REMOVED with issue, blocker and text. The text of a NEW_ISSUE is
              the new issue's own text: it opens with the line `## What must be true`, and its other
              sections, such as `## What is there now`, `## Plan` and `## Acceptance`, each stand once
              under a second-level heading. It holds no first-level heading, no date and no section
              Operator decisions, Also needs or Attachments. A new issue has no entry in `issues`. Its
              repository is one a task can work in: never the project's own, which holds `project.yml`,
              where the project names other repositories.
            - `questions`: to the person, `{"id", "text", "example", "issues", "choices"}` and,
              for a question that carries a SCOPE finding, `"finding"` with that finding's id. Ask
              what an issue's Open questions leave open that way too, and name each entry the answer
              settles in `"open"`, a list of `{"issue", "words"}`: `issue` one of the question's
              issues, `words` the whole list entry or paragraph under its Open questions, word for
              word as stories.md gives it. Quote it in the question's text or example too, so the
              person sees what the answer settles. The person's answer is written under the issue's
              Operator decisions at the acceptance, and the entry is taken out. Each
              choice `{"id", "text", "line", "recommended"}`, two to nine choices, exactly one
              recommended. A question for a fact has an empty list of choices, and the person answers it
              in words. A question to the person counts only here: what you write in your terminal or in
              the chat reaches nobody. Leave an answered question as it is; one you change is open again.
            - `agentQuestions`: your open questions to other agents, `{"id", "to", "text"}`, `to` one of
              the analysis's agents; drop one once it is answered.

            """
                    + "@scope@"
                    + """

            Every id is 1 to 64 letters, digits, '.', '_' or '-', and stays the same across your newer
            results, so the person's answer stays tied to it. Name stories and issues by their ids as
            stories.md gives them.
            """;

    /**
     * How the agents check an issue's proposed parts against what was ordered: the one place that
     * names which parts of an issue's analysis are checked line by line.
     */
    static final String SCOPE_CHECK =
            """
            Check each line of every issue's proposed plan and acceptance against what was
            ordered: the issue's What must be true, its story, and the approved designs the story
            names. A part that neither names is a blocking SCOPE finding (`blocks` true), carried by
            a question to the person whose `finding` names it, with an example and choices; the
            analysis cannot be accepted while that question is open, and the person's answer
            settles the finding and is written under the issue's Operator decisions.
            """;

    /** What an analysis says of an issue, its size and estimate where it gives them. */
    private static final String PLANNED =
            """
            - `issues`: per issue you analyzed, `{"id", "issue", "plan", @members@"toCheck",
              "acceptance"}`; `id` is a name you give the point: 1 to 64 letters, digits, '.', '_' or
              '-', so no '#', such as "plan-979" for the issue porelo-planner#979. Every open issue of
              your repositories needs one: where you find nothing to build, its plan says that, and
              where you cannot analyze it, you ask. It holds
              your plan, @values@what is still to be
              checked (a list of lines); and `acceptance`, the issue's Acceptance apart from its plan,
              which is written into the issue's Acceptance section. Leave it out only where you give
              none: the issue's Acceptance then stays as it is.\
            """;

    /** What an estimation says of an issue: no plan and no acceptance. */
    private static final String ESTIMATED =
            """
            - `issues`: per issue you estimated, `{"id", "issue", "size", "estimate", "toCheck"}`; `id` is
              a name you give the point: 1 to 64 letters, digits, '.', '_' or '-', so no '#', such as
              "size-979" for the issue porelo-planner#979. Every open issue of your repositories needs
              one: where you cannot estimate it, you ask. It holds the size (XS, S, M, L or XL), the
              estimate in minutes and `toCheck`, what makes the two uncertain (a list of lines). Once
              accepted, each line is added to the issue's section To be checked, whose own lines stay,
              so name only what is new. Repeat neither the issue's plan nor its acceptance: both stay
              in the issue as they are.\
            """;

    private Prompts() {}

    /**
     * How the result format is written, given to every agent as format.md.
     *
     * @param planned whether the agents give plans and acceptances
     * @param sized whether the agents give sizes and estimates
     * @return the words
     */
    static String formatGuide(final boolean planned, final boolean sized) {
        return FORMAT_GUIDE
                .replace("@issues@", planned ? PLANNED : ESTIMATED)
                .replace("@scope@", planned ? SCOPE_CHECK : "")
                .replace("@members@", sized ? "\"size\", \"estimate\", " : "")
                .replace(
                        "@values@",
                        sized
                                ? "the size (XS, S, M, L or XL), the estimate in minutes and "
                                : "no size and no minutes, which the estimation gives later, and ")
                .replace(
                        "@proposals@",
                        sized
                                ? "NEW_ISSUE with story, repository, title, text, size and\n"
                                        + "  estimate; SIZE with issue, size and text; ESTIMATE with"
                                        + " issue, estimate and text;"
                                : "NEW_ISSUE with story, repository, title and text;");
    }

    /**
     * An agent's first turn.
     *
     * @param analysis the analysis's id
     * @param agent the agent
     * @param revision the revision it starts at
     * @param planned whether it plans the issues, or only estimates what is planned
     * @return the words
     */
    static String prompt(
            final String analysis, final Agent agent, final int revision, final boolean planned) {
        return "You are "
                + agent.name()
                + " in the analysis "
                + analysis
                + ", "
                + part(agent, planned)
                + ". The stories at revision "
                + revision
                + " are in stories.md, the person's answers so far in answers.md, and format.md says"
                + " how you write your result to "
                + Analyses.RESULT_FILE
                + ". Ask the person through questions in your result alone: what you write in your"
                + " terminal or in the chat does not reach the person. Ask so too what an issue's"
                + " Open questions leave open, and quote the entry in that question's open. While such a question is open"
                + " your state is ASKING, never DONE. Ask other agents through agentQuestions and the"
                + " chat. Each later revision reaches your inbox: read it and hand in your result again with"
                + " `revision` set to its number, changed or not, since the analysis waits for a result of"
                + " every agent to it.";
    }

    /** What an agent does in its analysis. */
    private static String part(final Agent agent, final boolean planned) {
        if (agent.kind() == Agent.Kind.REVIEWER) {
            return "a whole-set reviewer: review the "
                    + (planned ? "analysis" : "estimate")
                    + " of every issue across all repositories";
        }
        return "the agent of the lane that works "
                + String.join(", ", agent.repositories())
                + (planned
                        ? ": analyze the issues built there"
                        : ": estimate the issues built there by the plan each holds");
    }

    /**
     * The stories as the agents read them.
     *
     * @param stories the stories
     * @param taken what the project's finished issues took
     * @param revision the revision
     * @return the text of stories.md
     */
    static String stories(final List<Story> stories, final Taken taken, final int revision) {
        final StringBuilder text = new StringBuilder("# Revision ").append(revision).append("\n");
        text.append("\n## What finished issues took, in minutes and new tokens\n");
        stories.stream()
                .flatMap(story -> story.issues().stream())
                .map(Story.Issue::repository)
                .distinct()
                .forEach(
                        repository ->
                                sizes(
                                        text,
                                        repository,
                                        taken.sizes().getOrDefault(repository, List.of())));
        for (final Story story : stories) {
            text.append("\n## Story ")
                    .append(story.id())
                    .append(": ")
                    .append(story.title())
                    .append("\n");
            for (final Story.Issue issue : story.issues()) {
                text.append("\n### Issue ")
                        .append(issue.id())
                        .append(": ")
                        .append(issue.title())
                        .append("\n\n- Repository: ")
                        .append(issue.repository())
                        .append("\n- Size: ")
                        .append(issue.size() == null ? "none" : issue.size())
                        .append("\n- Estimate: ")
                        .append(issue.estimate() == null ? "none" : issue.estimate() + " min")
                        .append("\n- Most like it among the finished issues: ")
                        .append(nearest(taken.nearest().get(issue.id())))
                        .append("\n\n")
                        .append(issue.text())
                        .append("\n");
            }
        }
        return text.toString();
    }

    private static void sizes(
            final StringBuilder text, final String repository, final List<Taken.Size> sizes) {
        text.append("\n### Repository ").append(repository).append("\n\n");
        final List<Taken.Size> measured =
                sizes.stream()
                        .filter(size -> size.minutes() != null || size.tokens() != null)
                        .toList();
        if (measured.isEmpty()) {
            text.append("Nothing is measured yet.\n");
            return;
        }
        for (final Taken.Size size : measured) {
            text.append("- ").append(size.size()).append(": minutes ");
            figures(text, size.minutes());
            text.append("; new tokens ");
            figures(text, size.tokens());
            text.append("\n");
        }
    }

    private static void figures(final StringBuilder text, final Taken.@Nullable Figures figures) {
        if (figures == null) {
            text.append("not measured yet");
            return;
        }
        text.append("median ")
                .append(number(figures.median()))
                .append(", 80th percentile ")
                .append(number(figures.p80()))
                .append(", from ")
                .append(figures.issues())
                .append(figures.own() ? " issues of this repository" : " issues of the project");
    }

    private static String nearest(final Taken.@Nullable Nearest nearest) {
        if (nearest == null) {
            return "none";
        }
        return nearest.id()
                + ": "
                + Analyses.oneLine(nearest.title())
                + " (size "
                + (nearest.size() == null ? "unknown" : nearest.size())
                + ", "
                + (nearest.minutes() == null
                        ? "minutes unknown"
                        : number(nearest.minutes()) + " min")
                + ", "
                + (nearest.tokens() == null
                        ? "new tokens unknown"
                        : number(nearest.tokens()) + " new tokens")
                + ")";
    }

    /** A figure with at most one decimal and no exponent, which a sum of tokens would get. */
    private static String number(final double figure) {
        return BigDecimal.valueOf(figure)
                .setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    /**
     * The person's answers so far, for agents started anew.
     *
     * @param state the analysis
     * @return the text of answers.md
     */
    static String answers(final Analyses.State state) {
        final StringBuilder text = new StringBuilder("# The person's answers so far\n");
        if (state.answers.isEmpty() && state.questionAnswers.isEmpty()) {
            return text.append("\nNone yet.\n").toString();
        }
        state.answers.values().stream()
                .filter(answer -> !state.questionAnswers.containsKey(answer.key()))
                .sorted((a, b) -> a.key().compareTo(b.key()))
                .forEach(
                        answer ->
                                text.append("\n- ")
                                        .append(answer.key())
                                        .append(": ")
                                        .append(
                                                answer.kind()
                                                        .name()
                                                        .toLowerCase(java.util.Locale.ROOT))
                                        .append(
                                                answer.reason() == null
                                                        ? ""
                                                        : ", because " + answer.reason()));
        // Each with its question: the agent may have asked another one under the same id since.
        state.answered.forEach(
                (asked, answer) -> {
                    text.append("\n- ").append(asked.key()).append(": ");
                    if (answer.choice() != null) {
                        text.append("choice ").append(answer.choice());
                    }
                    if (answer.words() != null && !answer.words().isBlank()) {
                        text.append(answer.choice() == null ? "" : "; ")
                                .append(answer.words().strip());
                    }
                    text.append("\n  The question: ")
                            .append(Analyses.oneLine(asked.question().text()));
                    asked.question().choices().stream()
                            .filter(offered -> offered.id().equals(answer.choice()))
                            .forEach(
                                    choice ->
                                            text.append("\n  The choice: ")
                                                    .append(choice.text())
                                                    .append(": ")
                                                    .append(Analyses.oneLine(choice.line())));
                });
        return text.append("\n").toString();
    }
}
