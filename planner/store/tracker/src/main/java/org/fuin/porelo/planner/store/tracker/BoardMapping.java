package org.fuin.porelo.planner.store.tracker;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.ItemList;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;

/**
 * Maps a board's items, as an adapter's issues service gives them in the planner's board records,
 * to the store's snapshot, views and revision.
 */
final class BoardMapping {

    private static final Pattern REPOSITORY_PART = Pattern.compile("[A-Za-z0-9._-]{1,100}");

    private static final byte NONE = 0;

    private static final byte SOME = 1;

    /** The first words of the fault of a repository's issue list that was not read whole. */
    /** How a fault of a field's kind ends. */
    private static final String KIND_FAULT = " is not of the kind used";

    /**
     * The Status options the planner's workflow renamed, by the state's name now: a tracked board
     * keeps its option under the old name until the person renames it there.
     */
    private static final Map<String, String> RENAMED_STATES =
            Map.of("Backlog check", "Preparing for Backlog");

    /** The state of an issue that is open, as {@link BoardModel.BoardIssue#state()} holds it. */
    static final String OPEN = "open";

    static final String CUT_SHORT = Board.UNLISTED_CUT_SHORT;

    private BoardMapping() {}

    /** An issue author's login, or null when none valid was given. */
    static @Nullable String author(final @Nullable String login) {
        return login != null && UnlistedIssue.isLogin(login) ? login : null;
    }

    /** How an issue's author stands to the repository, or null when none known was given. */
    static @Nullable String association(final @Nullable String association) {
        return association != null && UnlistedIssue.ASSOCIATIONS.contains(association)
                ? association
                : null;
    }

    /**
     * The blockers of the items' issues that are no issues of items in the project's repositories,
     * by their node ids, each once in the order the items name them.
     */
    static Map<String, BoardModel.IssueRef> offBoard(
            final Map<String, BoardModel.ProjectItem> items, final ProjectConfig config) {
        final Set<String> onBoard = onBoard(items, config);
        final Map<String, BoardModel.IssueRef> blockers = new LinkedHashMap<>();
        for (final BoardModel.ProjectItem item : items.values()) {
            final BoardModel.BoardIssue issue = item.issue();
            if (issue == null) {
                continue;
            }
            for (final BoardModel.IssueRef ref : issue.blockedBy().nodes()) {
                if (!onBoard.contains(ref.id())) {
                    blockers.putIfAbsent(ref.id(), ref);
                }
            }
        }
        return blockers;
    }

    /**
     * The parents of the items' issues that are no issues of items in the project's repositories,
     * by their node ids, each once in the order the items name them; kept apart from the blockers,
     * since no work waits on them.
     */
    static Set<String> parentsOffBoard(
            final Map<String, BoardModel.ProjectItem> items, final ProjectConfig config) {
        final Set<String> onBoard = onBoard(items, config);
        final Set<String> parents = new LinkedHashSet<>();
        for (final BoardModel.ProjectItem item : items.values()) {
            final BoardModel.BoardIssue issue = item.issue();
            final String parent = issue == null ? null : issue.parentId();
            if (parent != null && !onBoard.contains(parent)) {
                parents.add(parent);
            }
        }
        return parents;
    }

    private static Set<String> onBoard(
            final Map<String, BoardModel.ProjectItem> items, final ProjectConfig config) {
        final Set<String> onBoard = new HashSet<>();
        for (final BoardModel.ProjectItem item : items.values()) {
            final BoardModel.BoardIssue issue = item.issue();
            if (issue != null && planned(issue.repository(), config)) {
                onBoard.add(issue.id());
            }
        }
        return onBoard;
    }

    /** Whether the tracker's name of a repository is one of the project's, under its owner. */
    private static boolean planned(final String nameWithOwner, final ProjectConfig config) {
        final int slash = nameWithOwner.indexOf('/');
        return slash > 0
                && nameWithOwner.substring(0, slash).equalsIgnoreCase(config.owner())
                && config.names()
                        .contains(nameWithOwner.substring(slash + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Maps a board's items, as read or as held, to the board and the snapshot that holds it, as a
     * read of the tracker's item list maps them; a reader of another tracker that gives its items
     * in the tracker's form gives the store the same snapshot.
     *
     * @param read what the items were read with, the fields' and options' ids included
     * @param faults the faults of the board's fields and of its repositories' issue lists
     * @param items the items by their ids, in the tracker's order
     * @param fieldNames the fields' names by their ids
     * @param restFieldIds the fields' numeric ids by their ids, empty where the tracker has none
     * @param waits the blockers that are no items of the board, by their ids, as last read
     * @param repositoryIssues the open issues of the repositories as their lists last gave them
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @return the snapshot
     */
    static Snapshot mappedSnapshot(
            final ProjectConfig read,
            final List<String> faults,
            final Map<String, BoardModel.ProjectItem> items,
            final Map<String, String> fieldNames,
            final Map<String, Long> restFieldIds,
            final Map<String, Waited> waits,
            final List<Snapshot.Unlisted> repositoryIssues,
            final StoryStates states) {
        return mappedSnapshot(
                read,
                faults,
                items,
                fieldNames,
                restFieldIds,
                waits,
                Map.of(),
                repositoryIssues,
                states);
    }

    /**
     * Maps a board's items as {@link #mappedSnapshot(ProjectConfig, List, Map, Map, Map, Map, List,
     * StoryStates)} does, telling an archived parent from one outside the project.
     *
     * @param read what the items were read with, the fields' and options' ids included
     * @param faults the faults of the board's fields and of its repositories' issue lists
     * @param items the items by their ids, in the tracker's order
     * @param fieldNames the fields' names by their ids
     * @param restFieldIds the fields' numeric ids by their ids, empty where the tracker has none
     * @param waits the blockers that are no items of the board, by their ids, as last read
     * @param parents the parents that are no items of the board, by their ids, each with whether it
     *     is archived
     * @param repositoryIssues the open issues of the repositories as their lists last gave them
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @return the snapshot
     */
    static Snapshot mappedSnapshot(
            final ProjectConfig read,
            final List<String> faults,
            final Map<String, BoardModel.ProjectItem> items,
            final Map<String, String> fieldNames,
            final Map<String, Long> restFieldIds,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents,
            final List<Snapshot.Unlisted> repositoryIssues,
            final StoryStates states) {
        return snapshot(
                read,
                faults,
                mapped(items, read, fieldNames, waits, parents, states),
                fieldNames,
                restFieldIds,
                repositoryIssues,
                states);
    }

    /**
     * Maps the items read to the board and the snapshot that holds it, keeping beside its items
     * what lays a change of a few of them onto it without mapping it whole again.
     */
    private static Snapshot snapshot(
            final ProjectConfig read,
            final List<String> faults,
            final ItemsRead current,
            final Map<String, String> fieldNames,
            final Map<String, Long> restFieldIds,
            final List<Snapshot.Unlisted> repositoryIssues,
            final StoryStates states) {
        final List<String> allFaults = new ArrayList<>(faults);
        allFaults.addAll(current.faults());
        final IssueMapping.Mapped mapped = trackerVersions(current.mapped(), current);
        final List<Snapshot.Unlisted> given = List.copyOf(repositoryIssues);
        final List<UnlistedIssue> unlistedIssues =
                unlisted(read, current.items(), mapped, given, allFaults);
        final List<String> boardFaults = List.copyOf(allFaults);
        final byte[] rest =
                rest(read.shape(), boardFaults, current.waits(), current.parents(), unlistedIssues);
        final long[] sum = new long[LANES];
        for (final BoardModel.ProjectItem item : current.items().values()) {
            plus(sum, digest(item, fieldNames));
        }
        final Board board =
                new Board(
                        revision(rest, current.items().size(), sum),
                        read.workflow(),
                        ItemList.of(mapped.stories()),
                        ItemList.of(mapped.issues()),
                        read.repositories(),
                        boardFaults,
                        true,
                        unlistedIssues,
                        List.of(),
                        read.takes());
        final LaidItems laid =
                LaidItems.whole(
                        new LaidItems.Whole(
                                read,
                                fieldNames,
                                states,
                                current.items(),
                                current.positioned(),
                                current.overflowing(),
                                current.storyPlaces(),
                                current.issuePlaces(),
                                current.waits(),
                                current.parents()),
                        board,
                        rest,
                        sum,
                        given,
                        List.copyOf(faults));
        return new Snapshot(
                board,
                laid.byId(),
                read,
                laid,
                laid.fieldFaults(),
                fieldNames,
                restFieldIds,
                current.waits(),
                current.parents(),
                given,
                Snapshot.Tokens.NONE);
    }

    /**
     * Lays a fetch's answer onto the newest board: a board read whole replaces it, waits read again
     * are mapped onto its items, and a delta of nothing leaves it as it is.
     *
     * @param newest the board to lay it onto, the newest held
     * @param delta what was read
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @return the board with it
     */
    static Snapshot laidOn(final Snapshot newest, final Reread delta, final StoryStates states) {
        final Snapshot whole = delta.whole();
        if (whole != null) {
            return whole;
        }
        if (delta.put().isEmpty()
                && delta.issues().isEmpty()
                && delta.waits().isEmpty()
                && delta.parents().read().isEmpty()) {
            return newest;
        }
        // A change that keeps every link of the board is laid on its items alone.
        final Snapshot laid = LaidItems.relaid(newest, delta, states);
        if (laid != null) {
            return laid;
        }
        // A delta lays items and waits only: the board keeps the fields it was read with.
        final ProjectConfig read = newest.config();
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final Map.Entry<String, BoardModel.ProjectItem> each : newest.raw().entrySet()) {
            final BoardModel.BoardIssue issue = each.getValue().issue();
            if (issue == null || !delta.issues().contains(issue.id())) {
                items.put(each.getKey(), each.getValue());
                continue;
            }
            final BoardModel.ProjectItem fresh = delta.put().get(each.getKey());
            if (fresh != null) {
                items.put(each.getKey(), archived(fresh, delta));
            }
        }
        for (final BoardModel.ProjectItem fresh : delta.put().values()) {
            items.putIfAbsent(fresh.id(), archived(fresh, delta));
        }
        final Map<String, Waited> waits = new LinkedHashMap<>(newest.waits());
        waits.putAll(delta.waits());
        final Map<String, Waited> ordered = new LinkedHashMap<>();
        for (final String id : BoardMapping.offBoard(items, read).keySet()) {
            final Waited wait = waits.get(id);
            if (wait != null) {
                ordered.put(id, wait);
            }
        }
        final Map<String, Boolean> parents = delta.parents().onto(newest.parents());
        parents.keySet().retainAll(parentsOffBoard(items, read));
        // An issue now on the board is no longer offered off it.
        final List<Snapshot.Unlisted> unlisted =
                newest.unlisted().stream()
                        .filter(each -> !items.containsKey(each.nodeId()))
                        .toList();
        // The tokens of the reads the board was laid on: older than what is laid, never newer.
        return BoardMapping.mappedSnapshot(
                        read,
                        newest.fieldFaults(),
                        items,
                        newest.fieldNames(),
                        newest.restFieldIds(),
                        ordered,
                        parents,
                        unlisted,
                        states)
                .withTokens(newest.tokens());
    }

    /** An item read by name, archived as a look's list named it, else as the tracker answered. */
    static BoardModel.ProjectItem archived(final BoardModel.ProjectItem fresh, final Reread delta) {
        final Boolean listed = delta.archived().get(fresh.id());
        if (listed == null || listed == fresh.archived()) {
            return fresh;
        }
        return new BoardModel.ProjectItem(
                fresh.id(),
                listed,
                fresh.issue(),
                fresh.values(),
                fresh.valuesPage(),
                fresh.valueCount(),
                fresh.version());
    }

    /**
     * The stories and issues, each with the tracker's own version of its item where the tracker
     * gives one, so what the window sends back as seen is what the tracker expects unchanged; an
     * item without one keeps the version the planner derives.
     */
    private static IssueMapping.Mapped trackerVersions(
            final IssueMapping.Mapped mapped, final ItemsRead current) {
        final Map<String, org.fuin.porelo.planner.store.Version> versions = new HashMap<>();
        for (final ItemView view : current.views()) {
            final String id = IssueMapping.idOf(view);
            final BoardModel.ProjectItem item = current.items().get(view.itemId());
            final String version = item == null ? null : item.version();
            if (id != null && version != null && !view.archived()) {
                versions.put(id, new org.fuin.porelo.planner.store.Version(version));
            }
        }
        if (versions.isEmpty()) {
            return mapped;
        }
        return new IssueMapping.Mapped(
                mapped.stories().stream()
                        .map(
                                story -> {
                                    final var version = versions.get(story.id());
                                    return version == null ? story : story.withVersion(version);
                                })
                        .toList(),
                mapped.issues().stream()
                        .map(
                                issue -> {
                                    final var version = versions.get(issue.id());
                                    return version == null ? issue : issue.withVersion(version);
                                })
                        .toList(),
                mapped.faults(),
                mapped.outside());
    }

    /**
     * The repositories' open issues that are no items of the project, archived items included: each
     * named by its reference within one of the project's repositories, never by an id the board
     * already holds. One that cannot be named so is a fault and left out, so it never fails the
     * board.
     */
    private static List<UnlistedIssue> unlisted(
            final ProjectConfig read,
            final Map<String, BoardModel.ProjectItem> items,
            final IssueMapping.Mapped mapped,
            final List<Snapshot.Unlisted> repositoryIssues,
            final List<String> faults) {
        if (repositoryIssues.isEmpty()) {
            return List.of();
        }
        final Set<String> itemIssues = new HashSet<>();
        for (final BoardModel.ProjectItem item : items.values()) {
            final BoardModel.BoardIssue issue = item.issue();
            if (issue != null) {
                itemIssues.add(issue.id());
            }
        }
        final Set<String> taken = new HashSet<>();
        mapped.stories().forEach(story -> taken.add(story.id()));
        mapped.issues().forEach(issue -> taken.add(issue.id()));
        final Set<String> nodes = new HashSet<>();
        final List<UnlistedIssue> unlisted = new ArrayList<>();
        for (final Snapshot.Unlisted issue : repositoryIssues) {
            if (itemIssues.contains(issue.nodeId()) || !nodes.add(issue.nodeId())) {
                continue;
            }
            final String repository = issue.repository();
            final String id = issue.nodeId();
            // A repository's name reaches a fault only in a form an address can have.
            final String where =
                    REPOSITORY_PART.matcher(repository).matches()
                            ? "An open issue of " + repository
                            : "An open issue";
            if (!read.names().contains(repository)
                    || !Ids.isIssue(id)
                    || !ItemNames.isMention(issue.mention())) {
                faults.add(
                        where
                                + " outside the project has no id in its repositories"
                                + " and is left out");
                continue;
            }
            if (!taken.add(id)) {
                faults.add(
                        "The open issue "
                                + id
                                + " outside the project bears the id of another issue and"
                                + " is left out");
                continue;
            }
            final boolean story = IssueMapping.STORY_TYPE.equals(issue.type());
            if (story && !repository.equals(read.own())) {
                // Once a project item, such a story stands on the board as a warned issue no work
                // starts on, so it is not offered for an add.
                faults.add(
                        "The open issue "
                                + id
                                + " outside the project is a story outside the project's own"
                                + " repository; as a project item it stands on the board as a warned"
                                + " issue, so it is not offered");
                continue;
            }
            unlisted.add(
                    new UnlistedIssue(
                                    id,
                                    repository,
                                    issue.title(),
                                    story ? UnlistedIssue.Kind.STORY : UnlistedIssue.Kind.ISSUE,
                                    issue.link(),
                                    // Tracker text outside the known form is left out.
                                    author(issue.author()),
                                    association(issue.authorAssociation()))
                            .withCreated(issue.created())
                            .withMention(issue.mention()));
        }
        return unlisted;
    }

    /**
     * One read of the project's item list and what it maps to.
     *
     * @param items the items by their ids, in the tracker's order
     * @param views the items the board maps
     * @param positioned each item's view in the items' order, null for one the board leaves out
     * @param faults the faults of the items and their mapping, in that order
     * @param mapped the stories and issues
     * @param storyPlaces each story's place in the board's order, in the stories' order
     * @param issuePlaces each issue's place in the board's order, in the issues' order
     * @param missing the node ids of sub-issues named outside the project that no item of the list
     *     holds
     * @param waits the blockers that are no items of the board, by their node ids, as last read
     * @param overflowing the ids of the items read past one page
     */
    private record ItemsRead(
            Map<String, BoardModel.ProjectItem> items,
            List<ItemView> views,
            List<@Nullable ItemView> positioned,
            List<String> faults,
            IssueMapping.Mapped mapped,
            List<IssueMapping.Place> storyPlaces,
            List<IssueMapping.Place> issuePlaces,
            Set<String> missing,
            Map<String, Waited> waits,
            Map<String, Boolean> parents,
            Set<String> overflowing) {}

    private static boolean incomplete(
            final BoardModel.ProjectItem item, final BoardModel.BoardIssue issue) {
        return Boolean.TRUE.equals(issue.subIssues().pageInfo().hasNextPage())
                || Boolean.TRUE.equals(issue.blockedBy().pageInfo().hasNextPage())
                || Boolean.TRUE.equals(issue.labelsPage().hasNextPage())
                || Boolean.TRUE.equals(item.valuesPage().hasNextPage());
    }

    /** Maps the items, with the story states given, to the board's stories and issues. */
    private static ItemsRead mapped(
            final Map<String, BoardModel.ProjectItem> items,
            final ProjectConfig read,
            final Map<String, String> fieldNames,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents,
            final StoryStates states) {
        final List<String> faults = new ArrayList<>();
        final List<ItemView> views = new ArrayList<>();
        final List<@Nullable ItemView> positioned = new ArrayList<>(items.size());
        final Set<String> overflowing = new HashSet<>();
        final Set<String> listed = new HashSet<>();
        for (final BoardModel.ProjectItem item : items.values()) {
            final BoardModel.BoardIssue issue = item.issue();
            if (issue != null) {
                listed.add(issue.id());
            }
            final ItemView view = view(item, read, fieldNames, faults, overflowing);
            positioned.add(view);
            if (view != null) {
                views.add(view);
            }
        }
        final IssueMapping.Placed placed =
                TrackerMapping.readPlaced(views, overflowing, read, states, waits, parents);
        final IssueMapping.Mapped mapped = placed.mapped();
        faults.addAll(mapped.faults());
        // A sub-issue the list holds lies in a repository the project does not plan: no lag.
        final Set<String> missing = new LinkedHashSet<>(mapped.outside());
        missing.removeAll(listed);
        return new ItemsRead(
                items,
                views,
                positioned,
                faults,
                mapped,
                placed.storyPlaces(),
                placed.issuePlaces(),
                missing,
                waits,
                parents,
                Set.copyOf(overflowing));
    }

    /**
     * The fault for a state the Status field lacks, naming the option to rename and its new name
     * when the field still holds the state under the name it had before the workflow renamed it and
     * the project's workflow does not hold that old name as a state of its own, whose items a
     * rename would move.
     */
    private static String missingStatus(
            final String state, final Map<String, String> held, final ProjectConfig config) {
        final String fault = missingOption(FieldNames.STATUS, state);
        final String before = RENAMED_STATES.get(state);
        return before != null
                        && held.containsKey(before)
                        && !config.workflow().states().contains(before)
                ? fault + ": rename the option " + before + " to " + state
                : fault;
    }

    private static String missingOption(final String field, final String option) {
        return "The project's field " + field + " has no option " + option;
    }

    /** Names every field the store uses that the project lacks or holds of another kind. */
    static void checkFields(
            final ProjectConfig config,
            final Map<String, String> dataTypes,
            final Map<String, Map<String, String>> optionIds,
            final List<String> faults) {
        for (final Map.Entry<String, FieldNames.Kind> field :
                new TreeMap<>(FieldNames.ALL).entrySet()) {
            final String type = dataTypes.get(field.getKey());
            if (type == null) {
                faults.add("The project has no field " + field.getKey());
            } else if (!type.equals(field.getValue().name())) {
                faults.add("The project's field " + field.getKey() + KIND_FAULT);
            }
        }
        final Map<String, List<String>> options = new LinkedHashMap<>();
        // Status is an item's state, so the field needs every state, the closed ones too.
        options.put(FieldNames.STATUS, config.workflow().states());
        options.put(FieldNames.SIZE, IssueMapping.SIZES);
        options.put(FieldNames.WORKER, List.of("Agent", "Manual"));
        options.put(
                FieldNames.RISK, Arrays.stream(Risk.values()).map(Risk::spelled).sorted().toList());
        for (final Map.Entry<String, List<String>> field : options.entrySet()) {
            // A field of another kind is named once above; its options would only repeat it.
            if (!FieldNames.Kind.SINGLE_SELECT.name().equals(dataTypes.get(field.getKey()))) {
                continue;
            }
            final Map<String, String> held = optionIds.getOrDefault(field.getKey(), Map.of());
            for (final String option : field.getValue()) {
                if (!held.containsKey(option)) {
                    faults.add(
                            FieldNames.STATUS.equals(field.getKey())
                                    ? missingStatus(option, held, config)
                                    : missingOption(field.getKey(), option));
                }
            }
        }
    }

    /**
     * Maps one item, or answers null for an item the board leaves out unseen: one without an issue
     * silently, one outside the project's owner with a fault. An item whose sub-issues, blockers,
     * labels or values run past one page is mapped and named among the overflowing, so the board
     * shows it warned.
     */
    static @Nullable ItemView view(
            final BoardModel.ProjectItem item,
            final ProjectConfig config,
            final Map<String, String> fieldNames,
            final List<String> faults,
            final Set<String> overflowing) {
        final BoardModel.BoardIssue issue = item.issue();
        if (issue == null) {
            // A draft or a pull request is no planning item.
            return null;
        }
        final String nameWithOwner = issue.repository();
        final int slash = nameWithOwner.indexOf('/');
        // the tracker's words reach a fault only in a form a repository's address can have.
        final boolean shaped =
                slash > 0
                        && REPOSITORY_PART.matcher(nameWithOwner.substring(0, slash)).matches()
                        && REPOSITORY_PART.matcher(nameWithOwner.substring(slash + 1)).matches();
        final String where = Wait.isReference(issue.id()) ? "Item " + issue.id() : "An item";
        if (!shaped || !nameWithOwner.substring(0, slash).equalsIgnoreCase(config.owner())) {
            faults.add(where + " lies outside the project's owner and is left out");
            return null;
        }
        final String repository;
        try {
            // the tracker keeps a repository's name in the case it was made with; an id takes it
            // lowercased.
            repository = Ids.name(nameWithOwner.substring(slash + 1).toLowerCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            faults.add(where + " lies outside the project's repositories and is left out");
            return null;
        }
        if (incomplete(item, issue)) {
            // Shown as far as it was read, warned, so no work starts on what was read in part.
            overflowing.add(item.id());
        }
        final String reason = issue.stateReason();
        return new ItemView(
                item.id(),
                issue.id(),
                repository,
                issue.names(),
                issue.title(),
                Objects.requireNonNullElse(issue.body(), ""),
                OPEN.equals(issue.state()),
                reason,
                values(item, fieldNames),
                issue.labels(),
                issue.parentId(),
                issue.subIssues().nodes().stream().map(BoardModel.IssueRef::id).toList(),
                issue.blockedBy().nodes().stream().map(BoardModel.IssueRef::id).toList(),
                issue.link(),
                issue.updatedAt(),
                item.archived(),
                issue.blockedBy().nodes().stream()
                        .map(ref -> new ItemView.Blocker(ref.id(), ref.link()))
                        .toList(),
                unseen(issue.blockedBy()),
                issue.issueType(),
                issue.closedAt(),
                issue.subIssues().totalCount(),
                issue.blockedBy().totalCount(),
                partial(item.valuesPage(), issue),
                ItemView.unseen(issue.labelCount(), issue.labels().size()),
                ItemView.unseen(item.valueCount(), item.values().size()),
                statusSince(item.values(), fieldNames),
                issue.created());
    }

    /**
     * When the tracker last changed the project's Status value on an item: the time of its option
     * value, or null when the item has none or the tracker told no time.
     */
    static @Nullable Instant statusSince(
            final List<BoardModel.ItemValue> given, final Map<String, String> fieldNames) {
        for (final BoardModel.ItemValue value : given) {
            if (FieldNames.STATUS.equals(fieldNames.get(value.fieldId()))
                    && value.optionId() != null) {
                return value.updatedAt();
            }
        }
        return null;
    }

    /** Whether an item's labels or field values lie past the one page read of them. */
    static boolean partial(final BoardModel.PageInfo values, final BoardModel.BoardIssue issue) {
        return Boolean.TRUE.equals(values.hasNextPage())
                || Boolean.TRUE.equals(issue.labelsPage().hasNextPage());
    }

    /**
     * How many more issues the tracker counts in a whole first page than it names, as it leaves out
     * one the person's login cannot read; none where more pages follow, as such an item is left
     * out.
     */
    static int unseen(final BoardModel.IssueRefs refs) {
        return Boolean.TRUE.equals(refs.pageInfo().hasNextPage())
                ? 0
                : Math.max(0, refs.totalCount() - refs.nodes().size());
    }

    /**
     * The item's field values by field name, each as text; a field the project lacks is skipped.
     */
    private static Map<String, String> values(
            final BoardModel.ProjectItem item, final Map<String, String> fieldNames) {
        return values(item.values(), fieldNames, item.issue());
    }

    /**
     * Field values by field name, each as text as the board reads it; a field not named is skipped.
     * The tracker's own field Title repeats the issue's title, which the item holds, so a title a
     * save wrote would look like a field somebody else changed.
     *
     * @param given the values as the tracker gives them
     * @param fieldNames the fields' names by their ids
     * @return the values
     */
    static Map<String, String> values(
            final List<BoardModel.ItemValue> given, final Map<String, String> fieldNames) {
        final Map<String, String> values = new LinkedHashMap<>();
        for (final BoardModel.ItemValue value : given) {
            final String field = fieldNames.get(value.fieldId());
            final String text = text(value);
            if (field != null
                    && !FieldNames.PRIORITY.equals(field)
                    && !FieldNames.TITLE.equals(field)
                    && text != null) {
                values.put(field, text);
            }
        }
        return values;
    }

    /** Combines project values with the Priority option carried by the issue itself. */
    static Map<String, String> values(
            final List<BoardModel.ItemValue> given,
            final Map<String, String> fieldNames,
            final BoardModel.@Nullable BoardIssue issue) {
        final Map<String, String> values = values(given, fieldNames);
        final String priority = issue == null ? null : heldPriority(issue);
        if (priority != null) {
            values.put(FieldNames.PRIORITY, priority);
        }
        return values;
    }

    /** The Priority option an issue holds in its own field, or null for none. */
    static @Nullable String heldPriority(final BoardModel.BoardIssue issue) {
        return issue.fieldOptions().stream()
                .filter(value -> FieldNames.PRIORITY.equals(value.field()))
                .map(BoardModel.IssueFieldOption::option)
                .findFirst()
                .orElse(null);
    }

    private static @Nullable String text(final BoardModel.ItemValue value) {
        final String name = value.name();
        final String text = value.text();
        final Double number = value.number();
        if (value.optionId() != null && name != null) {
            return name;
        }
        if (text != null) {
            return text;
        }
        if (number != null) {
            final double n = number;
            return Double.isFinite(n) && n == Math.rint(n) && Math.abs(n) < 1e15
                    ? Long.toString((long) n)
                    : Double.toString(n);
        }
        return name;
    }

    /** How many longs an item's digest is summed in. */
    static final int LANES = 4;

    /**
     * The board's revision: a digest of the digest of its other parts, the number of its items and
     * the sum of their digests. A sum depends on no order, and taking one item's digest out and
     * another's in gives the sum of the board with that item changed, so a change of a few items
     * costs a digest of those alone.
     *
     * @param rest the digest of the board's other parts, from {@link #rest}
     * @param count how many items the board holds
     * @param sum the sum of the items' digests, from {@link #digest}, each lane modulo 2^64
     * @return the revision
     */
    static Revision revision(final byte[] rest, final int count, final long[] sum) {
        final MessageDigest digest = sha256();
        digest.update(rest);
        add(digest, Integer.toString(count));
        final ByteBuffer lanes = ByteBuffer.allocate(Long.BYTES * LANES);
        for (final long lane : sum) {
            lanes.putLong(lane);
        }
        digest.update(lanes.array());
        return new Revision(HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * Digests the commit of the project's files, the board's faults, its waits, the archived
     * parents of its issues and every open issue outside the project the board names with its title
     * and kind, so a change of any of them, a fault's alone included, gives another revision.
     */
    static byte[] rest(
            final String commit,
            final List<String> faults,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents,
            final List<UnlistedIssue> unlisted) {
        final MessageDigest digest = sha256();
        add(digest, commit);
        // The faults follow the tracker's order of the items, which may shift between two reads.
        add(
                digest,
                faults.stream()
                        .map(fault -> fault.startsWith(CUT_SHORT) ? CUT_SHORT : fault)
                        .sorted()
                        .toList());
        // A wait's state changes the board's, as a blocker on it closing offers its issue.
        final Map<String, Waited> sortedWaits = new TreeMap<>(waits);
        add(digest, Integer.toString(sortedWaits.size()));
        for (final Map.Entry<String, Waited> wait : sortedWaits.entrySet()) {
            add(digest, wait.getKey());
            addNullable(digest, String.valueOf(wait.getValue().closed()));
        }
        // A parent archived or removed changes its issues' warnings while they stay as they are.
        add(digest, parents.keySet().stream().filter(parents::get).sorted().toList());
        // An issue made outside the project, or a new title or author of one, is told to the window
        // too.
        final Map<String, UnlistedIssue> sortedUnlisted = new TreeMap<>();
        unlisted.forEach(issue -> sortedUnlisted.put(issue.id(), issue));
        add(digest, Integer.toString(sortedUnlisted.size()));
        for (final UnlistedIssue issue : sortedUnlisted.values()) {
            add(digest, issue.id());
            add(digest, issue.title());
            add(digest, issue.kind().name());
            addNullable(digest, issue.author());
            addNullable(digest, issue.authorAssociation());
        }
        return digest.digest();
    }

    /**
     * Digests one item: its node id, issue, repository, number, title, body, labels, whether labels
     * or field values lie past one page, change time, open and archived state and its reason,
     * parent, sub-issues, blockers, field values, the time its Status was set and the tracker's own
     * version, so a change of any of them gives another digest.
     *
     * @param item the item
     * @param fieldNames the fields' names by their ids
     * @return the digest, in {@link #LANES} longs
     */
    static long[] digest(final BoardModel.ProjectItem item, final Map<String, String> fieldNames) {
        final MessageDigest digest = sha256();
        final BoardModel.BoardIssue issue = item.issue();
        add(digest, item.id());
        if (issue == null) {
            // A tag no length-prefixed text begins with, so no id stands for it.
            digest.update(NONE);
        } else {
            digest.update(SOME);
            add(digest, issue.id());
            add(digest, issue.repository());
            add(digest, issue.names().sortKey());
            add(digest, issue.names().shortName());
            addNullable(digest, issue.names().mention());
            add(digest, issue.title());
            addNullable(digest, issue.body());
            add(digest, issue.labels());
            // Whether labels or values lie past one page decides a warning on its own.
            add(digest, String.valueOf(Boolean.TRUE.equals(issue.labelsPage().hasNextPage())));
            add(digest, String.valueOf(Boolean.TRUE.equals(item.valuesPage().hasNextPage())));
            // the tracker's counts tell a label or value added past that page.
            add(digest, Integer.toString(issue.labelCount()));
            add(digest, Integer.toString(item.valueCount()));
            // The type makes an item a story or an issue.
            addNullable(digest, issue.issueType());
            add(digest, issue.updatedAt().toString());
            add(digest, issue.state());
            addNullable(digest, issue.stateReason());
            // The time it closed is a story's tested day.
            final Instant closedAt = issue.closedAt();
            addNullable(digest, closedAt == null ? null : closedAt.toString());
            add(digest, String.valueOf(item.archived()));
            addNullable(digest, issue.parentId());
            add(digest, issue.subIssues());
            add(digest, issue.blockedBy());
            final Map<String, String> values = new TreeMap<>(values(item, fieldNames));
            add(digest, Integer.toString(values.size()));
            for (final Map.Entry<String, String> value : values.entrySet()) {
                add(digest, value.getKey());
                add(digest, value.getValue());
            }
            // The time its Status was set is the issue's time in its state, which the window shows,
            // and a Status set again to the same value changes no other part.
            final Instant since = statusSince(item.values(), fieldNames);
            addNullable(digest, since == null ? null : since.toString());
            // The tracker's own version is what the window sends back as seen; a tracker may change
            // it while every other part stays.
            addNullable(digest, item.version());
        }
        final long[] lanes = new long[LANES];
        ByteBuffer.wrap(digest.digest()).asLongBuffer().get(lanes);
        return lanes;
    }

    /** Adds an item's digest to a sum, each lane modulo 2^64. */
    static void plus(final long[] sum, final long[] one) {
        for (int i = 0; i < LANES; i++) {
            sum[i] += one[i];
        }
    }

    /** Takes an item's digest out of a sum, each lane modulo 2^64. */
    static void minus(final long[] sum, final long[] one) {
        for (int i = 0; i < LANES; i++) {
            sum[i] -= one[i];
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    private static void add(final MessageDigest digest, final BoardModel.IssueRefs refs) {
        add(
                digest,
                refs.nodes().size()
                        + (Boolean.TRUE.equals(refs.pageInfo().hasNextPage()) ? "+" : "")
                        + "/"
                        + refs.totalCount());
        refs.nodes().forEach(ref -> add(digest, ref.id()));
    }

    /** Adds a list of texts with their count before them. */
    private static void add(final MessageDigest digest, final List<String> texts) {
        add(digest, Integer.toString(texts.size()));
        texts.forEach(text -> add(digest, text));
    }

    /** Adds a text that may be missing, told apart from an empty one by a tag. */
    private static void addNullable(final MessageDigest digest, final @Nullable String text) {
        if (text == null) {
            digest.update(NONE);
        } else {
            digest.update(SOME);
            add(digest, text);
        }
    }

    /** Adds a text with its length before it, so two texts never run into one another. */
    private static void add(final MessageDigest digest, final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        digest.update((bytes.length + ":").getBytes(StandardCharsets.US_ASCII));
        digest.update(bytes);
    }
}
