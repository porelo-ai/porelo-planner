package org.fuin.porelo.planner.store.files;

/**
 * Refuses a folder on the way to the planner's own files that is not safe to use, naming it and,
 * where the account can mend it, how. No later start gets past it before the folder is mended.
 */
public final class UnsafeFolder extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /**
     * Refuses the folder.
     *
     * @param words which folder it is, what is wrong and what to do
     */
    public UnsafeFolder(final String words) {
        super(words);
    }
}
