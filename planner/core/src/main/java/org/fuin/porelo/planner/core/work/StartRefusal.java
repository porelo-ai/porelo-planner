package org.fuin.porelo.planner.core.work;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What Porelo refused a Start with, as the window reports it: Porelo's own name for the refusal,
 * its parameters and its words. The planner keeps every well-shaped name as given and judges none.
 *
 * @param name the refusal's name, 1 to 64 letters and digits
 * @param parameters the refusal's parameters, at most 16, each key 1 to 64 characters and each
 *     value at most 500
 * @param detail Porelo's words, at most 1000 characters, line breaks allowed
 */
public record StartRefusal(String name, Map<String, String> parameters, String detail) {
    /** Keeps the parameters in the order they were reported, immutable. */
    public StartRefusal {
        parameters = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }
}
