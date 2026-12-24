package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.contracts.planner.Attachment;
import org.fuin.porelo.contracts.planner.AttachmentLimits;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.issues.AttachmentLinks;
import org.jspecify.annotations.Nullable;

/** Maps what a board takes as attachments, and the attachments of its items' texts. */
final class AttachmentViews {

    private AttachmentViews() {}

    /** What the board takes, or null when its store takes no files. */
    static @Nullable AttachmentLimits limits(final Board board) {
        final org.fuin.porelo.planner.store.AttachmentLimits limits = board.takes().attachments();
        return limits == null
                ? null
                : new AttachmentLimits(
                        limits.attach().entrySet().stream()
                                .collect(
                                        java.util.stream.Collectors.toMap(
                                                java.util.Map.Entry::getKey,
                                                each ->
                                                        Math.min(
                                                                AttachmentUploads.MOST,
                                                                each.getValue()))),
                        Math.min(AttachmentUploads.MOST, limits.image()),
                        Math.min(AttachmentUploads.MOST, limits.file()),
                        limits.images(),
                        limits.removalNote());
    }

    /** The attachments an item's text links, none where the board's store takes no files. */
    static List<Attachment> of(final Board board, final String text) {
        final org.fuin.porelo.planner.store.AttachmentLimits limits = board.takes().attachments();
        return limits == null
                ? List.of()
                : AttachmentLinks.of(text, limits).stream()
                        .map(each -> attachment(limits, each))
                        .toList();
    }

    static Attachment attachment(
            final org.fuin.porelo.planner.store.AttachmentLimits limits,
            final AttachmentLinks.Attachment each) {
        final @Nullable String type = MediaTypes.of(each.name());
        return new Attachment(
                each.id(),
                each.name(),
                each.address(),
                each.image() || type != null && limits.images().contains(type),
                type,
                each.size(),
                each.inSection() ? "ATTACHMENTS" : "TEXT");
    }
}
