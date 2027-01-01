package org.fuin.porelo.planner.analysis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Reads a result in the format {@value Result#FORMAT} strictly: every member it does not know is
 * refused, except the top-level members an extension reads, which it hands to that extension alone.
 * Faults are bounded at {@value #MOST_FAULTS}, each starting with the member it names.
 */
final class ResultReader {

    /** How many faults a refusal names at most. */
    static final int MOST_FAULTS = 20;

    /** The sizes an issue may have. */
    static final List<String> SIZES = List.of("XS", "S", "M", "L", "XL");

    /** The longest estimate in minutes. */
    static final int MOST_MINUTES = 100_000;

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private static final Set<String> TOP =
            Set.of(
                    "format",
                    "revision",
                    "state",
                    "issues",
                    "findings",
                    "proposals",
                    "questions",
                    "agentQuestions");

    /**
     * What a result is read against.
     *
     * @param agent the agent that gave it
     * @param agents every agent of the analysis
     * @param stories the stories of the analysis
     * @param issues the issues of the analysis
     * @param without its stories made without an issue, which a question or finding may name
     * @param revision the analysis's current revision
     * @param members the top-level members an extension reads
     */
    record Context(
            String agent,
            Set<String> agents,
            Set<String> stories,
            Set<String> issues,
            Set<String> without,
            int revision,
            Set<String> members) {}

    /**
     * What a reading gave: a result, or its faults.
     *
     * @param result the result, null when refused
     * @param faults the faults, empty when read
     */
    record Reading(@Nullable Result result, List<String> faults) {}

    private final Context context;
    private final List<String> faults = new ArrayList<>();
    private final Set<String> ids = new HashSet<>();

    /** The story of each new issue the result proposes for a story without issues, by its id. */
    private final Map<String, String> proposed = new HashMap<>();

    private ResultReader(final Context context) {
        this.context = context;
    }

    /**
     * Reads one result.
     *
     * @param text the result file's text
     * @param context what it is read against
     * @return the result or its faults
     */
    static Reading read(final String text, final Context context) {
        final Object json;
        try {
            json = Json.read(text);
        } catch (final IllegalArgumentException notJson) {
            return new Reading(null, List.of("format: " + notJson.getMessage()));
        }
        final ResultReader reader = new ResultReader(context);
        final Result result = reader.top(json);
        if (!reader.faults.isEmpty()) {
            final List<String> faults =
                    reader.faults.size() > MOST_FAULTS
                            ? reader.faults.subList(0, MOST_FAULTS)
                            : reader.faults;
            return new Reading(null, List.copyOf(faults));
        }
        return new Reading(result, List.of());
    }

    private @Nullable Result top(final Object json) {
        if (!(json instanceof Map<?, ?> top)) {
            faults.add("result: The result must be one JSON object.");
            return null;
        }
        final Map<String, Object> members = members(top);
        final Map<String, Object> extension = new LinkedHashMap<>();
        members.forEach(
                (name, value) -> {
                    if (context.members().contains(name)) {
                        extension.put(name, value);
                    } else if (!TOP.contains(name)) {
                        faults.add(name + ": The member " + name + " is not part of the format.");
                    }
                });
        if (!Result.FORMAT.equals(members.get("format"))) {
            faults.add("format: The format must be " + Result.FORMAT + ".");
        }
        final Integer revision = whole(members.get("revision"), "revision", 1, Integer.MAX_VALUE);
        if (revision != null && revision > context.revision()) {
            faults.add(
                    "revision: The analysis is at revision "
                            + context.revision()
                            + "; a result cannot read a later one.");
        }
        final Result.AgentState state =
                kind(members.get("state"), "state", Result.AgentState.values());
        proposed(members.get("proposals"));
        final List<Result.IssueAnalysis> issues = new ArrayList<>();
        each(members, "issues", (entry, at) -> issue(entry, at, issues));
        final List<Result.Finding> findings = new ArrayList<>();
        each(members, "findings", (entry, at) -> finding(entry, at, findings));
        final List<Result.Proposal> proposals = new ArrayList<>();
        each(members, "proposals", (entry, at) -> proposal(entry, at, proposals));
        final List<Result.Question> questions = new ArrayList<>();
        each(members, "questions", (entry, at) -> question(entry, at, ids, findings, questions));
        final List<Result.AgentQuestion> asked = new ArrayList<>();
        each(members, "agentQuestions", (entry, at) -> asked(entry, at, ids, asked));
        if (!faults.isEmpty() || revision == null || state == null) {
            return null;
        }
        return new Result(
                revision, state, issues, findings, proposals, questions, asked, extension);
    }

    private void proposed(final @Nullable Object proposals) {
        if (!(proposals instanceof List<?> list)) {
            return;
        }
        for (final Object each : list) {
            if (each instanceof Map<?, ?> proposal
                    && Result.ProposalKind.NEW_ISSUE.name().equals(proposal.get("kind"))
                    && proposal.get("id") instanceof String id
                    && proposal.get("story") instanceof String story
                    && context.without().contains(story)) {
                proposed.put(id, story);
            }
        }
    }

    private interface Entry {
        void read(Map<String, Object> entry, String at);
    }

    private void each(final Map<String, Object> members, final String name, final Entry entry) {
        final Object value = members.get(name);
        if (value == null) {
            return;
        }
        if (!(value instanceof List<?> list)) {
            faults.add(name + ": The member must be a list.");
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            final String at = name + "[" + i + "]";
            if (list.get(i) instanceof Map<?, ?> map) {
                entry.read(members(map), at);
            } else {
                faults.add(at + ": Each entry must be an object.");
            }
        }
    }

    private void issue(
            final Map<String, Object> entry,
            final String at,
            final List<Result.IssueAnalysis> issues) {
        only(entry, at, "id", "issue", "plan", "size", "estimate", "toCheck", "acceptance");
        if (entry.get("issue") instanceof String named && proposed.containsKey(named)) {
            faults.add(
                    at
                            + ".issue: "
                            + named
                            + " is a new issue, which its proposal holds whole: leave this entry"
                            + " out and give its plan, Acceptance and what is to be checked in the"
                            + " proposal's text.");
            return;
        }
        final String id = pointId(entry, at);
        final String issue = known(entry, at, "issue", context.issues());
        final String plan = text(entry.get("plan"), at + ".plan", 20_000, true);
        final String size = size(entry.get("size"), at + ".size");
        final Integer estimate = whole(entry.get("estimate"), at + ".estimate", 1, MOST_MINUTES);
        final List<String> toCheck = texts(entry.get("toCheck"), at + ".toCheck", 2_000);
        // An Acceptance left out is missing, which the planner tells apart from an empty one.
        final String acceptance =
                entry.containsKey("acceptance")
                        ? text(entry.get("acceptance"), at + ".acceptance", 20_000, true)
                        : null;
        if (id != null && issue != null && plan != null && size != null && estimate != null) {
            issues.add(
                    new Result.IssueAnalysis(id, issue, plan, size, estimate, toCheck, acceptance));
        }
    }

    private void finding(
            final Map<String, Object> entry, final String at, final List<Result.Finding> findings) {
        only(entry, at, "id", "kind", "issues", "text", "blocks");
        final String id = pointId(entry, at);
        final Result.FindingKind kind =
                kind(entry.get("kind"), at + ".kind", Result.FindingKind.values());
        final List<String> issues = issues(entry.get("issues"), at + ".issues");
        if (issues.isEmpty()) {
            faults.add(at + ".issues: A finding names the issues it is about" + orStory());
        }
        final String text = text(entry.get("text"), at + ".text", 4_000, true);
        final Object blocks = entry.get("blocks");
        if (!(blocks instanceof Boolean)) {
            faults.add(at + ".blocks: Whether it blocks must be true or false.");
        }
        if (id != null && kind != null && text != null && blocks instanceof Boolean block) {
            findings.add(new Result.Finding(id, kind, issues, text, block));
        }
    }

    private void proposal(
            final Map<String, Object> entry,
            final String at,
            final List<Result.Proposal> proposals) {
        final String id = pointId(entry, at);
        final Result.ProposalKind kind =
                kind(entry.get("kind"), at + ".kind", Result.ProposalKind.values());
        if (kind == null) {
            return;
        }
        final String text = text(entry.get("text"), at + ".text", 4_000, true);
        switch (kind) {
            case NEW_ISSUE -> {
                only(
                        entry,
                        at,
                        "id",
                        "kind",
                        "story",
                        "repository",
                        "title",
                        "text",
                        "size",
                        "estimate");
                final String story = known(entry, at, "story", context.stories());
                final String repository =
                        text(entry.get("repository"), at + ".repository", 200, false);
                final String title = text(entry.get("title"), at + ".title", 200, false);
                final String size = size(entry.get("size"), at + ".size");
                final Integer estimate =
                        whole(entry.get("estimate"), at + ".estimate", 1, MOST_MINUTES);
                if (id != null
                        && story != null
                        && repository != null
                        && title != null
                        && text != null
                        && size != null
                        && estimate != null) {
                    proposals.add(
                            new Result.Proposal(
                                    id,
                                    kind,
                                    null,
                                    story,
                                    repository,
                                    title,
                                    text,
                                    size,
                                    estimate,
                                    null));
                }
            }
            case SIZE -> {
                only(entry, at, "id", "kind", "issue", "size", "text");
                final String issue = known(entry, at, "issue", context.issues());
                final String size = size(entry.get("size"), at + ".size");
                if (id != null && issue != null && size != null && text != null) {
                    proposals.add(
                            new Result.Proposal(
                                    id, kind, issue, null, null, null, text, size, null, null));
                }
            }
            case ESTIMATE -> {
                only(entry, at, "id", "kind", "issue", "estimate", "text");
                final String issue = known(entry, at, "issue", context.issues());
                final Integer estimate =
                        whole(entry.get("estimate"), at + ".estimate", 1, MOST_MINUTES);
                if (id != null && issue != null && estimate != null && text != null) {
                    proposals.add(
                            new Result.Proposal(
                                    id, kind, issue, null, null, null, text, null, estimate, null));
                }
            }
            case BLOCKER_ADDED, BLOCKER_REMOVED -> {
                only(entry, at, "id", "kind", "issue", "blocker", "text");
                final String issue = known(entry, at, "issue", context.issues());
                final String blocker = known(entry, at, "blocker", context.issues());
                if (issue != null && issue.equals(blocker)) {
                    faults.add(at + ".blocker: An issue cannot wait on itself.");
                }
                if (id != null && issue != null && blocker != null && text != null) {
                    proposals.add(
                            new Result.Proposal(
                                    id, kind, issue, null, null, null, text, null, null, blocker));
                }
            }
        }
    }

    private void question(
            final Map<String, Object> entry,
            final String at,
            final Set<String> questionIds,
            final List<Result.Finding> findings,
            final List<Result.Question> questions) {
        only(entry, at, "id", "text", "example", "issues", "choices", "finding", "open");
        final String id = id(entry.get("id"), at + ".id", questionIds);
        final String text = text(entry.get("text"), at + ".text", 2_000, true);
        final String example = text(entry.get("example"), at + ".example", 2_000, true);
        final List<String> issues = issues(entry.get("issues"), at + ".issues");
        if (issues.isEmpty()) {
            faults.add(at + ".issues: A question is tied to one issue or several" + orStory());
        }
        final List<Result.Choice> choices = new ArrayList<>();
        final Object list = entry.get("choices");
        if (!(list instanceof List<?> values) || values.size() == 1 || values.size() > 9) {
            faults.add(at + ".choices: A question has two to nine choices, or none for a fact.");
        } else if (!values.isEmpty()) {
            final Set<String> choiceIds = new HashSet<>();
            for (int i = 0; i < values.size(); i++) {
                final String c = at + ".choices[" + i + "]";
                if (!(values.get(i) instanceof Map<?, ?> map)) {
                    faults.add(c + ": Each choice must be an object.");
                    continue;
                }
                final Map<String, Object> choice = members(map);
                only(choice, c, "id", "text", "line", "recommended");
                final String choiceId = id(choice.get("id"), c + ".id", choiceIds);
                final String words = text(choice.get("text"), c + ".text", 500, false);
                final String line = text(choice.get("line"), c + ".line", 500, false);
                final Object recommended = choice.getOrDefault("recommended", Boolean.FALSE);
                if (!(recommended instanceof Boolean)) {
                    faults.add(c + ".recommended: It must be true or false.");
                }
                if (choiceId != null && words != null && line != null) {
                    choices.add(
                            new Result.Choice(
                                    choiceId, words, line, Boolean.TRUE.equals(recommended)));
                }
            }
            if (choices.stream().filter(Result.Choice::recommended).count() != 1) {
                faults.add(at + ".choices: Exactly one choice is recommended.");
            }
        }
        // A question that carries a finding settles it once answered, so it names one that holds
        // the acceptance: a blocking SCOPE finding of the same result.
        final Object carried = entry.get("finding");
        if (carried != null
                && findings.stream()
                        .noneMatch(
                                finding ->
                                        finding.id().equals(carried)
                                                && finding.kind() == Result.FindingKind.SCOPE
                                                && finding.blocks())) {
            faults.add(at + ".finding: It must name a blocking SCOPE finding of this result.");
        }
        if (id != null && text != null && example != null) {
            questions.add(
                    new Result.Question(
                            id,
                            text,
                            example,
                            issues,
                            choices,
                            carried instanceof String finding ? finding : null,
                            open(entry.get("open"), at + ".open", issues, text, example)));
        }
    }

    /**
     * The entries of its issues' Open questions a question settles. The person sees no list of
     * them, so the question itself shows each.
     */
    private List<Result.Open> open(
            final @Nullable Object value,
            final String at,
            final List<String> issues,
            final String text,
            final String example) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            faults.add(at + ": It must be a list.");
            return List.of();
        }
        final List<Result.Open> open = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            final String each = at + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> map)) {
                faults.add(each + ": Each entry must be an object.");
                continue;
            }
            final Map<String, Object> entry = members(map);
            only(entry, each, "issue", "words");
            final Object issue = entry.get("issue");
            if (!(issue instanceof String id) || !issues.contains(id)) {
                faults.add(each + ".issue: It must name one of the question's issues.");
                continue;
            }
            final String words = text(entry.get("words"), each + ".words", 2_000, true);
            if (words == null) {
                continue;
            }
            if (Quote.plain(words).isEmpty()
                    || !Quote.holds(text, words) && !Quote.holds(example, words)) {
                faults.add(
                        each
                                + ".words: The question's text or example must quote them, so the"
                                + " person sees what the answer settles.");
                continue;
            }
            open.add(new Result.Open(id, words));
        }
        return open;
    }

    private void asked(
            final Map<String, Object> entry,
            final String at,
            final Set<String> questionIds,
            final List<Result.AgentQuestion> asked) {
        only(entry, at, "id", "to", "text");
        final String id = id(entry.get("id"), at + ".id", questionIds);
        final String to = known(entry, at, "to", context.agents());
        if (to == null) {
            faults.add(at + ".to: A question to the person belongs into questions.");
        }
        if (context.agent().equals(to)) {
            faults.add(at + ".to: An agent does not ask itself.");
        }
        final String text = text(entry.get("text"), at + ".text", 2_000, true);
        if (id != null && to != null && text != null) {
            asked.add(new Result.AgentQuestion(id, to, text));
        }
    }

    private void only(final Map<String, Object> entry, final String at, final String... names) {
        final Set<String> allowed = Set.of(names);
        for (final String name : entry.keySet()) {
            if (!allowed.contains(name)) {
                faults.add(
                        at + "." + name + ": The member " + name + " is not part of the format.");
            }
        }
    }

    private @Nullable String pointId(final Map<String, Object> entry, final String at) {
        return id(entry.get("id"), at + ".id", ids);
    }

    private @Nullable String id(
            final @Nullable Object value, final String at, final Set<String> taken) {
        if (!(value instanceof String id) || !ID.matcher(id).matches()) {
            faults.add(at + ": An id is 1 to 64 letters, digits, '.', '_' or '-'.");
            return null;
        }
        if (!taken.add(id)) {
            faults.add(at + ": The id " + id + " is given twice.");
            return null;
        }
        return id;
    }

    private @Nullable String known(
            final Map<String, Object> entry,
            final String at,
            final String name,
            final Set<String> known) {
        final Object value = entry.get(name);
        if (!(value instanceof String id) || !known.contains(id)) {
            final String what =
                    known == context.agents()
                            ? "agents"
                            : known == context.stories() ? "stories" : "issues";
            faults.add(at + "." + name + ": It must name one of the analysis's " + what + ".");
            return null;
        }
        return id;
    }

    private List<String> issues(final @Nullable Object value, final String at) {
        if (!(value instanceof List<?> list)) {
            faults.add(at + ": The issues must be a list.");
            return List.of();
        }
        final List<String> issues = new ArrayList<>();
        for (final Object issue : list) {
            final String named = issue instanceof String id ? proposed.getOrDefault(id, id) : "";
            if (context.issues().contains(named) || context.without().contains(named)) {
                if (!issues.contains(named)) {
                    issues.add(named);
                }
            } else {
                faults.add(at + ": Each entry must name one of the analysis's issues" + orStory());
            }
        }
        return issues;
    }

    /** What else may be named, where the analysis has a story without issues. */
    private String orStory() {
        return context.without().isEmpty()
                ? "."
                : ", or the story itself where it has no issue yet.";
    }

    private @Nullable String size(final @Nullable Object value, final String at) {
        if (!(value instanceof String size) || !SIZES.contains(size)) {
            faults.add(at + ": The size is one of " + String.join(", ", SIZES) + ".");
            return null;
        }
        return size;
    }

    private List<String> texts(final @Nullable Object value, final String at, final int most) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            faults.add(at + ": It must be a list of lines.");
            return List.of();
        }
        final List<String> texts = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            final String text = text(list.get(i), at + "[" + i + "]", most, false);
            if (text != null) {
                texts.add(text);
            }
        }
        return texts;
    }

    private @Nullable String text(
            final @Nullable Object value, final String at, final int most, final boolean lines) {
        if (!(value instanceof String text) || text.isBlank()) {
            faults.add(at + ": It must be a text that is not blank.");
            return null;
        }
        if (text.length() > most) {
            faults.add(at + ": It is longer than " + most + " characters.");
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (Character.isISOControl(c) && !(lines && (c == '\n' || c == '\t'))) {
                faults.add(at + ": It holds a control character.");
                return null;
            }
        }
        return text;
    }

    private @Nullable Integer whole(
            final @Nullable Object value, final String at, final int least, final int most) {
        if (value instanceof BigDecimal number
                && number.scale() > -10
                && number.precision() - number.scale() < 11) {
            try {
                final int whole = number.intValueExact();
                if (whole >= least && whole <= most) {
                    return whole;
                }
            } catch (final ArithmeticException notWhole) {
                // Said below.
            }
        }
        faults.add(at + ": It must be a whole number from " + least + " to " + most + ".");
        return null;
    }

    private <E extends Enum<E>> @Nullable E kind(
            final @Nullable Object value, final String at, final E[] kinds) {
        if (value instanceof String name) {
            for (final E kind : kinds) {
                if (kind.name().equals(name)) {
                    return kind;
                }
            }
        }
        final List<String> names = new ArrayList<>();
        for (final E kind : kinds) {
            names.add(kind.name());
        }
        faults.add(at + ": It is one of " + String.join(", ", names) + ".");
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> members(final Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
