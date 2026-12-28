package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * One plan in {@code plan.json} and its events in segments {@code events-<first revision>.jsonl} in
 * its own directory, every file owner-only and checked as the account's own. One instance serves
 * one plan under the project's lock.
 */
public final class FilePlanStore implements PlanStore {

    /** The plan's file. */
    static final String PLAN = "plan.json";

    private static final Pattern SEGMENT_NAME = Pattern.compile("events-(\\d{20})\\.jsonl");

    private static final byte NEWLINE = '\n';

    /** The most one append may hold: what a work record of 256 MiB can carry pending. */
    private static final int MOST_APPEND = 256 * 1024 * 1024;

    /** A segment may run past its size by one append. */
    private static final int MOST_SEGMENT = SEGMENT + MOST_APPEND;

    private final PlanDisk disk;
    private final int segmentSize;

    /** The segments, oldest first; the last is the one written. */
    private final List<Segment> segments = new ArrayList<>();

    private long last;
    private boolean opened;

    /**
     * A store in a plan's private directory.
     *
     * @param directory the plan's own directory, already checked as the account's own
     * @param files the platform's private files
     */
    public FilePlanStore(final Path directory, final PrivateFiles files) {
        this(new SystemPlanDisk(directory, files));
    }

    /**
     * A store over given file steps.
     *
     * @param disk the steps
     */
    FilePlanStore(final PlanDisk disk) {
        this(disk, SEGMENT);
    }

    /**
     * A store over given file steps whose segments close at another size.
     *
     * @param disk the steps
     * @param segmentSize the size at which a segment is closed
     */
    FilePlanStore(final PlanDisk disk, final int segmentSize) {
        this.disk = disk;
        this.segmentSize = segmentSize;
    }

    /** One segment: its first revision and how many whole lines it holds. */
    private static final class Segment {
        final String name;
        final long first;
        long count;
        long size;

        Segment(final String name, final long first, final long count, final long size) {
            this.name = name;
            this.first = first;
            this.count = count;
            this.size = size;
        }

        long lastRevision() {
            return first + count - 1;
        }
    }

    @Override
    public synchronized Opened open() {
        segments.clear();
        last = 0;
        opened = false;
        final byte @Nullable [] plan;
        final List<String> names;
        try {
            plan = disk.exists(PLAN) ? disk.read(PLAN, MOST_PLAN) : null;
            names = new ArrayList<>(disk.list());
        } catch (final IOException failed) {
            throw new Unavailable(
                    "The plan's files cannot be read: " + failed.getMessage(), failed);
        }
        names.removeIf(name -> !SEGMENT_NAME.matcher(name).matches());
        names.sort(null);
        long expected = -1;
        for (int i = 0; i < names.size(); i++) {
            final String name = names.get(i);
            final long first = firstOf(name);
            if (expected >= 0 && first != expected) {
                throw new Unavailable(
                        "The plan's log has a gap: "
                                + name
                                + " starts at "
                                + first
                                + ", not "
                                + expected);
            }
            final boolean newest = i == names.size() - 1;
            final Segment segment = loaded(name, first, newest);
            segments.add(segment);
            expected = first + segment.count;
            last = segment.count > 0 ? segment.lastRevision() : first - 1;
        }
        forceNewest();
        opened = true;
        return new Opened(plan, segments.isEmpty() ? 0 : oldestKept(), last);
    }

    /** Forces the newest segment, whose whole lines a crash before their force may have left. */
    private void forceNewest() {
        if (segments.isEmpty()) {
            return;
        }
        final String name = segments.get(segments.size() - 1).name;
        try {
            disk.force(name);
            disk.forceDirectory();
        } catch (final IOException failed) {
            throw new Unavailable("The plan's log " + name + " cannot be forced", failed);
        }
    }

    /** Reads one segment, cutting a half last line of the newest one back. */
    private Segment loaded(final String name, final long first, final boolean newest) {
        final byte[] bytes;
        try {
            bytes = disk.read(name, MOST_SEGMENT);
        } catch (final IOException failed) {
            throw new Unavailable(
                    "The plan's log " + name + " cannot be read: " + failed.getMessage(), failed);
        }
        int start = 0;
        long count = 0;
        while (start < bytes.length) {
            final int end = indexOf(bytes, start);
            if (end < 0) {
                if (!newest) {
                    throw new Unavailable("The plan's log " + name + " ends in a half line");
                }
                cut(name, start);
                break;
            }
            final String line = new String(bytes, start, end - start, StandardCharsets.UTF_8);
            final long revision = first + count;
            if (!line.startsWith("{\"revision\":" + revision + ",")) {
                throw new Unavailable(
                        "The plan's log "
                                + name
                                + " holds an unreadable line where revision "
                                + revision
                                + " belongs");
            }
            count++;
            start = end + 1;
        }
        if (count == 0 && !newest) {
            throw new Unavailable("The plan's log " + name + " is empty");
        }
        return new Segment(name, first, count, Math.min(start, bytes.length));
    }

    /** Cuts a half last line back, which no caller was answered for. */
    private void cut(final String name, final long length) {
        try {
            disk.truncate(name, length);
        } catch (final IOException failed) {
            throw new Unavailable(
                    "The plan's log " + name + " cannot be cut back to its last whole line",
                    failed);
        }
    }

    @Override
    public synchronized void append(final List<Line> lines) {
        requireOpened();
        if (lines.isEmpty()) {
            return;
        }
        final StringBuilder text = new StringBuilder();
        long expected = last + 1;
        for (final Line line : lines) {
            if (line.revision() != expected) {
                throw new IllegalArgumentException(
                        "Revision " + line.revision() + " does not follow " + (expected - 1));
            }
            if (line.line().getBytes(StandardCharsets.UTF_8).length > MOST_EVENT) {
                throw new IllegalArgumentException(
                        "The event of revision "
                                + line.revision()
                                + " is over "
                                + MOST_EVENT
                                + " bytes");
            }
            text.append(line.line()).append('\n');
            expected++;
        }
        final byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MOST_APPEND) {
            throw new IllegalArgumentException("The events are more than one append may hold");
        }
        final Segment current = current(lines.get(0).revision());
        final boolean fresh = current.size == 0;
        try {
            disk.append(current.name, bytes);
            disk.force(current.name);
            if (fresh) {
                disk.forceDirectory();
            }
        } catch (final IOException failed) {
            undo(current, fresh, failed);
            throw new Unavailable(
                    "The plan's events cannot be appended: " + failed.getMessage(), failed);
        }
        current.size += bytes.length;
        current.count += lines.size();
        last = expected - 1;
    }

    /** The segment to append to: the newest, or a new one once it reached its size. */
    private Segment current(final long first) {
        if (!segments.isEmpty()) {
            final Segment newest = segments.get(segments.size() - 1);
            if (newest.size < segmentSize) {
                return newest;
            }
        }
        final Segment fresh = new Segment(name(first), first, 0, 0);
        segments.add(fresh);
        return fresh;
    }

    /** Cuts a failed append back to the last whole line; a new segment left empty is removed. */
    private void undo(final Segment current, final boolean fresh, final IOException failed) {
        try {
            if (disk.exists(current.name)) {
                if (fresh) {
                    disk.delete(current.name);
                    disk.forceDirectory();
                } else {
                    disk.truncate(current.name, current.size);
                }
            }
        } catch (final IOException cutting) {
            failed.addSuppressed(cutting);
            // How far the log reaches is not known now; only a new open reads it again.
            opened = false;
        }
        if (fresh) {
            segments.remove(current);
        }
    }

    @Override
    public synchronized void replacePlan(final byte[] plan) {
        requireOpened();
        if (plan.length > MOST_PLAN) {
            throw new Unavailable("The plan is larger than 16 MiB");
        }
        try {
            // Its name needs no force of its own: a lost one leaves the older plan, whose events
            // the log keeps, since a drop forces the name before it deletes anything.
            disk.replace(PLAN, plan);
        } catch (final IOException failed) {
            throw new Unavailable("The plan cannot be written: " + failed.getMessage(), failed);
        }
    }

    @Override
    public synchronized Page read(final long since, final int most) {
        requireOpened();
        if (last == 0 || since > last) {
            return new Page(List.of(), null);
        }
        final long oldest = oldestKept();
        if (since < oldest) {
            throw new Gone(oldest);
        }
        final List<Line> lines = new ArrayList<>();
        long used = 0;
        long revision = since;
        for (final Segment segment : segments) {
            if (segment.count == 0 || segment.lastRevision() < revision) {
                continue;
            }
            final byte[] bytes;
            try {
                bytes = disk.read(segment.name, MOST_SEGMENT);
            } catch (final IOException failed) {
                throw new Unavailable(
                        "The plan's log "
                                + segment.name
                                + " cannot be read: "
                                + failed.getMessage(),
                        failed);
            }
            int start = 0;
            for (long at = segment.first; at <= segment.lastRevision(); at++) {
                final int end = indexOf(bytes, start);
                if (end < 0) {
                    throw new Unavailable("The plan's log " + segment.name + " was cut short");
                }
                if (at >= revision) {
                    final int length = end - start;
                    if (!lines.isEmpty() && used + length > most) {
                        return new Page(lines, revision);
                    }
                    lines.add(
                            new Line(at, new String(bytes, start, length, StandardCharsets.UTF_8)));
                    used += length;
                    revision = at + 1;
                }
                start = end + 1;
            }
        }
        return new Page(lines, revision <= last ? revision : null);
    }

    @Override
    public synchronized long drop(final long taken, final Instant now, final Retention retention) {
        requireOpened();
        while (segments.size() > 1) {
            final Segment oldest = segments.get(0);
            if (oldest.lastRevision() > taken) {
                break;
            }
            final long entries = last - oldest.first + 1;
            long bytes = 0;
            for (final Segment segment : segments) {
                bytes += segment.size;
            }
            final boolean old;
            try {
                old = disk.modified(oldest.name).isBefore(now.minus(retention.age()));
            } catch (final IOException failed) {
                throw new Unavailable(
                        "The plan's log " + oldest.name + " cannot be read: " + failed.getMessage(),
                        failed);
            }
            if (!old && entries <= retention.entries() && bytes <= retention.bytes()) {
                break;
            }
            try {
                // The plan's new name stands before any segment below it goes, and a segment
                // dropped earlier before this one: a crash leaves no gap and no plan behind its
                // log, however the file system orders the names.
                disk.forceDirectory();
                disk.delete(oldest.name);
            } catch (final IOException failed) {
                throw new Unavailable(
                        "The plan's log "
                                + oldest.name
                                + " cannot be dropped: "
                                + failed.getMessage(),
                        failed);
            }
            segments.remove(0);
            // One segment a call: the next drop's force makes this delete stand first.
            break;
        }
        return segments.isEmpty() ? 0 : oldestKept();
    }

    private long oldestKept() {
        return segments.get(0).first;
    }

    private void requireOpened() {
        if (!opened) {
            throw new Unavailable("The plan's files are not open");
        }
    }

    private static String name(final long first) {
        return String.format("events-%020d.jsonl", first);
    }

    private static long firstOf(final String name) {
        final var matcher = SEGMENT_NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(name);
        }
        final long first = Long.parseLong(matcher.group(1));
        if (first < 1) {
            throw new Unavailable("The plan's log " + name + " starts below revision 1");
        }
        return first;
    }

    private static int indexOf(final byte[] bytes, final int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == NEWLINE) {
                return i;
            }
        }
        return -1;
    }
}
