package org.fuin.porelo.planner.core.query;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The views a query can read, in their registered order. */
public final class Catalog {

    private final Map<String, View> views;

    private Catalog(final Map<String, View> views) {
        this.views = views;
    }

    /**
     * Registers views.
     *
     * @param views the views, each name once
     * @return the catalog
     */
    public static Catalog of(final List<View> views) {
        final Map<String, View> byName = new LinkedHashMap<>();
        for (final View view : views) {
            if (byName.put(view.name(), view) != null) {
                throw new IllegalArgumentException("A view name stands once in a catalog.");
            }
        }
        return new Catalog(byName);
    }

    /** Answers the views in their registered order. */
    public List<View> views() {
        return List.copyOf(views.values());
    }

    /** Answers the view of that name, if any; the name is case-sensitive. */
    public Optional<View> view(final String name) {
        return Optional.ofNullable(views.get(name));
    }
}
