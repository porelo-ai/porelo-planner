package org.fuin.porelo.planner.store.issues;

import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * One item of the tracker\'s board as the store reads it: an issue with its fields, before it is
 * mapped to a story or an issue of the board.
 *
 * @param itemId the project item's node id, which a field value is written to
 * @param issueId the issue's node id, which a comment, a body or a state is written to
 * @param repository the name of the repository that holds the issue
 * @param number the issue's number in its repository
 * @param title its title
 * @param body its body
 * @param open whether the tracker has it open
 * @param stateReason why the tracker closed it ({@code completed}, {@code notPlanned}), or null
 *     while open
 * @param fields the project values and the issue's Priority option by field name, each as text: an
 *     option's name, a text, a number
 * @param labels its labels' names
 * @param parentIssueId the node id of its parent issue, or null
 * @param subIssueIds the node ids of its sub-issues, in the tracker's order
 * @param blockedByIds the node ids of the issues it is blocked by
 * @param link where a person reads it
 * @param updatedAt when the tracker last changed it
 * @param archived whether the item is archived in the project
 * @param blockers the issues it is blocked by, each with its repository and number, in the order of
 *     {@code blockedByIds}; empty when the read named only their ids
 * @param unseenBlockers how many more issues the tracker counts among its blockers than it names,
 *     as it leaves out one the person's login cannot read
 * @param issueType the name of its issue type, which makes it a story when it is {@link
 *     IssueMapping#STORY_TYPE}, or null when it has none
 * @param closedAt when the tracker last closed it, or null while it was never closed
 * @param subIssueCount how many sub-issues the tracker counts, which may be more than it names
 * @param blockerCount how many blockers the tracker counts, which may be more than it names
 * @param partial whether its labels or its field values lie past the one page read of them
 * @param unseenLabels how many more labels the tracker counts than the page read names
 * @param unseenValues how many more field values the tracker counts on the project item than the
 *     page read holds
 * @param statusSince when the tracker last changed the project's Status value of the item, or null
 *     when it told none
 * @param created when the tracker made the issue, or null when it told none
 */
public record ItemView(
        String itemId,
        String issueId,
        String repository,
        int number,
        String title,
        String body,
        boolean open,
        @Nullable String stateReason,
        Map<String, String> fields,
        List<String> labels,
        @Nullable String parentIssueId,
        List<String> subIssueIds,
        List<String> blockedByIds,
        URI link,
        Instant updatedAt,
        boolean archived,
        List<Blocker> blockers,
        int unseenBlockers,
        @Nullable String issueType,
        @Nullable Instant closedAt,
        int subIssueCount,
        int blockerCount,
        boolean partial,
        int unseenLabels,
        int unseenValues,
        @Nullable Instant statusSince,
        @Nullable Instant created) {

    /** An item whose tracker told no time it made its issue. */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived,
            final List<Blocker> blockers,
            final int unseenBlockers,
            final @Nullable String issueType,
            final @Nullable Instant closedAt,
            final int subIssueCount,
            final int blockerCount,
            final boolean partial,
            final int unseenLabels,
            final int unseenValues,
            final @Nullable Instant statusSince) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                issueType,
                closedAt,
                subIssueCount,
                blockerCount,
                partial,
                unseenLabels,
                unseenValues,
                statusSince,
                null);
    }

    /** An item whose Status value carries no change time. */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived,
            final List<Blocker> blockers,
            final int unseenBlockers,
            final @Nullable String issueType,
            final @Nullable Instant closedAt,
            final int subIssueCount,
            final int blockerCount,
            final boolean partial,
            final int unseenLabels,
            final int unseenValues) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                issueType,
                closedAt,
                subIssueCount,
                blockerCount,
                partial,
                unseenLabels,
                unseenValues,
                null);
    }

    /**
     * An issue that blocks the item's, as the tracker names it.
     *
     * @param issueId its node id
     * @param repository its repository with its owner, as the tracker names it
     * @param number its number in its repository
     * @param link where a person reads it, as the tracker names it
     */
    public record Blocker(String issueId, String repository, int number, URI link) {}

    /** Copies the map and the lists, keeping their order. */
    public ItemView {
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        labels = List.copyOf(labels);
        subIssueIds = List.copyOf(subIssueIds);
        blockedByIds = List.copyOf(blockedByIds);
        blockers = List.copyOf(blockers);
        if (unseenBlockers < 0) {
            throw new IllegalArgumentException("An item counts no blockers below none");
        }
        if (subIssueCount < 0 || blockerCount < 0) {
            throw new IllegalArgumentException(
                    "An item counts no sub-issues or blockers below none");
        }
        if (unseenLabels < 0 || unseenValues < 0) {
            throw new IllegalArgumentException("An item counts no labels or values below none");
        }
    }

    /**
     * An item whose lists were read whole: the tracker counts the sub-issues, blockers, labels and
     * values it names, and no label or value lies past the page read.
     *
     * @param itemId the project item's node id
     * @param issueId the issue's node id
     * @param repository the name of the repository that holds the issue
     * @param number the issue's number in its repository
     * @param title its title
     * @param body its body
     * @param open whether the tracker has it open
     * @param stateReason why the tracker closed it, or null while open
     * @param fields the project values and the issue's Priority option by field name
     * @param labels its labels' names
     * @param parentIssueId the node id of its parent issue, or null
     * @param subIssueIds the node ids of its sub-issues
     * @param blockedByIds the node ids of the issues it is blocked by
     * @param link where a person reads it
     * @param updatedAt when the tracker last changed it
     * @param archived whether the item is archived in the project
     * @param blockers the issues it is blocked by, each with its repository and number
     * @param unseenBlockers how many more blockers the tracker counts than it names
     * @param issueType the name of its issue type, or null when it has none
     * @param closedAt when the tracker last closed it, or null while it was never closed
     */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived,
            final List<Blocker> blockers,
            final int unseenBlockers,
            final @Nullable String issueType,
            final @Nullable Instant closedAt) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                issueType,
                closedAt,
                subIssueIds.size(),
                blockedByIds.size() + unseenBlockers,
                false,
                0,
                0);
    }

    /**
     * An item of no issue type.
     *
     * @param itemId the project item's node id
     * @param issueId the issue's node id
     * @param repository the name of the repository that holds the issue
     * @param number the issue's number in its repository
     * @param title its title
     * @param body its body
     * @param open whether the tracker has it open
     * @param stateReason why the tracker closed it, or null while open
     * @param fields the project values and the issue's Priority option by field name
     * @param labels its labels' names
     * @param parentIssueId the node id of its parent issue, or null
     * @param subIssueIds the node ids of its sub-issues
     * @param blockedByIds the node ids of the issues it is blocked by
     * @param link where a person reads it
     * @param updatedAt when the tracker last changed it
     * @param archived whether the item is archived in the project
     * @param blockers the issues it is blocked by, each with its repository and number
     */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived,
            final List<Blocker> blockers) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                0,
                null,
                null);
    }

    /**
     * An item of no issue type with the blockers the tracker counts but does not name.
     *
     * @param itemId the project item's node id
     * @param issueId the issue's node id
     * @param repository the name of the repository that holds the issue
     * @param number the issue's number in its repository
     * @param title its title
     * @param body its body
     * @param open whether the tracker has it open
     * @param stateReason why the tracker closed it, or null while open
     * @param fields the project values and the issue's Priority option by field name
     * @param labels its labels' names
     * @param parentIssueId the node id of its parent issue, or null
     * @param subIssueIds the node ids of its sub-issues
     * @param blockedByIds the node ids of the issues it is blocked by
     * @param link where a person reads it
     * @param updatedAt when the tracker last changed it
     * @param archived whether the item is archived in the project
     * @param blockers the issues it is blocked by, each with its repository and number
     * @param unseenBlockers how many more issues the tracker counts among its blockers than it
     *     names
     */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived,
            final List<Blocker> blockers,
            final int unseenBlockers) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                null,
                null);
    }

    /**
     * Answers the same item with an issue type.
     *
     * @param type the name of its issue type, or null for none
     * @return the item
     */
    public ItemView typed(final @Nullable String type) {
        return new ItemView(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                type,
                closedAt,
                subIssueCount,
                blockerCount,
                partial,
                unseenLabels,
                unseenValues,
                statusSince,
                created);
    }

    /**
     * Answers the same item closed by the tracker at a time.
     *
     * @param at when the tracker last closed it, or null while it was never closed
     * @return the item
     */
    public ItemView withClosedAt(final @Nullable Instant at) {
        return new ItemView(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                blockers,
                unseenBlockers,
                issueType,
                at,
                subIssueCount,
                blockerCount,
                partial,
                unseenLabels,
                unseenValues,
                statusSince,
                created);
    }

    /**
     * An item whose blockers are known by their ids alone.
     *
     * @param itemId the project item's node id
     * @param issueId the issue's node id
     * @param repository the name of the repository that holds the issue
     * @param number the issue's number in its repository
     * @param title its title
     * @param body its body
     * @param open whether the tracker has it open
     * @param stateReason why the tracker closed it, or null while open
     * @param fields the project values and the issue's Priority option by field name
     * @param labels its labels' names
     * @param parentIssueId the node id of its parent issue, or null
     * @param subIssueIds the node ids of its sub-issues
     * @param blockedByIds the node ids of the issues it is blocked by
     * @param link where a person reads it
     * @param updatedAt when the tracker last changed it
     * @param archived whether the item is archived in the project
     */
    public ItemView(
            final String itemId,
            final String issueId,
            final String repository,
            final int number,
            final String title,
            final String body,
            final boolean open,
            final @Nullable String stateReason,
            final Map<String, String> fields,
            final List<String> labels,
            final @Nullable String parentIssueId,
            final List<String> subIssueIds,
            final List<String> blockedByIds,
            final URI link,
            final Instant updatedAt,
            final boolean archived) {
        this(
                itemId,
                issueId,
                repository,
                number,
                title,
                body,
                open,
                stateReason,
                fields,
                labels,
                parentIssueId,
                subIssueIds,
                blockedByIds,
                link,
                updatedAt,
                archived,
                List.of(),
                0,
                null,
                null);
    }

    /**
     * How many more entries the tracker counts than a read names; none when it counts fewer.
     *
     * @param count the tracker's count
     * @param read how many the read named
     * @return how many it did not name
     */
    public static int unseen(final int count, final int read) {
        return Math.max(0, count - read);
    }
}
