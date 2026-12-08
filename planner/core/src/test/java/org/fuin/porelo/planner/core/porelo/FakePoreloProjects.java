package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;

/**
 * An in-memory {@link PoreloProjects}: the list is set; a watch blocks as Porelo's stream does,
 * handing the taker the list on each change until it answers false, and breaks when Porelo stops
 * answering.
 */
public final class FakePoreloProjects implements PoreloProjects {

    private List<PoreloProject> projects = List.of();
    private boolean answers = true;
    private long version;
    private int reads;
    private int watchers;

    /**
     * Sets the list; every watch is handed it.
     *
     * @param now the whole list
     */
    public synchronized void set(final List<PoreloProject> now) {
        projects = List.copyOf(now);
        version++;
        notifyAll();
    }

    /**
     * Sets whether Porelo answers; when not, a read throws and each watch breaks.
     *
     * @param answering whether Porelo answers
     */
    public synchronized void answering(final boolean answering) {
        answers = answering;
        notifyAll();
    }

    /**
     * @return how many times the list was read
     */
    public synchronized int reads() {
        return reads;
    }

    /**
     * @return how many watches are under way
     */
    public synchronized int watchers() {
        return watchers;
    }

    @Override
    public synchronized List<PoreloProject> list() {
        reads++;
        if (!answers) {
            throw new TaskRecords.Unanswered("no answer");
        }
        return projects;
    }

    @Override
    public void watch(final Predicate<List<PoreloProject>> taker) {
        long seen = -1;
        synchronized (this) {
            watchers++;
        }
        try {
            while (true) {
                final List<PoreloProject> list;
                synchronized (this) {
                    while (answers && version == seen) {
                        try {
                            wait();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new TaskRecords.Unanswered("interrupted");
                        }
                    }
                    if (!answers) {
                        throw new TaskRecords.Unanswered("no answer");
                    }
                    list = projects;
                    seen = version;
                }
                if (!taker.test(list)) {
                    return;
                }
            }
        } finally {
            synchronized (this) {
                watchers--;
            }
        }
    }
}
