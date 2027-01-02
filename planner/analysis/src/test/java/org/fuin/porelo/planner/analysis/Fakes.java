package org.fuin.porelo.planner.analysis;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/** Fakes of the analysis's ports, and one analysis set up over them. */
final class Fakes {

    static final Instant START = Instant.parse("2026-12-21T10:00:00Z");

    /** A judge of the answers' decisions that takes every one. */
    static final java.util.function.BiConsumer<String, String> ANY_DECISION =
            (question, decision) -> {};

    final Board board = new Board();
    final Agents agents = new Agents();
    final Writes writes = new Writes();
    final Journal journal = new Journal();
    final MovingClock clock = new MovingClock();
    final Map<String, Extension> extensions = new HashMap<>();
    final List<String> changed = java.util.Collections.synchronizedList(new ArrayList<>());

    /** The project's own repository, none unless a test names it. */
    @Nullable String own;

    Rules rules =
            new Rules(
                    Map.of("porelo-frontend", "Frontend", "porelo-connections", "Frontend"),
                    new Rules.Agent("author", "claude", "opus"),
                    List.of(new Rules.Reviewer("Architect", "reviewer", "codex", "large")),
                    null,
                    null);
    private final AtomicInteger ids = new AtomicInteger();

    /** Three issues of one story, in porelo and porelo-frontend. */
    Fakes() {
        board.put(
                new Story(
                        "o/p#1",
                        "Story one",
                        "v1",
                        List.of(
                                new Story.Issue(
                                        "o/porelo#11",
                                        "Core part",
                                        "porelo",
                                        "Text 11",
                                        "M",
                                        120,
                                        "v1"),
                                new Story.Issue(
                                        "o/porelo-frontend#12",
                                        "Window part",
                                        "porelo-frontend",
                                        "Text 12",
                                        "S",
                                        45,
                                        "v1"),
                                new Story.Issue(
                                        "o/porelo#13",
                                        "Docs",
                                        "porelo",
                                        "Text 13",
                                        null,
                                        null,
                                        "v1"))));
        board.put(new Story("o/p#2", "Story two", "v1", List.of()));
    }

    Analyses analyses() {
        return new Analyses(
                board,
                new WorkRules() {
                    @Override
                    public Rules analysis() {
                        return rules;
                    }

                    @Override
                    public @Nullable String own() {
                        return own;
                    }
                },
                agents,
                writes,
                journal,
                clock,
                () -> "a" + ids.incrementAndGet(),
                extensions::get,
                changed::add);
    }

    /** Makes and starts an analysis of story one. */
    String started(final Analyses analyses) {
        final Made made = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true);
        analyses.start(made.id());
        return made.id();
    }

    /** A result of one issue's analysis, with optional members appended as JSON text. */
    static String result(final int revision, final String state, final String... members) {
        final StringBuilder json =
                new StringBuilder(
                        "{\"format\":\"porelo-analysis-result-1\",\"revision\":"
                                + revision
                                + ",\"state\":\""
                                + state
                                + "\"");
        for (final String member : members) {
            json.append(',').append(member);
        }
        return json.append('}').toString();
    }

    static String analysisOf(final String id, final String issue) {
        return "\"issues\":[{\"id\":\""
                + id
                + "\",\"issue\":\""
                + issue
                + "\",\"plan\":\"Do it.\",\"size\":\"M\",\"estimate\":90,\"toCheck\":[\"x\"]}]";
    }

    static String finding(final String id, final boolean blocks) {
        return "\"findings\":[{\"id\":\""
                + id
                + "\",\"kind\":\"CONTRACT\",\"issues\":[\"o/porelo#11\",\"o/porelo-frontend#12\"],"
                + "\"text\":\"They disagree.\",\"blocks\":"
                + blocks
                + "}]";
    }

    static String newIssue(final String id) {
        return "\"proposals\":[{\"id\":\""
                + id
                + "\",\"kind\":\"NEW_ISSUE\",\"story\":\"o/p#1\",\"repository\":\"porelo\","
                + "\"title\":\"Split\",\"text\":\"Needed.\",\"size\":\"S\",\"estimate\":30}]";
    }

    static String question(final String id) {
        return "\"questions\":[{\"id\":\""
                + id
                + "\",\"text\":\"Which?\",\"example\":\"Like this.\",\"issues\":[\"o/porelo#11\"],"
                + "\"choices\":[{\"id\":\"a\",\"text\":\"A\",\"line\":\"First.\",\"recommended\":true},"
                + "{\"id\":\"b\",\"text\":\"B\",\"line\":\"Second.\"}]}]";
    }

    /** A question that settles an entry of the first issue's Open questions, quoted in it. */
    static String openQuestion(final String id, final String text, final String words) {
        return question(id)
                .replace(
                        "\"text\":\"Which?\"",
                        "\"open\":[{\"issue\":\"o/porelo#11\",\"words\":\""
                                + words
                                + "\"}],\"text\":\""
                                + text
                                + "\"")
                .replace("Like this.", "The issue says: " + words);
    }

    /** A blocking SCOPE finding of one issue and the question to the person that carries it. */
    static String scopeFinding(final String finding, final String question) {
        return "\"findings\":[{\"id\":\""
                + finding
                + "\",\"kind\":\"SCOPE\",\"issues\":[\"o/porelo#11\"],"
                + "\"text\":\"The plan adds a setting no order names.\",\"blocks\":true}],"
                + scopeQuestion(question, finding);
    }

    static String scopeQuestion(final String id, final String finding) {
        return "\"questions\":[{\"id\":\""
                + id
                + "\",\"finding\":\""
                + finding
                + "\",\"text\":\"Keep the setting?\",\"example\":\"A switch in the settings.\","
                + "\"issues\":[\"o/porelo#11\"],"
                + "\"choices\":[{\"id\":\"a\",\"text\":\"Drop it\",\"line\":\"Build only the order.\","
                + "\"recommended\":true},"
                + "{\"id\":\"b\",\"text\":\"Keep it\",\"line\":\"Build the setting too.\"}]}]";
    }

    /** The analyses of the lane's own issues of story one, each with an id of its own. */
    static String analysesOf(final String agent) {
        return switch (agent) {
            case "porelo" -> analysesOf("a11", "o/porelo#11", "a13", "o/porelo#13");
            case "Frontend" -> analysesOf("a12", "o/porelo-frontend#12");
            default -> "\"issues\":[]";
        };
    }

    /** The analyses of the issues named, as pairs of a point's id and its issue. */
    static String analysesOf(final String id, final String issue, final String... more) {
        final StringBuilder all = new StringBuilder(analysisOf(id, issue));
        for (int at = 0; at < more.length; at += 2) {
            final String next = analysisOf(more[at], more[at + 1]);
            all.setLength(all.length() - 1);
            all.append(',').append(next, "\"issues\":[".length(), next.length());
        }
        return all.toString();
    }

    /** Hands every agent a finished result to the given revision with nothing open. */
    void allGive(final Analyses analyses, final String id, final int revision) {
        for (final AnalysisView.AgentView agent : analyses.view(id).agents()) {
            final String name = agent.agent().name();
            analyses.resultGiven(id, name, result(revision, "DONE", analysesOf(name)));
        }
    }

    /** The key the view gives a point or question now, by its agent's name and its id. */
    static String key(final Analyses analyses, final String id, final String plain) {
        final AnalysisView view = analyses.view(id);
        return java.util.stream.Stream.concat(
                        view.points().stream().map(AnalysisView.PointView::key),
                        view.questions().stream().map(AnalysisView.QuestionView::key))
                .filter(key -> plain(key).equals(plain))
                .findFirst()
                .orElse(plain);
    }

    /** A key without its content's mark. */
    static String plain(final String key) {
        final int mark = key.indexOf('~');
        return mark < 0 ? key : key.substring(0, mark);
    }

    /** The keys of the points the person has not decided, as the question to them counts them. */
    static List<String> undecided(final Analyses analyses, final String id) {
        return analyses.view(id).points().stream()
                .filter(
                        point ->
                                (point.standing() == AnalysisView.Standing.OPEN
                                                || point.standing()
                                                        == AnalysisView.Standing.IN_DISCUSSION)
                                        && !(point.point() instanceof Result.Finding finding
                                                && finding.blocks()))
                .map(AnalysisView.PointView::key)
                .toList();
    }

    /** Accepts the analysis with every point the person has not decided. */
    static void acceptWhole(final Analyses analyses, final String id) {
        analyses.accept(id, undecided(analyses, id), List.of());
    }

    /** Waits until a held call may go on. */
    private static void waitFor(final CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the held call was never let go on");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    static final class Board implements org.fuin.porelo.planner.analysis.Board {
        final Map<String, Story> stories = new LinkedHashMap<>();

        /** What finished issues took; nothing is measured by default. */
        Taken taken = new Taken(Map.of(), Map.of());

        void put(final Story story) {
            stories.put(story.id(), story);
        }

        @Override
        public List<Story> stories(final List<String> ids) {
            final List<Story> found = new ArrayList<>();
            for (final String id : ids) {
                final Story story = stories.get(id);
                if (story == null) {
                    throw new AnalysisRefusal(AnalysisRefusal.Code.UNKNOWN_STORY, "No story " + id);
                }
                found.add(story);
            }
            return found;
        }

        @Override
        public Measured measured(final List<String> ids) {
            return new Measured(stories(ids), taken);
        }

        /** The issues the board holds as closed. */
        final Set<String> closed = new java.util.HashSet<>();

        /** Gives the first issue of story one another text. */
        void text(final String text) {
            final Story story = stories.get("o/p#1");
            final List<Story.Issue> issues = new ArrayList<>(story.issues());
            final Story.Issue first = issues.getFirst();
            issues.set(
                    0,
                    new Story.Issue(
                            first.id(),
                            first.title(),
                            first.repository(),
                            text,
                            first.size(),
                            first.estimate(),
                            first.version()));
            put(new Story(story.id(), story.title(), story.version(), issues));
        }

        /** An entry stands on a line of its own here, wherever that is. */
        @Override
        public boolean standsOpen(final String text, final String words) {
            return text.lines().anyMatch(("- " + words)::equals);
        }

        /** What the board says of each proposed new issue, null where it takes it. */
        @Nullable String refusal;

        @Override
        public @Nullable String refusal(final Result.Proposal proposal) {
            return refusal;
        }

        /** While true, the closed issues cannot be read. */
        boolean closedFails;

        /** Run by each read of the closed issues. */
        Runnable onClosed = () -> {};

        @Override
        public Set<String> closed(final java.util.Collection<String> issues) {
            onClosed.run();
            if (closedFails) {
                throw new IllegalStateException("board failed");
            }
            return issues.stream()
                    .filter(closed::contains)
                    .collect(java.util.stream.Collectors.toSet());
        }
    }

    static final class Agents implements AgentTasks {
        final List<Start> starts = new ArrayList<>();
        final List<Task> stopped = new ArrayList<>();
        final List<Map.Entry<Task, String>> told = new ArrayList<>();
        final Map<String, Newest> newest = new HashMap<>();
        @Nullable Long usage = 0L;
        @Nullable Instant usageSince;

        /** The tasks the usage was last asked of. */
        List<Task> usageOf = List.of();

        /** What became of a start no answer is recorded of; none for a key not in it. */
        final Map<String, Became> became = new HashMap<>();

        /** The tasks whose usage cannot be read, as where the model refused their every request. */
        final Set<Task> unread = new java.util.HashSet<>();

        /** While true, every usage read throws. */
        boolean usageFails;

        /** The number of the start that fails, 0 for none. */
        int failStart;

        /** The tasks that ended by themselves. */
        final Set<Task> gone = new java.util.HashSet<>();

        /** The tasks whose agents rest at their prompts. */
        final Set<Task> resting = new java.util.HashSet<>();

        /** While true, which tasks ended cannot be read. */
        boolean goneFails;

        /** Tasks whose stop, newest or tell fails. */
        final Set<String> failing = new java.util.HashSet<>();

        /** Counted down by the first newest read while held. */
        final CountDownLatch entered = new CountDownLatch(1);

        /** While set, every newest read waits until it is counted down. */
        volatile @Nullable CountDownLatch held;

        /** Counted down by the first start while starts are held. */
        final CountDownLatch starting = new CountDownLatch(1);

        /** While set, every start waits until it is counted down. */
        volatile @Nullable CountDownLatch startsHeld;

        /** The number of the first start that is held while starts are. */
        int heldFrom;

        /** Counted down by the first stop while stops are held. */
        final CountDownLatch stopping = new CountDownLatch(1);

        /** While set, every stop waits until it is counted down. */
        volatile @Nullable CountDownLatch stopsHeld;

        private int next;

        /** Holds every newest read until {@link #free()}. */
        void hold() {
            held = new CountDownLatch(1);
        }

        /** Lets the held starts go on. */
        void freeStarts() {
            final CountDownLatch latch = startsHeld;
            if (latch != null) {
                latch.countDown();
            }
        }

        /** Lets the held reads go on. */
        void free() {
            final CountDownLatch latch = held;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public Task start(final Start start) {
            final CountDownLatch latch = startsHeld;
            if (latch != null && starts.size() + 1 >= heldFrom) {
                starting.countDown();
                waitFor(latch);
            }
            synchronized (this) {
                if (starts.size() + 1 == failStart) {
                    starts.add(start);
                    throw new IllegalStateException("start failed");
                }
                starts.add(start);
                return new Task("box", "project", "analysis-" + start.analysis() + "-" + ++next);
            }
        }

        @Override
        public Became became(final String key, final Instant since) {
            return became.getOrDefault(key, new Became.None());
        }

        @Override
        public Newest newest(final Task task) {
            final CountDownLatch latch = held;
            if (latch != null) {
                entered.countDown();
                waitFor(latch);
            }
            fail(task);
            return newest.getOrDefault(task.name(), new Newest(null, null, null));
        }

        @Override
        public Doing doing(final java.util.Collection<Task> tasks) {
            if (goneFails) {
                throw new IllegalStateException("list failed");
            }
            return new Doing(among(gone, tasks), among(resting, tasks));
        }

        private static Set<Task> among(
                final Set<Task> some, final java.util.Collection<Task> tasks) {
            return tasks.stream()
                    .filter(some::contains)
                    .collect(java.util.stream.Collectors.toSet());
        }

        @Override
        public void tell(final Task task, final String words) {
            fail(task);
            told.add(Map.entry(task, words));
        }

        @Override
        public @Nullable Long usage(final List<Task> tasks, final Instant since) {
            usageSince = since;
            usageOf = List.copyOf(tasks);
            if (usageFails) {
                throw new IllegalStateException("usage failed");
            }
            return tasks.stream().anyMatch(unread::contains) ? null : usage;
        }

        @Override
        public void stop(final Task task) {
            final CountDownLatch latch = stopsHeld;
            if (latch != null) {
                stopping.countDown();
                waitFor(latch);
            }
            synchronized (this) {
                fail(task);
                stopped.add(task);
            }
        }

        private void fail(final Task task) {
            if (failing.contains(task.name())) {
                throw new IllegalStateException("task " + task.name() + " failed");
            }
        }

        List<String> toldTo(final @Nullable Task task) {
            return told.stream()
                    .filter(entry -> entry.getKey().equals(task))
                    .map(Map.Entry::getValue)
                    .toList();
        }
    }

    static final class Writes implements IssueWrites {
        final List<String> done = new ArrayList<>();

        /** The Acceptance written per issue, "missing" where the analysis gave none. */
        final java.util.Map<String, String> acceptances = new java.util.LinkedHashMap<>();

        /** The kind of write that fails: size, estimate, file, blocker or analysis. */
        @Nullable String failing;

        /** The issue whose text cannot take what the acceptance writes, or null for none. */
        @Nullable String unfit;

        /** What each check was asked, by issue. */
        final List<IssueWrites.Whole> checked = new ArrayList<>();

        /** The proposal the board cannot take, by its point, or null for none. */
        @Nullable String unfitPoint;

        /** Counted down by the first write of an issue's analysis while held. */
        final CountDownLatch entered = new CountDownLatch(1);

        /** While set, every write of an issue's analysis waits until it is counted down. */
        volatile @Nullable CountDownLatch held;

        /** The most acceptances seen writing at the same time. */
        final AtomicInteger mostAtOnce = new AtomicInteger();

        private final AtomicInteger atOnce = new AtomicInteger();

        private int filed = 100;

        /** Holds every write of an issue's analysis until {@link #free()}. */
        void hold() {
            held = new CountDownLatch(1);
        }

        /** Lets the held writes go on. */
        void free() {
            final CountDownLatch latch = held;
            if (latch != null) {
                latch.countDown();
            }
        }

        /** The writes of each save that went out. */
        final List<List<Write>> saves = new ArrayList<>();

        /** The issue or point whose writes the board refuses, or null for none. */
        @Nullable String refusing;

        /** While true, every save writes and then throws, as a stop before its end was told. */
        boolean cutOff;

        /** Run whenever it is asked what became of writes, before the answer. */
        Runnable atSettled = () -> {};

        /** What {@link #settled} answers, by the write's id. */
        final Map<String, Outcome> found = new HashMap<>();

        /** What a write asked about became, where {@link #found} does not say. */
        Fate unseen = Fate.REFUSED;

        /** The state each issue of an accepted analysis goes to, none to move nothing. */
        @Nullable String to;

        /** What was moved on. */
        final List<Moving> moved = new ArrayList<>();

        /** Run as the issues are moved on. */
        Runnable onMove = () -> {};

        /** What the board holds of an issue's parts where somebody changed them, by issue. */
        final Map<String, Map<Part, String>> now = new HashMap<>();

        /** Run in a save's own turn, before it compares anything. */
        Runnable atTurn = () -> {};

        @Override
        public List<Difference> differences(
                final Map<String, Map<Part, String>> writes, final Map<String, Known> known) {
            final List<Difference> differences = new ArrayList<>();
            writes.forEach(
                    (issue, parts) ->
                            now.getOrDefault(issue, Map.of())
                                    .forEach(
                                            (part, held) -> {
                                                final String written = parts.get(part);
                                                final Known of =
                                                        known.getOrDefault(
                                                                issue, new Known(null, Map.of()));
                                                if (written != null
                                                        && !held.equals(written)
                                                        && !held.equals(of.own().get(part))
                                                        && !held.equals(began(of, part))) {
                                                    differences.add(
                                                            new Difference(
                                                                    issue, part, held, written));
                                                }
                                            }));
            return differences;
        }

        private static @Nullable String began(final Known known, final Part part) {
            final Story.Issue began = known.began();
            return switch (part) {
                case SIZE -> began == null ? null : began.size();
                case ESTIMATE -> began == null ? null : String.valueOf(began.estimate());
                case PLAN, ACCEPTANCE, TO_BE_CHECKED -> null;
            };
        }

        private static Map<Part, String> parts(final Write write) {
            return switch (write) {
                case Write.Text text ->
                        text.analysis() == null ? Map.of() : IssueWrites.sections(text.analysis());
                case Write.Sizes sizes -> IssueWrites.sizes(sizes.size(), sizes.estimate());
                case Write.Blockers blockers -> Map.of();
                case Write.NewIssue made -> Map.of();
            };
        }

        private static String issue(final Write write) {
            return switch (write) {
                case Write.Text text -> text.issue();
                case Write.Sizes sizes -> sizes.issue();
                case Write.Blockers blockers -> blockers.issue();
                case Write.NewIssue made -> made.point();
            };
        }

        @Override
        public Saved save(
                final String save, final List<Write> writes, final @Nullable Shown shown) {
            atTurn.run();
            if (shown != null) {
                final List<Difference> over = new ArrayList<>();
                for (final Write write : writes) {
                    over.addAll(
                            shown.unnamed(
                                    differences(
                                            Map.of(issue(write), parts(write)), shown.known())));
                }
                if (!over.isEmpty()) {
                    return new Saved(
                            writes.stream()
                                    .map(each -> new Outcome(each.id(), Fate.REFUSED, null, null))
                                    .toList(),
                            null,
                            over);
                }
            }
            saves.add(List.copyOf(writes));
            mostAtOnce.accumulateAndGet(atOnce.incrementAndGet(), Math::max);
            try {
                final CountDownLatch latch = held;
                if (latch != null) {
                    entered.countDown();
                    waitFor(latch);
                }
            } finally {
                atOnce.decrementAndGet();
            }
            final List<Outcome> outcomes = new ArrayList<>();
            for (final Write write : writes) {
                final Outcome outcome = written(write, writes);
                outcomes.add(outcome);
                if (cutOff && outcome.fate() == Fate.SAVED) {
                    found.put(write.id(), outcome);
                }
            }
            if (cutOff) {
                throw new IllegalStateException("the planner stopped");
            }
            return new Saved(
                    outcomes,
                    outcomes.stream().allMatch(each -> each.fate() == Fate.SAVED)
                            ? null
                            : new IllegalStateException(
                                    (failing == null ? "write" : failing) + " failed"));
        }

        private Outcome written(final Write write, final List<Write> all) {
            final String target =
                    switch (write) {
                        case Write.Text text -> text.issue();
                        case Write.Sizes sizes -> sizes.issue();
                        case Write.Blockers blockers -> blockers.issue();
                        case Write.NewIssue made -> made.point();
                    };
            // An issue's sizes need its text.
            final boolean behind =
                    write instanceof Write.Sizes
                            && "analysis".equals(failing)
                            && all.stream()
                                    .anyMatch(
                                            each ->
                                                    each instanceof Write.Text text
                                                            && text.issue().equals(target));
            if (target.equals(refusing) || fails(write) || behind) {
                return new Outcome(write.id(), Fate.REFUSED, null, "The tracker refused it.");
            }
            String made = null;
            switch (write) {
                case Write.Text text -> {
                    final Result.IssueAnalysis analysis = text.analysis();
                    if (analysis != null) {
                        acceptances.put(
                                target,
                                analysis.acceptance() == null ? "missing" : analysis.acceptance());
                        done.add(
                                "analysis "
                                        + target
                                        + " "
                                        + analysis.size()
                                        + " "
                                        + analysis.estimate());
                    }
                    text.decisions().forEach(each -> done.add("decision " + target + " " + each));
                }
                case Write.Sizes sizes -> {
                    if (!planned(target, all)) {
                        if (sizes.size() != null) {
                            done.add("size " + target + " " + sizes.size());
                        }
                        if (sizes.estimate() != null) {
                            done.add("estimate " + target + " " + sizes.estimate());
                        }
                    }
                }
                case Write.Blockers blockers -> {
                    blockers.removed().forEach(each -> done.add("blocker- " + target + " " + each));
                    blockers.added().forEach(each -> done.add("blocker+ " + target + " " + each));
                }
                case Write.NewIssue each -> {
                    made = "o/" + each.proposal().repository() + "#" + ++filed;
                    done.add("file " + made + " " + each.proposal().title());
                }
            }
            return new Outcome(write.id(), Fate.SAVED, made, null);
        }

        /** Whether the save writes the issue's analysis, whose size and estimate it names. */
        private static boolean planned(final String issue, final List<Write> all) {
            return all.stream()
                    .anyMatch(
                            each ->
                                    each instanceof Write.Text text
                                            && text.issue().equals(issue)
                                            && text.analysis() != null);
        }

        private boolean fails(final Write write) {
            final String kind = failing;
            return kind != null && kinds(write).contains(kind);
        }

        private static List<String> kinds(final Write write) {
            return switch (write) {
                case Write.Text text ->
                        text.decisions().isEmpty()
                                ? List.of("analysis")
                                : List.of("analysis", "decision");
                case Write.Sizes sizes ->
                        sizes.size() == null
                                ? List.of("estimate")
                                : sizes.estimate() == null
                                        ? List.of("size")
                                        : List.of("size", "estimate");
                case Write.Blockers blockers -> List.of("blocker");
                case Write.NewIssue made -> List.of("file");
            };
        }

        @Override
        public List<Outcome> settled(
                final String save,
                final Map<String, java.util.Optional<Result.Proposal>> writes,
                final Set<String> others) {
            atSettled.run();
            return writes.keySet().stream()
                    .map(id -> found.getOrDefault(id, new Outcome(id, unseen, null, null)))
                    .toList();
        }

        @Override
        public Map<String, String> moves(final Moving moving) {
            final String state = to;
            final Map<String, String> moves = new LinkedHashMap<>();
            if (state != null) {
                moving.issues().stream()
                        .filter(issue -> !moving.kept().contains(issue))
                        .forEach(issue -> moves.put(issue, state));
            }
            return moves;
        }

        @Override
        public void move(final Moving moving) {
            onMove.run();
            moved.add(moving);
        }

        @Override
        public List<String> check(final IssueWrites.Whole whole) {
            checked.add(whole);
            final List<String> reasons = new ArrayList<>();
            final String point = unfitPoint;
            if (point != null
                    && whole.changes().stream().anyMatch(change -> change.point().equals(point))) {
                reasons.add(point);
            }
            final String refused = unfit;
            if (refused != null && whole.issues().containsKey(refused)) {
                reasons.add(refused);
            }
            return reasons;
        }
    }

    static final class Journal implements org.fuin.porelo.planner.analysis.Journal {
        final Map<String, List<Event>> events = new LinkedHashMap<>();
        boolean failing;

        /** The kind of event whose append fails, null for none. */
        @Nullable Class<? extends Event> failingKind;

        /** The analyses whose events cannot be read. */
        final Set<String> unreadable = new java.util.HashSet<>();

        @Override
        public void append(final String analysis, final Event event) {
            if (failing || (failingKind != null && failingKind.isInstance(event))) {
                throw new IllegalStateException("journal failed");
            }
            events.computeIfAbsent(analysis, any -> new ArrayList<>()).add(event);
        }

        @Override
        public List<String> analyses() {
            return List.copyOf(events.keySet());
        }

        @Override
        public List<Event> events(final String analysis) {
            if (unreadable.contains(analysis)) {
                throw new IllegalArgumentException("An analysis's event cannot be read.");
            }
            return List.copyOf(events.getOrDefault(analysis, List.of()));
        }

        @Override
        public String text(final Result.Point point) {
            return point.toString();
        }

        @Override
        public String text(final Result.Question question) {
            return question.toString();
        }
    }

    static final class MovingClock extends Clock {
        Instant now = START;

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** An extension that reads the member "order" and applies each of its moves. */
    static final class Order implements Extension {
        final List<String> applied = new ArrayList<>();
        final List<Object> checked = new ArrayList<>();

        /** Each application asked, as "analysis@revision". */
        final List<String> asked = new ArrayList<>();

        /** The blockers the plan's draft holds. */
        final Map<String, List<String>> blockers = new HashMap<>();

        @Override
        public Map<String, List<String>> blockers() {
            return blockers;
        }

        /** Fails each application while set, as a stop before it was written. */
        boolean failing;

        /** Why each application is refused while set, as on a plan that changed meanwhile. */
        @Nullable String refusing;

        /** While true, the plan holds every order already, so none changes it. */
        boolean holds;

        @Override
        public String noun() {
            return "plan";
        }

        @Override
        public String key() {
            return "plan/d1";
        }

        @Override
        public String chat() {
            return "plan-d1";
        }

        @Override
        public Map<String, String> given() {
            return Map.of("order.md", "# Order\n");
        }

        @Override
        public Set<String> members() {
            return Set.of("order");
        }

        @Override
        public List<String> check(final Agent agent, final String member, final Object value) {
            checked.add(value);
            if (value == Extension.JSON_NULL) {
                return List.of();
            }
            return value instanceof List<?>
                    ? List.of()
                    : List.of("order: It must be a list of moves.");
        }

        @Override
        public Applied apply(
                final String analysis,
                final int revision,
                final Agent agent,
                final String member,
                final Object value) {
            if (failing) {
                throw new IllegalStateException("apply failed");
            }
            final boolean again = asked.contains(analysis + "@" + revision);
            asked.add(analysis + "@" + revision);
            final String refused = refusing;
            if (refused != null) {
                return new Applied(List.of(), List.of(refused));
            }
            final List<String> lines = new ArrayList<>();
            if (value == Extension.JSON_NULL || holds) {
                return Applied.NOTHING;
            }
            for (final Object move : (List<?>) value) {
                lines.add("moved " + move);
                if (!again) {
                    applied.add(String.valueOf(move));
                }
            }
            return new Applied(lines, List.of());
        }
    }
}
