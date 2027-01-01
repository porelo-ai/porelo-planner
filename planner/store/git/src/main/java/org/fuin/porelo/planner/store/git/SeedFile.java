package org.fuin.porelo.planner.store.git;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Fields;

/**
 * Reads the minutes a project expects of an issue of each size, which hold until enough finished
 * issues are measured.
 */
final class SeedFile {

    /** The file in the project's own repository. */
    static final String FILE = "stats/seed.csv";

    private static final String HEADER = "size,minutes";

    private static final Pattern LINE = Pattern.compile("([^,]*),([0-9]+(?:\\.[0-9]+)?)");

    private SeedFile() {}

    /**
     * Reads the text of the file: its header, then one line per size.
     *
     * @param text the text
     * @return the minutes by size
     * @throws IllegalArgumentException when it is anything else, naming the file and the line
     */
    static Map<String, Double> read(final String text) {
        final List<String> lines = text.lines().toList();
        if (lines.isEmpty() || !lines.getFirst().equals(HEADER)) {
            throw fault(1, "expected the header " + HEADER);
        }
        final Map<String, Double> seed = new LinkedHashMap<>();
        for (int at = 1; at < lines.size(); at++) {
            final Matcher line = LINE.matcher(lines.get(at));
            if (!line.matches()) {
                throw fault(at + 1, "expected a size and its minutes, a number above 0");
            }
            final String size = line.group(1);
            final double minutes = Double.parseDouble(line.group(2));
            if (!Fields.SIZES.contains(size)) {
                throw fault(at + 1, "the size is none of " + Fields.SIZES);
            }
            if (!(minutes > 0 && Double.isFinite(minutes))) {
                throw fault(at + 1, "the minutes of " + size + " are no number above 0");
            }
            if (seed.putIfAbsent(size, minutes) != null) {
                throw fault(at + 1, "duplicate size " + size);
            }
        }
        return seed;
    }

    private static IllegalArgumentException fault(final int line, final String message) {
        return new IllegalArgumentException(FILE + ":" + line + ": " + message);
    }
}
