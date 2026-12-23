package org.fuin.porelo.planner.store.issues;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.jspecify.annotations.Nullable;

/**
 * The table from the planner's five words for a priority to the options a store keeps them as. A
 * word without an option cannot be set there, and an option that stands for no word is read as no
 * priority.
 *
 * @param field the name of the tracker's field that holds the option
 * @param options the option of each word that has one, by the word; empty for a store that keeps no
 *     priority
 */
public record PriorityOptions(String field, Map<String, String> options) {

    /** A store that keeps no priority. */
    public static final PriorityOptions NONE = new PriorityOptions(Map.of());

    /** Each word standing for itself, for a store that keeps the planner's own words. */
    public static final PriorityOptions WORDS =
            new PriorityOptions(
                    Story.PRIORITIES.stream()
                            .collect(
                                    java.util.stream.Collectors.toMap(word -> word, word -> word)));

    /**
     * Orders the words, the highest first.
     *
     * @throws IllegalArgumentException for a word none of {@link Story#PRIORITIES}, or an option
     *     that stands for two words, which no read could tell apart
     */
    public PriorityOptions {
        if (!Story.PRIORITIES.containsAll(options.keySet())) {
            throw new IllegalArgumentException("A priority is none of " + Story.PRIORITIES);
        }
        if (new java.util.HashSet<>(options.values()).size() != options.size()) {
            throw new IllegalArgumentException("An option stands for one priority alone");
        }
        final Map<String, String> ordered = new LinkedHashMap<>();
        for (final String word : Story.PRIORITIES) {
            final String option = options.get(word);
            if (option != null) {
                ordered.put(word, option);
            }
        }
        options = Collections.unmodifiableMap(ordered);
    }

    /**
     * The table of a store that keeps the option in the field {@link FieldNames#PRIORITY}.
     *
     * @param options the option of each word that has one, by the word
     */
    public PriorityOptions(final Map<String, String> options) {
        this(FieldNames.PRIORITY, options);
    }

    /**
     * The words that have an option.
     *
     * @return the words, the highest first; none for a store that keeps no priority
     */
    public List<String> words() {
        return List.copyOf(options.keySet());
    }

    /**
     * Whether a word has an option.
     *
     * @param priority the planner's priority
     * @return true when the store can keep it
     */
    public boolean holds(final String priority) {
        return options.containsKey(priority);
    }

    /**
     * The planner's word for an option.
     *
     * @param option the option's name, or null for none
     * @return the planner's priority, or null for none or an option that stands for no word
     */
    public @Nullable String read(final @Nullable String option) {
        for (final Map.Entry<String, String> each : options.entrySet()) {
            if (each.getValue().equals(option)) {
                return each.getKey();
            }
        }
        return null;
    }

    /**
     * The option for a planner's priority.
     *
     * @param id the item the priority is for, named in a refusal
     * @param priority the planner's priority
     * @return the option's name
     * @throws StoreException.NotSavable for none or a word without an option
     */
    public String option(final String id, final @Nullable String priority) {
        final String option = priority == null ? null : options.get(priority);
        if (option == null) {
            throw new StoreException.NotSavable(
                    id,
                    Takes.ALL
                            .withPriorities(words())
                            .lacks(priority == null ? "" : priority)
                            .orElseThrow());
        }
        return option;
    }
}
