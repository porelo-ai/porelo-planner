package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One split of a story of a running plan by the plan's assistant, noted in the record before the
 * first of its issues is saved, so a stop at any point leaves none made twice and none unknown. It
 * stands until each issue is known and the plan holds the split; what it answered is kept after
 * that for the same call sent again.
 *
 * @param id its own id, which the plan's events of it carry
 * @param plan the plan's id
 * @param story the story split
 * @param role the role of the task that asked for it
 * @param key the key that task was started under
 * @param reason the task's words why
 * @param seen the plan's revision the task saw
 * @param digest names the call, so the same one sent again is known
 * @param parts its new issues, in the order asked
 * @param revision the plan's revision that holds the split, or null while it holds none
 * @param done whether nothing of it is left to do
 */
public record StorySplit(
        String id,
        String plan,
        String story,
        String role,
        String key,
        String reason,
        long seen,
        String digest,
        List<Part> parts,
        @Nullable Long revision,
        boolean done) {

    /** Refuses a split of nothing and one that is done without the plan holding it. */
    public StorySplit {
        parts = List.copyOf(parts);
        if (parts.isEmpty() || seen < 1 || done && revision == null) {
            throw new IllegalArgumentException("a story's split fails its check");
        }
    }

    /**
     * One new issue of a split.
     *
     * @param group the id its save is made under, drawn once
     * @param title its title, empty once the split is done
     * @param mustBeTrue the paragraph its text opens with, empty once the split is done
     * @param repository the repository it is made in
     * @param minutes its estimate
     * @param issue its id, or null while it is not known to stand
     * @param refusal why it was not made, as the answer carries it, or null
     * @param placed whether nothing is left to do for the state it stands in
     */
    public record Part(
            String group,
            String title,
            String mustBeTrue,
            String repository,
            int minutes,
            @Nullable String issue,
            @Nullable String refusal,
            boolean placed) {

        /** Refuses one that is both made and refused, or placed without being made. */
        public Part {
            if (minutes < 1 || issue != null && refusal != null || issue == null && placed) {
                throw new IllegalArgumentException("a split's issue fails its check");
            }
        }

        /**
         * Whether it is known what became of the issue.
         *
         * @return whether it was made or refused
         */
        public boolean known() {
            return issue != null || refusal != null;
        }

        /**
         * This issue as made.
         *
         * @param made its id
         * @return the part
         */
        public Part made(final String made) {
            return new Part(group, title, mustBeTrue, repository, minutes, made, null, false);
        }

        /**
         * This issue as refused.
         *
         * @param why why, as the answer carries it
         * @return the part
         */
        public Part refused(final String why) {
            return new Part(group, title, mustBeTrue, repository, minutes, null, why, false);
        }

        /**
         * This issue in the state it stays in.
         *
         * @return the part
         */
        public Part settled() {
            return new Part(group, title, mustBeTrue, repository, minutes, issue, null, true);
        }

        private Part answered() {
            return new Part(group, "", "", repository, minutes, issue, refusal, placed);
        }
    }

    /**
     * This split with one issue changed.
     *
     * @param at the issue's place
     * @param part the issue
     * @return the split
     */
    public StorySplit with(final int at, final Part part) {
        final List<Part> changed = new java.util.ArrayList<>(parts);
        changed.set(at, part);
        return new StorySplit(
                id, plan, story, role, key, reason, seen, digest, changed, revision, done);
    }

    /**
     * This split as the plan holds it.
     *
     * @param held the plan's revision that holds it
     * @return the split
     */
    public StorySplit heldAt(final long held) {
        return new StorySplit(id, plan, story, role, key, reason, seen, digest, parts, held, done);
    }

    /**
     * This split with nothing left to do, without the texts of its issues, which the tracker keeps.
     *
     * @return the split
     */
    public StorySplit ended() {
        return new StorySplit(
                id,
                plan,
                story,
                role,
                key,
                reason,
                seen,
                digest,
                parts.stream().map(Part::answered).toList(),
                revision,
                true);
    }

    /**
     * The issues made.
     *
     * @return them, in the order asked
     */
    public List<Part> made() {
        return parts.stream().filter(part -> part.issue() != null).toList();
    }
}
