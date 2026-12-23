package org.fuin.porelo.planner.store.tracker;

import org.fuin.porelo.issues.api.IssueTrackers;
import org.jspecify.annotations.Nullable;

/** Issue trackers that can tell the name of their product to show to a person. */
public interface NamedTrackers extends IssueTrackers {

    /**
     * Answers the name to show, without a call to the tracker.
     *
     * @return the name, or null where the adapter gives none or was not started yet
     */
    @Nullable String displayName();
}
