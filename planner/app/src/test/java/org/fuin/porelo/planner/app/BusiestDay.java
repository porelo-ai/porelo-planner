package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The writing calls of the planner's busiest day with the times the adapter took that day, as
 * {@code busiest-day.txt} holds them. The file names each item by a running number, so whatever
 * else stands in a line is refused: it could be an issue's text or a person's name.
 *
 * @param calls the calls, in the order they arrived
 * @param times the times measured, by what they are of
 */
record BusiestDay(List<Call> calls, Map<String, Times> times) {

    /** What a call saves. */
    enum Kind {
        TEXT,
        FIELDS,
        BLOCKERS,
        ISSUE,
        STORY,
        MEMBERS,
        PRIORITY,
        MANY,
        STATES,
        MOVES,
        DROP,
        RESEND;

        /** The kind's word in the file. */
        String word() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * One call.
     *
     * @param at the milliseconds since the first call arrived
     * @param kind what it saves
     * @param window whether the window sent it, by the file's rule
     * @param item its item's running number, or empty where the journal names none
     * @param makes whether the call makes the item
     * @param count the items of a batch, or 0
     */
    record Call(long at, Kind kind, boolean window, String item, boolean makes, int count) {}

    /**
     * The times measured of one thing, by how many of a hundred took no longer.
     *
     * @param millis the milliseconds at each of {@link #LEVELS}, rising
     */
    record Times(List<Long> millis) {

        /** The shares the file gives a time for. */
        static final List<Double> LEVELS = List.of(0.0, .1, .25, .5, .75, .9, .95, .99, 1.0);

        /** The time in the middle of those measured. */
        long median() {
            return millis.get(LEVELS.indexOf(.5));
        }

        /** Draws a time, as often near each of the measured ones as they were measured. */
        long drawn(final RandomGenerator random) {
            final double share = random.nextDouble();
            int at = 1;
            while (LEVELS.get(at) < share) {
                at++;
            }
            final double from = LEVELS.get(at - 1);
            final double part = (share - from) / (LEVELS.get(at) - from);
            final long low = millis.get(at - 1);
            return Math.round(low + part * (millis.get(at) - low));
        }
    }

    private static final Pattern CALL =
            Pattern.compile(
                    "call (\\d{1,9}) ([a-z]{1,8}) (window|agent) (-|\\+?[is]\\d{1,5}) (\\d{1,3})");

    private static final Pattern TIME =
            Pattern.compile("time ([a-z-]{1,20}) \\d{1,5}((?: \\d{1,7}){9})");

    /** Reads the file beside the tests. */
    static BusiestDay shipped() {
        return read(shippedLines());
    }

    /** The lines of the file beside the tests. */
    static List<String> shippedLines() {
        try (InputStream in =
                Objects.requireNonNull(
                        BusiestDay.class.getResourceAsStream("/busiest-day.txt"),
                        "busiest-day.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads a load.
     *
     * @param lines the file's lines; one that begins with # is a comment
     * @return the load
     * @throws IllegalArgumentException for a line that is no call and no time, named by its number
     *     alone, so what stands in it reaches no log
     */
    static BusiestDay read(final List<String> lines) {
        final List<Call> calls = new ArrayList<>();
        final Map<String, Times> times = new LinkedHashMap<>();
        for (int at = 0; at < lines.size(); at++) {
            final String line = lines.get(at);
            if (line.startsWith("#")) {
                continue;
            }
            final Matcher call = CALL.matcher(line);
            final Matcher time = TIME.matcher(line);
            if (call.matches()) {
                final Call read = call(call, at + 1);
                if (!calls.isEmpty() && calls.getLast().at() > read.at()) {
                    throw refused(at + 1, "comes before the call above it");
                }
                calls.add(read);
            } else if (time.matches()) {
                final List<Long> millis =
                        Pattern.compile(" ")
                                .splitAsStream(time.group(2).strip())
                                .map(Long::valueOf)
                                .toList();
                if (!millis.equals(millis.stream().sorted().toList())) {
                    throw refused(at + 1, "gives times that do not rise");
                }
                times.put(time.group(1), new Times(millis));
            } else {
                throw refused(at + 1, "is no call and no time");
            }
        }
        return new BusiestDay(List.copyOf(calls), Map.copyOf(times));
    }

    private static Call call(final Matcher line, final int number) {
        for (final Kind kind : Kind.values()) {
            if (kind.word().equals(line.group(2))) {
                final String item = line.group(4);
                final boolean makes = item.startsWith("+");
                return new Call(
                        Long.parseLong(line.group(1)),
                        kind,
                        line.group(3).equals("window"),
                        item.equals("-") ? "" : item.substring(makes ? 1 : 0),
                        makes,
                        Integer.parseInt(line.group(5)));
            }
        }
        throw refused(number, "names no kind of call");
    }

    private static IllegalArgumentException refused(final int number, final String why) {
        return new IllegalArgumentException("Line " + number + " of the load " + why + ".");
    }

    /** The times measured of one thing. */
    Times time(final String what) {
        return Objects.requireNonNull(times.get(what), what);
    }
}
