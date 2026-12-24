package org.fuin.porelo.planner.store;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a project's tracker takes and serves as attachments, as its adapter declares it.
 *
 * @param attach the types a file may have to be attached, each with the most bytes of one
 * @param image the most bytes of an image fetched
 * @param file the most bytes of any other file fetched
 * @param images the types that are images
 * @param addresses the beginnings of the https addresses the tracker serves its attachments under
 * @param removalNote the tracker's words on what a removal leaves behind, or null for none
 */
public record AttachmentLimits(
        Map<String, Long> attach,
        long image,
        long file,
        List<String> images,
        List<String> addresses,
        @Nullable String removalNote) {

    /** Copies the lists. */
    public AttachmentLimits {
        attach = Map.copyOf(attach);
        images = List.copyOf(images);
        addresses = List.copyOf(addresses);
    }
}
