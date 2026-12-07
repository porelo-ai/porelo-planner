package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.wire.adapter.FunctionNotSupported;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Each repository's labels as last read, compared with the topic labels and the tracker's default
 * labels. They are read only when asked - at the project's first read and at each refresh, and one
 * repository's at its correction's preview and confirm - and kept between, so a plain read of the
 * board asks the tracker nothing about them; a correction's calls change the labels kept as they
 * change the tracker's.
 */
public final class RepositoryLabels {

    private static final Logger LOG = LoggerFactory.getLogger(RepositoryLabels.class);

    /** The most labels a page carries, as the list is asked for them. */
    static final int PAGE_SIZE = 100;

    /** The most pages read of one repository's labels; a list longer is a fault. */
    static final int MOST_PAGES = 30;

    /** One repository's labels as the tracker keeps them. */
    public interface Forge {

        /**
         * Asks for a page of a repository's labels.
         *
         * @param token the person's token
         * @param owner the repository's owner
         * @param repository the repository's name
         * @param page the page, from 1
         * @return the page
         */
        Page<Label> labels(String token, String owner, String repository, int page);

        /**
         * Deletes a label by its name.
         *
         * @param token the person's token
         * @param owner the repository's owner
         * @param repository the repository's name
         * @param name the label's name
         */
        void delete(String token, String owner, String repository, String name);

        /**
         * Creates a label.
         *
         * @param token the person's token
         * @param owner the repository's owner
         * @param repository the repository's name
         * @param name the label's name
         * @param color its color
         * @param description its description
         */
        void create(
                String token,
                String owner,
                String repository,
                String name,
                String color,
                String description);

        /**
         * Sets a label's color and description, keeping its name.
         *
         * @param token the person's token
         * @param owner the repository's owner
         * @param repository the repository's name
         * @param name the label's name
         * @param color its color
         * @param description its description
         */
        void update(
                String token,
                String owner,
                String repository,
                String name,
                String color,
                String description);
    }

    /**
     * A label as the tracker keeps it.
     *
     * @param name the label's name
     * @param color its color, six hex digits
     * @param description its description, or null
     */
    public record Label(String name, String color, @Nullable String description) {

        /** Checks the name and color. */
        public Label {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(color, "color");
        }
    }

    /**
     * A page of labels.
     *
     * @param items the labels
     * @param more whether a next page follows
     * @param <T> the entry
     */
    public record Page<T>(List<T> items, boolean more) {

        /** Copies the entries. */
        public Page {
            items = List.copyOf(items);
        }
    }

    private static final class TooMany extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooMany() {
            super("More labels than the planner reads", null, false, false);
        }
    }

    /** A label as kept: its color, lower-case, and its description, empty when it has none. */
    private record Kept(String color, String description) {}

    /** A store that keeps no repository's labels: it reads none and makes no call. */
    public static final RepositoryLabels NONE = new RepositoryLabels(null);

    private final @Nullable Forge forge;

    /** Each repository's labels as last read, by repository, then by lower-cased label name. */
    private final Map<String, Map<String, Kept>> kept = new LinkedHashMap<>();

    /** Each repository whose labels could not be read the last time, with why. */
    private final Map<String, String> faults = new LinkedHashMap<>();

    private boolean read;

    /**
     * Held for a whole read or correction, so two never interleave their calls and results; the
     * calls to the tracker run under it alone, never under the monitor that every answer about the
     * labels takes.
     */
    private final Object calling = new Object();

    /**
     * Keeps the labels read through a forge.
     *
     * @param forge the forge's calls, or null for a store that keeps none
     */
    public RepositoryLabels(final @Nullable Forge forge) {
        this.forge = forge;
    }

    /**
     * Whether the labels are kept: a store with them names its repositories' warnings and makes a
     * correction's calls.
     *
     * @return true when a forge was given
     */
    public boolean kept() {
        return forge != null;
    }

    /**
     * Whether the labels were read once.
     *
     * @return true after the first {@link #read}
     */
    public synchronized boolean everRead() {
        return read;
    }

    /**
     * Reads every repository's labels anew, each to its last page; one that cannot be read is a
     * fault naming the tracker's refusal alone, and its warning is left out until the next read.
     *
     * @param token the person's token
     * @param owner the repositories' owner
     * @param repositories the project's repositories
     */
    public void read(final String token, final String owner, final List<String> repositories) {
        final Forge calls = forge;
        if (calls == null) {
            return;
        }
        synchronized (calling) {
            readAll(calls, token, owner, repositories);
        }
    }

    /**
     * Reads every repository's labels as {@link #read} does, unless they were read once already: of
     * several board answers that find the labels unread at once, one reads them and the others,
     * once it ends, find them read and ask the tracker nothing.
     *
     * @param token the person's token
     * @param owner the repositories' owner
     * @param repositories the project's repositories
     */
    public void readFirst(final String token, final String owner, final List<String> repositories) {
        final Forge calls = forge;
        if (calls == null) {
            return;
        }
        synchronized (calling) {
            if (!everRead()) {
                readAll(calls, token, owner, repositories);
            }
        }
    }

    private void readAll(
            final Forge calls,
            final String token,
            final String owner,
            final List<String> repositories) {
        final Map<String, Map<String, Kept>> found = new LinkedHashMap<>();
        final Map<String, String> failed = new LinkedHashMap<>();
        for (final String repository : repositories) {
            try {
                found.put(repository, labelsOf(calls, token, owner, repository));
            } catch (final ForgeIssuesRefused e) {
                failed.put(repository, "the tracker refused the read: " + e.reason().wire());
            } catch (final TooMany e) {
                failed.put(repository, "it has more than " + MOST_PAGES * PAGE_SIZE + " labels");
            } catch (final RuntimeException e) {
                failed.put(repository, "the tracker did not answer");
                LOG.warn(
                        "The labels of a repository could not be read: {}",
                        e.getClass().getSimpleName());
            }
        }
        synchronized (this) {
            read = true;
            kept.clear();
            faults.clear();
            kept.putAll(found);
            faults.putAll(failed);
        }
    }

    /**
     * Reads one repository's labels anew to their last page, as {@link #read} reads each, and keeps
     * them in place of those read before, so a correction is computed from the labels as they stand
     * now; one that cannot be read is a fault until the next read, and the read is refused.
     *
     * @param token the person's token
     * @param owner the repository's owner
     * @param repository the repository's name
     * @throws StoreException.NotSavable when the tracker refused the read, named by its refusal, or
     *     the repository has more labels than the planner reads
     * @throws ForgeIssuesRefused for a read the tracker did not answer, or refused for the login or
     *     its rate limit, which the store's refusals answer
     * @throws UnsupportedOperationException when no labels are kept
     */
    public void reread(final String token, final String owner, final String repository) {
        final Forge calls = forge;
        if (calls == null) {
            throw new UnsupportedOperationException("no repository's labels are kept");
        }
        synchronized (calling) {
            try {
                final Map<String, Kept> found = labelsOf(calls, token, owner, repository);
                synchronized (this) {
                    kept.put(repository, found);
                    faults.remove(repository);
                }
            } catch (final ForgeIssuesRefused e) {
                failed(repository, "the tracker refused the read: " + e.reason().wire());
                if (refusedCall(e)) {
                    throw unread(repository, "the tracker refused the read: " + e.reason().wire());
                }
                throw e;
            } catch (final TooMany e) {
                final String why = "it has more than " + MOST_PAGES * PAGE_SIZE + " labels";
                failed(repository, why);
                throw unread(repository, why);
            } catch (final RuntimeException e) {
                failed(repository, "the tracker did not answer");
                throw e;
            }
        }
    }

    /** Drops a repository's labels kept and notes why they could not be read. */
    private synchronized void failed(final String repository, final String why) {
        kept.remove(repository);
        faults.put(repository, why);
    }

    private static StoreException.NotSavable unread(final String repository, final String why) {
        return new StoreException.NotSavable(
                repository,
                "The labels of repository " + repository + " could not be read: " + why);
    }

    /**
     * Notes that the labels could not be read at all, as when no token is at hand; each repository
     * is a fault until the next read. They count as never read, so the first board served once a
     * token is at hand reads them.
     *
     * @param repositories the project's repositories
     * @param why why, in the planner's words
     */
    public synchronized void unread(final List<String> repositories, final String why) {
        if (forge == null) {
            return;
        }
        kept.clear();
        faults.clear();
        repositories.forEach(repository -> faults.put(repository, why));
    }

    private static Map<String, Kept> labelsOf(
            final Forge calls, final String token, final String owner, final String repository) {
        final Map<String, Kept> labels = new LinkedHashMap<>();
        for (int page = 1; ; page++) {
            if (page > MOST_PAGES) {
                throw new TooMany();
            }
            final Page<Label> answer = calls.labels(token, owner, repository, page);
            for (final Label label : answer.items()) {
                labels.put(
                        label.name().toLowerCase(Locale.ROOT),
                        new Kept(
                                label.color().toLowerCase(Locale.ROOT),
                                Objects.requireNonNullElse(label.description(), "")));
            }
            if (!answer.more()) {
                return labels;
            }
        }
    }

    /**
     * The warnings of the repositories whose labels are not the topic labels, as last read, each
     * offering its correction.
     *
     * @param repositories the project's repositories, in the board's order
     * @return the warnings, in that order
     */
    public synchronized List<RepositoryWarning> warnings(final List<String> repositories) {
        final List<RepositoryWarning> warnings = new ArrayList<>();
        for (final String repository : repositories) {
            final Map<String, Kept> labels = kept.get(repository);
            if (labels != null) {
                final RepositoryWarning warning = compared(repository, labels);
                if (warning != null) {
                    warnings.add(warning);
                }
            }
        }
        return List.copyOf(warnings);
    }

    /**
     * The faults of the repositories whose labels could not be read the last time.
     *
     * @param repositories the project's repositories, in the board's order
     * @return the faults, in that order
     */
    public synchronized List<String> faults(final List<String> repositories) {
        final List<String> found = new ArrayList<>();
        for (final String repository : repositories) {
            final String why = faults.get(repository);
            if (why != null) {
                found.add("The labels of repository " + repository + " could not be read: " + why);
            }
        }
        return List.copyOf(found);
    }

    private static @Nullable RepositoryWarning compared(
            final String repository, final Map<String, Kept> labels) {
        final List<String> missing = new ArrayList<>();
        final List<String> differing = new ArrayList<>();
        for (final TopicLabels.Label topic : TopicLabels.ALL) {
            final Kept held = labels.get(topic.name());
            if (held == null) {
                missing.add(topic.name());
            } else if (!held.color().equals(topic.color())
                    || !held.description().equals(topic.description())) {
                differing.add(topic.name());
            }
        }
        final List<String> defaults =
                TopicLabels.DEFAULTS.stream().filter(labels::containsKey).toList();
        if (missing.isEmpty() && defaults.isEmpty() && differing.isEmpty()) {
            return null;
        }
        return new RepositoryWarning(
                        repository,
                        RepositoryWarning.TOPIC_LABELS,
                        missing,
                        defaults,
                        differing,
                        null)
                .offered();
    }

    /**
     * Makes a correction's calls on one repository in their order and keeps the labels as each call
     * left them; a call the tracker refuses, or one its adapter does not offer, stops the calls
     * after it, those made before it stay made.
     *
     * @param token the person's token
     * @param owner the repository's owner
     * @param repository the repository's name
     * @param calls the calls
     * @throws StoreException.NotSavable for a call the tracker refused, named by its refusal, or
     *     one its adapter does not offer
     * @throws ForgeIssuesRefused for a call the tracker did not answer, or refused for the login or
     *     its rate limit, which the store's refusals answer
     * @throws UnsupportedOperationException when no labels are kept
     */
    public void correct(
            final String token,
            final String owner,
            final String repository,
            final List<RepositoryWarning.Call> calls) {
        final Forge made = forge;
        if (made == null) {
            throw new UnsupportedOperationException("no repository's labels are kept");
        }
        synchronized (calling) {
            final Map<String, Kept> labels;
            final boolean read;
            synchronized (this) {
                read = kept.containsKey(repository);
                labels = new LinkedHashMap<>(kept.getOrDefault(repository, Map.of()));
            }
            try {
                correcting(made, token, owner, repository, calls, labels);
            } finally {
                // The labels as the calls made so far left them, also when one was refused; a
                // repository never read keeps none, since the calls show only what they set.
                if (read) {
                    synchronized (this) {
                        kept.put(repository, labels);
                    }
                }
            }
        }
    }

    private static void correcting(
            final Forge made,
            final String token,
            final String owner,
            final String repository,
            final List<RepositoryWarning.Call> calls,
            final Map<String, Kept> labels) {
        for (final RepositoryWarning.Call call : calls) {
            final String name = call.label();
            final String key = name.toLowerCase(Locale.ROOT);
            try {
                switch (call.action()) {
                    case DELETE -> {
                        made.delete(token, owner, repository, name);
                        labels.remove(key);
                    }
                    case CREATE -> {
                        final String color = Objects.requireNonNull(call.color());
                        final String description = Objects.requireNonNull(call.description());
                        made.create(token, owner, repository, name, color, description);
                        labels.put(key, new Kept(color.toLowerCase(Locale.ROOT), description));
                    }
                    case UPDATE -> {
                        final String color = Objects.requireNonNull(call.color());
                        final String description = Objects.requireNonNull(call.description());
                        made.update(token, owner, repository, name, color, description);
                        labels.put(key, new Kept(color.toLowerCase(Locale.ROOT), description));
                    }
                }
            } catch (final ForgeIssuesRefused e) {
                if (refusedCall(e)) {
                    throw new StoreException.NotSavable(
                            repository, "the tracker refused the call: " + e.reason().wire());
                }
                throw e;
            } catch (final FunctionNotSupported e) {
                throw new StoreException.NotSavable(
                        repository,
                        "the tracker's adapter does not offer the call " + e.function());
            }
        }
    }

    /** A refusal of the call itself, not of the login, its rate limit or an unanswered call. */
    private static boolean refusedCall(final ForgeIssuesRefused e) {
        return switch (e.reason()) {
            case REFUSED, CONFLICT, NO_SUCH_SCOPE, NO_SUCH_ISSUE -> true;
            default -> false;
        };
    }
}
