package org.fuin.porelo.planner.core.work;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * What the window sends of a run is checked here, before any of it is kept or named in a refusal.
 */
public final class WorkInputs {

    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");
    private static final Pattern AT =
            Pattern.compile(
                    "[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]+)?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})");

    private WorkInputs() {}

    /** Checks opaque and display labels before they can occur in any refusal. */
    public static void checkedReport(final String task, final Report report) {
        checkedMachine(report.machine());
        try {
            if (!Ids.isTask(task)
                    || !(report.event() == Event.REFUSED
                            ? report.container().isEmpty()
                            : Ids.isTask(report.container()))
                    || !UUID.fromString(report.offer()).toString().equals(report.offer())
                    || (report.event() == Event.ENDED) != (report.ended() != null)
                    || (report.event() == Event.LANDED) == report.landed().isEmpty()
                    || (report.event() == Event.REFUSED) != (report.refusal() != null)) {
                throw WorkRefusal.invalidSettings();
            }
            final StartRefusal refusal = report.refusal();
            if (refusal != null) {
                checkedStartRefusal(refusal);
            }
            report.landed().forEach(WorkInputs::checkedLanding);
            final Ended ended = report.ended();
            if (ended != null) {
                ended.landed().forEach(WorkInputs::checkedLanding);
                if (ended.at().length() > 128
                        || !AT.matcher(ended.at()).matches()
                        || ended.unpushed() < 0
                        || ended.answer().getBytes(StandardCharsets.UTF_8).length
                                > WorkEnds.MOST_ANSWER) {
                    throw WorkRefusal.invalidSettings();
                }
                reportedAt(ended.at());
                checkedWords(ended.why());
            }
        } catch (final IllegalArgumentException | DateTimeParseException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /**
     * Parses the time a task reported as its end: any offset the report's pattern takes, with
     * fractional digits beyond nanoseconds dropped.
     *
     * @param at the reported time
     * @return the instant it names
     * @throws DateTimeParseException when it names no time
     */
    public static Instant reportedAt(final String at) {
        return OffsetDateTime.parse(at.replaceFirst("(\\.[0-9]{9})[0-9]+", "$1")).toInstant();
    }

    /**
     * Answers whether a landing is one Porelo may report: a branch and a remote-tracking name that
     * are branch names, a ref under {@code refs/} by the same rules, and a commit of 40 or 64
     * lowercase hex digits.
     *
     * @param landing the landing
     * @return whether each of its names is well formed
     */
    public static boolean isLanding(final NextStep.Landing landing) {
        return fault(landing) == null;
    }

    private static final Pattern REFUSAL_NAME = Pattern.compile("[A-Za-z0-9]{1,64}");

    /**
     * Checks what Porelo's refusal of a Start carries against its bounds, naming no part of it in
     * the refusal.
     *
     * @param refusal the refusal
     * @throws WorkRefusal {@code InvalidSettings} when a bound is exceeded or a control character
     *     stands in a word; only the detail may hold line breaks
     */
    public static void checkedStartRefusal(final StartRefusal refusal) {
        if (!REFUSAL_NAME.matcher(refusal.name()).matches()
                || refusal.parameters().size() > 16
                || !fits(refusal.detail(), 0, 1000, true)) {
            throw WorkRefusal.invalidSettings();
        }
        for (final Map.Entry<String, String> parameter : refusal.parameters().entrySet()) {
            if (!fits(parameter.getKey(), 1, 64, false)
                    || !fits(parameter.getValue(), 0, 500, false)) {
                throw WorkRefusal.invalidSettings();
            }
        }
    }

    private static boolean fits(
            final String text, final int least, final int most, final boolean lines) {
        final int length = text.codePointCount(0, text.length());
        return length >= least
                && length <= most
                && text.codePoints()
                        .noneMatch(
                                point ->
                                        !(lines && (point == '\n' || point == '\r'))
                                                && (Character.isISOControl(point)
                                                        || point == 0x2028
                                                        || point == 0x2029));
    }

    /** Refuses a malformed landing, naming the part that is malformed but never its value. */
    private static void checkedLanding(final NextStep.Landing landing) {
        final String part = fault(landing);
        if (part != null) {
            throw WorkRefusal.invalidSettings("The landing's " + part + " is malformed.");
        }
    }

    private static @Nullable String fault(final NextStep.Landing landing) {
        if (!isBranch(landing.branch())) {
            return "branch";
        }
        if (!landing.ref().startsWith("refs/") || !isBranch(landing.ref())) {
            return "ref";
        }
        if (!isBranch(landing.remote())) {
            return "remote";
        }
        return COMMIT.matcher(landing.commit()).matches() ? null : "commit";
    }

    /**
     * Answers whether a text is a Git ref name as Porelo may report one: 1 to 255 characters
     * (Unicode code points), none of them a control character, a space, a line or paragraph
     * separator or any of {@code ~^:?*[\}, without "..", not starting with - or /, not ending with
     * / or .lock. Letters beyond ASCII are names Git takes.
     *
     * @param name the text
     * @return whether it is a ref name
     */
    public static boolean isBranch(final String name) {
        return !name.isEmpty()
                && name.codePointCount(0, name.length()) <= 255
                && !name.contains("..")
                && !name.startsWith("-")
                && !name.startsWith("/")
                && !name.endsWith("/")
                && !name.endsWith(".lock")
                && name.codePoints().noneMatch(WorkInputs::refusedInName);
    }

    /** A line break of any kind would put words on a line of their own in a reader's order. */
    private static boolean refusedInName(final int point) {
        return point <= 0x20
                || point >= 0x7F && point <= 0x9F
                || point == 0x2028
                || point == 0x2029
                || "~^:?*[\\".indexOf(point) >= 0;
    }

    /** Checks a verbatim display name without interpreting it as a machine address. */
    public static void checkedMachine(final String machine) {
        final int length = machine.codePointCount(0, machine.length());
        if (length < 1
                || length > 128
                || machine.codePoints()
                        .anyMatch(
                                point ->
                                        Character.isISOControl(point)
                                                || point == 0x2028
                                                || point == 0x2029)) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /**
     * Refuses words longer than the most text an end may carry.
     *
     * @param words the words
     * @throws WorkRefusal {@code InvalidSettings} for words over that length
     */
    public static void checkedWords(final String words) {
        if (words.codePointCount(0, words.length()) > WorkEnds.MOST_TEXT) {
            throw WorkRefusal.invalidSettings();
        }
    }
}
