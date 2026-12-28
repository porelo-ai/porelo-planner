package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The issues of a plan, each with its story or none, in the plan's order: a plan consists of issues
 * alone, and a story is an attribute of its issues. An issue is held once.
 *
 * @param issues the plan's issues, in order
 */
public record Scope(List<Entry> issues) {

    /** No issue. */
    public static final Scope EMPTY = new Scope(List.of());

    /**
     * One issue of a plan.
     *
     * @param issue the issue's id
     * @param story the id of the story it is in, or null for an issue of no story
     */
    public record Entry(String issue, @Nullable String story) {}

    /** Keeps the issues in their order, each once, at its first place. */
    public Scope {
        final List<Entry> kept = new ArrayList<>();
        final Set<String> seen = new java.util.HashSet<>();
        for (final Entry entry : issues) {
            if (seen.add(entry.issue())) {
                kept.add(entry);
            }
        }
        issues = List.copyOf(kept);
    }

    /**
     * A scope of stories, each with its issues, in the order given.
     *
     * @param stories each story's issues, by the story's id, in order
     * @return the scope
     */
    public static Scope of(final Map<String, List<String>> stories) {
        final List<Entry> entries = new ArrayList<>();
        stories.forEach((story, its) -> its.forEach(issue -> entries.add(new Entry(issue, story))));
        return new Scope(entries);
    }

    /**
     * The issues' ids, in the plan's order.
     *
     * @return the ids
     */
    public List<String> ids() {
        return issues.stream().map(Entry::issue).toList();
    }

    /**
     * Whether the plan holds an issue.
     *
     * @param issue the issue's id
     * @return true when it does
     */
    public boolean holds(final String issue) {
        return entry(issue) != null;
    }

    /**
     * The story an issue of the plan is in.
     *
     * @param issue the issue's id
     * @return its story, or null for an issue of no story or one the plan does not hold
     */
    public @Nullable String storyOf(final String issue) {
        final @Nullable Entry entry = entry(issue);
        return entry == null ? null : entry.story();
    }

    /**
     * The key of the run that works an issue of the plan, as the work record keys its runs: its
     * story's, or for an issue of no story the issue's own.
     *
     * @param issue the issue's id
     * @return the key
     */
    public String runOf(final String issue) {
        final @Nullable String story = storyOf(issue);
        return story == null ? issue : story;
    }

    /** The key of the run that works an entry's issue, read off the entry with no search. */
    private static String run(final Entry entry) {
        final @Nullable String story = entry.story();
        return story == null ? entry.issue() : story;
    }

    /**
     * The issues of the plan in a story, in the plan's order.
     *
     * @param story the story's id
     * @return its issues, empty where the plan holds none of it
     */
    public List<String> issuesOf(final String story) {
        return issues.stream()
                .filter(entry -> story.equals(entry.story()))
                .map(Entry::issue)
                .toList();
    }

    /**
     * The stories the plan's issues are in, each once, in the order their first issue stands.
     *
     * @return the stories
     */
    public List<String> stories() {
        final Set<String> stories = new LinkedHashSet<>();
        for (final Entry entry : issues) {
            final @Nullable String story = entry.story();
            if (story != null) {
                stories.add(story);
            }
        }
        return List.copyOf(stories);
    }

    /**
     * Whether an issue of the plan is in a story.
     *
     * @param story the story's id
     * @return true when one is
     */
    public boolean touches(final String story) {
        return issues.stream().anyMatch(entry -> story.equals(entry.story()));
    }

    /**
     * The keys of the runs that work the plan's issues, each once, in the order their first issue
     * stands: each story's, and each issue of no story's own.
     *
     * @return the keys
     */
    public List<String> runs() {
        final Set<String> runs = new LinkedHashSet<>();
        issues.forEach(entry -> runs.add(run(entry)));
        return List.copyOf(runs);
    }

    /**
     * Each run key of the plan with the issues it works, in the order their first issue stands:
     * each story with its issues, and each issue of no story with itself alone.
     *
     * @return the issues, by the run key
     */
    public Map<String, List<String>> byRun() {
        final Map<String, List<String>> runs = new java.util.LinkedHashMap<>();
        issues.forEach(
                entry ->
                        runs.computeIfAbsent(run(entry), key -> new ArrayList<>())
                                .add(entry.issue()));
        final Map<String, List<String>> kept = new java.util.LinkedHashMap<>();
        runs.forEach((run, its) -> kept.put(run, List.copyOf(its)));
        return java.util.Collections.unmodifiableMap(kept);
    }

    /**
     * The run keys as an answer names them: each story, then each issue of no story, each in the
     * order its first issue stands.
     *
     * @return the keys
     */
    public List<String> storiesThenAlone() {
        final List<String> keys = new ArrayList<>(stories());
        runs().stream().filter(this::noStory).forEach(keys::add);
        return List.copyOf(keys);
    }

    /**
     * Whether the plan holds an issue as one of no story.
     *
     * @param issue the issue's id
     * @return true when it holds it and the issue is in no story
     */
    public boolean noStory(final String issue) {
        return holds(issue) && storyOf(issue) == null;
    }

    /**
     * This scope with an issue: at the end, or at its place where the plan holds it already, with
     * the story given.
     *
     * @param entry the issue with its story
     * @return the scope
     */
    public Scope with(final Entry entry) {
        return withAt(List.of(entry), issues.size());
    }

    /**
     * This scope without an issue.
     *
     * @param issue the issue's id
     * @return the scope
     */
    public Scope without(final String issue) {
        return new Scope(issues.stream().filter(entry -> !entry.issue().equals(issue)).toList());
    }

    /**
     * This scope with a story's issues, together at the end: an issue the plan holds already keeps
     * its place and is the story's from now on, and an issue of the story the list no longer names
     * leaves the plan.
     *
     * @param story the story's id
     * @param its its issues
     * @return the scope
     */
    public Scope withStory(final String story, final List<String> its) {
        final List<Entry> entries = new ArrayList<>();
        its.forEach(issue -> entries.add(new Entry(issue, story)));
        final Scope kept = withoutStory(story, its);
        return kept.withAt(entries, kept.issues().size());
    }

    /**
     * This scope without a story's issues.
     *
     * @param story the story's id
     * @return the scope
     */
    public Scope withoutStory(final String story) {
        return withoutStory(story, List.of());
    }

    private Scope withoutStory(final String story, final List<String> kept) {
        return new Scope(
                issues.stream()
                        .filter(
                                entry ->
                                        !story.equals(entry.story())
                                                || kept.contains(entry.issue()))
                        .toList());
    }

    /**
     * This scope with issues inserted together at a place: an issue the plan holds already keeps
     * its place and takes the story given, the others stand in the order given before the issue
     * that stood at the place.
     *
     * @param entries the issues with their stories
     * @param place the index among the plan's issues: 0 for the first place, the count of its
     *     issues or more for the end
     * @return the scope
     */
    public Scope withAt(final List<Entry> entries, final int place) {
        final List<Entry> next = new ArrayList<>(issues);
        final List<Entry> added = new ArrayList<>();
        for (final Entry entry : entries) {
            final int at = indexOf(next, entry.issue());
            if (at >= 0) {
                next.set(at, entry);
            } else if (indexOf(added, entry.issue()) < 0) {
                added.add(entry);
            }
        }
        next.addAll(Math.max(0, Math.min(place, next.size())), added);
        return new Scope(next);
    }

    private static int indexOf(final List<Entry> entries, final String issue) {
        for (int at = 0; at < entries.size(); at++) {
            if (entries.get(at).issue().equals(issue)) {
                return at;
            }
        }
        return -1;
    }

    private @Nullable Entry entry(final String issue) {
        for (final Entry entry : issues) {
            if (entry.issue().equals(issue)) {
                return entry;
            }
        }
        return null;
    }
}
