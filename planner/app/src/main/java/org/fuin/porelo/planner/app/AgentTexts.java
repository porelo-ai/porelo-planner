package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.ReportTaking;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads what a task's agent wrote, an idea or a stage's result: no request, so each fault is
 * collected and told to the agent by its field, and nothing written is repeated.
 */
final class AgentTexts {

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();

    private AgentTexts() {}

    private static final String NO_IDEA = "The report's text is no idea.";

    /**
     * Reads the text of a task's idea report strictly: one JSON object in the idea format, read as
     * {@link #idea(JsonNode, List)} reads it; a refusal names the field, never repeats the text.
     *
     * @param text the report's text, checked as a report's text before
     * @return the idea and the faults of its shape
     * @throws WorkRefusal {@code IdeaRefused} for a text that is no JSON object
     */
    static ReportTaking.Read ideaText(final String text) {
        final JsonNode idea;
        try {
            idea = object(text);
        } catch (final WorkRefusal invalid) {
            throw noIdea("text: The text must be one JSON object in the idea format.");
        }
        final List<String> shape = new ArrayList<>();
        final NewIdeas.Idea read = idea(idea, shape);
        return new ReportTaking.Read(read, shape);
    }

    /**
     * Reads the bytes of a stage's result file Porelo handed as a hand-in, strictly: one JSON
     * object, a member of the wrong type arriving as an empty text or zero and a member the format
     * does not name as a fault of its shape, so the core names every fault by its field and nothing
     * handed is repeated. Bytes that are no JSON object are a missing result, unreadable.
     *
     * @param bytes the file's bytes
     * @return the hand-in
     */
    static HandedResults.HandIn resultFromBytes(final byte[] bytes) {
        final JsonNode body;
        try {
            body = object(bytes);
        } catch (final WorkRefusal invalid) {
            return new HandedResults.HandIn(null, ResultTaking.UNREADABLE, List.of());
        }
        final List<String> shape = new ArrayList<>();
        final HandedResults.File file = resultFile(body, shape);
        return new HandedResults.HandIn(file, null, shape);
    }

    private static HandedResults.File resultFile(final JsonNode result, final List<String> shape) {
        if (!Set.of("format", "kind", "issues").containsAll(result.propertyNames())) {
            shape.add("result: It holds a member the result format does not name.");
        }
        List<HandedResults.@Nullable Entry> entries = null;
        final JsonNode items = result.get("issues");
        if (items != null && items.isArray()) {
            entries = new ArrayList<>();
            for (final JsonNode item : items) {
                entries.add(
                        item.isObject()
                                ? resultEntry(item, "issues[" + entries.size() + "]", shape)
                                : null);
            }
        }
        return new HandedResults.File(anyText(result, "format"), anyText(result, "kind"), entries);
    }

    private static HandedResults.Entry resultEntry(
            final JsonNode item, final String at, final List<String> shape) {
        // A story's analysis and estimate are analyses of the analysis module: their members are
        // no part of a readiness check's result, so they are refused as any unknown member is.
        if (!Set.of("id", "ready", "lacks", "why").containsAll(item.propertyNames())) {
            shape.add(at + ": It holds a member the result format does not name.");
        }
        final JsonNode ready = item.get("ready");
        if (ready != null && !ready.isBoolean()) {
            // Said once here: the entry is taken as not ready, so the check names no second fault
            // of ready; the shape fault refuses the result.
            shape.add(at + ".ready: It must be true or false.");
        }
        return new HandedResults.Entry(
                anyText(item, "id"),
                ready == null ? null : ready.isBoolean() ? ready.asBoolean() : Boolean.FALSE,
                lines(item, "lacks", at, shape),
                anyText(item, "why"));
    }

    /** A text member as sent, an empty text for any other value, or null when absent. */
    private static @Nullable String anyText(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        if (value == null) {
            return null;
        }
        return value.isString() ? value.asString() : "";
    }

    /** A list of texts, each other value an empty text, or null when absent. */
    private static @Nullable List<String> lines(
            final JsonNode node, final String name, final String at, final List<String> shape) {
        final JsonNode value = node.get(name);
        if (value == null) {
            return null;
        }
        if (!value.isArray()) {
            shape.add(at + "." + name + ": It must be a list of one-line texts.");
            return List.of();
        }
        final List<String> lines = new ArrayList<>();
        value.forEach(item -> lines.add(item.isString() ? item.asString() : ""));
        return lines;
    }

    private static WorkRefusal noIdea(final String fault) {
        return WorkRefusal.ideaRefused(NO_IDEA, List.of(fault), null);
    }

    /**
     * Reads an idea's story object as {@link #idea(JsonNode, List)} reads it.
     *
     * @param story the story's member, of any type
     * @param shape takes the faults of the story's shape, each by its field
     * @return the story, or null when the member is no object
     */
    private static NewIdeas.@Nullable Story story(final JsonNode story, final List<String> shape) {
        if (!story.isObject()) {
            return null;
        }
        known(story, Set.of("title", "gain", "test", "priority"), "story", shape);
        return new NewIdeas.Story(
                textOrNull(story, "title"),
                textOrNull(story, "gain"),
                textOrNull(story, "test"),
                textOrNull(story, "priority"));
    }

    /**
     * Reads an idea object: a member of the wrong type arrives as null or an empty text, and a
     * member the idea format does not name as a fault of its shape, so the core names every fault
     * by its field and nothing sent is repeated.
     *
     * @param idea the idea object
     * @param shape takes the faults of the idea's shape, each by its field
     * @return the idea
     */
    private static NewIdeas.Idea idea(final JsonNode idea, final List<String> shape) {
        known(idea, Set.of("story", "issues"), "idea", shape);
        final NewIdeas.Story readStory = story(idea.path("story"), shape);
        final List<NewIdeas.@Nullable Issue> issues = new ArrayList<>();
        final JsonNode items = idea.path("issues");
        if (items.isArray()) {
            for (final JsonNode item : items) {
                if (!item.isObject()) {
                    issues.add(null);
                    continue;
                }
                known(
                        item,
                        Set.of("repository", "title", "mustBeTrue", "size", "worker"),
                        "issues[" + issues.size() + "]",
                        shape);
                final JsonNode size = item.get("size");
                issues.add(
                        new NewIdeas.Issue(
                                textOrNull(item, "repository"),
                                textOrNull(item, "title"),
                                textOrNull(item, "mustBeTrue"),
                                size == null ? null : size.isString() ? size.asString() : "",
                                textOrNull(item, "worker")));
            }
        }
        return new NewIdeas.Idea(readStory, issues);
    }

    // A member's name was sent, so the fault names only where it stands.
    private static void known(
            final JsonNode node,
            final Set<String> names,
            final String field,
            final List<String> shape) {
        if (!names.containsAll(node.propertyNames())) {
            shape.add(field + ": It holds a member the idea format does not name.");
        }
    }

    private static @Nullable String textOrNull(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        return value != null && value.isString() ? value.asString() : null;
    }

    private static JsonNode object(final String text) {
        try {
            return checked(JSON.readTree(text));
        } catch (final JacksonException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    private static JsonNode object(final byte[] bytes) {
        try {
            return checked(JSON.readTree(bytes));
        } catch (final JacksonException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    private static JsonNode checked(final @Nullable JsonNode body) {
        if (body == null || !body.isObject()) {
            throw WorkRefusal.invalidSettings();
        }
        return body;
    }
}
