package org.fuin.porelo.planner.store.tracker;

import java.util.Objects;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.LabelChanges;
import org.fuin.porelo.planner.store.StoreException;

/**
 * A repository's labels through an adapter's issues service: its whole list in one answer, and a
 * label created, deleted or updated by its name.
 */
public final class AdapterLabels implements RepositoryLabels.Forge {

    private final IssuesReader issues;

    private final String instance;

    /**
     * Makes the calls.
     *
     * @param issues the adapter's issues service
     * @param instance the tracker's instance, which a repository's scope starts with
     */
    public AdapterLabels(final IssuesReader issues, final String instance) {
        this.issues = issues;
        this.instance = instance;
    }

    /** Answers the whole list as one page: the service gives a repository's labels whole. */
    @Override
    public RepositoryLabels.Page<RepositoryLabels.Label> labels(
            final String token, final String owner, final String repository, final int page) {
        return new RepositoryLabels.Page<>(
                issues.labels(access(token), scope(owner, repository)).stream()
                        .map(
                                label ->
                                        new RepositoryLabels.Label(
                                                label.name(),
                                                // A label without a color differs from a topic
                                                // label's, so it is offered for an update.
                                                Objects.requireNonNullElse(label.color(), ""),
                                                label.description()))
                        .toList(),
                false);
    }

    @Override
    public void delete(
            final String token, final String owner, final String repository, final String name) {
        // A label already gone is what the delete was for, so no answer of the adapter is wrong.
        issues.deleteLabel(access(token), scope(owner, repository), name);
    }

    @Override
    public void create(
            final String token,
            final String owner,
            final String repository,
            final String name,
            final String color,
            final String description) {
        if (!issues.addLabel(
                access(token),
                scope(owner, repository),
                new IssueLabel(name, color, description))) {
            throw ForgeIssuesRefused.refused("label", null);
        }
    }

    @Override
    public void update(
            final String token,
            final String owner,
            final String repository,
            final String name,
            final String color,
            final String description) {
        if (issues.updateLabel(
                        access(token),
                        scope(owner, repository),
                        name,
                        new LabelChanges(null, color, description))
                == null) {
            throw new StoreException.NotSavable(
                    repository,
                    "the label " + name + " is no longer in the repository, so it was not updated");
        }
    }

    private ForgeAccess access(final String token) {
        return new ForgeAccess(instance, token);
    }

    /** A repository's scope, as the reader and the writer form it. */
    private String scope(final String owner, final String repository) {
        return instance + "/" + owner + "/" + repository;
    }
}
