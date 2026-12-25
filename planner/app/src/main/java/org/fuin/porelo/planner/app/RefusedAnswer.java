package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a batch's answer tells of a call that did not end as asked, though it was answered well: no
 * save of it is left that could tell so.
 *
 * @param partly whether something of an item stands; otherwise every item was refused unwritten
 * @param reason why, in the planner's fixed words
 * @param items the items that stand in part, or those the call would have written, each once
 */
record RefusedAnswer(boolean partly, String reason, List<String> items) {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Copies the items. */
    RefusedAnswer {
        items = List.copyOf(items);
    }

    /**
     * Reads a batch's answer.
     *
     * @param body the answer's body as kept
     * @return the refusal; empty for an answer of another form, or one with no item in part and one
     *     not refused
     */
    static Optional<RefusedAnswer> of(final String body) {
        final JsonNode answer;
        try {
            answer = JSON.readTree(body);
        } catch (final JacksonException unread) {
            return Optional.empty();
        }
        // A batch of moves names its items, any other batch its results.
        final boolean moves = answer.has("items");
        final JsonNode each = answer.path(moves ? "items" : "results");
        if (!each.isArray() || each.isEmpty()) {
            return Optional.empty();
        }
        final List<String> refused = new ArrayList<>();
        final List<String> partly = new ArrayList<>();
        boolean whole = true;
        for (final JsonNode one : each) {
            if (!"REFUSED".equals(one.path(moves ? "state" : "outcome").asString(""))) {
                whole = false;
                continue;
            }
            final String item = one.path(moves ? "id" : "item").asString("");
            final List<String> named =
                    "PartlySaved".equals(one.path("refusal").path("title").asString(""))
                            ? partly
                            : refused;
            if (!named.contains(item)) {
                named.add(item);
            }
        }
        if (!partly.isEmpty()) {
            partly.remove("");
            return Optional.of(new RefusedAnswer(true, HeldReasons.of("PartlySaved", ""), partly));
        }
        if (!whole) {
            return Optional.empty();
        }
        refused.remove("");
        final String name = each.get(0).path("refusal").path("title").asString("");
        final String first = each.get(0).path(moves ? "id" : "item").asString("");
        return Optional.of(new RefusedAnswer(false, reason(name, first), refused));
    }

    private static String reason(final String name, final String item) {
        return switch (name) {
            case "ItemChanged" -> HeldReasons.of("Changed", item);
            case "NoSuchIssue" -> HeldReasons.of(name, item);
            // The time went before the save's turn came.
            case "CallTimeSpent" -> HeldReasons.of("Busy", "");
            // The subject of a refusal of the store is no item, so it is left out.
            default ->
                    HeldReasons.WORDS.containsKey(name)
                            ? HeldReasons.of(name, "")
                            : HeldReasons.of("NotSavable", item);
        };
    }
}
