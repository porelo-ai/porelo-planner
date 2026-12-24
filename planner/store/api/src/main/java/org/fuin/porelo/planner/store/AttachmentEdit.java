package org.fuin.porelo.planner.store;

/**
 * A change of one entry of the section Attachments of an item's text. Applied to a text that holds
 * it already it changes nothing, so a save sent again after a lost answer writes nothing twice.
 */
public sealed interface AttachmentEdit {

    /**
     * The file's address at the tracker.
     *
     * @return the address
     */
    String address();

    /**
     * The whole entry, which may take several lines.
     *
     * @return its lines, parted by line feeds, without an ending after the last
     */
    String entry();

    /**
     * Adds an entry at the section's end, making the section where the text has none; nothing
     * changes where the section holds the address already.
     *
     * @param address the address the tracker gave the uploaded file
     * @param entry the whole entry, which links the address
     */
    record Add(String address, String entry) implements AttachmentEdit {}

    /**
     * Takes out entries equal to the one given until the section holds as many as are to be left,
     * so of two equal entries one stays.
     *
     * @param address the address the entry links
     * @param entry the whole entry as the text was read
     * @param left how many equal entries the section holds after the removal
     */
    record Remove(String address, String entry, int left) implements AttachmentEdit {

        /**
         * Checks the count.
         *
         * @throws IllegalArgumentException for a count below zero
         */
        public Remove {
            if (left < 0) {
                throw new IllegalArgumentException("Fewer than no entries cannot be left");
            }
        }
    }
}
