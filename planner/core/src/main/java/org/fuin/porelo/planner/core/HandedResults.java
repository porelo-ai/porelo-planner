package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.StageResult;
import org.jspecify.annotations.Nullable;

/**
 * Checks the result a stage's task handed in and keeps one outcome per offer, so a repeated hand-in
 * answers the first outcome and never saves twice.
 */
public final class HandedResults {

    /** The refusal's name the window reads. */
    public static final String REFUSED_NAME = "ResultRefused";

    /** An offer whose result is saved and whose issues moved. */
    public static final String SAVED = "SAVED";

    /** An offer whose task left no result, or ended without handing one in. */
    public static final String MISSING = "MISSING";

    /** An offer whose result was refused, with its faults. */
    public static final String REFUSED = "REFUSED";

    /** An offer whose save began and has not ended. */
    public static final String PENDING = "PENDING";

    /** The fault of a result handed in again while its own save is still at the store. */
    static final String IN_FLIGHT = "result: The save of this offer's result is still in flight.";

    /**
     * An offer whose result the forge refused for the person's access before anything was written;
     * the task's end is held and its result is asked for again until it is saved.
     */
    public static final String WAITING = "WAITING";

    /**
     * An offer whose result was sent and may stand at the tracker, which gave no answer; it is
     * handed in again and judged on its issues read anew, so a write that stands counts as saved.
     */
    public static final String UNSURE = "UNSURE";

    /**
     * An offer whose result was put off before anything was written, as by a limit: to every
     * question as if none was handed in, but how the parts stood as it was judged is kept.
     */
    public static final String PUT_OFF = "PUT_OFF";

    /** The most parts of one issue the record keeps. */
    private static final int MOST_PARTS = 16;

    /** Why an issue of a result that may stand asks the person. */
    static final String UNTOLD = "the tracker did not say whether its result was saved";

    /** The most outcomes kept; a new one drops the oldest. */
    public static final int MOST_KEPT = 500;

    /** The most faults a refusal names. */
    public static final int MOST_FAULTS = 10;

    /** The most code points of one line: a size's why, a missing result's reason, a fault. */
    public static final int MOST_LINE = 300;

    /** The most code points of why an issue is not ready, so its kept reason stays in bounds. */
    public static final int MOST_WHY = 200;

    /** What an issue not ready may lack, in the order its reason names them. */
    public static final List<String> LACKS = List.of("PLAN", "SIZE", "BLOCKERS");

    private static final String NOT_A_RESULT = "The result does not follow the result format.";

    private HandedResults() {}

    /**
     * What the record keeps of an offer's hand-in: no plan text, only what a replay answers.
     *
     * @param status {@value #SAVED}, {@value #MISSING}, {@value #REFUSED}, {@value #PENDING},
     *     {@value #WAITING}, {@value #UNSURE} or {@value #PUT_OFF}
     * @param task the task the offer was bound to
     * @param issues the offer's issues; of a result refused, unsure or pending in part, those alone
     *     that do not surely stand
     * @param faults the refusal's faults, empty unless refused
     * @param reason why the result is missing, empty unless missing
     * @param order the record's generation when it was written, the oldest the lowest
     * @param save the id of the save in flight while {@value #PENDING}, which alone settles it;
     *     empty otherwise, and for a mark written before saves were named
     * @param stood by issue, how the parts a result writes over stood when the offer's first result
     *     was judged, as the store tells them; none once its outcome is told for good, and in a
     *     record written before they were kept
     */
    public record Handed(
            String status,
            String task,
            List<String> issues,
            List<String> faults,
            String reason,
            long order,
            String save,
            Map<String, Map<String, String>> stood) {

        /** Copies what it is given. */
        public Handed {
            issues = List.copyOf(issues);
            faults = List.copyOf(faults);
            final Map<String, Map<String, String>> copied = new LinkedHashMap<>();
            stood.forEach(
                    (id, parts) ->
                            copied.put(
                                    id, Collections.unmodifiableMap(new LinkedHashMap<>(parts))));
            stood = Collections.unmodifiableMap(copied);
        }

        /** An outcome that keeps nothing of how the parts stood. */
        public Handed(
                final String status,
                final String task,
                final List<String> issues,
                final List<String> faults,
                final String reason,
                final long order,
                final String save) {
            this(status, task, issues, faults, reason, order, save, Map.of());
        }

        /** The same with how the parts of its issues stood. */
        Handed withStood(final Map<String, Map<String, String>> parts) {
            final Map<String, Map<String, String>> own = new LinkedHashMap<>(parts);
            own.keySet().retainAll(issues);
            return new Handed(status, task, issues, faults, reason, order, save, own);
        }
    }

    /**
     * The result file as Porelo handed it; a member of the wrong type arrives as an empty text or
     * zero, which its check refuses.
     *
     * @param format the format's name
     * @param kind READINESS, the one stage that hands back a result
     * @param issues one entry per issue, null for an entry that is no object
     */
    public record File(
            @Nullable String format,
            @Nullable String kind,
            @Nullable List<@Nullable Entry> issues) {

        /**
         * Keeps the entries as handed in.
         *
         * @param format the format's name
         * @param kind READINESS, the one stage that hands back a result
         * @param issues one entry per issue
         */
        // Declared in full, since a compact constructor's parameters carry no nullness that the
        // app's NullAway reads from the compiled class.
        public File(
                final @Nullable String format,
                final @Nullable String kind,
                final @Nullable List<@Nullable Entry> issues) {
            this.format = format;
            this.kind = kind;
            this.issues =
                    issues == null
                            ? null
                            : java.util.Collections.unmodifiableList(new ArrayList<>(issues));
        }
    }

    /**
     * One issue's entry of a readiness check's result file.
     *
     * @param id the issue's id
     * @param ready whether the check found the issue ready, or null when absent
     * @param lacks what an issue not ready lacks, each one of {@link #LACKS}, or null when absent
     * @param why one line why an issue is not ready, or null when absent
     */
    public record Entry(
            @Nullable String id,
            @Nullable Boolean ready,
            @Nullable List<String> lacks,
            @Nullable String why) {

        /**
         * Keeps the entry as handed in.
         *
         * @param id the issue's id
         * @param ready whether it is ready
         * @param lacks what it lacks
         * @param why why it is not ready
         */
        // Declared in full, since a compact constructor's parameters carry no nullness that the
        // app's NullAway reads from the compiled class.
        public Entry(
                final @Nullable String id,
                final @Nullable Boolean ready,
                final @Nullable List<String> lacks,
                final @Nullable String why) {
            this.id = id;
            this.ready = ready;
            this.lacks = lacks;
            this.why = why;
        }
    }

    /**
     * A hand-in: the result, or why it is missing, and the faults of its shape the reader found.
     *
     * @param result the result file, or null when the hand-in says it is missing
     * @param missing why the result is missing, or null when it carries one
     * @param shape the faults of its shape, each starting with the field it names
     */
    public record HandIn(@Nullable File result, @Nullable String missing, List<String> shape) {

        /**
         * Copies the faults.
         *
         * @param result the result file
         * @param missing why it is missing
         * @param shape the faults of its shape
         */
        public HandIn(
                final @Nullable File result,
                final @Nullable String missing,
                final List<String> shape) {
            this.result = result;
            this.missing = missing;
            this.shape = List.copyOf(shape);
        }
    }

    /**
     * What a hand-in answers.
     *
     * @param outcome {@value #SAVED} or {@value #MISSING}
     * @param board the board as it stands after the hand-in
     * @param issues the offer's issues
     */
    public record Answer(String outcome, Board board, List<String> issues) {

        /** Copies the issues. */
        public Answer {
            issues = List.copyOf(issues);
        }
    }

    /**
     * Checks an offer's form: a canonical lowercase UUID, as every offer of the record is.
     *
     * @param offer the offer
     * @return the offer
     * @throws WorkRefusal {@code ResultRefused} for any other text
     */
    public static String offer(final String offer) {
        try {
            if (UUID.fromString(offer).toString().equals(offer)) {
                return offer;
            }
        } catch (final IllegalArgumentException invalid) {
            // Refused below in fixed words.
        }
        throw refused("offer: The offer must be a lowercase UUID.");
    }

    /**
     * A refusal of one fault, never recorded, for a hand-in no offer can take.
     *
     * @param fault the fault, starting with its field
     * @return the refusal
     */
    static WorkRefusal refused(final String fault) {
        return WorkRefusal.resultRefused("The hand-in is refused.", List.of(fault));
    }

    /**
     * The refusal a recorded outcome answers.
     *
     * @param faults the recorded faults
     * @return the refusal
     */
    static WorkRefusal refused(final List<String> faults) {
        return WorkRefusal.resultRefused(NOT_A_RESULT, faults);
    }

    /**
     * Checks a hand-in against the rule's kind and the offer's issues, before anything is saved.
     *
     * @param kind what the offer's rule hands back
     * @param issues the offer's issues
     * @param handIn the hand-in
     * @return the faults, at most {@value #MOST_FAULTS}, each starting with the field it names;
     *     empty when the hand-in is sound
     */
    public static List<String> check(
            final StageResult.Kind kind, final List<String> issues, final HandIn handIn) {
        final List<String> faults = new ArrayList<>(handIn.shape());
        final File file = handIn.result();
        final String missing = handIn.missing();
        if (file == null || missing != null) {
            if (file != null || missing == null) {
                faults.add("body: The body must hold either a result or why it is missing.");
            } else {
                line(missing, "missing", "why it is missing", MOST_LINE, faults);
            }
            return bounded(faults);
        }
        if (!StageOrder.FORMAT.equals(file.format())) {
            faults.add("format: The format must be " + StageOrder.FORMAT + ".");
        }
        if (!kind.name().equals(file.kind())) {
            faults.add("kind: The kind must be " + kind.name() + " for this task.");
        }
        final List<@Nullable Entry> entries = file.issues();
        if (entries == null) {
            faults.add("issues: The issues must be a list of one object per issue.");
            return bounded(faults);
        }
        final Set<String> named = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            final String at = "issues[" + i + "]";
            final Entry entry = entries.get(i);
            if (entry == null) {
                faults.add(at + ": Each issue must be an object.");
                continue;
            }
            final String id = entry.id();
            if (id == null || !issues.contains(id)) {
                faults.add(at + ".id: The id is none of the order's issues.");
            } else if (!named.add(id)) {
                faults.add(at + ".id: The issue " + id + " is named twice.");
            }
            entry(kind, entry, at, faults);
        }
        for (final String id : issues) {
            if (!named.contains(id)) {
                faults.add("issues: The result names no entry for " + id + ".");
            }
        }
        if (faults.isEmpty()) {
            final String from = "Working";
            try {
                result(kind, from, "Done", "Back", file);
            } catch (final IllegalArgumentException unsound) {
                faults.add("issues: " + bound(String.valueOf(unsound.getMessage())));
            }
        }
        return bounded(faults);
    }

    private static void entry(
            final StageResult.Kind kind,
            final Entry entry,
            final String at,
            final List<String> faults) {
        // A story's analysis and estimate run in the analysis module; only a readiness check is a
        // stage that hands back a result.
        if (kind != StageResult.Kind.READINESS) {
            faults.add(at + ": Only a readiness check hands back a result.");
            return;
        }
        readiness(entry, at, faults);
    }

    /** Checks a readiness entry: ready, or not ready with what it lacks and why. */
    private static void readiness(final Entry entry, final String at, final List<String> faults) {
        final Boolean ready = entry.ready();
        if (ready == null) {
            faults.add(at + ".ready: Each issue must say whether it is ready, true or false.");
            return;
        }
        final List<String> lacks = entry.lacks();
        final String why = entry.why();
        if (ready) {
            if (lacks != null || why != null) {
                faults.add(at + ": A ready issue names no lacks and no why.");
            }
            return;
        }
        if (lacks == null
                || lacks.isEmpty()
                || !LACKS.containsAll(lacks)
                || new HashSet<>(lacks).size() != lacks.size()) {
            faults.add(
                    at
                            + ".lacks: An issue not ready lacks one to three of "
                            + String.join(", ", LACKS)
                            + ", each once.");
        }
        if (why == null) {
            faults.add(at + ".why: An issue not ready needs one line why.");
        } else {
            line(why, at + ".why", "why it is not ready", MOST_WHY, faults);
            // Held to what a kept reason may hold, so the reason is never refused at the store.
            if (why.codePoints().anyMatch(org.fuin.porelo.planner.store.Writes.Reason::unshown)) {
                faults.add(at + ".why: Why it is not ready holds a character a reason may not.");
            }
        }
    }

    /**
     * The reason kept with an issue not ready: fixed words naming what it lacks, in the order of
     * {@link #LACKS}, then why.
     *
     * @param lacks what it lacks
     * @param why why it is not ready
     * @return the reason
     */
    static String reason(final List<String> lacks, final String why) {
        final List<String> named = new ArrayList<>();
        for (final String lack : LACKS) {
            if (lacks.contains(lack)) {
                named.add(
                        switch (lack) {
                            case "PLAN" -> "a plan";
                            case "SIZE" -> "a size";
                            default -> "its blockers";
                        });
            }
        }
        final String joined =
                named.size() == 1
                        ? named.getFirst()
                        : String.join(", ", named.subList(0, named.size() - 1))
                                + " and "
                                + named.getLast();
        return "Not ready: it lacks " + joined + ". " + why.strip();
    }

    private static void line(
            final String text,
            final String at,
            final String what,
            final int most,
            final List<String> faults) {
        final int length = text.codePointCount(0, text.length());
        if (text.isBlank() || length > most) {
            faults.add(
                    at
                            + ": "
                            + capital(what)
                            + " must be one line of 1 to "
                            + most
                            + " characters.");
        } else if (text.codePoints().anyMatch(c -> forbidden(c))) {
            faults.add(at + ": " + capital(what) + " holds a control or direction character.");
        }
    }

    private static String capital(final String what) {
        return Character.toUpperCase(what.charAt(0)) + what.substring(1);
    }

    /**
     * Whether a code point may stand nowhere in a result: a control character, a line or paragraph
     * separator, or a format character such as a direction mark or a zero-width one.
     *
     * @param c the code point
     * @return whether it is refused
     */
    static boolean forbidden(final int c) {
        return Character.isISOControl(c)
                || c == 0x2028
                || c == 0x2029
                || Character.getType(c) == Character.FORMAT;
    }

    private static List<String> bounded(final List<String> faults) {
        return List.copyOf(faults.subList(0, Math.min(faults.size(), MOST_FAULTS)));
    }

    /**
     * Bounds a text to one line of {@value #MOST_LINE} code points without control or direction
     * characters, for words that came from elsewhere.
     *
     * @param text the text
     * @return the bounded line
     */
    static String bound(final String text) {
        final StringBuilder line = new StringBuilder();
        text.codePoints()
                .limit(MOST_LINE)
                .forEach(c -> line.appendCodePoint(forbidden(c) ? ' ' : c));
        return line.toString().strip();
    }

    /**
     * Builds what the store saves from a checked result.
     *
     * @param kind what the rule hands back
     * @param from the working state the issues stand in
     * @param to the state they move to, for a readiness check the ready ones
     * @param back the state a readiness check returns an issue not ready to
     * @param file the checked result file
     * @return the stage's result
     * @throws IllegalArgumentException when the store could not save it as it stands
     */
    static StageResult result(
            final StageResult.Kind kind,
            final String from,
            final String to,
            final String back,
            final File file) {
        if (kind == StageResult.Kind.READINESS) {
            final List<StageResult.Verdict> verdicts = new ArrayList<>();
            for (final Entry entry : java.util.Objects.requireNonNull(file.issues())) {
                final Entry e = java.util.Objects.requireNonNull(entry);
                final String id = java.util.Objects.requireNonNull(e.id());
                verdicts.add(
                        Boolean.TRUE.equals(e.ready())
                                ? new StageResult.Verdict(id, from, to, null)
                                : new StageResult.Verdict(
                                        id,
                                        from,
                                        back,
                                        reason(
                                                java.util.Objects.requireNonNull(e.lacks()),
                                                java.util.Objects.requireNonNull(e.why()))));
            }
            return new StageResult(kind, List.of(), verdicts);
        }
        throw new IllegalArgumentException("Only a readiness check hands back a result.");
    }

    /**
     * One line saying why an offer's issues did not move, for the person.
     *
     * @param handed what the record keeps of the offer, or null when nothing was handed in
     * @return the line
     */
    static String why(final @Nullable Handed handed) {
        if (handed == null) {
            return "its task ended without handing in a result";
        }
        return switch (handed.status()) {
            case MISSING -> "its task left no result: " + handed.reason();
            case REFUSED ->
                    "its result was refused: "
                            + (handed.faults().isEmpty() ? "" : handed.faults().getFirst());
            case PENDING -> "the save of its result is still in flight";
            case WAITING -> "the save of its result waits for the person's access to the forge";
            case UNSURE -> UNTOLD;
            case PUT_OFF -> why(null);
            default -> "its result is saved";
        };
    }

    /**
     * Whether an offer's result is to be handed in again.
     *
     * @param handed what the record keeps of the offer, or null when nothing was handed in
     * @return true while it waits for access or may stand unanswered
     */
    static boolean again(final @Nullable Handed handed) {
        return handed != null
                && (WAITING.equals(handed.status()) || UNSURE.equals(handed.status()));
    }

    /** Whether an offer's result was only put off, so one is taken as if it was the first. */
    static boolean putOff(final @Nullable Handed handed) {
        return handed != null && PUT_OFF.equals(handed.status());
    }

    /**
     * What an offer's hand-in came to.
     *
     * @param snapshot the record
     * @param offer the offer
     * @return what the record keeps of it, or null when none was handed in or it was only put off
     */
    static @Nullable Handed told(final Snapshot snapshot, final String offer) {
        final Handed handed = snapshot.results().get(offer);
        return putOff(handed) ? null : handed;
    }

    /**
     * Checks a handed result as the record keeps it.
     *
     * @param offer the offer
     * @param handed what the record keeps of it
     * @throws IllegalArgumentException when a part fails its check
     */
    public static void validate(final String offer, final Handed handed) {
        if (!UUID.fromString(offer).toString().equals(offer)
                || handed.order() < 0
                || !Set.of(SAVED, MISSING, REFUSED, PENDING, WAITING, UNSURE, PUT_OFF)
                        .contains(handed.status())
                || handed.issues().isEmpty()
                || handed.faults().size() > MOST_FAULTS
                || REFUSED.equals(handed.status()) == handed.faults().isEmpty()
                || handed.task().isBlank()
                || handed.task().codePointCount(0, handed.task().length()) > 128
                || handed.reason().codePointCount(0, handed.reason().length()) > MOST_LINE
                || handed.faults().stream()
                        .anyMatch(
                                f ->
                                        f.isBlank()
                                                || f.codePointCount(0, f.length())
                                                        > 2 * MOST_LINE)) {
            throw new IllegalArgumentException("a handed result fails its check");
        }
        // What the record answers or logs is held to what the planner itself would have written.
        if (Stream.concat(Stream.of(handed.reason()), handed.faults().stream())
                .anyMatch(text -> text.codePoints().anyMatch(HandedResults::forbidden))) {
            throw new IllegalArgumentException("a handed result holds a hidden character");
        }
        Ids.task(handed.task());
        handed.issues().forEach(Ids::issue);
        // The values are compared alone, never answered or logged, so any a person wrote may be.
        if (!handed.stood().isEmpty()
                && (Set.of(SAVED, MISSING, REFUSED).contains(handed.status())
                        || !handed.issues().containsAll(handed.stood().keySet())
                        || handed.stood().values().stream()
                                .anyMatch(parts -> parts.size() > MOST_PARTS))) {
            throw new IllegalArgumentException("a handed result keeps parts it cannot have");
        }
        // A mark written before saves were named carries no id; the repair at open refuses it.
        if (!handed.save().isEmpty()
                && (!PENDING.equals(handed.status())
                        || !UUID.fromString(handed.save()).toString().equals(handed.save()))) {
            throw new IllegalArgumentException("a handed result names a save it cannot have");
        }
    }

    /**
     * Records an offer's outcome, dropping the oldest outcome beyond {@value #MOST_KEPT}.
     *
     * @param snapshot the record
     * @param offer the offer
     * @param status the outcome's status
     * @param task the task the offer is bound to
     * @param issues the offer's issues
     * @param faults the refusal's faults, empty unless refused
     * @param reason why the result is missing, empty unless missing
     * @return the record with the outcome
     */
    static Snapshot with(
            final Snapshot snapshot,
            final String offer,
            final String status,
            final String task,
            final List<String> issues,
            final List<String> faults,
            final String reason) {
        return kept(
                snapshot,
                offer,
                new Handed(status, task, issues, faults, reason, snapshot.generation() + 1, ""));
    }

    /**
     * Records an offer's result as one to be handed in again.
     *
     * @param snapshot the record
     * @param offer the offer
     * @param status {@value #WAITING}, {@value #UNSURE} or {@value #PUT_OFF}
     * @param task the task the offer is bound to
     * @param issues the issues that do not surely stand
     * @param stood how the parts stood when the offer's first result was judged, by issue
     * @return the record with the result
     */
    static Snapshot waits(
            final Snapshot snapshot,
            final String offer,
            final String status,
            final String task,
            final List<String> issues,
            final Map<String, Map<String, String>> stood) {
        return kept(
                snapshot,
                offer,
                new Handed(status, task, issues, List.of(), "", snapshot.generation() + 1, "")
                        .withStood(stood));
    }

    /**
     * Records an offer's result as pending under the save that writes it.
     *
     * @param snapshot the record
     * @param offer the offer
     * @param task the task the offer is bound to
     * @param issues the offer's issues
     * @param save the save's own id
     * @param stood how the parts stood when the offer's first result was judged, by issue
     * @return the record with the pending result
     */
    static Snapshot pending(
            final Snapshot snapshot,
            final String offer,
            final String task,
            final List<String> issues,
            final String save,
            final Map<String, Map<String, String>> stood) {
        return kept(
                snapshot,
                offer,
                new Handed(PENDING, task, issues, List.of(), "", snapshot.generation() + 1, save)
                        .withStood(stood));
    }

    /**
     * Records an offer's outcome as given, dropping the oldest beyond {@value #MOST_KEPT}, or
     * removes the offer's outcome when none is given.
     */
    static Snapshot kept(
            final Snapshot snapshot, final String offer, final @Nullable Handed handed) {
        final Map<String, Handed> results = new LinkedHashMap<>(snapshot.results());
        if (handed == null) {
            results.remove(offer);
        } else {
            results.put(offer, handed);
        }
        while (results.size() > MOST_KEPT) {
            results.entrySet().stream()
                    .min(Comparator.comparingLong(entry -> entry.getValue().order()))
                    .map(Map.Entry::getKey)
                    .ifPresent(results::remove);
        }
        return snapshot.withResults(snapshot.generation() + 1, results);
    }
}
