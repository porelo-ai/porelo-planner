package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.planner.store.ItemNames;
import org.jspecify.annotations.Nullable;

/**
 * The planner's own records of a tracker's board, into which an adapter's issues service's answers
 * are mapped and from which the store maps its snapshot; no tracker's own client type reaches the
 * store.
 */
public final class BoardModel {

    private BoardModel() {}

    /**
     * Where a list of a board's answer stands.
     *
     * @param hasNextPage whether more follows
     * @param endCursor where the next page starts, or null
     */
    public record PageInfo(Boolean hasNextPage, @Nullable String endCursor) {

        /** Checks the flag. */
        public PageInfo {
            Objects.requireNonNull(hasNextPage, "hasNextPage");
        }
    }

    /**
     * An issue as another names it.
     *
     * @param id the issue's id at its tracker
     * @param databaseId the issue's numeric id, 0 where the tracker has none
     * @param repository the repository, {@code <owner>/<name>}
     * @param link where a person reads it, as the tracker names it
     */
    public record IssueRef(String id, long databaseId, String repository, URI link) {

        /** Checks the id and repository. */
        public IssueRef {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(link, "link");
        }
    }

    /**
     * Issues another names, as far as read.
     *
     * @param nodes the issues read
     * @param pageInfo whether more were left unread
     * @param totalCount how many there are
     */
    public record IssueRefs(List<IssueRef> nodes, PageInfo pageInfo, int totalCount) {

        /** Copies the list and checks the count. */
        public IssueRefs {
            nodes = List.copyOf(nodes);
            Objects.requireNonNull(pageInfo, "pageInfo");
            if (totalCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * An issue field's chosen option on an issue.
     *
     * @param field the field's name
     * @param option the option's name
     */
    public record IssueFieldOption(String field, String option) {

        /** Checks both names. */
        public IssueFieldOption {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(option, "option");
        }
    }

    /**
     * An issue on a board.
     *
     * @param id the issue's id at its tracker
     * @param databaseId the issue's numeric id, 0 where the tracker has none
     * @param names how the tracker names, shortens and sorts the issue
     * @param title the title
     * @param body the body, or null
     * @param state {@code OPEN} or {@code CLOSED}
     * @param stateReason why it was closed, or null
     * @param updatedAt when it last changed
     * @param repository the repository, {@code <owner>/<name>}
     * @param link where a person reads it, as the tracker names it
     * @param labels the labels read
     * @param parentId the parent issue's id, or null
     * @param subIssues the sub-issues
     * @param blockedBy the issues that block it
     * @param labelsPage whether labels were left unread
     * @param issueType the issue's type, or null
     * @param closedAt when it was closed, or null
     * @param fieldOptions the issue fields' options
     * @param labelCount how many labels there are
     * @param assignees the people it is assigned to
     * @param author who opened it, or null
     * @param authorAssociation the author's association with the repository
     * @param created when the issue was made, or null where the tracker told no time
     */
    public record BoardIssue(
            String id,
            long databaseId,
            ItemNames names,
            String title,
            @Nullable String body,
            String state,
            @Nullable String stateReason,
            Instant updatedAt,
            String repository,
            URI link,
            List<String> labels,
            @Nullable String parentId,
            IssueRefs subIssues,
            IssueRefs blockedBy,
            PageInfo labelsPage,
            @Nullable String issueType,
            @Nullable Instant closedAt,
            List<IssueFieldOption> fieldOptions,
            int labelCount,
            List<String> assignees,
            @Nullable String author,
            String authorAssociation,
            @Nullable Instant created) {

        /** Copies the lists and checks what must be given. */
        public BoardIssue {
            assignees = List.copyOf(assignees);
            Objects.requireNonNull(authorAssociation, "authorAssociation");
            Objects.requireNonNull(labelsPage, "labelsPage");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(updatedAt, "updatedAt");
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(link, "link");
            labels = List.copyOf(labels);
            Objects.requireNonNull(subIssues, "subIssues");
            Objects.requireNonNull(blockedBy, "blockedBy");
            fieldOptions = List.copyOf(fieldOptions);
            if (labelCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }

        /**
         * An issue whose tracker told no time it was made.
         *
         * @param id the issue's id at its tracker
         * @param databaseId the issue's numeric id, 0 where the tracker has none
         * @param names how the tracker names, shortens and sorts the issue
         * @param title the title
         * @param body the body, or null
         * @param state {@code OPEN} or {@code CLOSED}
         * @param stateReason why it was closed, or null
         * @param updatedAt when it last changed
         * @param repository the repository, {@code <owner>/<name>}
         * @param link where a person reads it, as the tracker names it
         * @param labels the labels read
         * @param parentId the parent issue's id, or null
         * @param subIssues the sub-issues
         * @param blockedBy the issues that block it
         * @param labelsPage whether labels were left unread
         * @param issueType the issue's type, or null
         * @param closedAt when it was closed, or null
         * @param fieldOptions the issue fields' options
         * @param labelCount how many labels there are
         * @param assignees the people it is assigned to
         * @param author who opened it, or null
         * @param authorAssociation the author's association with the repository
         */
        public BoardIssue(
                final String id,
                final long databaseId,
                final ItemNames names,
                final String title,
                final @Nullable String body,
                final String state,
                final @Nullable String stateReason,
                final Instant updatedAt,
                final String repository,
                final URI link,
                final List<String> labels,
                final @Nullable String parentId,
                final IssueRefs subIssues,
                final IssueRefs blockedBy,
                final PageInfo labelsPage,
                final @Nullable String issueType,
                final @Nullable Instant closedAt,
                final List<IssueFieldOption> fieldOptions,
                final int labelCount,
                final List<String> assignees,
                final @Nullable String author,
                final String authorAssociation) {
            this(
                    id,
                    databaseId,
                    names,
                    title,
                    body,
                    state,
                    stateReason,
                    updatedAt,
                    repository,
                    link,
                    labels,
                    parentId,
                    subIssues,
                    blockedBy,
                    labelsPage,
                    issueType,
                    closedAt,
                    fieldOptions,
                    labelCount,
                    assignees,
                    author,
                    authorAssociation,
                    null);
        }
    }

    /**
     * A board field's value on an item.
     *
     * @param fieldId the field's id
     * @param optionId the chosen option's id, or null
     * @param name the chosen option's name, or null
     * @param text the text, or null
     * @param number the number, or null
     * @param updatedAt when it last changed, or null
     */
    public record ItemValue(
            String fieldId,
            @Nullable String optionId,
            @Nullable String name,
            @Nullable String text,
            @Nullable Double number,
            @Nullable Instant updatedAt) {

        /** Checks the field. */
        public ItemValue {
            Objects.requireNonNull(fieldId, "fieldId");
        }
    }

    /**
     * An item of a board.
     *
     * @param id the item's id
     * @param archived whether it is archived
     * @param issue its issue, or null for an item that is no issue
     * @param values its field values read
     * @param valuesPage whether values were left unread
     * @param valueCount how many values there are
     * @param version the tracker's own version of the issue as read, which the board shows as the
     *     item's version, or null where the tracker gives none and the planner derives its own
     */
    public record ProjectItem(
            String id,
            boolean archived,
            @Nullable BoardIssue issue,
            List<ItemValue> values,
            PageInfo valuesPage,
            int valueCount,
            @Nullable String version) {

        /** Copies the values and checks what must be given. */
        public ProjectItem {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(valuesPage, "valuesPage");
            values = List.copyOf(values);
            if (valueCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
            if (version != null && version.isBlank()) {
                throw new IllegalArgumentException("Expected no version or one not blank");
            }
        }

        /**
         * An item of a tracker that gives no version of its own.
         *
         * @param id the item's id
         * @param archived whether it is archived
         * @param issue its issue, or null for an item that is no issue
         * @param values its field values read
         * @param valuesPage whether values were left unread
         * @param valueCount how many values there are
         */
        public ProjectItem(
                final String id,
                final boolean archived,
                final @Nullable BoardIssue issue,
                final List<ItemValue> values,
                final PageInfo valuesPage,
                final int valueCount) {
            this(id, archived, issue, values, valuesPage, valueCount, null);
        }
    }
}
