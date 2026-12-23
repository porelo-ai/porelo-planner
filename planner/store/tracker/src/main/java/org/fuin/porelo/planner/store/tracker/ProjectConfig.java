package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.PriorityOptions;

/**
 * What a tracker's board is read and written with: where it is, the project's own files as the Git
 * store read them, and the tracker's ids of its fields.
 *
 * @param forge the origin of the forge's instance, which the token is asked for
 * @param owner the owner of the project's own repository
 * @param commit the commit of the own repository the project's files were read from; the board and
 *     its revision follow its {@link #shape()}, which one commit or another can share
 * @param workflow the project's workflow
 * @param repositories the project's repositories, its own first, each with its folder
 * @param fieldIds the tracker's ids of the project's fields, by field name; empty until they are
 *     read
 * @param optionIds the tracker's ids of each single-select field's options, by field name and
 *     option name
 * @param projectId the board as the tracker names it; empty until it is read
 * @param scopes the scopes the tracker's schema names, which its repositories are told by; empty
 *     until it is read
 * @param options the tracker's options for the planner's priorities
 * @param takes what the tracker takes of an item, its priorities those {@code options} has
 */
public record ProjectConfig(
        URI forge,
        String owner,
        String commit,
        Workflow workflow,
        List<ProjectRepository> repositories,
        Map<String, String> fieldIds,
        Map<String, Map<String, String>> optionIds,
        String projectId,
        List<ScopeRef> scopes,
        PriorityOptions options,
        Takes takes) {

    /**
     * Answers whether the board read under this configuration stands under the other: what of the
     * project's files shapes the board is the same, whichever commit they were read from.
     *
     * @param other the configuration read now
     * @return whether a board read under this one needs no read under the other
     */
    public boolean standsUnder(final ProjectConfig other) {
        return shape().equals(other.shape());
    }

    /**
     * A digest of what of the project's files shapes its board: the forge, the owner, the workflow
     * and the repositories in their order. A commit of the files that changes none of them keeps
     * it, one of the work rules alone among them, so a board held and its revision stay good; what
     * the tracker itself holds, its fields and priorities, is never part of it.
     *
     * @return the digest, the same for the same files in every planner of this version
     */
    public String shape() {
        final String described =
                SHAPE_VERSION + "\n" + forge + "\n" + owner + "\n" + workflow + "\n" + repositories;
        try {
            return java.util.HexFormat.of()
                    .formatHex(
                            java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            described.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)),
                            0,
                            16);
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    /** Raised when what {@link #shape()} describes changes its form, not its content. */
    private static final String SHAPE_VERSION = "shape-3";

    /**
     * Makes the configuration before the organization's issue field Priority is read.
     *
     * @param forge the forge's origin
     * @param owner the owner of the project's own repository
     * @param commit the commit the project's files were read from
     * @param workflow the project's workflow
     * @param repositories the project's repositories, its own first, each with its folder
     * @param fieldIds the tracker's ids of the project's fields, by field name
     * @param optionIds the tracker's ids of each single-select field's options
     * @param projectId the board as the tracker names it
     */
    public ProjectConfig(
            final URI forge,
            final String owner,
            final String commit,
            final Workflow workflow,
            final List<ProjectRepository> repositories,
            final Map<String, String> fieldIds,
            final Map<String, Map<String, String>> optionIds,
            final String projectId) {
        this(
                forge,
                owner,
                commit,
                workflow,
                repositories,
                fieldIds,
                optionIds,
                projectId,
                List.of(),
                PriorityOptions.WORDS,
                Takes.ALL);
    }

    /**
     * Makes the configuration before the project's node id is read.
     *
     * @param forge the forge's origin
     * @param owner the owner of the project's own repository
     * @param commit the commit the project's files were read from
     * @param workflow the project's workflow
     * @param repositories the project's repositories, its own first, each with its folder
     * @param fieldIds the tracker's ids of the project's fields, by field name
     * @param optionIds the tracker's ids of each single-select field's options
     */
    public ProjectConfig(
            final URI forge,
            final String owner,
            final String commit,
            final Workflow workflow,
            final List<ProjectRepository> repositories,
            final Map<String, String> fieldIds,
            final Map<String, Map<String, String>> optionIds) {
        this(forge, owner, commit, workflow, repositories, fieldIds, optionIds, "");
    }

    /** Checks the forge and the names, and copies the lists and maps. */
    public ProjectConfig {
        TokenSource.checkedOrigin(forge);
        if (commit.isBlank()) {
            throw new IllegalArgumentException("A project's files are read from a commit");
        }
        repositories = List.copyOf(repositories);
        if (repositories.isEmpty()) {
            throw new IllegalArgumentException("A project holds its own repository");
        }
        fieldIds = Collections.unmodifiableMap(new LinkedHashMap<>(fieldIds));
        final Map<String, Map<String, String>> ids = new LinkedHashMap<>();
        optionIds.forEach(
                (field, byName) ->
                        ids.put(field, Collections.unmodifiableMap(new LinkedHashMap<>(byName))));
        optionIds = Collections.unmodifiableMap(ids);
        scopes = List.copyOf(scopes);
        // The options alone say which priorities there are.
        takes = takes.withPriorities(options.words());
    }

    /**
     * Answers the priorities the tracker has, the highest first, which a correction of a story's
     * priority offers.
     *
     * @return the priorities; empty for a tracker without one
     */
    public List<String> priorities() {
        return takes.priorities();
    }

    /**
     * Answers this configuration with the tracker's options for the planner's priorities; without
     * it each of the planner's words stands for itself.
     *
     * @param table the options
     * @return the configuration
     */
    public ProjectConfig withOptions(final PriorityOptions table) {
        return new ProjectConfig(
                forge,
                owner,
                commit,
                workflow,
                repositories,
                fieldIds,
                optionIds,
                projectId,
                scopes,
                table,
                takes);
    }

    /**
     * Answers this configuration with the scopes the tracker's schema names.
     *
     * @param named the scopes
     * @return the configuration
     */
    ProjectConfig withScopes(final List<ScopeRef> named) {
        return new ProjectConfig(
                forge,
                owner,
                commit,
                workflow,
                repositories,
                fieldIds,
                optionIds,
                projectId,
                named,
                options,
                takes);
    }

    /**
     * Answers the project's own repository, which holds its stories.
     *
     * @return its name
     */
    public String own() {
        return repositories.get(0).name();
    }

    /**
     * Answers the names of the project's repositories, by which the tracker knows them.
     *
     * @return their names, its own first
     */
    public List<String> names() {
        return ProjectRepository.names(repositories);
    }
}
