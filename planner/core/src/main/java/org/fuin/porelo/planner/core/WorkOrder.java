package org.fuin.porelo.planner.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The tasks the planner may start, computed without changing the board or recording a run, with the
 * repositories as accepted: the person's choices, and where each choice came from as the rule says.
 */
public record WorkOrder(
        Revision revision, List<Task> tasks, List<WorkProposal.Repository> repositories) {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(story|issues|tasks)\\}");

    /** Copies tasks so a prepared order cannot be changed through its input. */
    public WorkOrder {
        tasks = List.copyOf(tasks);
        repositories = List.copyOf(repositories);
    }

    /**
     * The complete arguments for one call to Start; {@code readLanded} names the Porelo tasks whose
     * forwarded work a reading task reads, so Porelo's gate gives it their branches, and is empty
     * for every other.
     *
     * @param repository the repository the task works in
     * @param issues the issues it owns
     * @param role the role its rule offers, whose parts Start is handed; the discussion of an idea
     *     has the one of {@link IdeaDiscussion#task()}
     * @param agent its agent
     * @param model the agent's model
     * @param effort the effort Start is handed: the person's choice for a task started by hand, the
     *     rule's for the task's risk for one that starts by itself; null for none
     * @param mode its mode
     * @param prompt its order
     * @param readLanded the Porelo tasks whose forwarded work it reads
     * @param basis where the rule's choice of agent, model and effort came from, empty when unknown
     * @param used the effort the task was said to start with, null while nobody said
     * @param result the plain name of the file a stage's task hands back instead of pushing, or
     *     null for work that pushes
     * @param given the files the task is given to read, each issue's text as the store holds it;
     *     empty for work that pushes
     * @param parameters the values Start is handed by name, ISSUE with every issue the task owns
     *     and PHASE with the stage's phase, for a planned stage's task of a project a tracker
     *     keeps; empty for any other
     * @param lead whether it leads its repository's work and may carry helpers
     * @param again whether the planner offers it by itself after the run's start: an author sent
     *     back to its work, or the building work of an issue the start held back
     * @param place where the run works, or null for the task's own gate push, Start's default
     */
    public record Task(
            String repository,
            List<String> issues,
            @Nullable Role role,
            String agent,
            String model,
            @Nullable String effort,
            String mode,
            String prompt,
            List<String> readLanded,
            String basis,
            @Nullable String used,
            @Nullable String result,
            List<Given> given,
            Map<String, List<String>> parameters,
            boolean lead,
            boolean again,
            @Nullable RunPlace place) {
        /**
         * Copies issue identities to preserve the accepted scope, and refuses parameters Start
         * would not take or naming an issue the task does not work.
         */
        public Task {
            issues = List.copyOf(issues);
            readLanded = List.copyOf(readLanded);
            given = List.copyOf(given);
            parameters = StartParameters.checked(parameters);
            // Start names the tracker's issues the planner ordered, never one beyond the task's
            // own.
            for (final String issue : parameters.getOrDefault(StartParameters.ISSUE, List.of())) {
                if (!issues.contains(StartParameters.reference(issue))) {
                    throw new IllegalArgumentException(
                            "A task's parameters name an issue it does not work");
                }
            }
        }

        /**
         * Whether the message filter screens the files Start gives the task. The planner asks for
         * it on every start, files or none, and never leaves it to Start's default.
         *
         * @return true
         */
        public boolean screenGiven() {
            return StageOrder.SCREEN_GIVEN;
        }

        /**
         * Answers the task handing Start the parameters given.
         *
         * @param named the parameters by name, empty for none
         * @return the task
         */
        public Task working(final Map<String, List<String>> named) {
            return new Task(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    result,
                    given,
                    named,
                    lead,
                    again,
                    place);
        }

        /**
         * Answers the task leading its repository's work.
         *
         * @return the task
         */
        public Task leading() {
            return new Task(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    result,
                    given,
                    parameters,
                    true,
                    again,
                    place);
        }

        /**
         * Answers the task as one the planner offers by itself after the run's start, at the place
         * given.
         *
         * @param at where it works, or null for the task's own gate push
         * @return the task
         */
        public Task again(final @Nullable RunPlace at) {
            return standing(lead, true, at);
        }

        /**
         * This task in no chat of its plan, whose order then names none.
         *
         * @param plan the id of the plan its run belongs to, or null for a run in no plan
         * @return the task
         */
        public Task inNoChat(final @Nullable String plan) {
            final String words = PlanChat.words(PlanChat.of(plan, null));
            return words.isEmpty() || !prompt.contains(words)
                    ? this
                    : new Task(
                            repository,
                            issues,
                            role,
                            agent,
                            model,
                            effort,
                            mode,
                            prompt.replace(words, ""),
                            readLanded,
                            basis,
                            used,
                            result,
                            given,
                            parameters,
                            lead,
                            again,
                            place);
        }

        /**
         * Answers the task with the standing given, as another task of the run has it.
         *
         * @param leads whether it leads its repository's work
         * @param offeredAgain whether the planner offers it by itself after the run's start
         * @param at where it works, or null for the task's own gate push
         * @return the task
         */
        public Task standing(
                final boolean leads, final boolean offeredAgain, final @Nullable RunPlace at) {
            return new Task(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    result,
                    given,
                    parameters,
                    leads,
                    offeredAgain,
                    at);
        }

        /**
         * Whether the task discusses an idea with the person, which names no role.
         *
         * @return whether it is a discussion's task
         */
        public boolean discussion() {
            return role == null;
        }

        /**
         * Whether the task reads work and builds none, by its role.
         *
         * @return whether its role ends by findings or by points
         */
        public boolean reading() {
            return role != null && role.reads();
        }

        /**
         * Whether the task works at another task's work, by its role.
         *
         * @return whether its role's workspace is another task's work
         */
        public boolean atAnothersWork() {
            return role != null && role.readsAnothersWork();
        }

        /**
         * Answers the task at the place given.
         *
         * @param at where it works, or null for Start's default, the task's own gate push
         * @return the task
         */
        public Task at(final @Nullable RunPlace at) {
            return new Task(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    result,
                    given,
                    parameters,
                    lead,
                    again,
                    at);
        }

        /**
         * A task that leads no repository's work and names no place, so it runs at its own gate
         * push.
         *
         * @param repository the repository the task works in
         * @param issues the issues it owns
         * @param role its role
         * @param agent its agent
         * @param model the agent's model
         * @param effort the effort Start is handed, null for none
         * @param mode its mode
         * @param prompt its order
         * @param readLanded the Porelo tasks whose forwarded work it reads
         * @param basis where the rule's choice came from, empty when unknown
         * @param used the effort the task was said to start with, null while nobody said
         * @param result the file a stage's task hands back, or null for work that pushes
         * @param given the files the task is given to read
         * @param parameters the parameters Start is handed by name, empty for none
         */
        public Task(
                final String repository,
                final List<String> issues,
                final @Nullable Role role,
                final String agent,
                final String model,
                final @Nullable String effort,
                final String mode,
                final String prompt,
                final List<String> readLanded,
                final String basis,
                final @Nullable String used,
                final @Nullable String result,
                final List<Given> given,
                final Map<String, List<String>> parameters) {
            this(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    result,
                    given,
                    parameters,
                    false,
                    false,
                    null);
        }

        /** A task that pushes its work, given no file and handing back none. */
        public Task(
                final String repository,
                final List<String> issues,
                final @Nullable Role role,
                final String agent,
                final String model,
                final @Nullable String effort,
                final String mode,
                final String prompt,
                final List<String> readLanded,
                final String basis,
                final @Nullable String used) {
            this(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    basis,
                    used,
                    null,
                    List.of(),
                    Map.of());
        }

        /** A task whose choice's origin is unknown and whose effort nobody confirmed. */
        public Task(
                final String repository,
                final List<String> issues,
                final @Nullable Role role,
                final String agent,
                final String model,
                final @Nullable String effort,
                final String mode,
                final String prompt,
                final List<String> readLanded) {
            this(
                    repository,
                    issues,
                    role,
                    agent,
                    model,
                    effort,
                    mode,
                    prompt,
                    readLanded,
                    "",
                    null);
        }

        /** A task that reads no other task's work. */
        public Task(
                final String repository,
                final List<String> issues,
                final @Nullable Role role,
                final String agent,
                final String model,
                final @Nullable String effort,
                final String mode,
                final String prompt) {
            this(repository, issues, role, agent, model, effort, mode, prompt, List.of());
        }
    }

    /**
     * A file a task is given to read, read only, beside its checkout.
     *
     * @param name the file's plain name, as {@link StageOrder#given} names an issue's
     * @param text its text
     */
    public record Given(String name, String text) {}

    /** An issue's chosen reading limit before validation. */
    public record Limit(String issue, Number rounds) {}

    /**
     * The operator's choices; omitted collections and limits take the proposal's defaults, {@code
     * issues}, when given, are the story's issues the work is for, none other, and {@code findings}
     * are what the person found, which a rework from outside its reading needs and no other start
     * takes.
     */
    public record Decision(
            String mode,
            Basis seen,
            @Nullable List<WorkProposal.Repository> repositories,
            @Nullable String comment,
            @Nullable Number readingRounds,
            @Nullable List<Limit> issueReadingRounds,
            @Nullable List<String> issues,
            @Nullable String findings) {
        /** Copies present choices to prevent concurrent changes while accepting. */
        public Decision {
            repositories = repositories == null ? null : List.copyOf(repositories);
            issueReadingRounds =
                    issueReadingRounds == null ? null : List.copyOf(issueReadingRounds);
            issues = issues == null ? null : List.copyOf(issues);
        }

        /**
         * Choices for the story's work as its proposal names it.
         *
         * @param mode the mode
         * @param seen the versions the person saw
         * @param repositories the chosen repositories, or null for the proposal's
         * @param comment the person's words, or null
         * @param readingRounds the readings granted, or null for the default
         * @param issueReadingRounds the readings granted per issue, or null
         */
        public Decision(
                final String mode,
                final Basis seen,
                final @Nullable List<WorkProposal.Repository> repositories,
                final @Nullable String comment,
                final @Nullable Number readingRounds,
                final @Nullable List<Limit> issueReadingRounds) {
            this(mode, seen, repositories, comment, readingRounds, issueReadingRounds, null, null);
        }
    }

    /** The most characters the person's findings for a rework hold. */
    public static final int MOST_FINDINGS = 4000;

    /**
     * The issues of a start that a rework rule takes from outside its reading: the working state
     * {@code to} is the rework a reading's rule names for its blocking findings, and the issue
     * stands neither in such a reading nor in {@code to} itself, as one sent back from Review does.
     * No reading's findings stand for such an issue, so only the person's can guide its rework.
     *
     * @param board the board as it stands
     * @param work the project's work rules
     * @param to the working state
     * @param issues the issues of the start
     * @return those of them reworked from outside a reading, in their order
     */
    public static List<String> reworkedFromOutside(
            final Board board, final Work work, final String to, final List<String> issues) {
        final Map<String, WorkRule> rules = work.rules();
        final boolean rework = rules.values().stream().anyMatch(rule -> to.equals(rule.blocked()));
        if (!rework) {
            return List.of();
        }
        return issues.stream()
                .filter(
                        id -> {
                            final String state = board.issue(id).map(Issue::state).orElse(to);
                            final WorkRule standing = rules.get(state);
                            return !state.equals(to)
                                    && (standing == null || !to.equals(standing.blocked()));
                        })
                .toList();
    }

    /**
     * Checks the person's findings against the start's issues: a rework from outside its reading
     * needs them, and any other start takes none.
     *
     * @param board the board as it stands
     * @param work the project's work rules
     * @param to the working state
     * @param issues the issues of the start
     * @param findings the person's findings, or null
     * @return the findings to hand on, without blanks at either end, or null when the start takes
     *     none
     * @throws WorkRefusal {@code ReworkNeedsFindings} for blank or missing findings of a rework
     *     from outside its reading, naming its first such issue; {@code InvalidSettings} for
     *     findings on any other start or over {@value #MOST_FINDINGS} characters
     */
    public static @Nullable String findings(
            final Board board,
            final Work work,
            final String to,
            final List<String> issues,
            final @Nullable String findings) {
        final List<String> outside = reworkedFromOutside(board, work, to, issues);
        if (outside.isEmpty()) {
            if (findings != null) {
                throw WorkRefusal.invalidSettings();
            }
            return null;
        }
        if (findings == null || findings.isBlank()) {
            throw WorkRefusal.reworkFromReviewNeedsFindings(outside.getFirst());
        }
        if (findings.codePointCount(0, findings.length()) > MOST_FINDINGS) {
            throw WorkRefusal.invalidSettings();
        }
        return findings.strip();
    }

    /**
     * The person's findings as an issue's Findings section, written as a reading's are: one bullet
     * a finding, each nonblank line one finding, a bullet the person wrote kept as one.
     *
     * @param findings the person's findings
     * @return the section's text, replacing what stood there
     */
    public static String findingsSection(final String findings) {
        final StringBuilder section = new StringBuilder();
        findings.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .map(
                        line ->
                                line.startsWith("- ") || line.startsWith("* ")
                                        ? line.substring(2).strip()
                                        : line)
                .filter(line -> !line.isEmpty())
                .forEach(line -> section.append("- ").append(line).append('\n'));
        return section.toString();
    }

    /**
     * Checks the person's findings again under the record's lock, after they were judged and
     * written on the board as it stood before: findings no rework from outside a reading takes now
     * mean that board moved, and are refused as the change of the start's issues they are.
     *
     * @param board the board as it stands under the lock
     * @param work the project's work rules
     * @param to the working state
     * @param issues the issues of the order's tasks
     * @param findings the person's findings, or null
     * @return as {@link #findings}
     * @throws org.fuin.porelo.planner.store.StoreException.Changed for findings no issue takes now
     * @throws WorkRefusal as {@link #findings}
     */
    public static @Nullable String findingsStill(
            final Board board,
            final Work work,
            final String to,
            final List<String> issues,
            final @Nullable String findings) {
        if (findings != null && reworkedFromOutside(board, work, to, issues).isEmpty()) {
            throw new org.fuin.porelo.planner.store.StoreException.Changed(
                    issues.stream().sorted().toList());
        }
        return findings(board, work, to, issues, findings);
    }

    /** Accepts a decision without inventing running records. */
    public static WorkOrder accept(
            final Board board,
            final Work work,
            final String id,
            final String to,
            final Decision decision) {
        return accept(board, work, id, to, decision, story -> List.of());
    }

    /** Validates the decision and returns tasks using explicit read-only running-work input. */
    public static WorkOrder accept(
            final Board board,
            final Work work,
            final String id,
            final String to,
            final Decision decision,
            final WorkProposal.RunningWork running) {
        final Story story = WorkProposal.story(board, id);
        if (!board.workflow().states().contains(to)) {
            throw WorkRefusal.invalidSettings();
        }
        Edits.unchanged(board, decision.seen(), Set.of(id));
        final List<String> active = List.copyOf(running.tasks(id));
        if (!active.isEmpty()) {
            throw WorkRefusal.workRunning(id, active);
        }
        final WorkProposal proposal =
                WorkProposal.propose(board, work, id, to, running, decision.issues());
        final Set<String> named = new java.util.LinkedHashSet<>();
        proposal.repositories().forEach(repository -> named.addAll(repository.issues()));
        Edits.unchanged(
                board, decision.seen(), Targets.of(board, new Operation.OrderStoryWork(id, named)));
        final WorkRule rule = WorkProposal.rule(board, work, story, to, decision.issues());
        if (!rule.modes().contains(decision.mode())) {
            throw refused(story, to, "The project does not allow that mode.");
        }
        final String suppliedComment = decision.comment();
        final String comment = suppliedComment == null ? "" : suppliedComment;
        if (comment.codePointCount(0, comment.length()) > 4000) {
            throw refused(story, to, "The comment exceeds 4000 characters.");
        }
        limits(story, to, proposal, decision);
        final List<WorkProposal.Repository> suppliedRepositories = decision.repositories();
        final List<WorkProposal.Repository> selected =
                suppliedRepositories == null ? proposal.repositories() : suppliedRepositories;
        final Map<String, WorkProposal.Repository> byRepository = new LinkedHashMap<>();
        for (final WorkProposal.Repository repository : selected) {
            if (byRepository.put(repository.repository(), repository) != null) {
                throw refused(story, to, "Choose every repository exactly once.");
            }
        }
        if (!byRepository
                .keySet()
                .equals(
                        new HashSet<>(
                                proposal.repositories().stream()
                                        .map(WorkProposal.Repository::repository)
                                        .toList()))) {
            throw refused(story, to, "Choose every proposed repository exactly once.");
        }
        final List<Task> tasks = new ArrayList<>();
        final List<WorkProposal.Repository> accepted = new ArrayList<>();
        for (final WorkProposal.Repository source : proposal.repositories()) {
            final WorkProposal.Repository choice = byRepository.get(source.repository());
            if (choice == null) {
                throw refused(story, to, "The repository was not proposed.");
            }
            final List<WorkProposal.Assignment> helpers =
                    validate(board, story, to, rule, source, choice, comment);
            final String mainEffort = effort(story, to, choice.main().effort());
            accepted.add(
                    new WorkProposal.Repository(
                            source.repository(),
                            source.issues(),
                            new WorkProposal.Main(
                                    source.main().name(),
                                    source.main().role(),
                                    choice.main().agent(),
                                    choice.main().model(),
                                    source.main().brief(),
                                    mainEffort,
                                    source.main().basis()),
                            helpers));
            final List<WorkProposal.Assignment> kept =
                    helpers.stream().filter(helper -> !helper.choice().equals("DROP")).toList();
            final List<String> dropped =
                    helpers.stream()
                            .filter(helper -> helper.choice().equals("DROP"))
                            .map(WorkProposal.Assignment::issue)
                            .toList();
            final String issues = issueText(board, story, to, source.issues());
            final String names =
                    String.join("\n", kept.stream().map(WorkProposal.Assignment::id).toList());
            String mainPrompt = prompt(rule, story, issues, names, comment, null);
            if (!dropped.isEmpty()) {
                mainPrompt +=
                        "\n\nOwn work from dropped participants:\n"
                                + issueText(board, story, to, dropped);
            }
            tasks.add(
                    task(
                                    story,
                                    to,
                                    source.repository(),
                                    source.issues(),
                                    rule.role(),
                                    choice.main().agent(),
                                    choice.main().model(),
                                    mainEffort,
                                    decision.mode(),
                                    mainPrompt,
                                    source.main().basis())
                            .standing(!rule.role().reads(), false, null));
            for (final WorkProposal.Assignment helper : kept) {
                final Issue issue = board.issue(helper.issue()).orElseThrow();
                tasks.add(
                        task(
                                story,
                                to,
                                issue.repository(),
                                List.of(helper.issue()),
                                rule.role(),
                                helper.agent(),
                                helper.model(),
                                helper.effort(),
                                decision.mode(),
                                prompt(
                                        rule,
                                        story,
                                        issueText(board, story, to, List.of(helper.issue())),
                                        "",
                                        comment,
                                        null),
                                helper.basis()));
            }
        }
        return new WorkOrder(
                board.revision(),
                tasks.stream()
                        .map(
                                task ->
                                        StageOrder.staged(
                                                board, rule, to, task, owned(board, task, tasks)))
                        .toList(),
                accepted);
    }

    /**
     * The issues a task owns: those of its repository, and for a main none a kept builder works on,
     * as the run binds them.
     */
    static List<String> owned(final Board board, final Task task, final List<Task> tasks) {
        return task.issues().stream()
                .filter(
                        id ->
                                Objects.equals(
                                        task.repository(),
                                        board.issue(id).orElseThrow().repository()))
                .filter(
                        id ->
                                !task.lead()
                                        || tasks.stream()
                                                .noneMatch(
                                                        other ->
                                                                !other.lead()
                                                                        && other.issues()
                                                                                .contains(id)))
                .toList();
    }

    private static List<WorkProposal.Assignment> validate(
            final Board board,
            final Story story,
            final String to,
            final WorkRule rule,
            final WorkProposal.Repository source,
            final WorkProposal.Repository choice,
            final String comment) {
        if (!source.issues().equals(choice.issues())
                || !source.main().name().equals(choice.main().name())
                || !source.main().brief().equals(choice.main().brief())
                || !choice.main().role().equals(source.main().role())) {
            throw refused(story, to, "A main identity, brief or repository's issues were changed.");
        }
        offered(
                story,
                to,
                Choice.of(
                        to,
                        rule,
                        board,
                        source.issues().stream().map(id -> board.issue(id).orElseThrow()).toList()),
                choice.main().agent(),
                choice.main().model());
        final Map<String, WorkProposal.Assignment> selected = new LinkedHashMap<>();
        for (final WorkProposal.Assignment helper : choice.subAgents()) {
            if (selected.put(helper.id(), helper) != null) {
                throw refused(story, to, "Choose every proposed helper exactly once.");
            }
        }
        final Set<String> ids =
                new HashSet<>(
                        source.subAgents().stream().map(WorkProposal.Assignment::id).toList());
        if (!ids.containsAll(selected.keySet())) {
            throw refused(story, to, "A helper identity or brief was changed.");
        }
        if (!selected.keySet().equals(ids)) {
            throw refused(story, to, "Choose every proposed helper exactly once.");
        }
        final List<WorkProposal.Assignment> checked = new ArrayList<>();
        for (final WorkProposal.Assignment original : source.subAgents()) {
            final WorkProposal.Assignment helper = selected.get(original.id());
            if (helper == null
                    || !original.issue().equals(helper.issue())
                    || !original.name().equals(helper.name())
                    || !original.kind().equals(helper.kind())
                    || !original.workingState().equals(helper.workingState())
                    || !original.brief().equals(helper.brief())) {
                throw refused(story, to, "A helper identity or brief was changed.");
            }
            if (!Set.of("KEEP", "CHANGE", "DROP").contains(helper.choice())
                    || helper.kind().equals("OTHER") && !helper.choice().equals("DROP")) {
                throw refused(story, to, "Unknown helpers cannot start.");
            }
            if (!helper.choice().equals("KEEP") && comment.isBlank()) {
                throw refused(story, to, "A changed or dropped participant needs a comment.");
            }
            if (helper.choice().equals("KEEP")
                    && (!original.agent().equals(helper.agent())
                            || !original.model().equals(helper.model()))) {
                throw refused(story, to, "A kept participant's agent or model was changed.");
            }
            // A kept helper starts with the offer's effort, whether the caller sent it back or not.
            if (helper.choice().equals("KEEP")
                    && helper.effort() != null
                    && !helper.effort().equals(original.effort())) {
                throw refused(story, to, "A kept participant's effort was changed.");
            }
            if (helper.choice().equals("CHANGE")) {
                offered(
                        story,
                        to,
                        Choice.of(
                                to,
                                rule,
                                board,
                                List.of(board.issue(original.issue()).orElseThrow())),
                        helper.agent(),
                        helper.model());
            }
            checked.add(
                    new WorkProposal.Assignment(
                            original.id(),
                            original.issue(),
                            original.name(),
                            original.kind(),
                            helper.choice().equals("CHANGE") ? helper.agent() : original.agent(),
                            helper.choice().equals("CHANGE") ? helper.model() : original.model(),
                            original.workingState(),
                            original.brief(),
                            helper.choice(),
                            helper.choice().equals("CHANGE")
                                    ? effort(story, to, helper.effort())
                                    : original.effort(),
                            original.basis()));
        }
        return checked;
    }

    /** An effort is a plain name or none, since it reaches the planner's Start. */
    private static @Nullable String effort(
            final Story story, final String to, final @Nullable String effort) {
        if (effort != null && !WorkRule.sound(effort)) {
            throw refused(story, to, "Choose an effort that is a plain name, or none.");
        }
        return effort;
    }

    private static void offered(
            final Story story,
            final String to,
            final Choice choice,
            final String agent,
            final String model) {
        if (!choice.takes(agent, model)) {
            throw refused(
                    story, to, "Choose an agent the rule offers and a model that is a plain name.");
        }
    }

    private static void limits(
            final Story story,
            final String to,
            final WorkProposal proposal,
            final Decision decision) {
        final Number suppliedRounds = decision.readingRounds();
        final Number rounds = suppliedRounds == null ? proposal.readingRounds() : suppliedRounds;
        if (!validRounds(rounds)) {
            throw refused(story, to, "Reading rounds must be integers from 1 to 10.");
        }
        final Set<String> proposed = new HashSet<>();
        proposal.repositories().forEach(repository -> proposed.addAll(repository.issues()));
        final Set<String> seen = new HashSet<>();
        final List<Limit> suppliedOverrides = decision.issueReadingRounds();
        final List<Limit> overrides = suppliedOverrides == null ? List.of() : suppliedOverrides;
        for (final Limit limit : overrides) {
            if (!proposed.contains(limit.issue())
                    || !seen.add(limit.issue())
                    || !validRounds(limit.rounds())) {
                throw refused(
                        story,
                        to,
                        "Choose a bounded reading limit for each proposed issue at most once.");
            }
        }
    }

    private static boolean validRounds(final Number number) {
        if (!(number instanceof Byte
                || number instanceof Short
                || number instanceof Integer
                || number instanceof Long
                || number instanceof BigInteger)) {
            return false;
        }
        try {
            final int value = new BigDecimal(number.toString()).intValueExact();
            return value >= 1 && value <= 10;
        } catch (final NumberFormatException | ArithmeticException invalid) {
            return false;
        }
    }

    static String issueText(
            final Board board, final Story story, final String to, final List<String> ids) {
        final List<String> pieces = new ArrayList<>();
        for (final String id : ids) {
            final String brief = WorkProposal.brief(board.issue(id).orElseThrow(), story, to);
            int longest = 0;
            int run = 0;
            for (int index = 0; index < brief.length(); index++) {
                run = brief.charAt(index) == '`' ? run + 1 : 0;
                longest = Math.max(longest, run);
            }
            final String fence = "`".repeat(Math.max(3, longest + 1));
            pieces.add(
                    "The following is the issue's text ("
                            + id
                            + "):\n"
                            + fence
                            + "\n"
                            + brief
                            + "\n"
                            + fence);
        }
        return String.join("\n\n", pieces);
    }

    /**
     * The planner moves an issue in its store itself, so a task that moves one too makes moves the
     * planner did not make.
     */
    static final String PLANNER_MOVES =
            "\n\nThe planner alone moves these issues from state to state: change no issue's state.";

    static String prompt(
            final WorkRule rule,
            final Story story,
            final String issues,
            final String tasks,
            final String comment,
            final @Nullable String conversation) {
        final Matcher matcher = PLACEHOLDER.matcher(rule.order());
        final StringBuilder expanded = new StringBuilder();
        while (matcher.find()) {
            final String value =
                    switch (matcher.group(1)) {
                        case "story" -> story.id();
                        case "issues" -> "\n" + issues + "\n";
                        case "tasks" -> tasks;
                        default -> throw new IllegalStateException("Unknown order placeholder");
                    };
            matcher.appendReplacement(expanded, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(expanded);
        return "Work order:\n"
                + expanded
                + "\n\nRelevant issues:\n"
                + issues
                + "\n\nSuccessful work reaches "
                + rule.done()
                + "."
                + PLANNER_MOVES
                + PlanChat.words(conversation)
                + "\n\nOperator comment:\n"
                + comment;
    }

    private static Task task(
            final Story story,
            final String to,
            final String repository,
            final List<String> issues,
            final Role role,
            final String agent,
            final String model,
            final @Nullable String effort,
            final String mode,
            final String prompt,
            final String basis) {
        if (prompt.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw refused(story, to, "A task prompt exceeds 65536 UTF-8 bytes.");
        }
        // A task started by hand starts with the effort the person's order names.
        return new Task(
                repository,
                issues,
                role,
                agent,
                model,
                effort,
                mode,
                prompt,
                List.of(),
                basis,
                effort);
    }

    private static WorkRefusal refused(final Story story, final String to, final String reason) {
        return WorkRefusal.notAllowed(story.state(), to, reason);
    }
}
