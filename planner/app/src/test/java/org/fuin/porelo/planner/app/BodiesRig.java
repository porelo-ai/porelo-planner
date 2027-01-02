package org.fuin.porelo.planner.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the running planner of a test is given in place of porelod, the person's Git and a tracker:
 * projects made one by one, each a small board of its own, so a call that writes leaves no other
 * call's board changed.
 */
final class BodiesRig {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String STORY = "example-project#1";
    static final String TWO_ISSUES = "example-project#2";
    static final String UNPRIORITIZED = "example-project#3";

    /** The issue of {@link #STORY}. */
    static final String ISSUE = "example-app#1";

    static final String FREE = "example-app#5";
    static final String OTHER_FREE = "example-app#6";

    private static final String APP = "example-app";

    private static final Pattern COUNTED = Pattern.compile("(example-[a-z]+)(?:#|%23)([0-9]+)");

    private static final Pattern KEYED = Pattern.compile("NOMBA-[0-9]+");

    private final Map<String, World> worlds = new ConcurrentHashMap<>();

    private final AtomicInteger made = new AtomicInteger();

    private final AtomicInteger containers = new AtomicInteger();

    /** Each analysis task's result, by its container. */
    private final Map<String, String> results = new ConcurrentHashMap<>();

    private final CountDownLatch ended = new CountDownLatch(1);

    final WorkRecord records;

    final ItemsDirectories directories;

    private final LocalDirectoryStores locals;

    final Path folder;

    final TrackerProjects tracker;

    final Projects projects;

    /** The application's analyses, given once it runs. */
    @Nullable AnalysisService analyses;

    /**
     * Makes the parts.
     *
     * @param folder a private folder of the test's own, where a local project keeps its items
     */
    BodiesRig(final Path folder) throws java.io.IOException {
        this.folder = folder;
        final Map<String, String> environment =
                Map.of(
                        "HOME",
                        folder.toString(),
                        "XDG_DATA_HOME",
                        folder(folder.resolve("data")).toString(),
                        "XDG_STATE_HOME",
                        folder.resolve("state").toString());
        records = new WorkRecord(environment, false);
        directories = new ItemsDirectories(PrivateFiles.ofSystem(), environment);
        folder(folder.resolve("items"));
        locals =
                new LocalDirectoryStores(
                        PrivateFiles.ofSystem(), environment, Clock.systemUTC(), directories);
        tracker =
                new TrackerProjects(
                        (project, repository, branch) ->
                                new TrackerProjects.Opened(
                                        Objects.requireNonNull(worlds.get(project)).open()),
                        records.files(),
                        new RunnerQueues(),
                        TrackerTells.atOnce());
        projects =
                new Projects(
                        tracker,
                        (project, given) -> () -> rules(worlds.get(project)),
                        records,
                        Installation.READY,
                        UUID.randomUUID().toString(),
                        FeatureHolder.none(),
                        null,
                        Projects.WAIT);
        projects.tools(TestProjects.RELEASED);
    }

    /** Makes a folder only the account can write, whatever its umask, as the planner demands. */
    static Path folder(final Path folder) throws java.io.IOException {
        return Files.createDirectory(
                folder,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static Work rules(final @Nullable World world) {
        final Work plain =
                world != null && world.analyzes ? StandInBoard.analyzing() : StandInBoard.rules();
        final Map<String, Role> roles = new HashMap<>(plain.roles());
        roles.put(Roles.ANALYST.name(), Roles.ANALYST);
        // A plan's deputy can be switched only where the rules name its role.
        roles.put(
                "deputy",
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE)));
        return new Work(
                plain.rules(),
                List.of(),
                roles,
                null,
                new Work.AnalysisRules(
                        null, null, new Work.Lane(Roles.ANALYST, "codex", "model"), List.of()));
    }

    /** Lets the starts that wait go. */
    void end() {
        ended.countDown();
        projects.forgetAll();
    }

    /** porelod, which answers what an analysis asks and nothing else. */
    PoreloCalls porelo() {
        return new ScriptedPorelo() {
            @Override
            public Map<String, Object> call(
                    final String method,
                    final Map<String, Object> parameters,
                    final Duration limit) {
                return switch (method) {
                    case "Start" -> Map.of("container", "task-" + containers.incrementAndGet());
                    case "StockLeft" -> Map.of("left", java.util.Collections.nCopies(9, Map.of()));
                    case "Stop" -> Map.of("outcome", "STOPPED");
                    case "EndStock" -> Map.of();
                    case "Tell" -> Map.of();
                    case "Result" -> {
                        final String content = results.get(String.valueOf(parameters.get("task")));
                        yield content == null
                                ? Map.of("state", "none")
                                : Map.of("state", "handed", "content", content);
                    }
                    default -> throw new TaskRecords.Unanswered("No porelod runs here");
                };
            }

            @Override
            public void follow(
                    final String method,
                    final Map<String, Object> parameters,
                    final Predicate<Map<String, Object>> reply) {
                if (method.equals("Start")) {
                    // A released plan's task is starting for as long as the test runs, so no
                    // start's outcome changes the plan between a call and the next.
                    try {
                        ended.await();
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                }
                throw new TaskRecords.Unanswered("No porelod runs here");
            }
        };
    }

    /** The records of the tasks of an analysis that spends past its bound, or none. */
    List<TaskRecord> spent(final String project) {
        final World world = worlds.get(project);
        return world == null ? List.of() : List.copyOf(world.spent);
    }

    /** A new project on a tracker. */
    World world() {
        return given(new World("corpus-" + made.incrementAndGet(), false, false));
    }

    /**
     * A new project on a tracker with keys, whose ids name no repository and grow by a digit on the
     * way. It is asked and answers by the ids {@link #world()} has for the same items.
     */
    World keyed() {
        return given(new World("corpus-" + made.incrementAndGet(), false, true));
    }

    /** A new project whose items lie in a directory on this computer. */
    World local() {
        return given(new World("corpus-" + made.incrementAndGet(), true, false));
    }

    private World given(final World world) {
        worlds.put(world.project, world);
        projects.put(world.project, StandInBoard.CLONE, null);
        projects.store(world.project).refresh();
        return world;
    }

    /** One project with its board. */
    final class World {

        final String project;

        private final boolean local;

        private final boolean keyed;

        private final VirtualClock clock = new VirtualClock();

        private final StandInTracker held =
                new StandInTracker(clock, StandInBoard.PLANNABLE.states(), this::saving);

        private final List<TaskRecord> spent = new ArrayList<>();

        /** Whether the analysis state's rule asks for the story's analysis. */
        private volatile boolean analyzes;

        private World(final String project, final boolean local, final boolean keyed) {
            this.project = project;
            this.local = local;
            this.keyed = keyed;
            if (keyed) {
                held.keyed("NOMBA", 99_998);
            }
            if (!local) {
                fill();
            }
        }

        /** A text to the planner, each id in it as this project's tracker has it. */
        String here(final String text) {
            if (!keyed) {
                return text;
            }
            final Map<String, String> ids = new HashMap<>();
            held.counted().forEach((id, counted) -> ids.put(counted, id));
            return COUNTED.matcher(text)
                    .replaceAll(
                            found ->
                                    ids.getOrDefault(
                                            found.group(1) + "#" + found.group(2), found.group()));
        }

        /** A text of the planner, each id in it as {@link #world()} has it. */
        String there(final String text) {
            if (!keyed) {
                return text;
            }
            final Map<String, String> ids = held.counted();
            return KEYED.matcher(text)
                    .replaceAll(found -> ids.getOrDefault(found.group(), found.group()));
        }

        private boolean saving() {
            return records.held(project);
        }

        private void fill() {
            for (int at = 1; at <= 3; at++) {
                held.describe(
                        held.add(StandInBoard.OWN, IssueMapping.STORY_TYPE, "Backlog"),
                        "Story " + at,
                        "It covers "
                                + at
                                + ".\n\n**What must be true.** It holds.\n\n"
                                + "**What a user gains.** Time.\n\n**The test.** Try it.\n\n"
                                + "## Plan\n\nRead it.\n\n## Acceptance\n\nSeen.\n\n"
                                + "## Open questions\n\nNone yet.\n\n## To be checked\n\nAll.\n\n"
                                + "## Notes\n\nOwn words.\n",
                        null);
            }
            held.withoutPriority(held.held(here(UNPRIORITIZED)));
            held.under(held.held(here(STORY)), issue(APP));
            final StandInTracker.Held parent = issue(APP);
            held.under(held.held(here(TWO_ISSUES)), parent);
            held.under(parent, issue(APP));
            held.under(held.held(here(TWO_ISSUES)), issue(APP));
            for (int at = 0; at < 4; at++) {
                issue(APP);
            }
            held.describe(held.add(APP, null, null), "Not listed", "A text.", null);
            for (final String repository : StandInBoard.REPOSITORIES) {
                held.labelsBut(repository, repository.equals(APP) ? 1 : 0);
            }
        }

        private StandInTracker.Held issue(final String repository) {
            final StandInTracker.Held issue = held.add(repository, null, "Backlog");
            held.describe(
                    issue,
                    "Issue",
                    "It covers this.\n\n**Why this size.** It is small.\n\n"
                            + "**What must be true.** It works.\n\nA loose one.\n\n"
                            + "## Plan\n\nRead it.\n\n## Acceptance\n\nSeen.\n\n"
                            + "## Open questions\n\nNone yet.\n\n## To be checked\n\nAll.\n\n"
                            + "## Findings\n\nNothing.\n\n## Notes\n\nOwn words.\n",
                    "M");
            held.estimated(issue.id(), 30);
            return issue;
        }

        private PlanningStore open() {
            if (local) {
                final TrackedProject own =
                        new TrackedProject(
                                null,
                                "",
                                "local",
                                ProjectRepository.named(List.of("engine")),
                                new Workflow(
                                                List.of("Backlog", "Building", "Review"),
                                                List.of(),
                                                List.of())
                                        .marked(List.of("Building"), "Review"),
                                "files",
                                states -> states.isEmpty() ? "Backlog" : states.getFirst());
                return locals.open(project, own, () -> own);
            }
            final TrackedProject tracked = StandInBoard.project(StandInBoard.PLANNABLE);
            // A rule is sound only for a state its workflow marks as working.
            final TrackedProject analyzing =
                    StandInBoard.project(
                            StandInBoard.PLANNABLE.marked(
                                    List.of("In analysis", "Building", "Reading", "Reworking"),
                                    "Review"));
            return StoreConfiguration.adapters(
                            StoreConfiguration.tokenHold(
                                    origin -> "github_pat_stand_in_0123456789",
                                    Duration.ofHours(1),
                                    clock::nanos),
                            adapter -> (access, board) -> held,
                            Duration.ofMinutes(2),
                            opener ->
                                    opener.timed(clock::nanos)
                                            .refreshing(refresh -> {})
                                            .labelling(Runnable::run))
                    .open(project, tracked, () -> analyzes ? analyzing : tracked);
        }

        /** The unlisted issue's id. */
        String unlisted() {
            final int number = held.unlisted(APP).getFirst();
            return keyed ? there("NOMBA-" + number) : APP + "#" + number;
        }

        /** The versions of the items named, as a window that saw them sends them. */
        ObjectNode seen(final String... ids) {
            final ObjectNode seen = JSON.createObjectNode();
            final var all = Basis.of(projects.store(project).board()).items();
            for (final String id : ids) {
                seen.put(id, Objects.requireNonNull(all.get(here(id)), id).value());
            }
            return seen;
        }

        /** The versions of every item the board holds. */
        ObjectNode seenAll() {
            final ObjectNode seen = JSON.createObjectNode();
            new TreeMap<>(Basis.of(projects.store(project).board()).items())
                    .forEach((id, version) -> seen.put(there(id), version.value()));
            return seen;
        }

        /** Has the analysis state's rule ask for the story's analysis from now on. */
        void analyzes() {
            analyzes = true;
            projects.store(project).refresh();
        }

        /** The tracker refuses every write unsent while this is on. */
        void refusesWrites(final boolean on) {
            held.gate(
                    on
                            ? request -> {
                                if (request.write()) {
                                    throw new org.fuin.porelo.issues.api.TrackerException(
                                            new org.fuin.porelo.issues.api.Failure.Invalid(
                                                    null, "Not sent"));
                                }
                            }
                            : null);
        }

        String heldSave() {
            return projects.tracker().held(project).groups().getLast().id();
        }

        /** The run of a story. */
        org.fuin.porelo.planner.core.work.Run run(final String story) {
            return Objects.requireNonNull(projects.work(project).work(here(story)), story);
        }

        /** The run of a plan. */
        org.fuin.porelo.planner.core.work.Run planned(final String plan) {
            return projects.work(project).snapshot().runs().values().stream()
                    .filter(run -> plan.equals(run.plan()))
                    .findFirst()
                    .orElseThrow();
        }

        /** Gives the person's answer to an issue of a plan as if the plan's work went on. */
        void answers(
                final String plan,
                final String issue,
                final org.fuin.porelo.planner.core.DeputyAnswers.Asked asked) {
            projects.work(project)
                    .deputy()
                    .answer(
                            project,
                            plan,
                            here(issue),
                            asked,
                            work -> null,
                            org.fuin.porelo.planner.core.DeputyAnswers.Hold.GOES_ON);
        }

        /** Hands the result of an analysis's agents in and takes it. */
        void handsIn(final JsonNode analysis, final String members) {
            for (final JsonNode agent : analysis.path("agents")) {
                results.put(
                        agent.path("task").path("name").asString(),
                        "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,"
                                + (members.contains("\"questions\"")
                                        ? "\"state\":\"ASKING\","
                                        : "\"state\":\"DONE\",")
                                + here(members)
                                + "}");
            }
            tick();
        }

        /** The tasks of an analysis spend past its bound, which stops them. */
        void spends(final JsonNode analysis) {
            for (final JsonNode agent : analysis.path("agents")) {
                final String task = agent.path("task").path("name").asString();
                spent.add(
                        new TaskRecord(
                                        task,
                                        task,
                                        project,
                                        null,
                                        List.of(),
                                        Instant.now(),
                                        null,
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        null,
                                        null)
                                .withTokens(new TaskTokens(100_000_000_000L, 1, 0)));
            }
            tick();
        }

        private void tick() {
            Objects.requireNonNull(analyses).tick(List.of(project));
        }

        /** Lets the project go. */
        void leave() {
            projects.remove(project, known -> true);
            worlds.remove(project);
        }
    }
}
