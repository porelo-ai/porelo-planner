package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;

/** An in-memory {@link PoreloProjects}: the list is set, each change is pushed to the watchers. */
public final class FakePoreloProjects implements PoreloProjects {

    private final java.util.concurrent.CopyOnWriteArrayList<Predicate<List<PoreloProject>>>
            watchers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile List<PoreloProject> projects = List.of();
    private volatile boolean answers = true;
    private volatile int reads;

    /**
     * Sets the list and tells the watchers; one that answers false is dropped.
     *
     * @param now the whole list
     */
    public void set(final List<PoreloProject> now) {
        projects = List.copyOf(now);
        watchers.removeIf(w -> !w.test(projects));
    }

    /**
     * @param answering whether Porelo answers; when not, a read throws
     */
    public void answering(final boolean answering) {
        answers = answering;
    }

    /**
     * @return how many times the list was read
     */
    public int reads() {
        return reads;
    }

    /**
     * @return how many watchers stand
     */
    public int watchers() {
        return watchers.size();
    }

    @Override
    public List<PoreloProject> list() {
        reads++;
        if (!answers) {
            throw new TaskRecords.Unanswered("no answer");
        }
        return projects;
    }

    @Override
    public void watch(final Predicate<List<PoreloProject>> taker) {
        if (!answers) {
            throw new TaskRecords.Unanswered("no answer");
        }
        if (taker.test(projects)) {
            watchers.add(taker);
        }
    }
}
