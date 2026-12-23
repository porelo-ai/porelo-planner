package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * What the tasks of a role get of one service or outside MCP server of the project, in the form the
 * project's file releases it by. What a pattern matches and what the project releases is Porelo's
 * to judge.
 *
 * @param server the service or outside MCP server
 * @param tools tools by their exact names
 * @param patterns patterns of tool names
 * @param access every tool the server gives this access, or null for none by access
 * @param resources the resources
 * @param prompts the prompts
 * @param sampling whether the server may ask the task's model for an answer
 */
public record ServerTools(
        String server,
        List<String> tools,
        List<String> patterns,
        @Nullable Access access,
        Names resources,
        Names prompts,
        boolean sampling) {

    /** The access a server gives an operation, in Porelo's words. */
    public enum Access {
        /** Operations that only read. */
        READ("read"),
        /** Operations that write, those that read among them. */
        WRITE("write");

        private final String word;

        Access(final String word) {
            this.word = word;
        }

        /**
         * Answers Porelo's word for the access.
         *
         * @return the word
         */
        public String word() {
            return word;
        }

        /**
         * Answers the access a word of the work rules names.
         *
         * @param word the word
         * @return the access, or empty for a word that names none
         */
        public static Optional<Access> of(final String word) {
            for (final Access access : values()) {
                if (access.word.equals(word)) {
                    return Optional.of(access);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * Resources or prompts, by name and by pattern.
     *
     * @param names the exact names
     * @param patterns the patterns
     */
    public record Names(List<String> names, List<String> patterns) {

        /** Neither a name nor a pattern. */
        public static final Names NONE = new Names(List.of(), List.of());

        /** Copies the lists. */
        public Names {
            names = List.copyOf(names);
            patterns = List.copyOf(patterns);
        }

        private boolean none() {
            return names.isEmpty() && patterns.isEmpty();
        }
    }

    /** Copies the lists and refuses a server without a name and one nothing is named of. */
    public ServerTools {
        tools = List.copyOf(tools);
        patterns = List.copyOf(patterns);
        if (server.isBlank()) {
            throw new IllegalArgumentException("a server without a name");
        }
        if (tools.isEmpty()
                && patterns.isEmpty()
                && access == null
                && resources.none()
                && prompts.none()
                && !sampling) {
            throw new IllegalArgumentException("nothing is named of " + server);
        }
    }
}
