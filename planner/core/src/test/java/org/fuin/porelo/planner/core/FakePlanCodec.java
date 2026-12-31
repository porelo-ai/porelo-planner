package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.plan.PlanCodec;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * Keeps events and files by a number of its own and writes only that number with the revision, so
 * the core's tests need no JSON; the app's codec is tested with its JSON.
 */
final class FakePlanCodec implements PlanCodec, PlanJournal.Applier {

    private static final Pattern LINE = Pattern.compile("\\{\"revision\":(\\d+),\"e\":(\\d+)}");

    private final Map<Integer, PlanEvent> events = new ConcurrentHashMap<>();
    private final Map<Integer, PlanFile> files = new ConcurrentHashMap<>();
    private final AtomicInteger next = new AtomicInteger();

    /** Which events are over the size a line may have. */
    volatile java.util.function.Predicate<PlanEvent> tooLong = event -> false;

    /** How long a variant is in the plan's file, set by the test. */
    volatile java.util.function.ToIntFunction<PlanVariant> sizes = variant -> 1;

    /** While true, no plan can be read. */
    volatile boolean unread;

    @Override
    public int size(final PlanVariant variant) {
        return sizes.applyAsInt(variant);
    }

    @Override
    public String line(final PlanEvent event) {
        if (tooLong.test(event)) {
            throw new IllegalArgumentException("A plan's event is over its bytes");
        }
        // As the real one, it writes no line longer than the log takes; its members alone count.
        if (event.change().values().stream().mapToInt(String::length).sum()
                > PlanStore.MOST_EVENT) {
            throw new IllegalArgumentException("over " + PlanStore.MOST_EVENT + " bytes");
        }
        final int key = next.incrementAndGet();
        events.put(key, event);
        return "{\"revision\":" + event.revision() + ",\"e\":" + key + "}";
    }

    @Override
    public PlanEvent event(final String line) {
        if (unread) {
            throw new PlanStore.Unavailable("The plan is not read");
        }
        final Matcher matcher = LINE.matcher(line);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("no event");
        }
        return events.get(Integer.parseInt(matcher.group(2)))
                .withRevision(Long.parseLong(matcher.group(1)));
    }

    @Override
    public byte[] file(final PlanFile file) {
        final int key = next.incrementAndGet();
        files.put(key, file);
        return ("f" + key).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public PlanFile file(final byte[] bytes) {
        if (unread) {
            throw new PlanStore.Unavailable("The plan is not read");
        }
        return files.get(Integer.parseInt(new String(bytes, StandardCharsets.UTF_8).substring(1)));
    }

    @Override
    public long taken(final byte @Nullable [] plan) {
        return PlanFold.taken(this, plan);
    }

    @Override
    public byte[] apply(
            final byte @Nullable [] plan, final List<PlanStore.Line> lines, final long oldest) {
        return PlanFold.file(this, plan, lines, oldest);
    }
}
