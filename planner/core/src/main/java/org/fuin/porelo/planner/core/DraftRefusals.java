package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.jspecify.annotations.Nullable;

/** The refusals that name a draft's open checks. */
final class DraftRefusals {

    private DraftRefusals() {}

    /**
     * Refuses the release of a draft while a check of it is open.
     *
     * @param project the project's name
     * @param checks the open checks, each with its kind, its issue, what it names and how it is
     *     settled
     * @return the refusal
     */
    static WorkRefusal draftNotReady(final String project, final List<DraftCheck.Check> checks) {
        final List<Map<String, Object>> named = new java.util.ArrayList<>();
        for (final DraftCheck.Check check : checks) {
            final Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("kind", check.kind().name());
            one.put("issue", check.issue());
            final @Nullable String names = check.names();
            if (names != null) {
                one.put("names", names);
            }
            one.put("settles", check.settles().stream().map(Enum::name).toList());
            named.add(java.util.Collections.unmodifiableMap(one));
        }
        return new WorkRefusal(
                "DraftNotReady",
                "The draft has "
                        + checks.size()
                        + " open check"
                        + (checks.size() == 1 ? "" : "s")
                        + "; settle "
                        + (checks.size() == 1 ? "it" : "each")
                        + " before the release.",
                Map.of("project", project, "checks", List.copyOf(named)));
    }
}
