package org.fuin.porelo.planner.analysis;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * One agent's result in the format {@value #FORMAT}, as the strict reader took it.
 *
 * @param revision the revision of the stories the agent read
 * @param state the agent's own state
 * @param issues per issue, the proposal of its analysis
 * @param findings the findings across issues
 * @param proposals the changes the agent proposes
 * @param questions the questions to the person
 * @param agentQuestions the agent's open questions to other agents
 * @param extension the members only an extension reads, by name, as JSON values
 */
public record Result(
        int revision,
        AgentState state,
        List<IssueAnalysis> issues,
        List<Finding> findings,
        List<Proposal> proposals,
        List<Question> questions,
        List<AgentQuestion> agentQuestions,
        Map<String, Object> extension) {

    /** The format's name, which every result names in its member {@code format}. */
    public static final String FORMAT = "porelo-analysis-result-1";

    /** Keeps its lists as they are. */
    public Result {
        issues = List.copyOf(issues);
        findings = List.copyOf(findings);
        proposals = List.copyOf(proposals);
        questions = List.copyOf(questions);
        agentQuestions = List.copyOf(agentQuestions);
        extension = Map.copyOf(extension);
    }

    /** What an agent says it does. */
    public enum AgentState {
        /** It works on its result. */
        RUNNING,
        /** It waits for the person's answer to a question. */
        ASKING,
        /** It answers another agent's question. */
        ANSWERING,
        /** Every issue is analyzed, with no question to the person or to another agent open. */
        DONE
    }

    /** A point the person accepts, rejects or discusses. */
    public sealed interface Point permits IssueAnalysis, Finding, Proposal {

        /**
         * The point's id, stable across the agent's newer results.
         *
         * @return the id
         */
        String id();

        /**
         * The issues the point is tied to.
         *
         * @return the issues
         */
        List<String> issues();
    }

    /**
     * The proposal of one issue's analysis, written into the issue when the person accepts the
     * analysis.
     *
     * @param id the point's id
     * @param issue the issue
     * @param plan the plan, or null from an estimation, which gives none
     * @param size the size, XS to XL, or null from an analysis, which gives none
     * @param estimate the estimate in minutes, or null from an analysis, which gives none
     * @param toCheck what is still to be checked, or what makes an estimation's size uncertain
     * @param acceptance the issue's Acceptance, apart from its plan, written into the issue's
     *     Acceptance section; null where the result gives none, which is missing, not empty
     */
    public record IssueAnalysis(
            String id,
            String issue,
            @Nullable String plan,
            @Nullable String size,
            @Nullable Integer estimate,
            List<String> toCheck,
            @Nullable String acceptance)
            implements Point {

        /** Keeps its list as it is. */
        public IssueAnalysis {
            toCheck = List.copyOf(toCheck);
        }

        @Override
        public List<String> issues() {
            return List.of(issue);
        }
    }

    /** What a finding is about. */
    public enum FindingKind {
        /** A contract between issues or repositories. */
        CONTRACT,
        /** Two issues doing the same. */
        OVERLAP,
        /** What the stories hold or leave out. */
        SCOPE,
        /** Time and order. */
        TIME
    }

    /**
     * A finding across issues.
     *
     * @param id the point's id
     * @param kind what it is about
     * @param issues the issues it names
     * @param text what was found
     * @param blocks whether it holds the analysis's acceptance until the person rejects it
     */
    public record Finding(
            String id, FindingKind kind, List<String> issues, String text, boolean blocks)
            implements Point {

        /** Keeps its list as it is. */
        public Finding {
            issues = List.copyOf(issues);
        }
    }

    /** What a proposal changes. */
    public enum ProposalKind {
        /** A new issue, filed only when accepted. */
        NEW_ISSUE,
        /** An issue's size. */
        SIZE,
        /** An issue's estimate. */
        ESTIMATE,
        /** A blocker added to an issue. */
        BLOCKER_ADDED,
        /** A blocker removed from an issue. */
        BLOCKER_REMOVED
    }

    /**
     * A change an agent proposes, applied when the person accepts it.
     *
     * @param id the point's id
     * @param kind what it changes
     * @param issue the issue it changes, null for a new issue
     * @param story the story a new issue joins, null for any other kind
     * @param repository the repository of a new issue, null for any other kind
     * @param title the title of a new issue, null for any other kind
     * @param text the text of a new issue, or why for any other kind
     * @param size the size an estimation gives a new issue, or the new size, else null
     * @param estimate the estimate in minutes an estimation gives a new issue, or the new one, else
     *     null
     * @param blocker the issue a blocker change names, else null
     */
    public record Proposal(
            String id,
            ProposalKind kind,
            @Nullable String issue,
            @Nullable String story,
            @Nullable String repository,
            @Nullable String title,
            String text,
            @Nullable String size,
            @Nullable Integer estimate,
            @Nullable String blocker)
            implements Point {

        @Override
        public List<String> issues() {
            return issue == null ? List.of() : List.of(issue);
        }
    }

    /**
     * A question to the person.
     *
     * @param id the question's id, stable across the agent's newer results
     * @param text the question
     * @param example an example that shows what it means
     * @param issues the issues it is tied to, one or several
     * @param choices two or more choices, one of them recommended; none for a question for a fact,
     *     which the person answers in words alone
     * @param finding the id of the blocking SCOPE finding of the same result the question carries,
     *     which the answer settles; null for a question that carries none
     * @param open the entries of the issues' Open questions the answer settles
     */
    public record Question(
            String id,
            String text,
            String example,
            List<String> issues,
            List<Choice> choices,
            @Nullable String finding,
            List<Open> open) {

        /** Keeps its lists as they are. */
        public Question {
            issues = List.copyOf(issues);
            choices = List.copyOf(choices);
            open = List.copyOf(open);
        }

        /** The question, carrying no finding. */
        Question withoutFinding() {
            return new Question(id, text, example, issues, choices, null, open);
        }
    }

    /**
     * One entry an issue leaves open.
     *
     * @param issue the issue, one of the question's
     * @param words the whole entry of its Open questions, word for word
     */
    public record Open(String issue, String words) {}

    /**
     * One choice of a question.
     *
     * @param id its id within the question
     * @param text the choice
     * @param line one line that explains it
     * @param recommended whether the agent recommends it
     */
    public record Choice(String id, String text, String line, boolean recommended) {}

    /**
     * An agent's open question to another agent.
     *
     * @param id the question's id
     * @param to the agent asked
     * @param text the question
     */
    public record AgentQuestion(String id, String to, String text) {}
}
