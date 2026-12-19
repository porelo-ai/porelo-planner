package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.core.OwnerResave;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Writes;

/**
 * The held save the mock mode gives a project on request, for the window's tests: two window's
 * saves that would change the priority of an issue of the mock board to one value, folded into one
 * line, tried three times between them, the last held with the forge's answer and its request id.
 * Their resend and their drop write nothing; a project given anew or reset keeps none.
 */
public final class MockHeldSaves {

    /** The held save's id, the newer of the two, which tells their line. */
    public static final String SAVE = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d90";

    /** The older held save's id, folded into the line of {@link #SAVE}. */
    public static final String FOLDED = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d8f";

    /** The review's save whose details are a long table: the blockers of eight issues. */
    public static final String LONG = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d91";

    /** The review's save refused for what it would write, which can only be dropped. */
    public static final String CONTENT = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d92";

    /**
     * The review's save that would move an issue of the mock board back to a state it has passed,
     * with a priority not written yet, so it stays held.
     */
    public static final String BACK = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d93";

    /** The review's move whose answer was lost: it may be written and is being looked up. */
    public static final String LOOKED = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d94";

    /** The review's new issue two items of the tracker read like, so a person decides. */
    public static final String ALIKE = "0b1d5a7e-4c2f-4e8a-9d3b-6f1e2a7c5d95";

    /** The issue the save {@link #BACK} would move back, in Review on the mock board. */
    public static final String PASSED = "MX24"; // not-a-citation: a mock board id

    /** The issues whose blockers the long save would set, each blocked by the next. */
    private static final List<String> BLOCKED =
            java.util.stream.IntStream.rangeClosed(540, 548).mapToObj(n -> "B" + n).toList();

    /** The issue of the mock board it would change. */
    public static final String ISSUE = "PJ58"; // not-a-citation: a mock board id

    /** The priority it would write. */
    public static final String PRIORITY = "Low";

    /** The request id the forge gave its last try. */
    public static final String REQUEST_ID = "C0DE:1234:5678:9ABC:DEF0";

    private static final Instant FIRST = Instant.parse("2026-11-26T09:00:00Z");

    private final Projects projects;

    /** Each project's held saves, by id. */
    private final Map<String, Set<String>> held = new ConcurrentHashMap<>();

    /**
     * Makes the mock's held saves.
     *
     * @param projects the projects given; one retired, as a reset of the mock board retires every
     *     project, keeps no held save
     */
    public MockHeldSaves(final Projects projects) {
        this.projects = projects;
        projects.onRetired(held::remove);
    }

    /**
     * Gives a project the two held saves, each until it is resent, dropped, the project given anew
     * or the mock board reset.
     *
     * @param project the project's name
     * @return false for a project not planned
     */
    public boolean hold(final String project) {
        return given(project, List.of(FOLDED, SAVE));
    }

    /** Puts the project's held saves in one step, so no reader sees part of them. */
    private boolean given(final String project, final List<String> ids) {
        try {
            projects.given(project);
        } catch (final Refusal notGiven) {
            return false;
        }
        final Set<String> saves = ConcurrentHashMap.newKeySet();
        saves.addAll(ids);
        held.put(project, saves);
        return true;
    }

    /**
     * Gives a project given before the two held saves and the review's five beside them, to look at
     * the held saves by: {@link #LONG}, {@link #CONTENT}, {@link #BACK}, {@link #LOOKED} and {@link
     * #ALIKE}.
     *
     * @param project the project's name
     * @return false for a project not planned
     */
    public boolean holdForReview(final String project) {
        if (!hold(project)) {
            return false;
        }
        held.computeIfAbsent(project, p -> ConcurrentHashMap.newKeySet())
                .addAll(List.of(LONG, CONTENT, BACK, LOOKED, ALIKE));
        return true;
    }

    /**
     * Answers a project's held saves: those given and still held, the older first.
     *
     * @param project the project's name
     * @return its held saves
     */
    HeldSaves of(final String project) {
        return new HeldSaves() {
            @Override
            public List<CommandOutbox.Group> groups() {
                final Set<String> saves = held.getOrDefault(project, Set.of());
                return List.of(FOLDED, SAVE, LONG, CONTENT, BACK, LOOKED, ALIKE).stream()
                        .filter(saves::contains)
                        .map(id -> group(project, id))
                        .toList();
            }

            @Override
            public CommandOutcome resend(final String group) {
                taken(project, group);
                return new CommandOutcome.Done(null, Map.of());
            }

            @Override
            public void drop(final String group) {
                taken(project, group);
            }

            @Override
            public OwnerResave runs() {
                return HeldSaves.NO_RUNS;
            }

            /** The mock's lost answer stays looked up, so a window can show it. */
            @Override
            public java.util.Optional<Map<String, org.fuin.porelo.planner.store.Sought>> looks(
                    final CommandOutbox.Group group, final CommandOutbox.Try tried) {
                return java.util.Optional.empty();
            }

            @Override
            public java.util.Optional<Map<String, org.fuin.porelo.planner.store.Sought>> looked(
                    final CommandOutbox.Group group, final CommandOutbox.Try tried) {
                return LOOKED.equals(group.id())
                        ? java.util.Optional.empty()
                        : java.util.Optional.of(Map.of());
            }

            // How a save of the mock's own queue ended is the project's, as outside mock mode.

            @Override
            public @org.jspecify.annotations.Nullable KeptKeys keys() {
                return projects.held(project).keys();
            }

            @Override
            public java.util.Optional<CommandOutbox.Saved> written(final String group) {
                return projects.held(project).written(group);
            }

            @Override
            public java.util.Optional<Stopped> stopped(final String group) {
                return projects.held(project).stopped(group);
            }

            @Override
            public java.util.Optional<List<String>> working(final String group) {
                return projects.held(project).working(group);
            }

            @Override
            public Map<String, String> left(final String window) {
                return projects.held(project).left(window);
            }
        };
    }

    private void taken(final String project, final String group) {
        final Set<String> saves = held.get(project);
        if (saves == null || !saves.remove(group)) {
            throw new IllegalStateException("The project keeps no group " + group + ".");
        }
    }

    private CommandOutbox.Group group(final String project, final String id) {
        final Projects.Given given = projects.given(project);
        final String branch = given.branch();
        final CommandOutbox.Source source =
                new CommandOutbox.Source(given.repository(), branch == null ? "" : branch);
        if (LONG.equals(id)) {
            final CommandOutbox.Why changed = new CommandOutbox.Why("Changed", "", "");
            final java.util.ArrayList<CommandOutbox.Told> told = new java.util.ArrayList<>();
            for (int i = 0; i + 1 < BLOCKED.size(); i++) {
                told.add(
                        new CommandOutbox.Told(
                                id + "/" + i,
                                "blockers",
                                BLOCKED.get(i),
                                i == 0 ? CommandOutbox.State.REFUSED : CommandOutbox.State.HELD,
                                changed.failure(),
                                List.of(),
                                blockers(BLOCKED.get(i + 1))));
            }
            return new CommandOutbox.Group(
                    source,
                    id,
                    told,
                    false,
                    false,
                    List.of(
                            new CommandOutbox.Try(
                                    FIRST.plusSeconds(900),
                                    CommandOutbox.State.REFUSED,
                                    changed,
                                    CommandOutbox.Answer.NONE)));
        }
        if (BACK.equals(id)) {
            final CommandOutbox.Why changed = new CommandOutbox.Why("Changed", "", "");
            return new CommandOutbox.Group(
                    source,
                    id,
                    List.of(
                            new CommandOutbox.Told(
                                    id + "/0",
                                    "write",
                                    PASSED,
                                    CommandOutbox.State.REFUSED,
                                    changed.failure(),
                                    List.of(),
                                    back(),
                                    // Judged on the issue before it moved on to Review.
                                    Map.of(PASSED, "mock-before-review")),
                            new CommandOutbox.Told(
                                    id + "/1",
                                    "fields",
                                    PASSED,
                                    CommandOutbox.State.HELD,
                                    changed.failure(),
                                    List.of(),
                                    priority())),
                    false,
                    false,
                    List.of(
                            new CommandOutbox.Try(
                                    FIRST.plusSeconds(1500),
                                    CommandOutbox.State.REFUSED,
                                    changed,
                                    CommandOutbox.Answer.NONE)));
        }
        if (LOOKED.equals(id)) {
            return untold(
                    source,
                    new CommandOutbox.Told(
                            id + "/0",
                            "write",
                            PASSED,
                            CommandOutbox.State.HELD,
                            LOST.failure(),
                            List.of(),
                            states(Map.of(PASSED, "Implementing"))),
                    List.of());
        }
        if (ALIKE.equals(id)) {
            final String repository = given.repository();
            return untold(
                    source,
                    new CommandOutbox.Told(
                            id + "/0",
                            "createIssue",
                            repository,
                            CommandOutbox.State.HELD,
                            LOST.failure(),
                            List.of(),
                            issue(repository)),
                    List.of("example-lib#31", "example-lib#32"));
        }
        if (CONTENT.equals(id)) {
            final CommandOutbox.Why refused =
                    new CommandOutbox.Why(
                            "NotSavable",
                            ISSUE,
                            "a part holds a blank line the tracker keeps apart");
            return new CommandOutbox.Group(
                    source,
                    id,
                    List.of(
                            new CommandOutbox.Told(
                                    id + "/0",
                                    "text",
                                    ISSUE,
                                    CommandOutbox.State.REFUSED,
                                    refused.failure(),
                                    List.of(),
                                    whyThisSize())),
                    false,
                    false,
                    List.of(
                            new CommandOutbox.Try(
                                    FIRST.plusSeconds(1200),
                                    CommandOutbox.State.REFUSED,
                                    refused,
                                    CommandOutbox.Answer.NONE)));
        }
        final CommandOutbox.Why held = new CommandOutbox.Why("Unreachable", "", "");
        return new CommandOutbox.Group(
                new CommandOutbox.Source(given.repository(), branch == null ? "" : branch),
                id,
                List.of(
                        new CommandOutbox.Told(
                                id + "/0",
                                "fields",
                                ISSUE,
                                SAVE.equals(id)
                                        ? CommandOutbox.State.HELD
                                        : CommandOutbox.State.REFUSED,
                                held.failure(),
                                List.of(),
                                priority())),
                false,
                false,
                SAVE.equals(id) ? tries(held) : List.of(firstTry()));
    }

    /** Why a save whose answer was lost is kept. */
    private static final CommandOutbox.Why LOST = new CommandOutbox.Why("Unreachable", "", "");

    /** A save of one command whose one try ended without the tracker telling whether it stands. */
    private static CommandOutbox.Group untold(
            final CommandOutbox.Source source,
            final CommandOutbox.Told told,
            final List<String> matches) {
        return new CommandOutbox.Group(
                source,
                told.id().substring(0, told.id().indexOf('/')),
                List.of(told),
                false,
                false,
                List.of(
                        new CommandOutbox.Try(
                                FIRST.plusSeconds(1800),
                                CommandOutbox.State.HELD,
                                LOST,
                                CommandOutbox.Answer.NONE,
                                FIRST.plusSeconds(1790),
                                true,
                                !matches.isEmpty(),
                                matches,
                                Map.of())));
    }

    private static CommandOutbox.Changes issue(final String repository) {
        final Map<String, Writes.Reason> none = Map.of();
        return new CommandOutbox.Changes(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                none,
                none,
                Map.of(),
                Map.of(),
                List.of(),
                List.of(),
                false,
                List.of(),
                List.of(),
                "",
                List.of(
                        new CommandOutbox.IssueData(
                                repository,
                                "Say which file could not be read",
                                "",
                                "AGENT",
                                List.of(),
                                Map.of())));
    }

    /** The older save's one try, refused. */
    private static CommandOutbox.Try firstTry() {
        return new CommandOutbox.Try(
                FIRST,
                CommandOutbox.State.REFUSED,
                new CommandOutbox.Why("Unreachable", "", ""),
                CommandOutbox.Answer.NONE);
    }

    /** The newer save's two tries, the last held with the forge's answer. */
    private static List<CommandOutbox.Try> tries(final CommandOutbox.Why held) {
        return List.of(
                new CommandOutbox.Try(
                        FIRST.plusSeconds(300),
                        CommandOutbox.State.REFUSED,
                        new CommandOutbox.Why("CredentialRefused", "", ""),
                        new CommandOutbox.Answer(401, "Bad credentials", "")),
                new CommandOutbox.Try(
                        FIRST.plusSeconds(600),
                        CommandOutbox.State.HELD,
                        held,
                        new CommandOutbox.Answer(
                                502, "Server Error; Try again later", REQUEST_ID)));
    }

    private static CommandOutbox.Changes blockers(final String by) {
        final Map<String, Writes.Reason> none = Map.of();
        return new CommandOutbox.Changes(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                none,
                none,
                Map.of(),
                Map.of(),
                List.of(),
                List.of(),
                false,
                List.of(by),
                List.of(),
                "",
                List.of());
    }

    private static CommandOutbox.Changes whyThisSize() {
        final Map<String, Writes.Reason> none = Map.of();
        return new CommandOutbox.Changes(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                none,
                none,
                Map.of(),
                Map.of(
                        "why_this_size",
                        "Not worth building: its finding is no longer true. Checked against the"
                                + " current main: the store the finding names was removed, so no"
                                + " answered change can be dropped by a push conflict.\n\nProposed:"
                                + " reject."),
                List.of(),
                List.of(),
                false,
                List.of(),
                List.of(),
                "",
                List.of());
    }

    /** The state of {@link #PASSED} set back to Implementing, and a priority it does not hold. */
    private static CommandOutbox.Changes back() {
        return states(Map.of(PASSED, "Implementing"));
    }

    private static CommandOutbox.Changes states(final Map<String, String> states) {
        final Map<String, Writes.Reason> none = Map.of();
        return new CommandOutbox.Changes(
                states, Map.of(), Map.of(), Map.of(), none, none, Map.of(), Map.of(), List.of(),
                List.of(), false, List.of(), List.of(), "", List.of());
    }

    private static CommandOutbox.Changes priority() {
        return OutboxStates.values(Map.of("PRIORITY", PRIORITY));
    }
}
