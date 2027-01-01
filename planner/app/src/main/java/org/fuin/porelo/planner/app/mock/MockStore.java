package org.fuin.porelo.planner.app.mock;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ResultText;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Serves the window's mock board from memory for the window's tests and saves moves into it; it
 * reaches no Git and no network.
 */
public final class MockStore implements PlanningStore {

    /** When the window's stand-in board says the tracker confirmed it. */
    private static final java.time.Instant CONFIRMED =
            java.time.Instant.parse("2026-12-09T09:00:00Z");

    /** Where the mock board lies on the class path. */
    public static final String BOARD = "mock/board.json";

    /**
     * The story whose save over more than one repository saves the first and fails the next, so the
     * window can test a partly saved batch.
     */
    public static final String PARTLY_SAVED = "ST292"; // a mock board's story, not-a-citation

    private static final String REVISION_PREFIX = "mock@";

    // A misspelled or missing field in the board must stop the start, not serve less.
    private static final JsonMapper MAPPER =
            JsonMapper.builder()
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .addMixIn(Issue.class, WithoutVersions.IssueMixIn.class)
                    .build();

    /**
     * The mock board as {@code mock/board.json} holds it.
     *
     * @param revision the board's fixed revision
     * @param repositories the project's repositories, its own first
     * @param workflow the states, phases and closed states
     * @param roles the roles of the project's tasks by name, in the shape of {@code
     *     stories/work.yml}
     * @param work the work rule per working state, in the shape of {@code stories/work.yml}
     * @param faults what the store could not read, in words
     * @param stories every story
     * @param issues every issue
     * @param labels the labels of the items that carry any, by id, in their order
     */
    record BoardFile(
            String revision,
            List<String> repositories,
            Workflow workflow,
            Map<String, RoleFile> roles,
            Map<String, RuleFile> work,
            List<String> faults,
            List<StoryFile> stories,
            List<Issue> issues,
            Map<String, List<String>> labels) {}

    /**
     * One story as {@code mock/board.json} holds it: its values, without a version, which the mock
     * takes over them as it does after every save.
     *
     * @param id its id
     * @param title its title
     * @param state its state
     * @param priority its priority
     * @param size its size, or null
     * @param issues the ids of the issues it needs, in its order
     * @param description its body
     * @param link where a person reads it, or null
     * @param issuesWhole whether {@code issues} holds every issue it names
     * @param closedAt when it was closed as completed, or null
     * @param warnings what the store could not read in it
     */
    record StoryFile(
            String id,
            String title,
            String state,
            String priority,
            @Nullable String size,
            List<String> issues,
            String description,
            java.net.@Nullable URI link,
            boolean issuesWhole,
            java.time.@Nullable Instant closedAt,
            List<org.fuin.porelo.planner.store.Warning> warnings) {

        /**
         * The story, its state its own stored value only when closed, as the mock gives every story
         * after a save, so a save leaves an untouched story's version as it was.
         */
        Story story(final Workflow workflow, final List<String> labels) {
            return new Story(
                    id,
                    title,
                    state,
                    workflow.closed().contains(state),
                    priority,
                    size,
                    issues,
                    description,
                    link,
                    issuesWhole,
                    closedAt,
                    warnings,
                    labels);
        }
    }

    /**
     * One work rule as {@code stories/work.yml} writes it.
     *
     * @param from the states the work starts from
     * @param done the state its success leads to
     * @param then the working state that follows, or null
     * @param blocked the working state blocking findings lead to, or null
     * @param per {@code story} or {@code repository}
     * @param modes the modes, the first the default
     * @param order the order the task is given
     * @param models the model per agent
     * @param risks what the rule chooses per risk, by the risk's name, or null for nothing
     * @param result what the stage hands back instead of pushing, or null when it pushes
     * @param role the name of the role its task takes, one of the board's roles
     * @param repository the repository a task per story works in, or null
     */
    record RuleFile(
            List<String> from,
            String done,
            @Nullable String then,
            @Nullable String blocked,
            String per,
            List<String> modes,
            String order,
            Map<String, String> models,
            @Nullable Map<String, RiskFile> risks,
            WorkRule.@Nullable Result result,
            String role,
            @Nullable String repository) {}

    /**
     * One role as {@code stories/work.yml} writes it, under its name.
     *
     * @param end how its task ends, by the end kind's name
     * @param workspace its workspace, in Porelo's word
     * @param readLanded whether its task also reads the forwarded work of the tasks whose build it
     *     reads
     * @param projectServices whether its task has the project's services
     * @param rights its rights, in Porelo's words
     */
    record RoleFile(
            String end,
            String workspace,
            boolean readLanded,
            boolean projectServices,
            List<String> rights) {}

    /**
     * What a rule of the mock board chooses for one risk.
     *
     * @param models the model per agent, empty when it names none
     * @param effort the effort, or null when it names none
     */
    record RiskFile(Map<String, String> models, @Nullable String effort) {}

    private final Board initial;

    /** The project's work rules, which stand beside the board and no save changes. */
    private final Work work;

    private volatile Board current;

    // Guarded by this store's monitor, as every change of the board is.
    private int saves;

    /** The fields of each issue the board does not show, as set; guarded by the monitor. */
    private final Map<String, Map<Fields.Field, Object>> kept = new java.util.HashMap<>();

    /** The reasons kept with each closed item, in the order saved; guarded by the monitor. */
    private final Map<String, List<Writes.Reason>> reasons = new java.util.HashMap<>();

    private static final Writes NOTHING = new Writes(Map.of(), Map.of());

    private static final Pattern ID = Pattern.compile("([A-Z]+)([0-9]+)");

    /**
     * Makes a store serving a board until it is changed or reset.
     *
     * @param board the board a reset restores
     */
    public MockStore(final Board board) {
        this(board, new Work(Map.of(), List.of()));
    }

    /**
     * Makes a store serving a board until it is changed or reset, and the project's work rules.
     *
     * @param board the board a reset restores
     * @param work the project's work rules
     */
    public MockStore(final Board board, final Work work) {
        this.initial = board;
        this.work = work;
        this.current = board;
    }

    /**
     * The project's work rules.
     *
     * @return the rules, the same for as long as the store is served
     */
    public Work work() {
        return work;
    }

    /**
     * Makes a store of its own on the board this one was made with, so a project's moves leave
     * another's board as it was.
     *
     * @return the new store
     */
    public MockStore copy() {
        return new MockStore(initial, work);
    }

    /**
     * Reads the mock board from the class path.
     *
     * @return a store serving it
     * @throws IllegalStateException if the board is missing or not sound
     */
    public static MockStore fromClassPath() {
        try (InputStream in = MockStore.class.getClassLoader().getResourceAsStream(BOARD)) {
            if (in == null) {
                throw new IllegalStateException(
                        "The mock board " + BOARD + " is not on the class path");
            }
            return read(in);
        } catch (final IOException e) {
            throw new UncheckedIOException("The mock board " + BOARD + " could not be read", e);
        }
    }

    /**
     * Reads a board and its work rules in the shape of {@code mock/board.json}.
     *
     * @param in the board's JSON
     * @return a store serving both
     * @return the board
     * @throws IllegalStateException if the JSON does not hold a sound board
     */
    static MockStore read(final InputStream in) {
        final BoardFile file;
        try {
            file = MAPPER.readValue(in, BoardFile.class);
        } catch (final RuntimeException e) {
            throw new IllegalStateException("The mock board is not sound: " + e.getMessage(), e);
        }
        final Map<String, Role> roles = new LinkedHashMap<>();
        file.roles().forEach((name, role) -> roles.put(name, role(name, role)));
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        file.work().forEach((state, rule) -> rules.put(state, rule(state, rule, roles)));
        // Corrections are offered for an issue's state alone, which every store offers.
        final Work work = new Work(rules, file.faults(), roles);
        final org.fuin.porelo.planner.store.Correction move =
                org.fuin.porelo.planner.store.Correction.ofState(file.workflow());
        final Board board =
                new Board(
                        new Revision(file.revision()),
                        file.workflow(),
                        file.stories().stream()
                                .map(
                                        story ->
                                                story.story(
                                                        file.workflow(),
                                                        file.labels()
                                                                .getOrDefault(
                                                                        story.id(), List.of())))
                                .toList(),
                        file.issues().stream()
                                .map(
                                        issue ->
                                                labelled(
                                                                issue,
                                                                file.labels()
                                                                        .getOrDefault(
                                                                                issue.id(),
                                                                                List.of()))
                                                        .withWarnings(
                                                                offering(issue.warnings(), move)))
                                .toList(),
                        // The mock board knows no project.yml, so each repository's folder is its
                        // name.
                        org.fuin.porelo.planner.store.ProjectRepository.named(file.repositories()));
        return new MockStore(board, work);
    }

    /** The issue carrying its labels, its version taken over them too. */
    private static Issue labelled(final Issue issue, final List<String> labels) {
        return new Issue(
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        issue.size(),
                        issue.blockedBy(),
                        issue.parent(),
                        issue.link(),
                        issue.text(),
                        issue.worker(),
                        issue.risk(),
                        issue.estimate(),
                        issue.minutes(),
                        issue.priority(),
                        issue.warnings(),
                        issue.waitsOn(),
                        labels)
                .withStateSince(issue.stateSince())
                .withTokens(issue.tokens())
                .withPlan(issue.plan());
    }

    /** Each warning about the state alone with the correction given, the others with none. */
    private static List<org.fuin.porelo.planner.store.Warning> offering(
            final List<org.fuin.porelo.planner.store.Warning> warnings,
            final org.fuin.porelo.planner.store.@Nullable Correction correction) {
        return warnings.stream()
                .map(
                        warning ->
                                warning.offering(
                                        warning.kind()
                                                                .equals(
                                                                        org.fuin.porelo.planner
                                                                                .store.Warning
                                                                                .STATE_OUTSIDE_WORKFLOW)
                                                        || warning.kind()
                                                                .equals(
                                                                        org.fuin.porelo.planner
                                                                                .store.Warning
                                                                                .NO_STATE)
                                                ? correction
                                                : null))
                .toList();
    }

    private static Role role(final String name, final RoleFile role) {
        final Role read =
                new Role(
                        name,
                        Role.End.valueOf(role.end()),
                        Role.Workspace.of(role.workspace())
                                .orElseThrow(() -> unsound(name, "workspace")),
                        role.readLanded(),
                        role.projectServices(),
                        role.rights().stream()
                                .map(
                                        right ->
                                                Role.Right.of(right)
                                                        .orElseThrow(() -> unsound(name, "rights")))
                                .toList());
        if (!read.broken().isEmpty()) {
            throw new IllegalStateException(
                    "The mock board's role " + name + " breaks " + read.broken());
        }
        return read;
    }

    private static IllegalStateException unsound(final String role, final String member) {
        return new IllegalStateException(
                "The mock board's role " + role + " has a " + member + " Porelo does not know");
    }

    private static WorkRule rule(
            final String state, final RuleFile rule, final Map<String, Role> roles) {
        final Role role = roles.get(rule.role());
        if (role == null) {
            throw new IllegalStateException(
                    "The mock board's rule for "
                            + state
                            + " names the role '"
                            + rule.role()
                            + "', which its roles do not define");
        }
        final WorkRule.Per per =
                switch (rule.per()) {
                    case "story" -> WorkRule.Per.STORY;
                    case "repository" -> WorkRule.Per.REPOSITORY;
                    default ->
                            throw new IllegalStateException(
                                    "The mock board's rule for "
                                            + state
                                            + " has per '"
                                            + rule.per()
                                            + "', neither story nor repository");
                };
        return new WorkRule(
                rule.from(),
                rule.done(),
                rule.then(),
                rule.blocked(),
                per,
                rule.modes(),
                rule.order(),
                rule.models(),
                risks(rule.risks()),
                rule.result(),
                role,
                rule.repository());
    }

    private static Map<Risk, WorkRule.ForRisk> risks(final @Nullable Map<String, RiskFile> risks) {
        final Map<Risk, WorkRule.ForRisk> chosen = new LinkedHashMap<>();
        if (risks != null) {
            risks.forEach(
                    (name, risk) ->
                            chosen.put(
                                    Risk.valueOf(name),
                                    new WorkRule.ForRisk(risk.models(), risk.effort())));
        }
        return chosen;
    }

    /** The mock board stands for a project a tracker keeps, one no forge is behind. */
    @Override
    public Tracker tracker() {
        return Tracker.adapter("mock", "Mock tracker");
    }

    @Override
    public Board board() {
        return current;
    }

    /**
     * The window's stand-in board is confirmed at one fixed time, as the mock board it compares.
     */
    @Override
    public java.util.Optional<java.time.Instant> confirmedAt(final Board board) {
        return java.util.Optional.of(CONFIRMED);
    }

    /**
     * The window's stand-in board was read at that same fixed time, so its held saves tell the
     * values they would change beside the board's, a move back among them.
     */
    @Override
    public java.util.Optional<java.time.Instant> boardReadAt(final Board board) {
        return java.util.Optional.of(CONFIRMED);
    }

    @Override
    public Board refresh() {
        return current;
    }

    /**
     * Saves the writes into the board, all of them or none, and answers it with the next revision;
     * a batch moving issues of {@link #PARTLY_SAVED} in more than one repository saves only those
     * of the first repository pushed and names the next as failed.
     *
     * @throws StoreException.StaleRevision if the board moved since that revision
     * @throws StoreException.PartlySaved for a batch over the fixed story's repositories
     */
    @Override
    public synchronized Board save(final Revision revision, final Writes writes) {
        final Board board = current;
        if (!board.revision().equals(revision)) {
            throw new StoreException.StaleRevision(board.revision().value());
        }
        if (writes.none()) {
            return board;
        }
        final List<String> order = pushOrder(board, writes);
        if (order.size() > 1 && movesPartlySavedStory(board, writes)) {
            final String pushed = order.getFirst();
            current = saved(board, only(board, writes, pushed));
            throw new StoreException.PartlySaved(
                    order.get(1),
                    List.of(pushed),
                    "The mock refuses the push of "
                            + order.get(1)
                            + " for a batch over the issues of "
                            + PARTLY_SAVED);
        }
        current = saved(board, writes);
        keep(writes.issueReasons());
        keep(writes.storyReasons());
        return current;
    }

    /** Sets the topic labels of an issue or a story and keeps every other label it carries. */
    @Override
    public boolean setsLabels() {
        return true;
    }

    /** Whether a move's reason is kept: in memory, with the item it closes. */
    @Override
    public boolean keepsReasons() {
        return true;
    }

    /**
     * Answers the reasons kept with an item.
     *
     * @param id the story's or the issue's id
     * @return its reasons, in the order saved
     */
    synchronized List<Writes.Reason> reasons(final String id) {
        return List.copyOf(reasons.getOrDefault(id, List.of()));
    }

    /**
     * Keeps each reason once per item, state and text, as a store writing marked comments does: a
     * new text after a reopen is kept again.
     */
    private void keep(final Map<String, Writes.Reason> given) {
        given.forEach(
                (id, reason) -> {
                    final List<Writes.Reason> held =
                            reasons.computeIfAbsent(id, key -> new ArrayList<>());
                    if (!held.contains(reason)) {
                        held.add(reason);
                    }
                });
    }

    /**
     * Saves a stage's result into the board in memory: each issue's state, size and a text built
     * from the result, or for a readiness check each issue's state and why one is not ready kept as
     * its reason; refused as a whole when an issue no longer stands in the state the stage
     * completes or where the result moves it, or would move to a closed state.
     */
    @Override
    public synchronized Board saveResult(
            final Revision revision, final StageResult result, final @Nullable StageEntry stage) {
        final Board board = fresh(revision);
        final Map<String, StageResult.ForIssue> given = new LinkedHashMap<>();
        final Map<String, String> states = new LinkedHashMap<>();
        // A readiness check moves its issues alone and keeps why one is not ready.
        final Map<String, Writes.Reason> notReady = new LinkedHashMap<>();
        for (final StageResult.Verdict verdict : result.verdicts()) {
            final Issue known = issueOf(board, verdict.id());
            if (!known.state().equals(verdict.from()) && !known.state().equals(verdict.to())) {
                throw new StoreException.NotSavable(
                        verdict.id(),
                        "It stands in " + known.state() + ", not in " + verdict.from());
            }
            if (!board.workflow().states().contains(verdict.to())
                    || board.workflow().closed().contains(verdict.to())) {
                throw new StoreException.NotSavable(verdict.id(), "It moves to no open state");
            }
            states.put(verdict.id(), verdict.to());
            final String reason = verdict.reason();
            if (reason != null) {
                notReady.put(verdict.id(), new Writes.Reason(verdict.to(), reason));
            }
        }
        for (final StageResult.ForIssue issue : result.issues()) {
            final Issue known = issueOf(board, issue.id());
            if (!known.state().equals(issue.from()) && !known.state().equals(issue.to())) {
                throw new StoreException.NotSavable(
                        issue.id(), "It stands in " + known.state() + ", not in " + issue.from());
            }
            if (!board.workflow().states().contains(issue.to())
                    || board.workflow().closed().contains(issue.to())) {
                throw new StoreException.NotSavable(issue.id(), "It moves to no open state");
            }
            given.put(issue.id(), issue);
            states.put(issue.id(), issue.to());
        }
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            final StageResult.ForIssue written = given.get(issue.id());
            issues.add(
                    written == null
                            ? issue
                            : new Issue(
                                            issue.id(),
                                            issue.repository(),
                                            issue.title(),
                                            issue.state(),
                                            written.size(),
                                            issue.blockedBy(),
                                            issue.parent(),
                                            issue.link(),
                                            ResultText.withoutHead(issue.text(), written),
                                            issue.worker(),
                                            issue.risk(),
                                            issue.estimate(),
                                            issue.minutes(),
                                            issue.priority(),
                                            issue.warnings(),
                                            issue.waitsOn())
                                    .withLabels(issue.labels())
                                    .withStateSince(issue.stateSince())
                                    .withTokens(issue.tokens())
                                    .withPlan(issue.plan()));
        }
        final Board sized =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        issues,
                        board.repositories(),
                        board.faults(),
                        false,
                        List.of(),
                        List.of(),
                        board.takes());
        current = saved(sized, new Writes(states, Map.of()));
        keep(notReady);
        return current;
    }

    /**
     * Sets an issue's fields in memory: its size, estimate and priority on the board, and all but
     * its size kept beside it with its rank.
     */
    @Override
    public synchronized Board setFields(
            final Revision revision, final String issue, final Fields fields) {
        final Board board = fresh(revision);
        final Issue held = issueOf(board, issue);
        final Map<Fields.Field, Object> values =
                kept.computeIfAbsent(issue, id -> new java.util.EnumMap<>(Fields.Field.class));
        final Map<Fields.Field, @Nullable Object> asked =
                new java.util.EnumMap<>(Fields.Field.class);
        asked.put(Fields.Field.ESTIMATE, fields.estimateMinutes());
        asked.put(Fields.Field.PRIORITY, fields.priority());
        asked.put(Fields.Field.RANK, fields.rank());
        boolean changes =
                fields.named().contains(Fields.Field.SIZE)
                        && !java.util.Objects.equals(fields.size(), held.size());
        for (final Map.Entry<Fields.Field, @Nullable Object> entry : asked.entrySet()) {
            changes |=
                    fields.named().contains(entry.getKey())
                            && !java.util.Objects.equals(
                                    entry.getValue(), values.get(entry.getKey()));
        }
        if (!changes) {
            // Values equal to the issue's save nothing, as the description says.
            return board;
        }
        keep(values, fields, Fields.Field.ESTIMATE, fields.estimateMinutes());
        keep(values, fields, Fields.Field.PRIORITY, fields.priority());
        keep(values, fields, Fields.Field.RANK, fields.rank());
        final List<Issue> issues = new ArrayList<>();
        for (final Issue known : board.issues()) {
            issues.add(
                    known.id().equals(issue)
                                    && (fields.named().contains(Fields.Field.SIZE)
                                            || fields.named().contains(Fields.Field.ESTIMATE)
                                            || fields.named().contains(Fields.Field.PRIORITY))
                            ? new Issue(
                                            known.id(),
                                            known.repository(),
                                            known.title(),
                                            known.state(),
                                            fields.named().contains(Fields.Field.SIZE)
                                                    ? fields.size()
                                                    : known.size(),
                                            known.blockedBy(),
                                            known.parent(),
                                            known.link(),
                                            known.text(),
                                            known.worker(),
                                            known.risk(),
                                            fields.named().contains(Fields.Field.ESTIMATE)
                                                    ? estimate(fields.estimateMinutes())
                                                    : known.estimate(),
                                            known.minutes(),
                                            fields.named().contains(Fields.Field.PRIORITY)
                                                    ? fields.priority()
                                                    : known.priority(),
                                            fields.named().contains(Fields.Field.PRIORITY)
                                                            && fields.priority() != null
                                                    ? prioritized(known.warnings())
                                                    : known.warnings(),
                                            known.waitsOn())
                                    .withLabels(known.labels())
                                    .withStateSince(known.stateSince())
                                    .withTokens(known.tokens())
                                    .withPlan(known.plan())
                            : known);
        }
        current = saved(withItems(board, board.stories(), issues), NOTHING);
        return current;
    }

    /**
     * Sets a story's issue list in memory, an issue another story holds leaving it; an open story's
     * state follows them again.
     */
    @Override
    public synchronized Board setStoryIssues(
            final Revision revision, final String story, final List<String> issues) {
        final Board board = fresh(revision);
        if (board.story(story)
                .orElseThrow(() -> new StoreException.NoSuchStory(story))
                .issues()
                .equals(issues)) {
            return board;
        }
        final List<Story> stories = new ArrayList<>();
        for (final Story known : leaving(board.stories(), issues, story)) {
            stories.add(
                    known.id().equals(story)
                            ? new Story(
                                            known.id(),
                                            known.title(),
                                            known.state(),
                                            known.priority(),
                                            known.size(),
                                            issues,
                                            known.description(),
                                            known.link(),
                                            known.issuesWhole(),
                                            known.warnings())
                                    .withLabels(known.labels())
                            : known);
        }
        current = saved(withItems(board, stories, board.issues()), NOTHING);
        return current;
    }

    /**
     * The stories with each issue named taken out of every story but the one it moves to, which
     * keeps its own list.
     */
    private static List<Story> leaving(
            final List<Story> stories, final List<String> issues, final @Nullable String to) {
        final List<Story> left = new ArrayList<>();
        for (final Story known : stories) {
            if (known.id().equals(to) || known.issues().stream().noneMatch(issues::contains)) {
                left.add(known);
                continue;
            }
            left.add(
                    new Story(
                                    known.id(),
                                    known.title(),
                                    known.state(),
                                    known.priority(),
                                    known.size(),
                                    known.issues().stream()
                                            .filter(id -> !issues.contains(id))
                                            .toList(),
                                    known.description(),
                                    known.link(),
                                    known.issuesWhole(),
                                    known.warnings())
                            .withLabels(known.labels()));
        }
        return left;
    }

    /** Sets an issue's blockers in memory. */
    @Override
    public synchronized Board setBlockedBy(
            final Revision revision, final String issue, final List<String> blockedBy) {
        final Board board = fresh(revision);
        if (issueOf(board, issue).blockedBy().equals(blockedBy)) {
            return board;
        }
        final List<Issue> issues = new ArrayList<>();
        for (final Issue known : board.issues()) {
            issues.add(
                    known.id().equals(issue)
                            ? new Issue(
                                            known.id(),
                                            known.repository(),
                                            known.title(),
                                            known.state(),
                                            known.size(),
                                            blockedBy,
                                            known.parent(),
                                            known.link(),
                                            known.text(),
                                            known.worker(),
                                            known.risk(),
                                            known.estimate(),
                                            known.minutes(),
                                            known.priority(),
                                            known.warnings(),
                                            known.waitsOn())
                                    .withLabels(known.labels())
                                    .withStateSince(known.stateSince())
                                    .withTokens(known.tokens())
                                    .withPlan(known.plan())
                            : known);
        }
        current = saved(withItems(board, board.stories(), issues), NOTHING);
        return current;
    }

    /** Judged on the issue held: an edit that cannot be told is left to its write. */
    @Override
    public synchronized boolean textChanges(final String id, final TextEdit edit) {
        final Issue known = current.issue(id).orElse(null);
        if (known == null || edit.labels() != null) {
            return true;
        }
        final String title = edit.title();
        try {
            return title != null && !title.strip().equals(known.title())
                    || !BodySections.edited(id, known.text(), edit).equals(known.text());
        } catch (final RuntimeException refused) {
            return true;
        }
    }

    /**
     * Sets a story's or an issue's title and named parts in memory, through the tracker store's
     * reading of a body, so every byte outside the parts named stays; an equal text keeps the
     * revision.
     */
    @Override
    public synchronized Board setText(
            final Revision revision, final String id, final TextEdit edit) {
        final Board board = fresh(revision);
        final boolean story = edit.kind() == TextEdit.Kind.STORY;
        final String title;
        final String text;
        if (story) {
            final Story known = storyOf(board, id);
            title = known.title();
            text = known.description();
        } else {
            final Issue known = issueOf(board, id);
            title = known.title();
            text = known.text();
        }
        final List<String> labels =
                story ? storyOf(board, id).labels() : issueOf(board, id).labels();
        final String newTitle = edit.title() == null ? title : edit.title();
        final String newText = BodySections.edited(id, text, edit);
        final List<String> asked = edit.labels();
        // The topic labels it carries asked again, in any order, are kept as they stand.
        final List<String> newLabels =
                asked == null || TopicLabels.topicOf(labels).equals(asked)
                        ? labels
                        : TopicLabels.after(labels, asked);
        if (newTitle.equals(title) && newText.equals(text) && newLabels.equals(labels)) {
            return board;
        }
        final List<Story> stories = new ArrayList<>();
        for (final Story known : board.stories()) {
            stories.add(
                    story && known.id().equals(id)
                            ? new Story(
                                            known.id(),
                                            newTitle,
                                            known.state(),
                                            known.priority(),
                                            known.size(),
                                            known.issues(),
                                            newText,
                                            known.link(),
                                            known.issuesWhole(),
                                            known.warnings())
                                    .withLabels(newLabels)
                            : known);
        }
        final List<Issue> issues = new ArrayList<>();
        for (final Issue known : board.issues()) {
            issues.add(
                    !story && known.id().equals(id)
                            ? new Issue(
                                            known.id(),
                                            known.repository(),
                                            newTitle,
                                            known.state(),
                                            known.size(),
                                            known.blockedBy(),
                                            known.parent(),
                                            known.link(),
                                            newText,
                                            known.worker(),
                                            known.risk(),
                                            known.estimate(),
                                            known.minutes(),
                                            known.priority(),
                                            known.warnings(),
                                            known.waitsOn())
                                    .withLabels(newLabels)
                                    .withStateSince(known.stateSince())
                                    .withTokens(known.tokens())
                                    .withPlan(known.plan())
                            : known);
        }
        current = saved(withItems(board, stories, issues), NOTHING);
        return current;
    }

    /** Takes a comment and keeps nothing of it: the board shows no comment. */
    @Override
    public synchronized void comment(final String issue, final String text) {
        issueOf(current, issue);
    }

    /**
     * Answers what the mock keeps of an issue's fields the board does not show.
     *
     * @param issue the issue's id
     * @return its estimate, priority and rank as set, by field
     */
    public synchronized Map<Fields.Field, Object> kept(final String issue) {
        return Map.copyOf(kept.getOrDefault(issue, Map.of()));
    }

    private Board fresh(final Revision revision) {
        final Board board = current;
        if (!board.revision().equals(revision)) {
            throw new StoreException.StaleRevision(board.revision().value());
        }
        return board;
    }

    private static void keep(
            final Map<Fields.Field, Object> values,
            final Fields fields,
            final Fields.Field field,
            final @Nullable Object value) {
        if (!fields.named().contains(field)) {
            return;
        }
        if (value == null) {
            values.remove(field);
        } else {
            values.put(field, value);
        }
    }

    private static Board withItems(
            final Board board, final List<Story> stories, final List<Issue> issues) {
        return new Board(
                board.revision(),
                board.workflow(),
                stories,
                issues,
                board.repositories(),
                board.faults(),
                false,
                List.of(),
                List.of(),
                board.takes());
    }

    /** Answers Markdown, as the stores it stands in for do. */
    @Override
    public TextFormat textFormat() {
        return TextFormat.MARKDOWN;
    }

    /**
     * Derives a story's state by the one rule every store derives it by; the mock's workflow names
     * its completed state first among the closed ones, every later closed state rejecting.
     */
    @Override
    public @Nullable String storyState(final List<String> issueStates) {
        return rule(current).map(rule -> rule.state(issueStates)).orElse(null);
    }

    /**
     * The one rule for the mock board's workflow, or none when the workflow lacks the states it
     * needs.
     */
    private static java.util.Optional<org.fuin.porelo.planner.core.StoryState> rule(
            final Board board) {
        final Workflow workflow = board.workflow();
        final List<String> closed = workflow.closed();
        return org.fuin.porelo.planner.core.StoryState.of(
                workflow, closed.isEmpty() ? List.of() : closed.subList(1, closed.size()));
    }

    /** The mock makes a story over issues of its board, as the tracker store does. */
    @Override
    public boolean makesStoriesFromIssues() {
        return true;
    }

    /**
     * Makes a story over issues of the board in memory, numbered after the highest story, its body
     * carrying the request's marker; its state follows its issues' as every story's here does, and
     * nothing reaches a repository. The same request sent again takes the story carrying its marker
     * that holds named issues alone, hangs the ones it lacks, and answers the board unchanged when
     * it lacks none, so no story is made twice. A closed issue or a sub-issue is refused, as the
     * tracker store refuses it; an issue another story holds leaves that story.
     */
    @Override
    public synchronized NewIdea.Added createStoryFromIssues(
            final Revision revision, final StoryFromIssues story) {
        final Board board = fresh(revision);
        final String marker = story.marker();
        @Nullable Story taken = null;
        for (final Story known : board.stories()) {
            if (known.description().contains(marker)
                    && known.title().equals(story.title())
                    && story.existing().containsAll(known.issues())) {
                taken = known;
                break;
            }
        }
        for (int index = 0; index < story.existing().size(); index++) {
            final String id = story.existing().get(index);
            final Issue issue = issueOf(board, id);
            if (!board.workflow().states().contains(issue.state())
                    || board.workflow().closed().contains(issue.state())) {
                throw new StoreException.NotSavable(
                        id,
                        "the issue is "
                                + issue.state()
                                + "; a new story takes open issues of the workflow only");
            }
            if (issue.closedOnTracker()) {
                throw new StoreException.NotSavable(
                        id,
                        "the issue is closed on the tracker; a new story takes open issues only");
            }
            if (issue.parent() != null) {
                throw new StoreException.NotSavable(
                        id, "the issue is a sub-issue of " + issue.parent());
            }
        }
        // An issue another story holds leaves it, as a story's list moves it.
        final List<Story> stories =
                leaving(board.stories(), story.existing(), taken == null ? null : taken.id());
        final String id;
        if (taken != null) {
            id = taken.id();
            if (taken.issues().equals(story.existing())) {
                return new NewIdea.Added(id, story.existing(), current);
            }
            stories.set(
                    stories.indexOf(taken),
                    new Story(
                                    id,
                                    taken.title(),
                                    taken.state(),
                                    taken.priority(),
                                    taken.size(),
                                    story.existing(),
                                    taken.description(),
                                    taken.link())
                            .withLabels(taken.labels()));
        } else {
            int last = 0;
            for (final Story known : board.stories()) {
                last = Math.max(last, Integer.parseInt(known.id().substring(2)));
            }
            id = "ST" + (last + 1);
            stories.add(
                    new Story(
                            id,
                            story.title(),
                            board.workflow().states().getFirst(),
                            story.priority(),
                            null,
                            story.existing(),
                            "**What a user gains.** "
                                    + story.gain()
                                    + "\n\n**The test.** "
                                    + story.test()
                                    + "\n\n"
                                    + marker
                                    + "\n",
                            null));
        }
        current = saved(withItems(board, stories, board.issues()), NOTHING);
        return new NewIdea.Added(id, story.existing(), current);
    }

    /**
     * Adds an idea to the board in memory: its story and an issue in each repository it names,
     * numbered after the highest of their kind; nothing reaches a repository.
     */
    @Override
    public synchronized NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
        final Board board = current;
        if (!board.revision().equals(revision)) {
            throw new StoreException.StaleRevision(board.revision().value());
        }
        final List<Issue> issues = new ArrayList<>(board.issues());
        final List<String> ids = new ArrayList<>();
        for (final NewIssue issue : idea.issues()) {
            final String id = next(issues, issue.repository());
            ids.add(id);
            issues.add(
                    new Issue(
                            id,
                            issue.repository(),
                            issue.title(),
                            board.workflow().states().getFirst(),
                            issue.size(),
                            List.of(),
                            null,
                            null,
                            "**What must be true.** " + issue.mustBeTrue() + "\n",
                            issue.worker(),
                            Risk.ORDINARY,
                            null,
                            null,
                            issue.priority(),
                            List.of(),
                            List.of()));
        }
        int story = 0;
        for (final Story known : board.stories()) {
            story = Math.max(story, Integer.parseInt(known.id().substring(2)));
        }
        final String id = "ST" + (story + 1);
        final List<Story> stories = new ArrayList<>(board.stories());
        stories.add(
                new Story(
                        id,
                        idea.title(),
                        board.workflow().states().getFirst(),
                        idea.priority(),
                        null,
                        ids,
                        "**What a user gains.** "
                                + idea.gain()
                                + "\n\n**The test.** "
                                + idea.test()
                                + "\n",
                        null));
        saves++;
        current =
                new Board(
                        new Revision(REVISION_PREFIX + (saves + 1)),
                        board.workflow(),
                        stories,
                        issues,
                        board.repositories(),
                        board.faults(),
                        false,
                        List.of(),
                        List.of(),
                        board.takes());
        return new NewIdea.Added(id, ids, current);
    }

    private static String next(final List<Issue> issues, final String repository) {
        String prefix = null;
        int highest = 0;
        for (final Issue issue : issues) {
            final Matcher id = ID.matcher(issue.id());
            if (issue.repository().equals(repository) && id.matches()) {
                if (prefix == null) {
                    prefix = id.group(1);
                }
                if (prefix.equals(id.group(1))) {
                    highest = Math.max(highest, Integer.parseInt(id.group(2)));
                }
            }
        }
        if (prefix == null) {
            throw new StoreException.NotSavable("", "The repository's issues give no prefix.");
        }
        return prefix + (highest + 1);
    }

    /** The name a rename gave the mock plan until the next reset, or null for its own. */
    private @org.jspecify.annotations.Nullable String planName;

    /**
     * The name a rename gave the mock plan.
     *
     * @return the name, or null while none was given since the last reset
     */
    public synchronized @org.jspecify.annotations.Nullable String planName() {
        return planName;
    }

    /**
     * Gives the mock plan a name until the next reset.
     *
     * @param name the name
     */
    public synchronized void planName(final String name) {
        planName = name;
    }

    /** The variants kept of the mock plan until the next reset. */
    private List<org.fuin.porelo.planner.core.plan.PlanVariant> planVariants = List.of();

    /**
     * The variants kept of the mock plan.
     *
     * @return the variants, none after a reset
     */
    public synchronized List<org.fuin.porelo.planner.core.plan.PlanVariant> planVariants() {
        return planVariants;
    }

    /**
     * Keeps these variants of the mock plan until the next reset.
     *
     * @param variants the variants
     */
    public synchronized void planVariants(
            final List<org.fuin.porelo.planner.core.plan.PlanVariant> variants) {
        planVariants = List.copyOf(variants);
    }

    /** Restores the board the store was made with, so each of the window's tests starts alike. */
    public synchronized void reset() {
        planName = null;
        planVariants = List.of();
        current = initial;
        saves = 0;
        kept.clear();
        reasons.clear();
    }

    /** The repositories a save writes, in a fixed order: the own one last. */
    private static List<String> pushOrder(final Board board, final Writes writes) {
        final Set<String> written = new LinkedHashSet<>();
        writes.issues().keySet().forEach(id -> written.add(repository(board, id)));
        writes.workers().keySet().forEach(id -> written.add(repository(board, id)));
        final String own = board.repositories().getFirst().name();
        if (!writes.stories().isEmpty()) {
            written.add(own);
        }
        final List<String> order = new ArrayList<>();
        board.names().stream()
                .filter(name -> !name.equals(own) && written.contains(name))
                .forEach(order::add);
        if (written.contains(own)) {
            order.add(own);
        }
        return order;
    }

    private static boolean movesPartlySavedStory(final Board board, final Writes writes) {
        return board.story(PARTLY_SAVED)
                .map(story -> story.issues().stream().anyMatch(writes.issues()::containsKey))
                .orElse(false);
    }

    /** The writes that land in one repository other than the own, which holds the stories. */
    private static Writes only(final Board board, final Writes writes, final String repository) {
        final Map<String, String> issues = new LinkedHashMap<>();
        writes.issues()
                .forEach(
                        (id, state) -> {
                            if (repository(board, id).equals(repository)) {
                                issues.put(id, state);
                            }
                        });
        final Map<String, Worker> workers = new LinkedHashMap<>();
        writes.workers()
                .forEach(
                        (id, worker) -> {
                            if (repository(board, id).equals(repository)) {
                                workers.put(id, worker);
                            }
                        });
        return new Writes(issues, Map.of(), workers);
    }

    private static String repository(final Board board, final String issue) {
        return issueOf(board, issue).repository();
    }

    /**
     * The one issue of an id, refusing one the board holds twice, which no write can tell apart.
     */
    private static Issue issueOf(final Board board, final String id) {
        final java.util.Optional<String> twice = board.twice(id);
        if (twice.isPresent()) {
            throw new StoreException.NotSavable(id, twice.get());
        }
        return board.issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
    }

    /**
     * The one story of an id, refusing one the board holds twice, which no write can tell apart.
     */
    private static Story storyOf(final Board board, final String id) {
        final java.util.Optional<String> twice = board.twice(id);
        if (twice.isPresent()) {
            throw new StoreException.NotSavable(id, twice.get());
        }
        return board.story(id).orElseThrow(() -> new StoreException.NoSuchStory(id));
    }

    /**
     * The board with the writes in it, every open story following its issues; called only with this
     * store's monitor held, since it counts the saves.
     */
    private Board saved(final Board board, final Writes writes) {
        for (final String id : writes.stories().keySet()) {
            storyOf(board, id);
        }
        for (final String id : writes.priorities().keySet()) {
            storyOf(board, id);
        }
        for (final String id : writes.issues().keySet()) {
            issueOf(board, id);
        }
        final Map<String, String> states = new LinkedHashMap<>();
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            final String state = writes.issues().getOrDefault(issue.id(), issue.state());
            states.put(issue.id(), state);
            issues.add(
                    new Issue(
                                    issue.id(),
                                    issue.repository(),
                                    issue.title(),
                                    state,
                                    issue.size(),
                                    issue.blockedBy(),
                                    issue.parent(),
                                    issue.link(),
                                    issue.text(),
                                    writes.workers().getOrDefault(issue.id(), issue.worker()),
                                    issue.risk(),
                                    issue.estimate(),
                                    issue.minutes(),
                                    issue.priority(),
                                    settled(
                                            issue.warnings(),
                                            issue.state(),
                                            writes.issues().get(issue.id()),
                                            board.workflow()),
                                    issue.waitsOn(),
                                    issue.labels())
                            // A moved issue has not stood in its new state before.
                            .withStateSince(state.equals(issue.state()) ? issue.stateSince() : null)
                            .withTokens(issue.tokens())
                            .withPlan(issue.plan()));
        }
        final List<Story> stories = new ArrayList<>();
        for (final Story story : board.stories()) {
            stories.add(story(board, story, writes, states));
        }
        final Board next =
                new Board(
                        new Revision(REVISION_PREFIX + (saves + 2)),
                        board.workflow(),
                        stories,
                        issues,
                        board.repositories(),
                        board.faults(),
                        false,
                        List.of(),
                        List.of(),
                        board.takes());
        saves++;
        return next;
    }

    /**
     * A story closed or reopened by the writes, or else as it stood: a closed one stays closed, as
     * a closed issue on the tracker does, and an open one follows its issues' states, never into a
     * close.
     */
    private Story story(
            final Board board,
            final Story story,
            final Writes writes,
            final Map<String, String> states) {
        final List<String> closed = board.workflow().closed();
        final String written = writes.stories().get(story.id());
        final List<String> issueStates = new ArrayList<>();
        final List<String> issueIds = new ArrayList<>();
        for (final String id : story.issues()) {
            final String issueState = states.get(id);
            if (issueState != null) {
                issueStates.add(issueState);
                issueIds.add(id);
            }
        }
        final String derived = storyState(issueStates);
        final String state;
        if (written != null && closed.contains(written)) {
            state = written;
        } else if (written == null && closed.contains(story.state())) {
            state = story.state();
        } else if (derived != null) {
            state = derived;
        } else {
            state = written != null ? written : story.state();
        }
        // The day its test passed is kept while it stands closed as it was.
        final java.time.Instant closedAt =
                state.equals(story.state()) && closed.contains(state) ? story.closedAt() : null;
        // A closed story's state is its own, so it counts toward its version; one its issues give
        // does not.
        return new Story(
                story.id(),
                story.title(),
                state,
                closed.contains(state),
                writes.priorities().getOrDefault(story.id(), story.priority()),
                story.size(),
                story.issues(),
                story.description(),
                story.link(),
                story.issuesWhole(),
                closedAt,
                behind(
                        settled(story.warnings(), written != null),
                        board,
                        state,
                        derived,
                        issueIds,
                        issueStates),
                story.labels());
    }

    /**
     * A story's warnings with the one naming its issues behind its derived state, set anew from the
     * issues as they stand now; a story whose state is not derived carries none.
     */
    private static List<org.fuin.porelo.planner.store.Warning> behind(
            final List<org.fuin.porelo.planner.store.Warning> warnings,
            final Board board,
            final String state,
            final @Nullable String derived,
            final List<String> ids,
            final List<String> issueStates) {
        final List<org.fuin.porelo.planner.store.Warning> kept =
                new ArrayList<>(
                        warnings.stream()
                                .filter(
                                        warning ->
                                                !warning.kind()
                                                        .equals(
                                                                org.fuin.porelo.planner.store
                                                                        .Warning
                                                                        .ISSUE_BEHIND_STORY))
                                .toList());
        if (state.equals(derived)) {
            rule(board).flatMap(rule -> rule.behind(state, ids, issueStates)).ifPresent(kept::add);
        }
        return List.copyOf(kept);
    }

    /** An issue's warnings after its priority is written: it has one now. */
    private static List<org.fuin.porelo.planner.store.Warning> prioritized(
            final List<org.fuin.porelo.planner.store.Warning> warnings) {
        return warnings.stream()
                .filter(
                        warning ->
                                !warning.kind()
                                        .equals(org.fuin.porelo.planner.store.Warning.NO_PRIORITY))
                .toList();
    }

    /**
     * An item's warnings after a save: one that wrote its state sets a state of the workflow, so a
     * warning about its state goes, as a store reading the item again would find it. The tracker's
     * disagreement with the state goes as the move leaves it: a close on the tracker under an open
     * state, when the move closes it or reopens it, and an open issue under a closed state, when
     * the move writes its state at all.
     */
    private static List<org.fuin.porelo.planner.store.Warning> settled(
            final List<org.fuin.porelo.planner.store.Warning> warnings,
            final String from,
            final @Nullable String to,
            final org.fuin.porelo.planner.store.Workflow workflow) {
        if (to == null) {
            return warnings;
        }
        final boolean reopened = workflow.closed().contains(to) || workflow.reopens(from, to);
        return warnings.stream()
                .filter(
                        warning ->
                                !warning.aboutState()
                                        && !(reopened
                                                && warning.kind()
                                                        .equals(
                                                                org.fuin.porelo.planner.store
                                                                        .Warning
                                                                        .CLOSED_UNDER_OPEN_STATE))
                                        && !warning.kind()
                                                .equals(
                                                        org.fuin.porelo.planner.store.Warning
                                                                .OPEN_UNDER_CLOSED_STATE))
                .toList();
    }

    /**
     * A story's warnings after a save: one that wrote its state sets a state of the workflow, so a
     * warning about its state goes.
     */
    private static List<org.fuin.porelo.planner.store.Warning> settled(
            final List<org.fuin.porelo.planner.store.Warning> warnings,
            final boolean stateWritten) {
        return stateWritten
                ? warnings.stream().filter(warning -> !warning.aboutState()).toList()
                : warnings;
    }

    /** An estimate in minutes as the board holds it, or none. */
    private static @Nullable Double estimate(final @Nullable Integer minutes) {
        return minutes == null ? null : minutes.doubleValue();
    }
}
