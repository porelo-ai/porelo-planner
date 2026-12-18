package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/** The immutable choices proposed from one board, with no runtime or store changes. */
public record WorkProposal(
        List<String> modes,
        List<Repository> repositories,
        String coordinator,
        String comment,
        int readingRounds,
        List<IssueRounds> issueReadingRounds,
        Revision revision,
        List<String> manual,
        List<Held> held) {

    /** Copies every collection so recomputation cannot be changed by a caller. */
    public WorkProposal {
        modes = List.copyOf(modes);
        repositories = List.copyOf(repositories);
        issueReadingRounds = List.copyOf(issueReadingRounds);
        manual = List.copyOf(manual);
        held = List.copyOf(held);
    }

    /** A proposal that holds no issue back. */
    public WorkProposal(
            final List<String> modes,
            final List<Repository> repositories,
            final String coordinator,
            final String comment,
            final int readingRounds,
            final List<IssueRounds> issueReadingRounds,
            final Revision revision,
            final List<String> manual) {
        this(
                modes,
                repositories,
                coordinator,
                comment,
                readingRounds,
                issueReadingRounds,
                revision,
                manual,
                List.of());
    }

    /**
     * An open issue of the story that no task of the proposal names, since the board holds it back.
     *
     * @param issue the issue's id
     * @param reason why, in the words of its warnings or of its id named twice
     */
    public record Held(String issue, String reason) {}

    /**
     * The proposed main participant; only its offered agent/model pair is a choice. The effort,
     * where the choice came from and the offered agents are the proposal's; a decision does not
     * choose them.
     *
     * @param name the participant's name
     * @param role the role the rule offers the task: one that builds, or one that reads for a
     *     reading started by hand
     * @param agent the proposed or chosen agent
     * @param model the agent's model
     * @param brief the rule's order for the task
     * @param effort the effort, or null for none
     * @param basis where the choice came from in words, empty when not known
     * @param offered every agent with its model the rule offers, in the rule's order, the proposed
     *     one first; empty where the main is a decision's
     */
    public record Main(
            String name,
            Role role,
            String agent,
            String model,
            String brief,
            @Nullable String effort,
            String basis,
            List<Offer> offered) {

        /** Copies the offered agents in their order. */
        public Main {
            offered = List.copyOf(offered);
        }

        /** A main with the proposal's effort and basis but no offered agents. */
        public Main(
                final String name,
                final Role role,
                final String agent,
                final String model,
                final String brief,
                final @Nullable String effort,
                final String basis) {
            this(name, role, agent, model, brief, effort, basis, List.of());
        }

        /** A main as a decision names it, without the proposal's effort and basis. */
        public Main(
                final String name,
                final Role role,
                final String agent,
                final String model,
                final String brief) {
            this(name, role, agent, model, brief, null, "");
        }
    }

    /**
     * An agent the rule offers a task, with the model it offers it.
     *
     * @param agent the agent
     * @param model the agent's offered model
     */
    public record Offer(String agent, String model) {

        /** The offers of a choice, in the rule's order. */
        static List<Offer> of(final Choice choice) {
            return choice.offered().entrySet().stream()
                    .map(e -> new Offer(e.getKey(), e.getValue()))
                    .toList();
        }
    }

    /**
     * A stable sub-issue identity with an explicit participant choice. The effort and where the
     * choice came from are the proposal's; a decision does not choose them.
     */
    public record Assignment(
            String id,
            String issue,
            String name,
            String kind,
            String agent,
            String model,
            String workingState,
            String brief,
            String choice,
            @Nullable String effort,
            String basis) {

        /** An assignment as a decision names it, without the proposal's effort and basis. */
        public Assignment(
                final String id,
                final String issue,
                final String name,
                final String kind,
                final String agent,
                final String model,
                final String workingState,
                final String brief,
                final String choice) {
            this(id, issue, name, kind, agent, model, workingState, brief, choice, null, "");
        }
    }

    /** The kind of a helper inside its main task; a helper is no task of its own role. */
    public static final String HELPER = "HELPER";

    /** The issues, main and helpers of one proposed repository group. */
    public record Repository(
            String repository, List<String> issues, Main main, List<Assignment> subAgents) {
        /** Copies both lists to preserve proposal identity. */
        public Repository {
            issues = List.copyOf(issues);
            subAgents = List.copyOf(subAgents);
        }
    }

    /** The maximum reading rounds chosen for one issue. */
    public record IssueRounds(String issue, int rounds) {}

    /** Read-only input from the run; a workflow state is never a running-work record. */
    @FunctionalInterface
    public interface RunningWork {
        /** Answers the names of recorded active tasks of the story. */
        List<String> tasks(String story);

        /** Answers whether the run has an active project coordinator. */
        default boolean coordinatorActive() {
            return false;
        }

        /**
         * Answers the story's issues a Start may work again in the working state they stand in:
         * those its run raised with the reason a row's Start passes over.
         */
        default Set<String> again(final String story) {
            return Set.of();
        }
    }

    /** Proposes work without inventing running records. */
    public static WorkProposal propose(
            final Board board, final Work work, final String id, final String to) {
        return propose(board, work, id, to, story -> List.of());
    }

    /** Proposes work using only the board and explicitly supplied coordinator knowledge. */
    public static WorkProposal propose(
            final Board board,
            final Work work,
            final String id,
            final String to,
            final RunningWork running) {
        return propose(board, work, id, to, running, null);
    }

    /**
     * Proposes work for the story's issues {@code picked}, or, when null, for its least advanced
     * open issues the rule takes from.
     *
     * @param board the board
     * @param work the project's work rules
     * @param id the story
     * @param to the working state
     * @param running the run's activity
     * @param picked the story's issues named for the work, or null for the story's own
     * @return the proposal
     */
    public static WorkProposal propose(
            final Board board,
            final Work work,
            final String id,
            final String to,
            final RunningWork running,
            final @Nullable List<String> picked) {
        final Story story = story(board, id);
        // A story held back offers none of its issues.
        WorkRefusal.unlessFree(board, story.id(), story.state(), to);
        final WorkRule rule =
                picked == null ? rule(board, work, story, to) : target(board, work, story, to);
        bounded(story, to, rule.order());
        // An issue held back, by a warning or by a blocker not done, is offered on no path.
        final List<Held> held = new ArrayList<>();
        final List<Issue> open = free(board, work, to, issues(board, story, to, held), held);
        if (picked != null) {
            for (final Held each : held) {
                if (picked.contains(each.issue())) {
                    throw WorkRefusal.notAllowed(story.state(), to, each.reason());
                }
            }
        }
        final List<Issue> issues =
                picked == null
                        ? leastAdvanced(board, rule, agents(open))
                        : named(story, to, rule, open, picked, running.again(id));
        final List<String> manual =
                picked == null
                        ? open.stream()
                                .filter(i -> i.worker() == Worker.MANUAL)
                                .map(Issue::id)
                                .toList()
                        : List.of();
        final boolean reading = rule.role().reads();
        if (rule.role().readsAnothersWork()) {
            // Another task's work is read only where it waits, offered by the read of that place.
            throw WorkRefusal.notAllowed(
                    story.state(), to, "The rule " + to + " reads where the work waits.");
        }
        if (issues.isEmpty() && !agents(open).isEmpty()) {
            // An agents' issue held back in from is named too, so the person sees what would be
            // worked once it is free; one this rule would not take then is left out.
            final List<String> reasons = new ArrayList<>();
            reasons.add(standing(agents(open), to, rule));
            held.stream()
                    .filter(
                            h ->
                                    board.issue(h.issue())
                                            .filter(i -> i.worker() != Worker.MANUAL)
                                            .filter(i -> rule.from().contains(i.state()))
                                            .isPresent())
                    .limit(MOST_NAMED)
                    .forEach(h -> reasons.add(h.reason()));
            throw WorkRefusal.notAllowed(story.state(), to, String.join(" ", reasons));
        }
        if (issues.isEmpty() && !held.isEmpty()) {
            // Work never starts over what a hand edit or an open blocker leaves in doubt; the
            // person sees why, before the issues a person works.
            throw WorkRefusal.notAllowed(
                    story.state(), to, String.join(" ", held.stream().map(Held::reason).toList()));
        }
        if (issues.isEmpty() && !manual.isEmpty()) {
            throw WorkRefusal.notAllowed(
                    story.state(),
                    to,
                    "A person works every open issue of the story: "
                            + String.join(", ", manual)
                            + ".");
        }
        if (issues.isEmpty() && rule.then() != null) {
            throw WorkRefusal.notAllowed(story.state(), to, "A reading needs an open issue.");
        }
        final Map<String, List<Issue>> groups = new LinkedHashMap<>();
        if (rule.per() == WorkRule.Per.STORY) {
            groups.put(storyRepository(board, story, to, rule, agents(open)), issues);
        } else {
            for (final Issue issue : issues) {
                groups.computeIfAbsent(issue.repository(), key -> new ArrayList<>()).add(issue);
            }
            if (groups.isEmpty()) {
                throw WorkRefusal.notAllowed(
                        story.state(), to, "Repository work needs an open issue.");
            }
        }
        final List<Repository> repositories = new ArrayList<>();
        for (final Map.Entry<String, List<Issue>> group : groups.entrySet()) {
            final List<Assignment> helpers = new ArrayList<>();
            for (final Issue issue : group.getValue()) {
                final String brief = brief(issue, story, to);
                if (!reading && issue.parent() != null && story.issues().contains(issue.parent())) {
                    final Choice own = Choice.of(to, rule, board, List.of(issue));
                    helpers.add(
                            new Assignment(
                                    group.getKey() + "/" + issue.id() + "/helper",
                                    issue.id(),
                                    "builder",
                                    HELPER,
                                    own.agent(),
                                    own.model(),
                                    to,
                                    brief,
                                    "KEEP",
                                    own.effort(),
                                    own.basis()));
                }
            }
            // A careful choice for one issue of the repository is never lost to a lighter beside
            // it.
            final Choice chosen = Choice.of(to, rule, board, group.getValue());
            final Main main =
                    new Main(
                            "main",
                            rule.role(),
                            chosen.agent(),
                            chosen.model(),
                            rule.order(),
                            chosen.effort(),
                            chosen.basis(),
                            Offer.of(chosen));
            repositories.add(
                    new Repository(
                            group.getKey(),
                            group.getValue().stream().map(Issue::id).toList(),
                            main,
                            helpers));
        }
        return new WorkProposal(
                rule.modes(),
                repositories,
                running.coordinatorActive() ? "TELL" : "START",
                "",
                2,
                List.of(),
                board.revision(),
                manual,
                held);
    }

    /**
     * The repository the one task of a story works in: the project's own where it names no other
     * repository, else the one the rule names, else the one every open issue of the story lies in.
     */
    private static String storyRepository(
            final Board board,
            final Story story,
            final String to,
            final WorkRule rule,
            final List<Issue> open) {
        if (board.repositories().isEmpty()) {
            throw WorkRefusal.notAllowed(story.state(), to, "The project names no own repository.");
        }
        if (board.repositories().size() == 1) {
            return board.repositories().getFirst().name();
        }
        if (rule.repository() != null) {
            return rule.repository();
        }
        final Set<String> lying = new java.util.TreeSet<>();
        open.forEach(i -> lying.add(i.repository()));
        if (lying.size() == 1) {
            return lying.iterator().next();
        }
        throw WorkRefusal.notAllowed(
                story.state(),
                to,
                "The rule "
                        + to
                        + " works per story, and no task works in the project's own repository: name"
                        + " the repository with 'repository' in the rule in stories/work.yml, or"
                        + " keep the story's open issues in one repository; they lie in "
                        + spoken(List.copyOf(lying))
                        + ".");
    }

    /** Why an issue of the project's own repository is held where the project names others. */
    static final String OWN_REPOSITORY =
            "No task works in the project's own repository, since the project names other"
                    + " repositories.";

    static Story story(final Board board, final String id) {
        Ids.story(id);
        final java.util.Optional<String> twice = board.twice(id);
        if (twice.isPresent()) {
            // Both stories are on the board, so "no such story" would send the person looking.
            throw WorkRefusal.notAllowed("", "", twice.get());
        }
        return board.story(id).orElseThrow(() -> WorkRefusal.noSuchStory(id));
    }

    /**
     * The sound rule of the working state {@code to} for the story's own work. The story's work is
     * judged from its issues, which {@link #propose} reads after it; only a story with no open
     * issue and nothing held, which has no issue to judge by, is judged by its own state.
     */
    static WorkRule rule(final Board board, final Work work, final Story story, final String to) {
        final WorkRule rule = target(board, work, story, to);
        if (!rule.from().contains(story.state())) {
            final List<Held> held = new ArrayList<>();
            if (issues(board, story, to, held).isEmpty() && held.isEmpty()) {
                throw WorkRefusal.notAllowed(
                        story.state(), to, "The rule does not allow work from this state.");
            }
        }
        return rule;
    }

    /**
     * The sound rule of the working state {@code to}: for the story's own work one judged from its
     * issues, for issues a person named one whatever the story's state, since each named issue is
     * checked against it.
     */
    static WorkRule rule(
            final Board board,
            final Work work,
            final Story story,
            final String to,
            final @Nullable List<String> picked) {
        return picked == null ? rule(board, work, story, to) : target(board, work, story, to);
    }

    /** The sound rule of the working state {@code to}, whatever the story's state. */
    private static WorkRule target(
            final Board board, final Work work, final Story story, final String to) {
        if (!board.workflow().states().contains(to)) {
            throw WorkRefusal.invalidSettings();
        }
        final WorkRule rule = WorkRules.check(board.workflow(), work).rules().get(to);
        if (rule == null) {
            throw WorkRefusal.notAllowed(story.state(), to, "The target has no sound work rule.");
        }
        return rule;
    }

    /**
     * The least advanced of the agents' open issues standing where the rule takes work from, as a
     * move of the story moves them, so an issue further on is never worked again.
     */
    private static List<Issue> leastAdvanced(
            final Board board, final WorkRule rule, final List<Issue> agents) {
        final List<String> order = board.workflow().states();
        final List<Issue> ready =
                agents.stream().filter(i -> rule.from().contains(i.state())).toList();
        final int least = ready.stream().mapToInt(i -> order.indexOf(i.state())).min().orElse(-1);
        return ready.stream().filter(i -> order.indexOf(i.state()) == least).toList();
    }

    /**
     * The issues a person named for the work, each once, each an open issue of the story an agent
     * works, standing where the rule takes work from, or in the working state itself where {@code
     * again} holds it; any other list is refused whole.
     */
    private static List<Issue> named(
            final Story story,
            final String to,
            final WorkRule rule,
            final List<Issue> open,
            final List<String> chosen,
            final Set<String> again) {
        if (chosen.isEmpty()) {
            throw WorkRefusal.notAllowed(story.state(), to, "Name at least one issue.");
        }
        if (new java.util.HashSet<>(chosen).size() != chosen.size()) {
            throw WorkRefusal.notAllowed(story.state(), to, "Name each issue once.");
        }
        final List<Issue> named = new ArrayList<>();
        for (final String id : chosen) {
            final Issue issue =
                    open.stream()
                            .filter(i -> i.id().equals(id))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            WorkRefusal.notAllowed(
                                                    story.state(),
                                                    to,
                                                    "A named issue is no open issue of the story."));
            if (issue.worker() == Worker.MANUAL) {
                throw WorkRefusal.notAllowed(
                        story.state(),
                        to,
                        "A person works " + id + ", so no agent's task starts on it.");
            }
            // Only a raised row's Start works its issue again where it stands.
            if (!rule.from().contains(issue.state())
                    && !(again.contains(id) && issue.state().equals(to))) {
                throw WorkRefusal.notAllowed(
                        issue.state(), to, "The rule does not allow work from this state.");
            }
            named.add(issue);
        }
        return named;
    }

    /**
     * What holds an issue back from work, in a person's words: each blocker on the board that
     * stands neither in the review state, where its builder calls it finished, nor in a closed
     * state, or that the board lacks, and each wait outside the board not known to be done; empty
     * when nothing does. A blocker sent back from review to rework holds again.
     *
     * @param board the board
     * @param issue the issue
     * @return what it waits on, the board's blockers first
     */
    public static List<String> openBlockers(final Board board, final Issue issue) {
        final Set<String> done = doneStates(board);
        return openBlockers(issue, id -> board.issue(id).orElse(null), done);
    }

    /**
     * The open blockers of an issue as {@link #openBlockers(Board, Issue)} lists them, for a caller
     * that has indexed the board's issues and the done states once.
     *
     * @param issue the issue
     * @param find finds an issue of the board by id, or null
     * @param done the states of a blocker that is done, as {@link #doneStates(Board)} answers
     * @return the blockers not done, as the board's ids and the waits' words
     */
    public static List<String> openBlockers(
            final Issue issue,
            final java.util.function.Function<String, @Nullable Issue> find,
            final Set<String> done) {
        final List<String> held = new ArrayList<>();
        for (final String blocker : issue.blockedBy()) {
            final Issue found = find.apply(blocker);
            if (found == null || !done.contains(found.state())) {
                held.add(blocker);
            }
        }
        for (final Wait wait : issue.waitsOn()) {
            if (wait.holds()) {
                held.add(wait.spoken());
            }
        }
        return held;
    }

    /**
     * The states a blocker stands in once it is done: the closed ones and the review state.
     *
     * @param board the board
     * @return the states
     */
    public static Set<String> doneStates(final Board board) {
        final Set<String> done = new java.util.HashSet<>(board.workflow().closed());
        StoryState.of(board.workflow(), List.of()).ifPresent(rule -> done.add(rule.review()));
        return done;
    }

    /**
     * Whether blockers hold issues back from the work of the working state {@code to}: only from
     * the building rule, the one that builds and pushes (no result, no reading) and takes work from
     * the workflow's backlog state. Analysis, estimation and every other work take a blocked issue
     * like any other. Where the workflow tells no backlog state, or names no rule for {@code to},
     * blockers hold under every rule, as nothing tells the building rule apart.
     *
     * @param board the board
     * @param work the project's work rules
     * @param to the working state
     * @return true when a blocker not done holds an issue back from that work
     */
    public static boolean blockersHold(final Board board, final Work work, final String to) {
        return blockersHoldIn(board.workflow(), work, to);
    }

    /** Whether blockers hold issues back, judged on the workflow alone. */
    static boolean blockersHoldIn(final Workflow workflow, final Work work, final String to) {
        final WorkRule rule = work.rules().get(to);
        final java.util.Optional<StoryState> states = StoryState.of(workflow, List.of());
        if (rule == null || states.isEmpty()) {
            return true;
        }
        return rule.result() == null
                && rule.blocked() == null
                && rule.from().contains(states.get().backlog());
    }

    /**
     * Whether a blocker on the board no longer holds the issues it blocks: it stands in a closed
     * state, or in the review state, where its builder calls it finished. With no review state in
     * the workflow, only a closed state counts.
     *
     * @param board the board
     * @param blocker the blocker, an issue of the board
     * @return true when it holds nothing back
     */
    public static boolean blockerDone(final Board board, final Issue blocker) {
        return doneStates(board).contains(blocker.state());
    }

    /**
     * Why issues are not offered, for example {@code AA2 waits on AA1 and other-org/lib#7. Work on
     * it starts once that is done.}
     *
     * @param board the board
     * @param issues the issues held back
     * @return the words
     */
    static String waiting(final Board board, final List<Issue> issues) {
        final List<String> named =
                issues.stream()
                        .limit(MOST_NAMED)
                        .map(i -> i.id() + " waits on " + spoken(openBlockers(board, i)))
                        .toList();
        final String more =
                issues.size() > MOST_NAMED ? " and " + (issues.size() - MOST_NAMED) + " more" : "";
        return String.join("; ", named) + more + ". Work on it starts once that is done.";
    }

    /** How many open issues a refusal names before it only counts the rest, to keep it short. */
    private static final int MOST_NAMED = 10;

    /**
     * Where the agents' open issues stand and where the rule takes from, so a person sees why
     * nothing starts, for example {@code AA2 stands in Idea; Implementing takes from Backlog and
     * Rework.}
     */
    private static String standing(final List<Issue> agents, final String to, final WorkRule rule) {
        final List<String> named =
                agents.stream()
                        .limit(MOST_NAMED)
                        .map(i -> i.id() + " stands in " + i.state())
                        .toList();
        final String more =
                agents.size() > MOST_NAMED ? " and " + (agents.size() - MOST_NAMED) + " more" : "";
        return String.join(", ", named)
                + more
                + "; "
                + to
                + " takes from "
                + spoken(rule.from())
                + ".";
    }

    /** Names joined as words: {@code A}, {@code A and B}, {@code A, B and C}. */
    private static String spoken(final List<String> names) {
        if (names.size() < 2) {
            return String.join("", names);
        }
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    /** The issues an agent works; one a person works never gets an agent's task. */
    private static List<Issue> agents(final List<Issue> issues) {
        return issues.stream().filter(i -> i.worker() != Worker.MANUAL).toList();
    }

    /**
     * The open issues nothing holds back, each one held back added to {@code held} with its reason,
     * so it is named but never worked. A warning that holds work holds under every rule; a blocker
     * or an outside wait only under the building rule ({@link #blockersHold}).
     */
    static List<Issue> free(
            final Board board,
            final Work work,
            final String to,
            final List<Issue> open,
            final @Nullable List<Held> held) {
        final boolean blockers = blockersHold(board, work, to);
        final String own =
                board.repositories().size() > 1 ? board.repositories().getFirst().name() : null;
        final List<Issue> free = new ArrayList<>();
        for (final Issue issue : open) {
            final java.util.Optional<String> reason =
                    java.util.Optional.ofNullable(
                                    issue.repository().equals(own) ? OWN_REPOSITORY : null)
                            .or(() -> board.holdsWork(issue.id()))
                            .or(
                                    () ->
                                            !blockers || openBlockers(board, issue).isEmpty()
                                                    ? java.util.Optional.empty()
                                                    : java.util.Optional.of(
                                                            waiting(board, List.of(issue))));
            if (reason.isEmpty()) {
                free.add(issue);
            } else if (held != null) {
                held.add(new Held(issue.id(), reason.get()));
            }
        }
        return free;
    }

    /**
     * The story's open issues and their open sub-issues; an id the board holds twice is added to
     * {@code held}, since it names no one issue.
     */
    private static List<Issue> issues(
            final Board board, final Story story, final String to, final List<Held> held) {
        final Map<String, Issue> named = new LinkedHashMap<>();
        for (final String id : story.issues()) {
            final java.util.Optional<String> twice = board.twice(id);
            if (twice.isPresent()) {
                held.add(new Held(id, twice.get()));
                continue;
            }
            final Issue issue =
                    board.issue(id)
                            .orElseThrow(
                                    () ->
                                            WorkRefusal.notAllowed(
                                                    story.state(),
                                                    to,
                                                    "The board lacks an issue of the story."));
            named.put(id, issue);
        }
        final Map<String, Issue> open = new LinkedHashMap<>();
        for (final Issue parent : named.values()) {
            // Named under its parent when the story names that too, else as an issue of its own.
            if (parent.parent() != null && named.containsKey(parent.parent())) {
                continue;
            }
            if (!board.workflow().closed().contains(parent.state())) {
                open.put(parent.id(), parent);
            }
            for (final Issue child : BoardIndex.of(board).children(parent.id())) {
                if (parent.repository().equals(child.repository())
                        && !board.workflow().closed().contains(child.state())) {
                    open.put(child.id(), child);
                }
            }
        }
        return List.copyOf(open.values());
    }

    static String brief(final Issue issue, final Story story, final String to) {
        final StringBuilder brief = new StringBuilder(issue.id() + " — " + issue.title());
        bounded(story, to, brief);
        final String marker = "**What must be true.**";
        boolean paragraph = false;
        final var lines = issue.text().lines().iterator();
        while (lines.hasNext()) {
            String line = lines.next();
            if (!paragraph) {
                if (!line.startsWith(marker)) {
                    continue;
                }
                paragraph = true;
                line = line.substring(marker.length()).strip();
                if (line.isEmpty()) {
                    continue;
                }
            } else if (line.isBlank() || line.startsWith("#")) {
                break;
            }
            line = line.stripTrailing();
            if (Character.codePointCount(brief, 0, brief.length())
                            + 1
                            + line.codePointCount(0, line.length())
                    > 4000) {
                throw WorkRefusal.notAllowed(
                        story.state(), to, "A work brief exceeds 4000 characters.");
            }
            brief.append('\n').append(line);
        }
        return brief.toString();
    }

    private static void bounded(final Story story, final String to, final CharSequence brief) {
        if (Character.codePointCount(brief, 0, brief.length()) > 4000) {
            throw WorkRefusal.notAllowed(
                    story.state(), to, "A work brief exceeds 4000 characters.");
        }
    }
}
