package org.fuin.porelo.planner.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.fuin.porelo.planner.analysis.IssueWrites.Write;
import org.jspecify.annotations.Nullable;

/** The writes accepted points need, joined to one for each part of each issue. */
final class PointSave {

    /**
     * What a write changes: the same place is written by one write of a save.
     *
     * @param part the part
     * @param target the issue, or the point that proposes a new one
     */
    record Place(Event.Part part, String target) {}

    /**
     * What was written last at a place.
     *
     * @param mark the mark of what was written
     * @param filed the id of the issue it made, else null
     */
    record Stand(String mark, @Nullable String filed) {}

    private final String id = UUID.randomUUID().toString();
    private final List<Write> writes = new ArrayList<>();
    private final List<Event.Sent> sent = new ArrayList<>();
    private final List<Event.Taken> points;
    private final Map<String, IssueWrites.Accepted> issues;
    private final Map<Place, Stand> stands;
    private final Set<Place> over;
    private final Journal journal;
    private final BiFunction<String, String, String> marks;

    /**
     * Joins the points and the issues' texts to the writes that do not stand yet.
     *
     * @param points the points accepted
     * @param issues what the acceptance writes into each issue; none before it
     * @param stands what the analysis wrote already, by place
     * @param journal gives a point's content
     * @param marks a short mark of a content under a name
     * @param over the places written although the same was written there before, since the board
     *     holds something else now
     */
    PointSave(
            final List<Event.Taken> points,
            final Map<String, IssueWrites.Accepted> issues,
            final Map<Place, Stand> stands,
            final Set<Place> over,
            final Journal journal,
            final BiFunction<String, String, String> marks) {
        this.points = List.copyOf(points);
        this.issues = issues;
        this.stands = stands;
        this.over = Set.copyOf(over);
        this.journal = journal;
        this.marks = marks;
        final Map<String, @Nullable String> sizes = new LinkedHashMap<>();
        final Map<String, @Nullable Integer> estimates = new LinkedHashMap<>();
        final Map<String, Set<String>> removed = new LinkedHashMap<>();
        final Map<String, Set<String>> added = new LinkedHashMap<>();
        final List<Event.Taken> filed = new ArrayList<>();
        for (final Event.Taken taken : points) {
            if (taken.point() instanceof Result.Proposal proposal) {
                final String issue = proposal.issue();
                switch (proposal.kind()) {
                    case NEW_ISSUE -> filed.add(taken);
                    case SIZE -> sizes.put(Objects.requireNonNull(issue), proposal.size());
                    case ESTIMATE ->
                            estimates.put(Objects.requireNonNull(issue), proposal.estimate());
                    case BLOCKER_REMOVED -> blocker(removed, proposal);
                    case BLOCKER_ADDED -> blocker(added, proposal);
                }
            }
        }
        removed.keySet().stream()
                .filter(issue -> !added.containsKey(issue))
                .forEach(issue -> blockers(issue, removed, added));
        filed.forEach(this::filed);
        final Set<String> alone = new LinkedHashSet<>(sizes.keySet());
        alone.addAll(estimates.keySet());
        alone.removeAll(issues.keySet());
        alone.forEach(issue -> sizes(issue, sizes.get(issue), estimates.get(issue)));
        added.keySet().forEach(issue -> blockers(issue, removed, added));
        issues.forEach(
                (issue, accepted) -> {
                    final Result.IssueAnalysis analysis = accepted.analysis();
                    text(issue, accepted);
                    final String size = analysis == null ? sizes.get(issue) : analysis.size();
                    final Integer estimate =
                            analysis == null ? estimates.get(issue) : analysis.estimate();
                    if (size != null || estimate != null) {
                        sizes(issue, size, estimate);
                    }
                });
    }

    private static void blocker(final Map<String, Set<String>> of, final Result.Proposal proposal) {
        of.computeIfAbsent(Objects.requireNonNull(proposal.issue()), any -> new LinkedHashSet<>())
                .add(Objects.requireNonNull(proposal.blocker()));
    }

    private void blockers(
            final String issue,
            final Map<String, Set<String>> removed,
            final Map<String, Set<String>> added) {
        final List<String> out = List.copyOf(removed.getOrDefault(issue, Set.of()));
        final List<String> in = List.copyOf(added.getOrDefault(issue, Set.of()));
        add(
                Event.Part.BLOCKERS,
                issue,
                "-" + out + "+" + in,
                write -> new Write.Blockers(write, issue, out, in));
    }

    private void filed(final Event.Taken taken) {
        add(
                Event.Part.NEW_ISSUE,
                taken.key(),
                journal.text(taken.point()),
                write -> new Write.NewIssue(write, taken.key(), (Result.Proposal) taken.point()));
    }

    private void sizes(
            final String issue, final @Nullable String size, final @Nullable Integer estimate) {
        add(
                Event.Part.SIZES,
                issue,
                size + " " + estimate,
                write -> new Write.Sizes(write, issue, size, estimate));
    }

    private void text(final String issue, final IssueWrites.Accepted accepted) {
        final Result.IssueAnalysis analysis = accepted.analysis();
        final List<String> decisions = accepted.decisions();
        final List<String> answered = accepted.answered();
        add(
                Event.Part.TEXT,
                issue,
                (analysis == null ? "" : journal.text(analysis))
                        + String.join("\n", decisions)
                        + (answered.isEmpty() ? "" : "\n" + String.join("\n", answered)),
                write -> new Write.Text(write, issue, analysis, decisions, answered));
    }

    private void add(
            final Event.Part part,
            final String target,
            final String content,
            final java.util.function.Function<String, Write> write) {
        final String mark = marks.apply(part.name(), content);
        final Place place = new Place(part, target);
        final Stand stand = stands.get(place);
        if (stand != null && stand.mark().equals(mark) && !over.contains(place)) {
            return;
        }
        final Write made = write.apply(id + "/" + writes.size());
        writes.add(made);
        sent.add(new Event.Sent(made.id(), part, target, mark));
    }

    String id() {
        return id;
    }

    List<Write> writes() {
        return writes;
    }

    Event.Saving saving(final java.time.Instant at, final boolean forming) {
        return new Event.Saving(at, id, forming, sent, points);
    }

    /** The place a part of an issue is written at. */
    static Place place(final IssueWrites.Difference difference) {
        return new Place(
                switch (difference.part()) {
                    case SIZE, ESTIMATE -> Event.Part.SIZES;
                    case PLAN, ACCEPTANCE, TO_BE_CHECKED -> Event.Part.TEXT;
                },
                difference.issue());
    }

    /** The places a point's content is written at, none for a point that writes nothing yet. */
    static List<Place> places(final Event.Taken taken, final boolean forming) {
        return switch (taken.point()) {
            case Result.Finding finding -> List.of();
            case Result.IssueAnalysis analysis ->
                    forming
                            ? List.of()
                            : analysis.size() == null && analysis.estimate() == null
                                    ? List.of(new Place(Event.Part.TEXT, analysis.issue()))
                                    : List.of(
                                            new Place(Event.Part.TEXT, analysis.issue()),
                                            new Place(Event.Part.SIZES, analysis.issue()));
            case Result.Proposal proposal ->
                    switch (proposal.kind()) {
                        case NEW_ISSUE -> List.of(new Place(Event.Part.NEW_ISSUE, taken.key()));
                        case SIZE, ESTIMATE ->
                                List.of(
                                        new Place(
                                                Event.Part.SIZES,
                                                Objects.requireNonNull(proposal.issue())));
                        case BLOCKER_ADDED, BLOCKER_REMOVED ->
                                List.of(
                                        new Place(
                                                Event.Part.BLOCKERS,
                                                Objects.requireNonNull(proposal.issue())));
                    };
        };
    }

    /**
     * What the save does, as its step tells it: its points are the proposals it writes and the
     * analyses, those accepted before among them; a finding writes nothing.
     */
    AnalysisView.Step step() {
        final Set<String> standing = new LinkedHashSet<>();
        final Set<Place> written = new HashSet<>();
        int made = 0;
        for (final Event.Sent each : sent) {
            written.add(new Place(each.part(), each.target()));
            if (each.part() == Event.Part.NEW_ISSUE) {
                made++;
            } else {
                standing.add(each.target());
            }
        }
        final long proposals =
                points.stream()
                        .filter(point -> point.point() instanceof Result.Proposal)
                        .filter(point -> places(point, false).stream().anyMatch(written::contains))
                        .count();
        final long analyses =
                issues.entrySet().stream()
                        .filter(issue -> issue.getValue().analysis() != null)
                        .filter(
                                issue ->
                                        written.contains(new Place(Event.Part.TEXT, issue.getKey()))
                                                || written.contains(
                                                        new Place(
                                                                Event.Part.SIZES, issue.getKey())))
                        .count();
        return new AnalysisView.Step(
                AnalysisView.StepName.SAVE,
                (int) (proposals + analyses),
                standing.size(),
                made,
                null);
    }

    /** A line for each write that does not stand, naming its issue or point and why. */
    static List<String> reasons(
            final Event.Saving saving,
            final Collection<Event.Sent> sent,
            final List<IssueWrites.Outcome> outcomes) {
        final List<String> reasons = new ArrayList<>();
        final Map<String, Event.Sent> byId = new LinkedHashMap<>();
        sent.forEach(each -> byId.put(each.id(), each));
        final Map<String, List<String>> standing = new LinkedHashMap<>();
        final Set<String> partly = new LinkedHashSet<>();
        for (final IssueWrites.Outcome outcome : outcomes) {
            final Event.Sent each = byId.get(outcome.write());
            if (each == null) {
                continue;
            }
            if (outcome.fate() == IssueWrites.Fate.SAVED) {
                final String filed = outcome.filed();
                standing.computeIfAbsent(
                                filed == null ? each.target() : filed, any -> new ArrayList<>())
                        .add(part(each.part()));
            } else {
                partly.add(each.target());
                reasons.add(
                        named(saving, each)
                                + ": "
                                + words(each.part(), outcome.fate())
                                + (outcome.words() == null ? "" : ": " + outcome.words()));
            }
        }
        if (!standing.isEmpty()) {
            final List<String> written = new ArrayList<>();
            standing.forEach(
                    (issue, parts) ->
                            written.add(
                                    partly.contains(issue)
                                            ? issue + " (" + String.join(", ", parts) + ")"
                                            : issue));
            reasons.add("Written already: " + String.join(", ", written) + ".");
        }
        return reasons;
    }

    /** The issue a write is for, a new one by its title and story. */
    private static String named(final Event.Saving saving, final Event.Sent sent) {
        return saving.points().stream()
                .filter(point -> sent.part() == Event.Part.NEW_ISSUE)
                .filter(point -> point.key().equals(sent.target()))
                .map(point -> (Result.Proposal) point.point())
                .map(made -> "New issue \"" + made.title() + "\" in " + made.story())
                .findFirst()
                .orElse(sent.target());
    }

    private static String part(final Event.Part part) {
        return switch (part) {
            case TEXT -> "its text";
            case SIZES -> "its size and estimate";
            case BLOCKERS -> "its blockers";
            case NEW_ISSUE -> "it";
        };
    }

    private static String words(final Event.Part part, final IssueWrites.Fate fate) {
        final String what = part(part);
        return switch (fate) {
            case HELD -> "still to be sent: " + what;
            case UNKNOWN -> "nobody can tell yet whether the tracker saved " + what;
            case REFUSED, SAVED ->
                    what
                            + (part == Event.Part.TEXT || part == Event.Part.NEW_ISSUE
                                    ? " is not saved"
                                    : " are not saved");
        };
    }
}
