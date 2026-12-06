package org.fuin.porelo.planner.app;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.Conditional;
import org.fuin.porelo.forge.github.CursorPage;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GraphQlCost;
import org.fuin.porelo.forge.github.Page;
import org.fuin.porelo.forge.github.ProjectItemSummary;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.IssueField;
import org.fuin.porelo.forge.github.model.IssueFieldOptionsInner;
import org.fuin.porelo.forge.github.model.IssueFieldValue;
import org.fuin.porelo.forge.github.model.IssueFieldValueSingleSelectOption;
import org.fuin.porelo.forge.github.model.IssueLabelsInner;
import org.fuin.porelo.forge.github.model.IssueType;
import org.fuin.porelo.forge.github.model.IssuesCreateRequestIssueFieldValuesInner;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequestIssueFieldValuesInner;
import org.fuin.porelo.forge.github.model.Label;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.tracker.ConditionalReads;
import org.fuin.porelo.planner.store.tracker.GitHubChanges;
import org.fuin.porelo.planner.store.tracker.ProjectQueries;
import org.fuin.porelo.planner.store.tracker.ProjectWrites;
import org.fuin.porelo.planner.store.tracker.RepositoryIssues;
import org.fuin.porelo.planner.store.tracker.RepositoryLabels;
import org.jspecify.annotations.Nullable;

/**
 * GitHub as the planner's store asks it, holding a project in memory: a write changes what the next
 * read answers. Each request takes the time its kind takes on the clock given and is noted with
 * whether the project's work record was locked while it was made.
 */
final class StandInGitHub {

    static final String OWNER = "example-org";

    private static final String PROJECT_ID = "PVT_1";
    private static final long PRIORITY_ID = 11L;
    private static final List<String> PRIORITIES = List.of("Urgent", "High", "Medium", "Low");
    private static final GitHubGraphQl.PageInfo LAST = new GitHubGraphQl.PageInfo(false, null);
    private static final GraphQlCost COST =
            new GraphQlCost(1, 4999, Instant.parse("2026-01-05T09:00:00Z"));
    private static final Batch<String> NOTHING =
            new Batch<>(List.of(), null, Duration.ofSeconds(1));

    /** One request, as it was made. */
    record Request(String kind, boolean write, boolean locked) {}

    /** Where a call or a save begins among the requests. */
    static final Request BEGIN = new Request("begin", false, false);

    /** An issue as GitHub holds it. */
    static final class Held {
        private final String repository;
        private final int number;
        private final long databaseId;
        private final @Nullable String type;
        private String title = "An item";
        private String body = "";
        private boolean open = true;
        private @Nullable String reason;
        private Instant updatedAt;
        private List<String> labels = List.of();
        private @Nullable String priority = "Medium";
        private @Nullable Held parent;
        private final List<Held> subIssues = new ArrayList<>();
        private final List<Held> blockedBy = new ArrayList<>();
        private @Nullable String item;
        private final Map<String, GitHubGraphQl.ItemValue> values = new LinkedHashMap<>();
        private final List<String> comments = new ArrayList<>();

        private Held(
                final String repository,
                final int number,
                final long databaseId,
                final @Nullable String type,
                final Instant updatedAt) {
            this.repository = repository;
            this.number = number;
            this.databaseId = databaseId;
            this.type = type;
            this.updatedAt = updatedAt;
        }

        String id() {
            return repository + "#" + number;
        }

        String node() {
            return "I_" + repository + "_" + number;
        }

        /** Whether it stands at the status. */
        boolean at(final String status) {
            final GitHubGraphQl.ItemValue value = values.get("F_status");
            return value != null && status.equals(value.name());
        }

        String title() {
            return title;
        }

        String body() {
            return body;
        }

        List<String> blockers() {
            return blockedBy.stream().map(Held::id).toList();
        }

        /** A person sets an issue that blocks this one. */
        void blockedBy(final Held blocker) {
            blockedBy.add(blocker);
        }
    }

    private final StandInClock clock;
    private final BooleanSupplier locked;
    private final List<String> statuses;
    private final Map<String, Held> byNode = new LinkedHashMap<>();
    private final Map<String, Held> byId = new LinkedHashMap<>();
    private final Map<String, Integer> last = new LinkedHashMap<>();
    private final Map<String, List<String>> repositoryLabels = new LinkedHashMap<>();
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    private volatile @Nullable Consumer<Request> gate;
    private boolean comingTwice;
    private java.util.function.Predicate<GitHubGraphQl.ItemChange> refusedChange = change -> false;
    private int changes;

    /**
     * Makes an empty GitHub.
     *
     * @param clock the clock its requests move
     * @param statuses the project's Status options
     * @param locked whether the project's work record is locked
     */
    StandInGitHub(
            final StandInClock clock, final List<String> statuses, final BooleanSupplier locked) {
        this.clock = clock;
        this.statuses = statuses;
        this.locked = locked;
    }

    // ---- what the project holds ----

    Held add(final String repository, final @Nullable String type, final @Nullable String status) {
        final int number = last.merge(repository, 1, Integer::sum);
        final Held held = new Held(repository, number, byNode.size() + 1L, type, clock.instant());
        byNode.put(held.node(), held);
        byId.put(held.id(), held);
        if (status != null) {
            held.item = "PVTI_" + held.node();
            put(held, GitHubGraphQl.FieldValue.option(held.item, "F_status", option(status)));
        }
        return held;
    }

    void describe(
            final Held held, final String title, final String body, final @Nullable String size) {
        held.title = title;
        held.body = body;
        if (size != null) {
            put(
                    held,
                    GitHubGraphQl.FieldValue.option(
                            Objects.requireNonNull(held.item), "F_size", "F_size_" + size));
            put(
                    held,
                    GitHubGraphQl.FieldValue.option(
                            Objects.requireNonNull(held.item), "F_worker", "F_worker_Agent"));
        }
    }

    void withoutPriority(final Held held) {
        held.priority = null;
    }

    void under(final Held parent, final Held child) {
        child.parent = parent;
        parent.subIssues.add(child);
    }

    void labels(final String repository, final List<String> names) {
        repositoryLabels.put(repository, new ArrayList<>(names));
    }

    /** A person changes one part of an issue on GitHub, moving it under the parent named. */
    void personEdits(final String id, final String what, final String parentTo) {
        final Held held = held(id);
        switch (what) {
            case "title" -> held.title = "Theirs";
            case "body" -> held.body = held.body + " Theirs.";
            case "priority" -> held.priority = "Low";
            case "size" ->
                    put(
                            held,
                            GitHubGraphQl.FieldValue.option(
                                    Objects.requireNonNull(held.item), "F_size", "F_size_XL"));
            case "state" ->
                    put(
                            held,
                            GitHubGraphQl.FieldValue.option(
                                    Objects.requireNonNull(held.item),
                                    "F_status",
                                    option("Rejected")));
            case "parent" -> {
                if (held.parent != null) held.parent.subIssues.remove(held);
                final Held to = held(parentTo);
                held.parent = to;
                to.subIssues.add(held);
            }
            default -> throw new IllegalArgumentException(what);
        }
        held.updatedAt = clock.instant();
    }

    /** Whether the part a person changed stands as they left it. */
    boolean personKept(final String id, final String what, final String parentTo) {
        final Held held = held(id);
        return switch (what) {
            case "title" -> held.title.equals("Theirs");
            case "body" -> held.body.contains("Theirs.");
            case "priority" -> "Low".equals(held.priority);
            case "size" -> String.valueOf(held.values.get("F_size")).contains("XL");
            case "state" -> String.valueOf(held.values.get("F_status")).contains("Rejected");
            case "parent" -> held.parent != null && held.parent.id().equals(parentTo);
            default -> throw new IllegalArgumentException(what);
        };
    }

    Held held(final String id) {
        return Objects.requireNonNull(byId.get(id), id);
    }

    List<String> childrenOf(final String id) {
        return held(id).subIssues.stream().map(Held::id).toList();
    }

    /** The numbers of a repository's issues the project does not list. */
    List<Integer> unlisted(final String repository) {
        return byNode.values().stream()
                .filter(held -> held.repository.equals(repository) && held.item == null)
                .map(held -> held.number)
                .toList();
    }

    int size() {
        return byNode.size();
    }

    // ---- what was asked ----

    /** The issue made last in a repository. */
    Held last(final String repository) {
        return held(repository + "#" + last.get(repository));
    }

    /** Takes the requests noted since the last take. */
    List<Request> take() {
        synchronized (requests) {
            final List<Request> taken = List.copyOf(requests);
            requests.clear();
            return taken;
        }
    }

    private final Map<String, long[]> spent = new java.util.TreeMap<>();

    /** Adds a request or helper of a kind, and the time it took, to what is summed. */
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

    /** Runs before each request is answered, or nothing with null. */
    void gate(final @Nullable Consumer<Request> each) {
        gate = each;
    }

    /** Refuses these changes of a mutation of several, and writes the others. */
    void refuseChanges(final java.util.function.Predicate<GitHubGraphQl.ItemChange> refused) {
        refusedChange = refused;
    }

    /** Makes each write go out twice, as a save that asks GitHub once too often would. */
    void sendEachWriteTwice() {
        comingTwice = true;
    }

    private <T> T asked(
            final String kind, final boolean write, final long millis, final Supplier<T> answer) {
        final Request request = new Request(kind, write, locked.getAsBoolean());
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
        try {
            synchronized (this) {
                return answer.get();
            }
        } finally {
            final long took = clock.nanos() - started;
            CallTimes.forge("GitHub." + kind, 200, took);
            spend(kind, took);
        }
    }

    private <T> T read(final String kind, final long millis, final Supplier<T> answer) {
        return asked(kind, false, millis, answer);
    }

    private <T> T write(final String kind, final Supplier<T> answer) {
        return asked(kind, true, 500, answer);
    }

    private void change(final String kind, final Held held, final Runnable change) {
        write(
                kind,
                () -> {
                    change.run();
                    changed(held);
                    return held;
                });
    }

    private Batch<String> each(
            final String kind, final List<Held> all, final Consumer<Held> change) {
        return write(
                kind,
                () -> {
                    all.forEach(
                            held -> {
                                change.accept(held);
                                changed(held);
                            });
                    return done(all.stream().map(Held::node).toList());
                });
    }

    private void changed(final Held held) {
        held.updatedAt = clock.instant();
        changes++;
    }

    private static Batch<String> done(final List<String> ids) {
        return ids.isEmpty()
                ? NOTHING
                : new Batch<>(
                        ids.stream().map(Batch.Outcome::of).toList(), null, Duration.ofSeconds(1));
    }

    private Held node(final String id) {
        return Objects.requireNonNull(byNode.get(id), id);
    }

    private Held numbered(final String repository, final int number) {
        return held(repository + "#" + number);
    }

    private Held database(final long id) {
        return byNode.values().stream()
                .filter(held -> held.databaseId == id)
                .findFirst()
                .orElseThrow();
    }

    // ---- the project's fields ----

    private static String option(final String status) {
        return "F_status_" + status;
    }

    private static GitHubGraphQl.ProjectField select(
            final long databaseId, final String id, final String name, final List<String> options) {
        return new GitHubGraphQl.ProjectField(
                id,
                name,
                "SINGLE_SELECT",
                options.stream()
                        .map(
                                each ->
                                        new GitHubGraphQl.FieldOption(
                                                id + "_" + each, each, "GRAY", ""))
                        .toList(),
                databaseId);
    }

    private static GitHubGraphQl.ProjectField number(
            final long databaseId, final String id, final String name) {
        return new GitHubGraphQl.ProjectField(id, name, "NUMBER", List.of(), databaseId);
    }

    private List<GitHubGraphQl.ProjectField> fields() {
        return List.of(
                new GitHubGraphQl.ProjectField("F_title", "Title", "TITLE", List.of(), 11),
                select(1, "F_status", FieldNames.STATUS, statuses),
                select(2, "F_size", FieldNames.SIZE, List.of("XS", "S", "M", "L", "XL")),
                select(3, "F_risk", FieldNames.RISK, List.of("harm", "ordinary", "small")),
                select(4, "F_worker", FieldNames.WORKER, List.of("Agent", "Manual")),
                number(5, "F_rank", FieldNames.RANK),
                number(6, "F_estimate", FieldNames.ESTIMATE),
                number(7, "F_minutes", FieldNames.MINUTES),
                number(8, "F_vm", FieldNames.VM_MINUTES),
                number(9, "F_tokens", FieldNames.TOKENS),
                number(10, "F_stages", FieldNames.STAGES));
    }

    /**
     * The item's values as a read gives them: its issue's title is the value of the field Title.
     */
    private List<GitHubGraphQl.ItemValue> values(final Held held) {
        final List<GitHubGraphQl.ItemValue> values = new ArrayList<>(held.values.values());
        values.add(
                new GitHubGraphQl.ItemValue(
                        "F_title", null, null, held.title, null, clock.instant()));
        return values;
    }

    private void put(final Held held, final GitHubGraphQl.FieldValue value) {
        if (value.clears()) {
            held.values.remove(value.fieldId());
            return;
        }
        final String optionId = value.optionId();
        held.values.put(
                value.fieldId(),
                new GitHubGraphQl.ItemValue(
                        value.fieldId(),
                        optionId,
                        optionId == null ? null : optionId.substring(value.fieldId().length() + 1),
                        value.text(),
                        value.number(),
                        clock.instant()));
    }

    // ---- what a read answers ----

    private static GitHubGraphQl.IssueRefs refs(final List<Held> all) {
        return new GitHubGraphQl.IssueRefs(
                all.stream()
                        .map(
                                held ->
                                        new GitHubGraphQl.IssueRef(
                                                held.node(),
                                                held.databaseId,
                                                held.number,
                                                OWNER + "/" + held.repository))
                        .toList(),
                LAST,
                all.size());
    }

    private static GitHubGraphQl.BoardIssue issue(final Held held) {
        return new GitHubGraphQl.BoardIssue(
                held.node(),
                held.databaseId,
                held.number,
                held.title,
                held.body,
                held.open ? "OPEN" : "CLOSED",
                held.reason,
                held.updatedAt,
                OWNER + "/" + held.repository,
                held.labels,
                held.parent == null ? null : held.parent.node(),
                refs(held.subIssues),
                refs(held.blockedBy),
                LAST,
                held.type,
                held.open ? null : held.updatedAt,
                held.priority == null
                        ? List.of()
                        : List.of(
                                new GitHubGraphQl.IssueFieldOption(
                                        FieldNames.PRIORITY, held.priority)),
                held.labels.size(),
                List.of(),
                null,
                "NONE");
    }

    private List<Held> items() {
        return byNode.values().stream().filter(held -> held.item != null).toList();
    }

    private GitHubGraphQl.ProjectItems itemsPage(final @Nullable String after, final int first) {
        final List<Held> all = items();
        final int from = after == null ? 0 : Integer.parseInt(after);
        final int until = Math.min(all.size(), from + first);
        return new GitHubGraphQl.ProjectItems(
                all.subList(from, until).stream()
                        .map(
                                held ->
                                        new GitHubGraphQl.ProjectItem(
                                                held.item,
                                                false,
                                                issue(held),
                                                values(held),
                                                LAST,
                                                held.values.size() + 1))
                        .toList(),
                new GitHubGraphQl.PageInfo(
                        until < all.size(), until < all.size() ? String.valueOf(until) : null),
                COST,
                all.size());
    }

    private GitHubGraphQl.IssueBoard boardOf(final List<String> nodes) {
        final List<GitHubGraphQl.@Nullable IssueOnBoard> answered = new ArrayList<>();
        for (final String id : nodes) {
            final Held held = byNode.get(id);
            answered.add(
                    held == null
                            ? null
                            : new GitHubGraphQl.IssueOnBoard(
                                    issue(held),
                                    held.item,
                                    values(held),
                                    LAST,
                                    held.values.size() + 1,
                                    false));
        }
        return new GitHubGraphQl.IssueBoard(answered, COST);
    }

    /** The tag of what is read: it changes with any change. */
    private String tag(final String what) {
        return "W/\"" + what + "-" + changes + "\"";
    }

    private static List<IssueFieldValue> fieldValues(final Held held) {
        final String priority = held.priority;
        if (priority == null) {
            return List.of();
        }
        final long option = 100L + PRIORITIES.indexOf(priority);
        return List.of(
                new IssueFieldValue(
                        PRIORITY_ID,
                        FieldNames.PRIORITY,
                        "IFV_11",
                        IssueFieldValue.DataTypeEnum.SINGLE_SELECT,
                        option,
                        new IssueFieldValueSingleSelectOption(option, priority, "gray"),
                        null));
    }

    private static Issue rest(final Held held) {
        final URI api = URI.create("https://api.github.com/repos/" + OWNER + "/" + held.repository);
        final java.time.OffsetDateTime at = held.updatedAt.atOffset(ZoneOffset.UTC);
        return new Issue(
                held.databaseId,
                held.node(),
                URI.create(api + "/issues/" + held.number),
                api,
                api + "/labels{/name}",
                URI.create(api + "/issues/" + held.number + "/comments"),
                URI.create(api + "/issues/" + held.number + "/events"),
                URI.create("https://github.com/" + OWNER + "/" + held.repository),
                held.number,
                "open",
                null,
                held.title,
                held.body,
                null,
                held.labels.stream()
                        .map(
                                name ->
                                        new IssueLabelsInner(
                                                null, null, null, name, null, null, null, null,
                                                null))
                        .toList(),
                List.of(),
                null,
                false,
                null,
                0,
                null,
                null,
                at,
                at,
                null,
                null,
                null,
                null,
                null,
                held.type == null
                        ? null
                        : new IssueType(7L, "IT_7", held.type, null, null, null, null, true),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                fieldValues(held),
                null,
                null);
    }

    // ---- the calls ----

    ProjectWrites writes() {
        return new Writes();
    }

    ConditionalReads conditionalReads() {
        return conditional();
    }

    RepositoryIssues.Pages issuePages() {
        return this::openIssues;
    }

    GitHubChanges.ItemPages itemPages() {
        return this::items;
    }

    RepositoryLabels.Forge labelForge() {
        return labels();
    }

    ProjectQueries queries() {
        return new ProjectQueries() {
            @Override
            public GitHubGraphQl.ProjectFields projectFields(
                    final String token,
                    final String owner,
                    final int number,
                    final @Nullable String after) {
                return read(
                        "projectFields",
                        300,
                        () ->
                                new GitHubGraphQl.ProjectFields(
                                        PROJECT_ID, "Plan", Instant.EPOCH, fields(), LAST, COST));
            }

            @Override
            public GitHubGraphQl.ProjectItems projectItems(
                    final String token,
                    final String owner,
                    final int number,
                    final @Nullable String after) {
                return projectItems(token, owner, number, after, 100);
            }

            @Override
            public GitHubGraphQl.ProjectItems projectItems(
                    final String token,
                    final String owner,
                    final int number,
                    final @Nullable String after,
                    final int first) {
                return read("projectItems", 900, () -> itemsPage(after, first));
            }

            @Override
            public GitHubGraphQl.IssueBoard issueBoard(
                    final String token, final List<String> issueIds, final String projectId) {
                return read("issueBoard", 400, () -> boardOf(issueIds));
            }
        };
    }

    private ConditionalReads conditional() {
        return new ConditionalReads() {
            @Override
            public Answer issues(
                    final String token,
                    final String owner,
                    final String repository,
                    final @Nullable String etag) {
                return read(
                        "issuesIfChanged",
                        200,
                        () -> {
                            final String tag = tag(repository);
                            return new Answer(!tag.equals(etag), tag, null, 4999L, 5000L);
                        });
            }

            @Override
            public Answer projectItems(
                    final String token,
                    final String owner,
                    final int number,
                    final @Nullable String after,
                    final @Nullable String etag) {
                return read(
                        "projectItemsIfChanged",
                        300,
                        () -> {
                            final int from = after == null ? 0 : Integer.parseInt(after);
                            final int until = Math.min(items().size(), from + PAGE_SIZE);
                            final String tag = tag("items" + from);
                            return new Answer(
                                    !tag.equals(etag),
                                    tag,
                                    until < items().size() ? String.valueOf(until) : null,
                                    4999L,
                                    5000L,
                                    until - from == PAGE_SIZE);
                        });
            }
        };
    }

    private Conditional<Page<Issue>> openIssues(
            final String token,
            final String owner,
            final String repository,
            final int page,
            final @Nullable String etag) {
        return read(
                "issuesIfChanged",
                300,
                () -> {
                    final List<Held> all =
                            byNode.values().stream()
                                    .filter(held -> held.repository.equals(repository) && held.open)
                                    .toList();
                    final int size = ConditionalReads.PAGE_SIZE;
                    final int from = Math.min(all.size(), (page - 1) * size);
                    final int until = Math.min(all.size(), from + size);
                    final String tag = tag(repository + page);
                    return tag.equals(etag)
                            ? new Conditional<>(null, tag, false, null, clock.instant())
                            : new Conditional<>(
                                    new Page<>(
                                            all.subList(from, until).stream()
                                                    .map(StandInGitHub::rest)
                                                    .toList(),
                                            until < all.size()),
                                    tag,
                                    true,
                                    null,
                                    clock.instant());
                });
    }

    private Conditional<CursorPage<ProjectItemSummary>> items(
            final String token,
            final String owner,
            final int number,
            final @Nullable String after,
            final int perPage,
            final List<Long> fieldIds,
            final @Nullable String etag) {
        return read(
                "projectItemsIfChanged",
                300,
                () -> {
                    final List<Held> all = items();
                    final int from = after == null ? 0 : Integer.parseInt(after);
                    final int until = Math.min(all.size(), from + perPage);
                    final String tag = tag("summary" + from);
                    if (tag.equals(etag)) {
                        return new Conditional<>(null, tag, false, null, clock.instant());
                    }
                    return new Conditional<>(
                            new CursorPage<>(
                                    all.subList(from, until).stream()
                                            .map(held -> summary(held, fieldIds))
                                            .toList(),
                                    until < all.size() ? String.valueOf(until) : null),
                            tag,
                            true,
                            null,
                            clock.instant());
                });
    }

    private ProjectItemSummary summary(final Held held, final List<Long> fieldIds) {
        final List<ProjectItemSummary.ValueSummary> values = new ArrayList<>();
        for (final GitHubGraphQl.ProjectField field : fields()) {
            final GitHubGraphQl.ItemValue value = held.values.get(field.id());
            if (value != null && fieldIds.contains(field.databaseId())) {
                values.add(
                        new ProjectItemSummary.ValueSummary(
                                field.databaseId(),
                                field.dataType().toLowerCase(java.util.Locale.ROOT),
                                value.optionId(),
                                value.text(),
                                value.number()));
            }
        }
        return new ProjectItemSummary(
                Objects.requireNonNull(held.item),
                held.updatedAt,
                false,
                "Issue",
                new ProjectItemSummary.IssueSummary(
                        held.node(),
                        OWNER + "/" + held.repository,
                        held.number,
                        held.updatedAt,
                        held.open ? "open" : "closed",
                        held.subIssues.size(),
                        held.blockedBy.size()),
                values);
    }

    private RepositoryLabels.Forge labels() {
        return new RepositoryLabels.Forge() {
            @Override
            public Page<Label> labels(
                    final String token,
                    final String owner,
                    final String repository,
                    final int page) {
                return read(
                        "labels",
                        200,
                        () ->
                                new Page<>(
                                        repositoryLabels
                                                .getOrDefault(repository, TopicLabels.NAMES)
                                                .stream()
                                                .map(StandInGitHub::label)
                                                .toList(),
                                        false));
            }

            @Override
            public void delete(
                    final String token,
                    final String owner,
                    final String repository,
                    final String name) {
                write(
                        "deleteLabel",
                        () ->
                                Objects.requireNonNull(repositoryLabels.get(repository))
                                        .remove(name));
            }

            @Override
            public void create(
                    final String token,
                    final String owner,
                    final String repository,
                    final String name,
                    final String color,
                    final String description) {
                write(
                        "createLabel",
                        () -> Objects.requireNonNull(repositoryLabels.get(repository)).add(name));
            }

            @Override
            public void update(
                    final String token,
                    final String owner,
                    final String repository,
                    final String name,
                    final String color,
                    final String description) {
                write("updateLabel", () -> name);
            }
        };
    }

    private static Label label(final String name) {
        final TopicLabels.@Nullable Label topic =
                TopicLabels.ALL.stream()
                        .filter(each -> each.name().equals(name))
                        .findFirst()
                        .orElse(null);
        return new Label(
                1L,
                "LA_1",
                URI.create("https://api.github.com/labels"),
                name,
                topic == null ? "" : topic.description(),
                topic == null ? "ededed" : topic.color(),
                false,
                null,
                null);
    }

    /** The writes, and the reads a save makes. */
    private final class Writes implements ProjectWrites {

        @Override
        public Runnable carrying(final Runnable task) {
            return task;
        }

        @Override
        public GitHubGraphQl.IssueBoard issueBoard(
                final String token, final List<String> issueIds, final String projectId) {
            return read("issueBoard", 400, () -> boardOf(issueIds));
        }

        @Override
        public Batch<String> addProjectItems(
                final String token, final String projectId, final List<String> issueIds) {
            return write(
                    "addProjectItems",
                    () -> {
                        final List<String> added = new ArrayList<>();
                        for (final String id : issueIds) {
                            final Held held = node(id);
                            held.item = "PVTI_" + held.node();
                            changed(held);
                            added.add(held.item);
                        }
                        return done(added);
                    });
        }

        @Override
        public Batch<String> setFieldValues(
                final String token,
                final String projectId,
                final List<GitHubGraphQl.FieldValue> values) {
            return write(
                    "setFieldValues",
                    () -> {
                        for (final GitHubGraphQl.FieldValue value : values) {
                            final Held held = node(value.itemId().substring("PVTI_".length()));
                            put(held, value);
                            changed(held);
                        }
                        return done(values.stream().map(GitHubGraphQl.FieldValue::itemId).toList());
                    });
        }

        @Override
        public Batch<String> changeItems(
                final String token,
                final String projectId,
                final List<GitHubGraphQl.ItemChange> changes) {
            if (changes.isEmpty() || changes.size() > GitHubGraphQl.MAX_ITEM_CHANGES) {
                // As the GitHub client refuses them.
                throw new IllegalArgumentException("not as many changes as one mutation holds");
            }
            return write(
                    "changeItems",
                    () ->
                            new Batch<>(
                                    changes.stream().map(this::written).toList(),
                                    null,
                                    Duration.ofSeconds(1)));
        }

        /** Writes one part, as GitHub does after those before it, refused or not. */
        private Batch.Outcome<String> written(final GitHubGraphQl.ItemChange change) {
            if (refusedChange.test(change)) {
                return Batch.Outcome.refused("Validation failed");
            }
            return switch (change) {
                case GitHubGraphQl.ItemChange.AddBlocker add -> {
                    final Held held = node(add.issueId());
                    if (held.blockedBy.contains(node(add.blockerId()))) {
                        yield Batch.Outcome.refused("Target issue has already been taken");
                    }
                    held.blockedBy.add(node(add.blockerId()));
                    changed(held);
                    yield Batch.Outcome.of(add.issueId());
                }
                case GitHubGraphQl.ItemChange.RemoveBlocker remove -> {
                    final Held held = node(remove.issueId());
                    held.blockedBy.remove(node(remove.blockerId()));
                    changed(held);
                    yield Batch.Outcome.of(remove.issueId());
                }
                case GitHubGraphQl.ItemChange.AddSub add -> {
                    final Held parent = node(add.issueId());
                    final Held sub = node(add.subId());
                    final Held before = sub.parent;
                    if (before == parent) {
                        yield Batch.Outcome.refused("Issue may not contain duplicate sub-issues");
                    }
                    if (before != null) {
                        if (!add.replaceParent()) {
                            yield Batch.Outcome.refused("Sub issue may only have one parent");
                        }
                        before.subIssues.remove(sub);
                        changed(before);
                    }
                    under(parent, sub);
                    changed(sub);
                    changed(parent);
                    yield Batch.Outcome.of(add.issueId());
                }
                case GitHubGraphQl.ItemChange.RemoveSub remove -> {
                    final Held parent = node(remove.issueId());
                    final Held sub = node(remove.subId());
                    parent.subIssues.remove(sub);
                    sub.parent = null;
                    changed(sub);
                    changed(parent);
                    yield Batch.Outcome.of(remove.issueId());
                }
                default -> throw new AssertionError("a save sent " + change);
            };
        }

        @Override
        public Created createIssue(
                final String token,
                final String owner,
                final String repository,
                final String title,
                final String body,
                final @Nullable String type,
                final List<IssuesCreateRequestIssueFieldValuesInner> issueFieldValues,
                final List<String> labels) {
            return write(
                    "createIssue",
                    () -> {
                        final Held held = add(repository, type, null);
                        held.title = title;
                        held.body = body;
                        held.labels = List.copyOf(labels);
                        held.priority = null;
                        for (final IssuesCreateRequestIssueFieldValuesInner value :
                                issueFieldValues) {
                            held.priority = (String) value.value();
                        }
                        changed(held);
                        return new Created(
                                held.node(),
                                held.databaseId,
                                held.number,
                                type,
                                fieldValues(held),
                                held.labels);
                    });
        }

        @Override
        public void addSubIssue(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final long subIssueId) {
            hang("addSubIssue", repository, number, subIssueId);
        }

        @Override
        public void moveSubIssue(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final long subIssueId) {
            // The forge client's call is the same, with the word to take it from its parent.
            hang("addSubIssue", repository, number, subIssueId);
        }

        private void hang(
                final String kind, final String repository, final int number, final long child) {
            final Held parent = numbered(repository, number);
            change(
                    kind,
                    parent,
                    () -> {
                        final Held sub = database(child);
                        final Held before = sub.parent;
                        if (before != null) {
                            before.subIssues.remove(sub);
                            changed(before);
                        }
                        under(parent, sub);
                        changed(sub);
                    });
        }

        @Override
        public void reprioritizeSubIssue(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final long subIssueId,
                final @Nullable Long afterId,
                final @Nullable Long beforeId) {
            final Held parent = numbered(repository, number);
            change(
                    "reprioritizeSubIssue",
                    parent,
                    () -> {
                        final Held sub = database(subIssueId);
                        parent.subIssues.remove(sub);
                        final int at =
                                afterId != null
                                        ? parent.subIssues.indexOf(database(afterId)) + 1
                                        : beforeId != null
                                                ? parent.subIssues.indexOf(database(beforeId))
                                                : 0;
                        parent.subIssues.add(at, sub);
                    });
        }

        @Override
        public String login(final String token) {
            return read("user", 200, () -> "the-person");
        }

        @Override
        public FoundPage issuesCreatedSince(
                final String token,
                final String login,
                final String owner,
                final String repository,
                final Instant since,
                final int page) {
            return read("issues", 300, () -> new FoundPage(List.of(), false));
        }

        @Override
        public List<String> updateIssue(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final @Nullable String title,
                final @Nullable String body,
                final @Nullable Opening opening,
                final @Nullable List<IssuesUpdateRequestIssueFieldValuesInner> issueFieldValues,
                final @Nullable List<String> labels) {
            final Held held = numbered(repository, number);
            change(
                    "updateIssue",
                    held,
                    () -> {
                        held.title = title == null ? held.title : title;
                        held.body = body == null ? held.body : body;
                        if (opening != null) {
                            held.open = opening.open();
                            held.reason =
                                    opening.open()
                                            ? null
                                            : opening.notPlanned() ? "NOT_PLANNED" : "COMPLETED";
                        }
                        if (issueFieldValues != null) {
                            for (final IssuesUpdateRequestIssueFieldValuesInner value :
                                    issueFieldValues) {
                                held.priority = (String) value.value();
                            }
                        }
                        held.labels = labels == null ? held.labels : List.copyOf(labels);
                    });
            return held.labels;
        }

        @Override
        public List<IssueField> issueFields(final String token, final String owner) {
            return read(
                    "issueFields",
                    200,
                    () ->
                            List.of(
                                    new IssueField(
                                            PRIORITY_ID,
                                            "IF_11",
                                            FieldNames.PRIORITY,
                                            "",
                                            IssueField.DataTypeEnum.SINGLE_SELECT,
                                            null,
                                            PRIORITIES.stream().map(this::priority).toList(),
                                            null,
                                            null)));
        }

        private IssueFieldOptionsInner priority(final String name) {
            return new IssueFieldOptionsInner(
                    100L + PRIORITIES.indexOf(name),
                    name,
                    null,
                    IssueFieldOptionsInner.ColorEnum.GRAY,
                    null,
                    null,
                    null);
        }

        @Override
        public List<IssueFieldValue> issueFieldValues(
                final String token, final String owner, final String repository, final int number) {
            return read("issue", 200, () -> fieldValues(numbered(repository, number)));
        }

        @Override
        public CommentsPage issueComments(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final int page) {
            return read(
                    "issueComments",
                    200,
                    () -> {
                        final List<Comment> all = new ArrayList<>();
                        for (final String body : numbered(repository, number).comments) {
                            all.add(new Comment(all.size() + 1L, body));
                        }
                        return new CommentsPage(all, false);
                    });
        }

        @Override
        public void createIssueComment(
                final String token,
                final String owner,
                final String repository,
                final int number,
                final String body) {
            final Held held = numbered(repository, number);
            change("createIssueComment", held, () -> held.comments.add(body));
        }

        @Override
        public Batch<String> closeIssues(
                final String token, final List<GitHubGraphQl.IssueClose> closes) {
            return each(
                    "closeIssues",
                    closes.stream().map(close -> node(close.issueId())).toList(),
                    held -> {
                        held.open = false;
                        held.reason = "COMPLETED";
                    });
        }

        @Override
        public Batch<String> reopenIssues(final String token, final List<String> issueIds) {
            return each(
                    "reopenIssues",
                    issueIds.stream().map(StandInGitHub.this::node).toList(),
                    held -> {
                        held.open = true;
                        held.reason = null;
                    });
        }

        @Override
        public Batch<String> addComments(
                final String token, final List<GitHubGraphQl.NewComment> comments) {
            return write(
                    "addComments",
                    () -> {
                        final List<String> made = new ArrayList<>();
                        for (final GitHubGraphQl.NewComment comment : comments) {
                            final Held held = node(comment.subjectId());
                            held.comments.add(comment.body());
                            changed(held);
                            made.add("IC_" + held.node() + "_" + held.comments.size());
                        }
                        return done(made);
                    });
        }

        @Override
        public Map<String, List<GitHubGraphQl.IssueComment>> commentsOf(
                final String token, final List<String> issueIds) {
            return read(
                    "issueComments",
                    300,
                    () -> {
                        final Map<String, List<GitHubGraphQl.IssueComment>> answer =
                                new LinkedHashMap<>();
                        for (final String id : issueIds) {
                            final List<GitHubGraphQl.IssueComment> all = new ArrayList<>();
                            for (final String body : node(id).comments) {
                                all.add(
                                        new GitHubGraphQl.IssueComment(
                                                "IC_" + id + "_" + (all.size() + 1),
                                                body,
                                                clock.instant(),
                                                "person"));
                            }
                            answer.put(id, all);
                        }
                        return answer;
                    });
        }
    }
}
