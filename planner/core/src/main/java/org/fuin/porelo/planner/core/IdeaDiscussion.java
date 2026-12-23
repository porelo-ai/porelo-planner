package org.fuin.porelo.planner.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Takes;
import org.jspecify.annotations.Nullable;

/**
 * One task that discusses an idea with a person over every repository of the project, read only,
 * and reports the idea back in the planner's idea format, through Porelo's {@code Report} with the
 * kind {@value TaskReport#IDEA}; the planner reads the task's reports itself.
 *
 * @param agent the agent the person chose, else the first the first sound work rule names for
 *     ordinary work, as a discussion has no issue
 * @param model that agent's model
 * @param effort the effort that rule names for ordinary work, or null when it names none or the
 *     person chose the agent
 * @param mode the mode a conversation runs in
 * @param prompt the complete brief
 * @param basis where the agent, model and effort came from in words
 */
public record IdeaDiscussion(
        String agent,
        String model,
        @Nullable String effort,
        String mode,
        String prompt,
        String basis) {

    /**
     * The task Porelo's Start takes for the discussion: no repository of its own and no issue,
     * every repository read only, the project's services, and its report alone to hand back.
     *
     * @return the task
     */
    public WorkOrder.Task task() {
        return new WorkOrder.Task(
                "",
                List.of(),
                new Role(
                        "discussion",
                        Role.End.REPORTS_FINDINGS,
                        Role.Workspace.ALL_REPOSITORIES,
                        false,
                        true,
                        List.of(Role.Right.REPORT)),
                agent,
                model,
                effort,
                mode,
                prompt,
                List.of(),
                basis,
                null,
                null,
                List.of(),
                Map.of(),
                false,
                false,
                null);
    }

    /** What stands in the idea format where a project's repositories' names go. */
    private static final String REPOSITORIES = "[\"{repositories}\"]";

    /** What stands in it where the most characters of a title and of a text go. */
    private static final String TITLE = "\"{title}\"";

    private static final String TEXT = "\"{text}\"";

    /** What stands in it where the priorities go. */
    private static final String PRIORITIES = "[\"{priorities}\"]";

    /** The idea format, {@code idea-1.json}, a JSON schema, without the project's names. */
    private static final String TEMPLATE = template();

    private static final int MOST = 4000;

    private static final int PROMPT = 65536;

    /**
     * Offers the discussion of an idea with the first sound work rule's agent and model.
     *
     * @param board the project's board
     * @param work the project's work rules
     * @param idea the person's first words of the idea
     * @return the offer
     * @throws WorkRefusal when the words are empty or too long, or no sound work rule offers an
     *     agent
     */
    public static IdeaDiscussion offer(final Board board, final Work work, final String idea) {
        return offer(board, work, idea, null, null);
    }

    /**
     * Offers the discussion of an idea.
     *
     * @param board the project's board
     * @param work the project's work rules
     * @param idea the person's first words of the idea
     * @param agent the agent the person chose, or null for the first sound rule's
     * @param model the model the person chose, or null for the first sound rule's; one without the
     *     other is refused
     * @return the offer
     * @throws WorkRefusal when the words are empty or too long, no sound work rule offers an agent,
     *     or the agent chosen is offered by none
     */
    public static IdeaDiscussion offer(
            final Board board,
            final Work work,
            final String idea,
            final @Nullable String agent,
            final @Nullable String model) {
        if (idea.isBlank()
                || idea.codePointCount(0, idea.length()) > MOST
                || (agent == null) != (model == null)) {
            throw WorkRefusal.invalidSettings();
        }
        if (board.repositories().isEmpty()) {
            throw WorkRefusal.noDiscussion("The project names no repository to discuss.");
        }
        boolean sound = false;
        for (final Map.Entry<String, WorkRule> rule :
                WorkRules.check(board.workflow(), work).rules().entrySet()) {
            final Choice first = Choice.of(rule.getKey(), rule.getValue(), Risk.ORDINARY);
            if (named(first.agent()) && named(first.model())) {
                sound = true;
                if (agent != null && model != null && !first.takes(agent, model)) {
                    continue;
                }
                final String prompt = brief(board, idea);
                if (prompt.getBytes(StandardCharsets.UTF_8).length > PROMPT) {
                    throw WorkRefusal.noDiscussion("The brief exceeds 65536 UTF-8 bytes.");
                }
                final boolean chosen = agent != null && model != null;
                return new IdeaDiscussion(
                        chosen ? Objects.requireNonNull(agent) : first.agent(),
                        chosen ? Objects.requireNonNull(model) : first.model(),
                        chosen ? null : first.effort(),
                        "AGENT",
                        prompt,
                        chosen ? "Chosen by the person" : first.basis());
            }
        }
        if (sound) {
            throw WorkRefusal.invalidSettings();
        }
        throw WorkRefusal.noDiscussion("The project has no sound work rule that offers an agent.");
    }

    /**
     * The idea format for a project: {@code idea-1.json}, a JSON schema that allows only the
     * project's repositories by name, the priorities its tracker has and texts no longer than the
     * tracker takes.
     *
     * @param repositories the names of the project's repositories
     * @param takes what the project's tracker takes
     * @return the format
     * @throws IllegalArgumentException when one is no repository's name
     */
    public static String format(final List<String> repositories, final Takes takes) {
        // A name holds no quote, backslash or brace, so it needs no escaping in JSON.
        repositories.forEach(Ids::name);
        return TEMPLATE.replace(REPOSITORIES, listed(repositories))
                .replace(
                        PRIORITIES,
                        // An idea names a priority even where the tracker keeps none.
                        listed(
                                takes.priorities().isEmpty()
                                        ? List.of(Takes.FILLED_IN)
                                        : takes.priorities()))
                .replace(TITLE, String.valueOf(takes.mostTitle().most()))
                .replace(TEXT, String.valueOf(takes.mostText().most()));
    }

    private static String listed(final List<String> names) {
        return names.stream()
                .map(name -> "\"" + name + "\"")
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static boolean named(final String name) {
        return !name.isBlank() && name.length() <= 128;
    }

    private static String brief(final Board board, final String idea) {
        final StringBuilder places = new StringBuilder();
        for (final ProjectRepository repository : board.repositories()) {
            places.append("- `")
                    .append(repository.name())
                    .append("`, read at `/workspace/")
                    .append(repository.folder())
                    .append("/`\n");
        }
        final String fence = fence(idea);
        return "Discuss an idea with the person and, once the person agrees, write it down as one"
                + " story and an issue for each repository it concerns.\n\n"
                + "The idea in the person's first words:\n"
                + fence
                + "\n"
                + idea
                + "\n"
                + fence
                + "\n\nThe project's repositories are here, each by the name an issue's"
                + " repository carries and the folder it is read at, read only; read what the"
                + " discussion needs and change nothing:\n"
                + places
                + "\nAsk the person until the story's title, what a user gains, the test that shows"
                + " it works and its priority are clear, and which repositories it concerns. For"
                + " each issue ask whether an agent or the person works it, and write `Agent` or"
                + " `Manual` as the person answers; never choose it yourself. Give a size only when"
                + " it is known.\n\n"
                + "When the person agrees, report the idea back once through Porelo's Report,"
                + " with the kind `"
                + TaskReport.IDEA
                + "` and as its text the idea as one JSON object, at most "
                + TaskReport.MOST_TEXT
                + " characters, valid against this schema:\n```json\n"
                + format(board.names(), board.takes())
                + "```\n";
    }

    private static String fence(final String text) {
        int longest = 0;
        int run = 0;
        for (int index = 0; index < text.length(); index++) {
            run = text.charAt(index) == '`' ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        return "`".repeat(Math.max(3, longest + 1));
    }

    private static String template() {
        final String template;
        try (InputStream in =
                Objects.requireNonNull(
                        IdeaDiscussion.class.getResourceAsStream("idea-1.json"),
                        "idea-1.json is not on the class path")) {
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException("idea-1.json cannot be read", e);
        }
        if (template.indexOf(REPOSITORIES) < 0
                || template.indexOf(REPOSITORIES) != template.lastIndexOf(REPOSITORIES)) {
            throw new IllegalStateException("idea-1.json does not name its repositories once");
        }
        return template;
    }
}
