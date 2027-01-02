package org.fuin.porelo.planner.analysis;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The one seam through which a plan adds its order to an analysis. Without one an analysis has no
 * order and no release gate.
 */
public interface Extension {

    /** The value a member's JSON null is handed as, since a map or list cannot hold Java's null. */
    Object JSON_NULL = Json.NULL;

    /**
     * The key the analysis's journal names this extension by, so a restart finds it again.
     *
     * @return the key
     */
    String key();

    /**
     * The name of the analysis's chat, which the plan keeps.
     *
     * @return the chat's name
     */
    String chat();

    /**
     * What the analysis's revisions are of, as each revision's notice to the agents names it.
     *
     * @return the noun, such as "plan"
     */
    String noun();

    /**
     * The files given to every agent besides the analysis's own, by their names.
     *
     * @return the files
     */
    Map<String, String> given();

    /**
     * The top-level result members this extension reads; the strict reader hands them to it alone.
     *
     * @return the members' names
     */
    Set<String> members();

    /**
     * Checks a member the extension reads.
     *
     * @param agent the agent that gave it, as the analysis recorded it when it was made
     * @param member the member's name
     * @param value its JSON value: a map, list, string, {@link java.math.BigDecimal}, boolean or
     *     {@link #JSON_NULL}
     * @return the faults, each starting with the member it names; empty when it is sound
     */
    List<String> check(Agent agent, String member, Object value);

    /**
     * Applies the proposals of a member the extension reads, without an answer of the person. A
     * stop may hand the same analysis's revision again after a restart: the extension then writes
     * nothing it wrote for it already, and answers the same lines.
     *
     * @param analysis the analysis's id
     * @param revision the analysis's revision the result was given to, which this application forms
     *     the next one after
     * @param agent the agent that gave it, as the analysis recorded it when it was made
     * @param member the member's name
     * @param value its JSON value, checked
     * @return what became of it
     */
    Applied apply(String analysis, int revision, Agent agent, String member, Object value);

    /**
     * What became of a member's proposals.
     *
     * @param lines one line per change applied; empty when nothing changed. Changes form a revision
     *     that stays out of the change list and blocks nothing.
     * @param faults why the proposals cannot be applied, each starting with the member it names;
     *     the result is then refused. Empty when they were applied or nothing was to change.
     */
    record Applied(List<String> lines, List<String> faults) {

        /** Nothing was to change. */
        public static final Applied NOTHING = new Applied(List.of(), List.of());

        /** Keeps its lists as they are. */
        public Applied {
            lines = List.copyOf(lines);
            faults = List.copyOf(faults);
        }
    }

    /**
     * The blockers this extension holds beside the board's, which an accepted blocker must not
     * close a circle with.
     *
     * @return each issue's blockers, by the issue's id
     */
    Map<String, List<String>> blockers();
}
