package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.LabelEdit;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Each repository's labels as last read, compared with the topic labels and the tracker's default
 * labels. They are read only when asked - at the project's first read and at each refresh, and one
 * repository's at its correction's preview and confirm - and kept between, so a plain read of the
 * board asks the tracker nothing about them; a correction's commands change the labels kept as they
 * change the tracker's.
 *
 * <p>A repository's labels are one {@code Labels} view of its scope, and a correction is one batch
 * of label commands without expectations, carried out by one call.
 */
public final class RepositoryLabels {

    private static final Logger LOG = LoggerFactory.getLogger(RepositoryLabels.class);

    private static final String NO_ANSWER = "the tracker did not answer";

    /** A label as kept: its color, lower-case, and its description, empty when it has none. */
    private record Kept(String color, String description) {}

    /** A store that keeps no repository's labels: it reads none and makes no call. */
    public static final RepositoryLabels NONE = new RepositoryLabels();

    private final @Nullable IssueTracker tracker;

    private final Function<String, ScopeRef> scopes;

    private final Duration within;

    /** The labels the tracker gives a new repository, asked anew for each warning. */
    private final Supplier<List<String>> defaults;

    /** Each repository's labels as last read, by repository, then by lower-cased label name. */
    private final Map<String, Map<String, Kept>> kept = new LinkedHashMap<>();

    /** Each repository whose labels could not be read the last time, with why. */
    private final Map<String, String> faults = new LinkedHashMap<>();

    private boolean read;

    /** Whether a read asks the tracker for labels now. */
    private boolean reading;

    /** The calls written since the read under way began, by repository. */
    private final Map<String, List<RepositoryWarning.Call>> writtenMeanwhile =
            new LinkedHashMap<>();

    /**
     * Held for a whole read or correction, so two never interleave their calls and results; the
     * calls to the tracker run under it alone, never under the monitor that every answer about the
     * labels takes.
     */
    private final Object calling = new Object();

    /**
     * Keeps the labels of a tracker's repositories.
     *
     * @param tracker the board's tracker, lent the person's token at each call
     * @param scopes the scope of a repository of the project, by its name
     * @param within how long the tracker may take for one write
     * @param defaults the labels the tracker gives a new repository, as it last named them
     */
    public RepositoryLabels(
            final IssueTracker tracker,
            final Function<String, ScopeRef> scopes,
            final Duration within,
            final Supplier<List<String>> defaults) {
        this.defaults = Objects.requireNonNull(defaults);
        this.within = Objects.requireNonNull(within);
        this.tracker = Objects.requireNonNull(tracker);
        this.scopes = Objects.requireNonNull(scopes);
    }

    private RepositoryLabels() {
        this.within = TrackerLimits.WRITE_WITHIN;
        this.defaults = List::of;
        this.tracker = null;
        this.scopes =
                repository -> {
                    throw new UnsupportedOperationException("no repository's labels are kept");
                };
    }

    /**
     * Whether the labels are kept: a store with them names its repositories' warnings and makes a
     * correction's calls.
     *
     * @return true when a tracker was given
     */
    public boolean kept() {
        return tracker != null;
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
     * Reads every repository's labels anew, one view each; one that cannot be read is a fault
     * naming the kind of the tracker's refusal alone, and its warning is left out until the next
     * read. The labels read before are kept until all are read. A read whose store stopped
     * meanwhile asks the tracker for no further repository, logs nothing for the call under way,
     * and keeps nothing of what it read.
     *
     * @param repositories the project's repositories
     * @param stopped whether the store the labels are read for stopped, as a retired store does
     *     once its tracker is closed
     */
    public void read(final List<String> repositories, final BooleanSupplier stopped) {
        final IssueTracker calls = tracker;
        if (calls == null) {
            return;
        }
        synchronized (calling) {
            readAll(calls, repositories, stopped);
        }
    }

    /**
     * Reads every repository's labels as {@link #read} does, unless they were read once already: of
     * several board answers that find the labels unread at once, one reads them and the others,
     * once it ends, find them read and ask the tracker nothing. After a read whose store stopped
     * meanwhile the labels still count as never read.
     *
     * @param repositories the project's repositories
     * @param stopped whether the store the labels are read for stopped, as a retired store does
     *     once its tracker is closed
     */
    public void readFirst(final List<String> repositories, final BooleanSupplier stopped) {
        final IssueTracker calls = tracker;
        if (calls == null) {
            return;
        }
        synchronized (calling) {
            if (!everRead()) {
                readAll(calls, repositories, stopped);
            }
        }
    }

    private void readAll(
            final IssueTracker calls,
            final List<String> repositories,
            final BooleanSupplier stopped) {
        readBegins();
        try {
            readEach(calls, repositories, stopped);
        } finally {
            readEnded();
        }
    }

    private void readEach(
            final IssueTracker calls,
            final List<String> repositories,
            final BooleanSupplier stopped) {
        final Map<String, Map<String, Kept>> found = new LinkedHashMap<>();
        final Map<String, String> failed = new LinkedHashMap<>();
        @Nullable String limited = null;
        for (final String repository : repositories) {
            if (stopped.getAsBoolean()) {
                return;
            }
            if (limited != null) {
                // The tracker is asked no more while its rate limit stands.
                failed.put(repository, limited);
                continue;
            }
            try {
                found.put(repository, labelsOf(calls, repository));
            } catch (final TrackerException e) {
                if (e.failure() instanceof Failure.RateLimited rate) {
                    limited = limitWords(rate.retryAfter());
                    failed.put(repository, limited);
                    continue;
                }
                failed.put(repository, refusedRead(e.failure()));
            } catch (final RuntimeException e) {
                if (stopped.getAsBoolean()) {
                    // The tracker of a stopped store is closed, which is no fault of its labels.
                    return;
                }
                failed.put(repository, NO_ANSWER);
                LOG.warn(
                        "The labels of a repository could not be read: {}",
                        e.getClass().getSimpleName());
            }
        }
        synchronized (this) {
            read = true;
            found.forEach(this::layWritten);
            kept.clear();
            faults.clear();
            kept.putAll(found);
            faults.putAll(failed);
        }
    }

    /**
     * Reads one repository's labels anew, as {@link #read} reads each, and keeps them in place of
     * those read before, so a correction is computed from the labels as they stand now; one that
     * cannot be read is a fault until the next read, and the read is refused.
     *
     * @param repository the repository's name
     * @throws StoreException.NotSavable when the tracker refused the read, named by the kind of its
     *     refusal
     * @throws StoreException for a read refused for the login or the tracker's rate limit, the rate
     *     limit with its wait, or one the tracker did not answer
     * @throws UnsupportedOperationException when no labels are kept
     */
    public void reread(final String repository) {
        final IssueTracker calls = tracker;
        if (calls == null) {
            throw new UnsupportedOperationException("no repository's labels are kept");
        }
        synchronized (calling) {
            rereading(calls, repository);
        }
    }

    private void rereading(final IssueTracker calls, final String repository) {
        readBegins();
        try {
            final Map<String, Kept> found = labelsOf(calls, repository);
            synchronized (this) {
                layWritten(repository, found);
                kept.put(repository, found);
                faults.remove(repository);
            }
        } catch (final TrackerException e) {
            final String why = refusedRead(e.failure());
            failed(repository, why);
            final StoreException access = access(repository, e.failure());
            throw access != null ? access : unread(repository, why);
        } catch (final StoreException e) {
            // The person's token could not be lent, which is no fault of the labels.
            throw e;
        } catch (final RuntimeException e) {
            failed(repository, NO_ANSWER);
            throw e;
        } finally {
            readEnded();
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

    /** A refused read, named by the kind of the tracker's failure alone, never by its words. */
    private static String refusedRead(final Failure failure) {
        return "the tracker refused the read: " + failure.getClass().getSimpleName();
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
        if (tracker == null) {
            return;
        }
        read = false;
        kept.clear();
        faults.clear();
        repositories.forEach(repository -> faults.put(repository, why));
    }

    private Map<String, Kept> labelsOf(final IssueTracker calls, final String repository) {
        final Map<String, Kept> labels = new LinkedHashMap<>();
        for (final Label label : calls.read(new View.Labels(scopes.apply(repository)))) {
            labels.put(
                    label.name().toLowerCase(Locale.ROOT),
                    new Kept(
                            // A label without a color differs from a topic label's, so it is
                            // offered for an update.
                            Objects.requireNonNullElse(label.color(), "").toLowerCase(Locale.ROOT),
                            Objects.requireNonNullElse(label.description(), "")));
        }
        return labels;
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

    private @Nullable RepositoryWarning compared(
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
        final List<String> defaults = carried(labels);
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
     * The tracker's default labels a repository still carries, less the planner's own: a topic
     * label a tracker also gives by default is wanted, never deleted.
     */
    private List<String> carried(final Map<String, Kept> labels) {
        final Map<String, String> found = new LinkedHashMap<>();
        for (final String name : defaults.get()) {
            final String key = name.toLowerCase(Locale.ROOT);
            if (labels.containsKey(key)
                    && !TopicLabels.NAMES.contains(key)
                    && TopicLabels.wellFormed(name)
                    && found.size() < Takes.LIST) {
                found.putIfAbsent(key, name);
            }
        }
        return List.copyOf(found.values());
    }

    /**
     * Carries out a correction's calls on one repository as one batch of label commands, in their
     * order, and keeps the labels as each command left them; the commands after one the tracker
     * refused are not made, those before it stay made, and a command whose outcome is unknown has
     * the repository's labels read again, so the labels kept are the tracker's.
     *
     * @param repository the repository's name
     * @param calls the calls
     * @throws StoreException.NotSavable for a command the tracker refused, named by the kind of its
     *     refusal, or one it does not offer
     * @throws StoreException.PartlySaved for a command whose outcome the tracker did not tell
     * @throws StoreException for a correction refused for the login or the tracker's rate limit,
     *     the rate limit with its wait, or one the tracker did not answer
     * @throws UnsupportedOperationException when no labels are kept
     */
    public void correct(final String repository, final List<RepositoryWarning.Call> calls) {
        final IssueTracker made = tracker;
        if (made == null) {
            throw new UnsupportedOperationException("no repository's labels are kept");
        }
        if (calls.isEmpty()) {
            return;
        }
        synchronized (calling) {
            final Map<String, Kept> labels;
            final boolean known;
            synchronized (this) {
                known = kept.containsKey(repository);
                labels = new LinkedHashMap<>(kept.getOrDefault(repository, Map.of()));
            }
            final StoreException refusal;
            try {
                refusal = correcting(made, repository, calls, labels);
            } finally {
                // The labels as the commands made so far left them, also when one was refused; a
                // repository never read keeps none, since the commands show only what they set.
                if (known) {
                    synchronized (this) {
                        kept.put(repository, labels);
                    }
                }
            }
            if (refusal instanceof StoreException.PartlySaved && known) {
                try {
                    rereading(made, repository);
                } catch (final RuntimeException e) {
                    // The fault the read noted stands for the labels; the correction's own
                    // refusal is what the person is told.
                    LOG.debug(
                            "The labels after an unknown outcome could not be read again: {}",
                            e.getClass().getSimpleName());
                }
            }
            if (refusal != null) {
                throw refusal;
            }
        }
    }

    /**
     * Keeps the labels as a correction the store's own write sent left them, asking the tracker
     * nothing. It waits for no read of the labels under way: such a read may have asked before the
     * calls were made, so the calls are laid on what it brings too.
     *
     * @param repository the repository's name
     * @param calls the calls, each of which stands at the tracker
     */
    public synchronized void written(
            final String repository, final List<RepositoryWarning.Call> calls) {
        final Map<String, Kept> labels = kept.get(repository);
        if (labels != null) {
            calls.forEach(call -> keep(call, labels));
        }
        if (reading) {
            writtenMeanwhile.computeIfAbsent(repository, name -> new ArrayList<>()).addAll(calls);
        }
    }

    /** Begins a read, from which on the calls written are laid on what it brings. */
    private synchronized void readBegins() {
        reading = true;
        writtenMeanwhile.clear();
    }

    private synchronized void readEnded() {
        reading = false;
        writtenMeanwhile.clear();
    }

    /** Lays the calls written since the read began on the labels it brought. */
    private void layWritten(final String repository, final Map<String, Kept> found) {
        writtenMeanwhile.getOrDefault(repository, List.of()).forEach(call -> keep(call, found));
    }

    /**
     * Sends the correction's calls, each a batch of its own in one execute, since a batch is
     * written whole or not at all and every call stands alone; applies each call that stood to the
     * labels and answers the refusal of the first that did not, or null when every one stood.
     */
    private @Nullable StoreException correcting(
            final IssueTracker made,
            final String repository,
            final List<RepositoryWarning.Call> calls,
            final Map<String, Kept> labels) {
        final ScopeRef scope = scopes.apply(repository);
        final List<Batch> batches = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            batches.add(
                    new Batch(
                            new BatchId("label-" + (i + 1)),
                            List.of(
                                    command(
                                            new CommandId("label-" + (i + 1)),
                                            scope,
                                            calls.get(i)))));
        }
        final List<BatchResult> results;
        try {
            results = made.execute(batches, within);
        } catch (final TrackerException e) {
            return switch (e.failure()) {
                // The call may have been sent before it broke.
                case Failure.Unreachable ignored -> unknown(repository, calls.getFirst());
                case Failure.NotLoaded ignored -> unknown(repository, calls.getFirst());
                case Failure.Internal ignored -> unknown(repository, calls.getFirst());
                default -> refusal(repository, null, e.failure());
            };
        } catch (final RuntimeException e) {
            LOG.warn("A labels correction broke: {}", e.getClass().getSimpleName());
            return unknown(repository, calls.getFirst());
        }
        if (results.size() != calls.size()) {
            // A tracker out of its contract may have made any of the calls.
            return unknown(repository, calls.getFirst());
        }
        StoreException first = null;
        for (int i = 0; i < calls.size(); i++) {
            final RepositoryWarning.Call call = calls.get(i);
            final StoreException refusal =
                    switch (results.get(i)) {
                        case BatchResult.NotWritten none ->
                                failed(repository, call, none.why(), labels);
                        // A batch without expectations has none to fail; a tracker answering one is
                        // out of its contract.
                        case BatchResult.Conflict ignored ->
                                new StoreException.Unreachable(repository, NO_ANSWER);
                        case BatchResult.Written written ->
                                written.commands().size() != 1
                                        ? new StoreException.Unreachable(repository, NO_ANSWER)
                                        : applied(
                                                repository,
                                                call,
                                                written.commands().getFirst(),
                                                labels);
                    };
            if (first == null) {
                first = refusal;
            }
        }
        return first;
    }

    private static @Nullable StoreException applied(
            final String repository,
            final RepositoryWarning.Call call,
            final CommandResult result,
            final Map<String, Kept> labels) {
        return switch (result) {
            case CommandResult.Done ignored -> keep(call, labels);
            case CommandResult.Unchanged ignored -> keep(call, labels);
            case CommandResult.Failed failed -> failed(repository, call, failed.why(), labels);
            case CommandResult.Partly ignored -> unknown(repository, call);
            case CommandResult.Unknown ignored -> unknown(repository, call);
            case CommandResult.NotSent ignored ->
                    new StoreException.Unreachable(repository, NO_ANSWER);
        };
    }

    private static @Nullable StoreException failed(
            final String repository,
            final RepositoryWarning.Call call,
            final Failure why,
            final Map<String, Kept> labels) {
        return call.action() == RepositoryWarning.Call.Action.DELETE
                        && why instanceof Failure.NotFound
                // A label already gone is what the delete was for.
                ? keep(call, labels)
                : refusal(repository, call, why);
    }

    private static StoreException.PartlySaved unknown(
            final String repository, final RepositoryWarning.Call call) {
        return new StoreException.PartlySaved(
                repository,
                List.of(),
                "The tracker did not say whether the call \""
                        + call.action().spelled()
                        + " "
                        + call.label()
                        + "\" was made; the repository's labels are read again");
    }

    private static Command command(
            final CommandId id, final ScopeRef scope, final RepositoryWarning.Call call) {
        return switch (call.action()) {
            case DELETE -> new Command.DeleteLabel(id, scope, call.label());
            case CREATE ->
                    new Command.CreateLabel(
                            id,
                            scope,
                            new Label(
                                    call.label(),
                                    Objects.requireNonNull(call.color()),
                                    Objects.requireNonNull(call.description())));
            case UPDATE ->
                    new Command.UpdateLabel(
                            id,
                            scope,
                            call.label(),
                            new LabelEdit(
                                    null,
                                    Objects.requireNonNull(call.color()),
                                    Objects.requireNonNull(call.description())));
        };
    }

    /** Sets the label kept as a call that stands at the tracker left it; answers no refusal. */
    private static @Nullable StoreException keep(
            final RepositoryWarning.Call call, final Map<String, Kept> labels) {
        final String key = call.label().toLowerCase(Locale.ROOT);
        switch (call.action()) {
            case DELETE -> labels.remove(key);
            case CREATE, UPDATE ->
                    labels.put(
                            key,
                            new Kept(
                                    Objects.requireNonNull(call.color()).toLowerCase(Locale.ROOT),
                                    Objects.requireNonNull(call.description())));
        }
        return null;
    }

    /**
     * The store's refusal of a correction the tracker failed, named by the kind of its failure
     * alone, never by its words.
     */
    private static StoreException refusal(
            final String repository,
            final RepositoryWarning.@Nullable Call call,
            final Failure failure) {
        final StoreException access = access(repository, failure);
        if (access != null) {
            return access;
        }
        if (call != null
                && call.action() == RepositoryWarning.Call.Action.UPDATE
                && failure instanceof Failure.NotFound) {
            return new StoreException.NotSavable(
                    repository,
                    "the label "
                            + call.label()
                            + " is no longer in the repository, so it was not updated");
        }
        if (failure instanceof Failure.NotSupported) {
            return new StoreException.NotSavable(
                    repository,
                    "the tracker does not offer the call"
                            + (call == null ? "" : " " + call.action().spelled()));
        }
        return new StoreException.NotSavable(
                repository, "the tracker refused the call: " + failure.getClass().getSimpleName());
    }

    /**
     * The store's refusal of a failure that is none of the labels' own: the login, the rate limit
     * with its wait, or a tracker that did not answer; null for any other.
     */
    private static @Nullable StoreException access(final String repository, final Failure failure) {
        return switch (failure) {
            case Failure.RateLimited limited -> rateLimited(repository, limited.retryAfter());
            case Failure.CredentialRefused ignored ->
                    new StoreException.CredentialRefused(repository);
            case Failure.Unreachable ignored ->
                    new StoreException.Unreachable(repository, NO_ANSWER);
            case Failure.NotLoaded ignored -> new StoreException.Unreachable(repository, NO_ANSWER);
            case Failure.Internal ignored -> new StoreException.Unreachable(repository, NO_ANSWER);
            default -> null;
        };
    }

    private static StoreException.Unreachable rateLimited(
            final String repository, final Duration retryAfter) {
        return new StoreException.Unreachable(repository, limitWords(retryAfter), retryAfter);
    }

    /** The rate limit with its wait, in the planner's words. */
    private static String limitWords(final Duration retryAfter) {
        return retryAfter.isPositive()
                ? "the tracker limits how often it is asked; it may be asked again in "
                        + retryAfter.toSeconds()
                        + " seconds"
                : "the tracker limits how often it is asked and did not say when it may be asked"
                        + " again";
    }
}
