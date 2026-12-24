package org.fuin.porelo.planner.store;

import org.jspecify.annotations.Nullable;

/**
 * What the tracker said of an attachment it wrote into a file.
 *
 * @param name the file's name as the tracker gave it, unchecked, or null when it gave none
 * @param contentType the file's type as the tracker gave it, unchecked, or null when it gave none
 */
public record FetchedAttachment(@Nullable String name, @Nullable String contentType) {}
