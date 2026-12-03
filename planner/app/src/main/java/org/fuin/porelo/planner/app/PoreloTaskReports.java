package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.core.TaskReport;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.store.Ids;

/**
 * The reports Porelo keeps of a task's name, read by running its executable's {@code task reports}
 * command and checking every field of its answer before any of it is used; a refusal names the
 * field, never a value, and never repeats Porelo's error output.
 */
public final class PoreloTaskReports implements TaskReports {

    /** How long one run of Porelo may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Set<String> PAGE = Set.of("reports", "last", "more");

    private static final Set<String> REPORT = Set.of("seq", "kind", "text", "at");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloTaskReports(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Page after(final String container, final long after) {
        // Checked before porelod is asked: no number below 0 is sent.
        Ids.task(container);
        if (after < 0) {
            throw new IllegalArgumentException("The last number taken is 0 or more");
        }
        final Page page =
                parse(calls.call("Reports", Map.of("task", container, "after", after), LIMIT));
        if (!page.reports().isEmpty() && page.reports().getFirst().seq() <= after) {
            throw new Unanswered("Porelo's reports field reports[0].seq is not after " + after);
        }
        if (page.reports().isEmpty() && page.last() != after) {
            // No report after the number asked, yet Porelo holds others: some were left out.
            throw new Unanswered("Porelo's reports field last is not " + after + " for no report");
        }
        return page;
    }

    private static Page parse(final Map<String, Object> answer) {
        final JsonNode root = JSON.valueToTree(answer);
        present(root, PAGE, "");
        final long last = count(root.get("last"), "last");
        final JsonNode more = root.get("more");
        if (!more.isBoolean()) {
            throw refused("more", "is no boolean");
        }
        final JsonNode items = root.get("reports");
        if (!items.isArray()) {
            throw refused("reports", "is no array");
        }
        final List<TaskReport> reports = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            reports.add(report(items.get(i), "reports[" + i + "]"));
        }
        try {
            return new Page(reports, last, more.booleanValue());
        } catch (final IllegalArgumentException ex) {
            throw new Unanswered("Porelo's reports contradict themselves: " + ex.getMessage());
        }
    }

    private static TaskReport report(final JsonNode item, final String path) {
        if (!item.isObject()) {
            throw refused(path, "is no object");
        }
        present(item, REPORT, path + ".");
        final long seq = count(item.get("seq"), path + ".seq");
        for (final String name : List.of("kind", "text", "at")) {
            if (!item.get(name).isTextual()) {
                throw refused(path + "." + name, "is no string");
            }
        }
        try {
            return new TaskReport(
                    seq,
                    item.get("kind").textValue(),
                    item.get("text").textValue(),
                    item.get("at").textValue());
        } catch (final IllegalArgumentException ex) {
            // The report's own check names its field, never its value.
            throw refused(path, "fails its check: " + ex.getMessage());
        }
    }

    /** Refuses a missing member; one not known is a later Porelo's and ignored. */
    private static void present(final JsonNode object, final Set<String> names, final String at) {
        for (final String name : names) {
            if (!object.hasNonNull(name)) {
                throw refused(at + name, "is missing");
            }
        }
    }

    private static long count(final JsonNode value, final String path) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw refused(path, "is no whole number of at least zero");
        }
        return value.longValue();
    }

    private static Unanswered refused(final String path, final String what) {
        return new Unanswered("Porelo's reports field " + path + " " + what);
    }
}
