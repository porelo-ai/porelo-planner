package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.WireRecord;
import org.jspecify.annotations.Nullable;

/** Writes what the planner answers: a contract's record as it writes itself, alone or in a list. */
final class AnswerJson {

    private AnswerJson() {}

    /**
     * Writes a value as its answer carries it.
     *
     * @param value a record, or lists, maps and plain values holding records
     * @return its JSON
     */
    static String write(final @Nullable Object value) {
        return value instanceof WireRecord record ? record.toJson() : Json.write(document(value));
    }

    /**
     * Gives a value with each record in it as its JSON document.
     *
     * @param value a record, or lists, maps and plain values holding records
     * @return the same in maps, lists and plain values alone
     */
    static @Nullable Object document(final @Nullable Object value) {
        return switch (value) {
            case WireRecord record -> record.toDocument();
            case Map<?, ?> map -> {
                final Map<String, @Nullable Object> members = new LinkedHashMap<>();
                map.forEach((name, member) -> members.put(String.valueOf(name), document(member)));
                yield members;
            }
            case List<?> list -> {
                final List<@Nullable Object> entries = new ArrayList<>(list.size());
                list.forEach(entry -> entries.add(document(entry)));
                yield entries;
            }
            case null -> null;
            default -> value;
        };
    }
}
