package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.app.answers.ChangedItem;

/** Answers the items a refused save names as their project holds them now. */
@FunctionalInterface
public interface ChangedItems {

    /**
     * The items as the project holds them now.
     *
     * @param project the project's name, not yet checked
     * @param ids the items' ids
     * @return one answer for each id, in order
     */
    List<ChangedItem> changed(String project, List<String> ids);
}
