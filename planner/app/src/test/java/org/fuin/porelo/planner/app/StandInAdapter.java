package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.build.api.ReviewAccount;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.CommentPage;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueChanges;
import org.fuin.porelo.issues.api.IssueComment;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.LabelChanges;
import org.fuin.porelo.issues.api.NewIssue;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.tracker.FakeIssues;
import org.jspecify.annotations.Nullable;

/**
 * An installed adapter's issues service as the planner's store asks it, holding a project in
 * memory: a write changes what the next read answers. Each call takes the time its kind takes on
 * the clock given and is noted by the service's method with whether the project's work record was
 * locked while it was made.
 */
final class StandInAdapter implements IssuesReader {

    static final String FORGE = "https://github.com";
    static final String OWNER = "example-org";
    static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final List<String> PRIORITIES = List.of("Urgent", "High", "Medium", "Low");

    /** One call, as it was made, named by the issues service's method. */
    record Request(String kind, boolean write, boolean locked, String detail) {}

    /** One issue's blockers as an edit writes them, by the planner's ids. */
    record Link(String issue, List<String> blockedBy) {}

    /** Where a call or a save begins among the requests. */
    static final Request BEGIN = new Request("begin", false, false, "");

    /** An issue as the tracker holds it. */
    final class Held {
        private final String repository;
        private final int number;

        private Held(final String repository, final int number) {
            this.repository = repository;
            this.number = number;
        }

        /** The planner's id of the issue. */
        String id() {
            return repository + "#" + number;
        }

        /** The tracker's reference of the issue. */
        String reference() {
            return scope(repository) + "#" + number;
        }

        private TrackerIssue now() {
            return fake.current(reference());
        }

        /** Whether it stands at the status. */
        boolean at(final String status) {
            return status.equals(now().fields().get(FieldNames.STATUS));
        }

        String title() {
            return now().title();
        }

        String body() {
            return now().body();
        }

        List<String> blockers() {
            return now().blockedBy().stream().map(StandInAdapter::idOf).toList();
        }

        /** A person sets an issue that blocks this one. */
        void blockedBy(final Held blocker) {
            fake.repositoryIssue(reference()).blockedBy(blocker.reference());
        }
    }

    final FakeIssues fake = new FakeIssues();

    private final StandInClock clock;
    private final BooleanSupplier locked;
    private final Map<String, Integer> last = new LinkedHashMap<>();
    private final Map<String, Held> byId = new LinkedHashMap<>();
    private final java.util.Set<String> unprioritized = new java.util.HashSet<>();
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, long[]> spent = new java.util.TreeMap<>();
    private volatile @Nullable Consumer<Request> gate;
    private boolean comingTwice;
    private volatile java.util.function.Predicate<Link> refusedLink = link -> false;
    private volatile @Nullable String refusedIssue;

    /**
     * Makes a tracker with the project's board and its fields.
     *
     * @param clock the clock its calls move
     * @param statuses the project's Status options
     * @param locked whether the project's work record is locked
     */
    StandInAdapter(
            final StandInClock clock, final List<String> statuses, final BooleanSupplier locked) {
        this.clock = clock;
        this.locked = locked;
        final List<String> options = new ArrayList<>(statuses);
        options.add("Rejected");
        final FakeIssues.BoardBuilder board =
                fake.board(BOARD)
                        .field(
                                FieldNames.STATUS,
                                BoardField.Kind.SELECT,
                                options.toArray(String[]::new))
                        .field(
                                FieldNames.PRIORITY,
                                BoardField.Kind.SELECT,
                                PRIORITIES.toArray(String[]::new))
                        .field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                        .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual")
                        .field(
                                FieldNames.SIZE,
                                BoardField.Kind.SELECT,
                                IssueMapping.SIZES.toArray(String[]::new));
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            board.field(number, BoardField.Kind.NUMBER);
        }
    }

    /** A repository's scope, its https address. */
    static String scope(final String repository) {
        return FORGE + "/" + OWNER + "/" + repository;
    }

    /** The planner's id of a tracker's reference. */
    static String idOf(final String reference) {
        return reference.substring((FORGE + "/" + OWNER + "/").length());
    }

    // ---- what the project holds ----

    /** A person takes an issue's priority away on the board. */
    void withoutPriority(final Held held) {
        fake.boardWrite(
                new ForgeAccess(FORGE, "a-person"),
                BOARD,
                List.of(
                        new BoardChange(
                                held.reference(),
                                BoardChange.Place.KEEP,
                                Map.of(FieldNames.PRIORITY, ""))));
    }

    /** Leaves the issue of this id without a priority when it is added. */
    void withoutPriority(final String id) {
        unprioritized.add(id);
    }

    /**
     * Adds an issue, on the board at the status when one is given, at priority Medium unless it is
     * to have none.
     */
    Held add(final String repository, final @Nullable String type, final @Nullable String status) {
        final int number = last.merge(repository, 1, Integer::sum);
        final Held held = new Held(repository, number);
        byId.put(held.id(), held);
        if (status == null) {
            fake.repositoryIssue(held.reference()).title("An item");
        } else {
            final FakeIssues.IssueBuilder issue =
                    fake.board(BOARD)
                            .issue(held.reference())
                            .title("An item")
                            .field(FieldNames.STATUS, status);
            if (!unprioritized.contains(held.id())) {
                issue.field(FieldNames.PRIORITY, "Medium");
            }
            if (type != null) {
                issue.type(type);
            }
        }
        return held;
    }

    void describe(
            final Held held, final String title, final String body, final @Nullable String size) {
        final FakeIssues.IssueBuilder issue =
                fake.repositoryIssue(held.reference()).title(title).body(body);
        if (size != null) {
            issue.field(FieldNames.SIZE, size).field(FieldNames.WORKER, "Agent");
        }
    }

    void under(final Held parent, final Held child) {
        fake.repositoryIssue(child.reference()).parent(parent.reference());
    }

    /** Gives a repository the planner's topic labels but the first ones, as a person left it. */
    void labelsBut(final String repository, final int missing) {
        TopicLabels.ALL.stream()
                .skip(missing)
                .forEach(
                        label ->
                                fake.label(
                                        scope(repository),
                                        new IssueLabel(
                                                label.name(), label.color(), label.description())));
    }

    /** A person changes one part of an issue at the tracker, moving it under the parent named. */
    void personEdits(final String id, final String what, final String parentTo) {
        final FakeIssues.IssueBuilder issue = fake.repositoryIssue(held(id).reference());
        switch (what) {
            case "title" -> issue.title("Theirs");
            case "body" -> issue.body(held(id).body() + " Theirs.");
            case "priority" -> issue.field(FieldNames.PRIORITY, "Low");
            case "size" -> issue.field(FieldNames.SIZE, "XL");
            case "state" -> issue.field(FieldNames.STATUS, "Rejected");
            case "parent" -> issue.parent(held(parentTo).reference());
            default -> throw new IllegalArgumentException(what);
        }
    }

    /** Whether the part a person changed stands as they left it. */
    boolean personKept(final String id, final String what, final String parentTo) {
        final TrackerIssue issue = fake.current(held(id).reference());
        return switch (what) {
            case "title" -> issue.title().equals("Theirs");
            case "body" -> issue.body().contains("Theirs.");
            case "priority" -> "Low".equals(issue.fields().get(FieldNames.PRIORITY));
            case "size" -> "XL".equals(issue.fields().get(FieldNames.SIZE));
            case "state" -> "Rejected".equals(issue.fields().get(FieldNames.STATUS));
            case "parent" -> held(parentTo).reference().equals(issue.parent());
            default -> throw new IllegalArgumentException(what);
        };
    }

    Held held(final String id) {
        return byId.computeIfAbsent(
                id,
                each -> {
                    final int hash = each.lastIndexOf('#');
                    final Held made =
                            new Held(
                                    each.substring(0, hash),
                                    Integer.parseInt(each.substring(hash + 1)));
                    fake.current(made.reference());
                    return made;
                });
    }

    List<String> childrenOf(final String id) {
        return fake.current(held(id).reference()).children().stream()
                .map(StandInAdapter::idOf)
                .toList();
    }

    /** The numbers of a repository's issues the board does not list. */
    List<Integer> unlisted(final String repository) {
        return byId.values().stream()
                .filter(
                        held ->
                                held.repository.equals(repository)
                                        && !fake.onBoard(BOARD, held.reference()))
                .map(held -> held.number)
                .toList();
    }

    int size() {
        return byId.size();
    }

    // ---- what was asked ----

    /** The issue made last in a repository, by a call or by the setup. */
    Held last(final String repository) {
        int number = last.getOrDefault(repository, 0);
        while (true) {
            try {
                fake.current(scope(repository) + "#" + (number + 1));
                number++;
            } catch (final IllegalArgumentException none) {
                break;
            }
        }
        return held(repository + "#" + number);
    }

    /** Takes the requests noted since the last take. */
    List<Request> take() {
        synchronized (requests) {
            final List<Request> taken = List.copyOf(requests);
            requests.clear();
            return taken;
        }
    }

    /** Adds a call or helper of a kind, and the time it took, to what is summed. */
    void spend(final String kind, final long nanos) {
        synchronized (spent) {
            final long[] sum = spent.computeIfAbsent(kind, key -> new long[2]);
            sum[0]++;
            sum[1] += nanos;
        }
    }

    /** Takes what was summed per kind since the last take: the count and the nanoseconds. */
    Map<String, long[]> takeSpent() {
        synchronized (spent) {
            final Map<String, long[]> taken = new java.util.TreeMap<>(spent);
            spent.clear();
            return taken;
        }
    }

    /** Notes that a call or a save begins. */
    void begins() {
        requests.add(BEGIN);
    }

    /** Runs before each call is answered, or nothing with null. */
    void gate(final @Nullable Consumer<Request> each) {
        gate = each;
    }

    /** Refuses the edits of these blockers, and writes the others. */
    void refuseLinks(final java.util.function.Predicate<Link> refused) {
        refusedLink = refused;
    }

    /**
     * Refuses the issue of this id at its read, as a tracker that will not hold its change answers,
     * so a save of it is refused before anything is written.
     */
    void refuseIssue(final String id) {
        refusedIssue = held(id).reference();
    }

    /** Notes each write twice, as a save that asks the tracker once too often would. */
    void sendEachWriteTwice() {
        comingTwice = true;
    }

    private <T> T asked(
            final String kind,
            final String detail,
            final boolean write,
            final long millis,
            final Supplier<T> answer) {
        final Request request = new Request(kind, write, locked.getAsBoolean(), detail);
        requests.add(request);
        if (write && comingTwice) {
            requests.add(request);
        }
        final Consumer<Request> held = gate;
        if (held != null) {
            held.accept(request);
        }
        final long started = clock.nanos();
        clock.pass(Duration.ofMillis(millis));
        int status = 0;
        try {
            final T answered = answer.get();
            status = 200;
            return answered;
        } finally {
            final long took = clock.nanos() - started;
            CallTimes.forge("Issues." + kind, status, took);
            spend(kind, took);
        }
    }

    private <T> T read(final String kind, final Supplier<T> answer) {
        return asked(kind, "", false, 300, answer);
    }

    private <T> T write(final String kind, final Supplier<T> answer) {
        return write(kind, "", answer);
    }

    /** A write whose request names what it writes, so a gate can stop that one alone. */
    private <T> T write(final String kind, final String detail, final Supplier<T> answer) {
        return asked(kind, detail, true, 500, answer);
    }

    // ---- the issues service ----

    @Override
    public TrackerIssue issue(final ForgeAccess access, final String reference) {
        return read(
                "issue",
                () -> {
                    if (reference.equals(refusedIssue)) {
                        throw ForgeIssuesRefused.refused(FieldNames.STATUS, reference);
                    }
                    return fake.issue(access, reference);
                });
    }

    @Override
    public TrackerIssue create(final ForgeAccess access, final String scope, final NewIssue issue) {
        return write("create", () -> fake.create(access, scope, issue));
    }

    @Override
    public TrackerIssue edit(
            final ForgeAccess access,
            final String reference,
            final IssueChanges changes,
            final String version) {
        return write(
                "edit",
                () -> {
                    final List<String> blockedBy = changes.blockedBy();
                    if (blockedBy != null
                            && refusedLink.test(
                                    new Link(
                                            idOf(reference),
                                            blockedBy.stream()
                                                    .map(StandInAdapter::idOf)
                                                    .toList()))) {
                        throw ForgeIssuesRefused.refused("blockedBy", reference);
                    }
                    return fake.edit(access, reference, changes, version);
                });
    }

    @Override
    public IssueComment comment(
            final ForgeAccess access, final String reference, final String text) {
        return write("comment", () -> fake.comment(access, reference, text));
    }

    @Override
    public CommentPage issueComments(
            final ForgeAccess access, final String reference, final @Nullable String cursor) {
        return read("issueComments", () -> fake.issueComments(access, reference, cursor));
    }

    @Override
    public IssuePage board(
            final ForgeAccess access,
            final String scope,
            final BoardSide which,
            final @Nullable String board,
            final @Nullable String cursor,
            final @Nullable String since) {
        return read("board", () -> fake.board(access, scope, which, board, cursor, since));
    }

    @Override
    public org.fuin.porelo.issues.api.UnlistedPage unlisted(
            final ForgeAccess access,
            final String board,
            final List<String> scopes,
            final java.util.Map<String, String> since,
            final @Nullable String cursor) {
        return read("unlisted", () -> fake.unlisted(access, board, scopes, since, cursor));
    }

    @Override
    public List<@Nullable TrackerIssue> boardIssues(
            final ForgeAccess access, final String scope, final List<String> references) {
        return read("boardIssues", () -> fake.boardIssues(access, scope, references));
    }

    @Override
    public List<BoardOutcome> boardWrite(
            final ForgeAccess access, final String scope, final List<BoardChange> changes) {
        return write(
                "boardWrite", changes.toString(), () -> fake.boardWrite(access, scope, changes));
    }

    @Override
    public List<IssueLabel> labels(final ForgeAccess access, final String scope) {
        return read("labels", () -> fake.labels(access, scope));
    }

    @Override
    public boolean addLabel(final ForgeAccess access, final String scope, final IssueLabel label) {
        return write("addLabel", () -> fake.addLabel(access, scope, label));
    }

    @Override
    public boolean deleteLabel(final ForgeAccess access, final String scope, final String name) {
        return write("deleteLabel", () -> fake.deleteLabel(access, scope, name));
    }

    @Override
    public @Nullable IssueLabel updateLabel(
            final ForgeAccess access,
            final String scope,
            final String name,
            final LabelChanges changes) {
        return write("updateLabel", () -> fake.updateLabel(access, scope, name, changes));
    }

    @Override
    public ReviewAccount account(final ForgeAccess access) {
        return read("account", () -> fake.account(access));
    }
}
