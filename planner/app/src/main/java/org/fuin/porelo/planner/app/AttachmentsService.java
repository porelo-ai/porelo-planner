package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.planner.Attachment;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.FetchedAttachment;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.AttachmentLinks;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Attaches files to an issue or a story, fetches them and takes them out. A file is only ever
 * fetched by an id looked up in the item's text, never from an address a caller names.
 */
@Service
public class AttachmentsService {

    /** Stands for the part of an address a tracker makes up, about as long as one. */
    private static final String ANY_FILE = "x".repeat(36);

    private final BoardProjects projects;

    private final BoardService edits;

    /**
     * Makes the service.
     *
     * @param projects the projects served
     * @param edits writes the line into the item's text
     */
    public AttachmentsService(final BoardProjects projects, final BoardService edits) {
        this.projects = projects;
        this.edits = edits;
    }

    /** A file attached: the save, and the attachment as the item holds it now. */
    record Attached(BoardService.Saved saved, Attachment attachment) {}

    /** A file fetched into the path given, with what its answer's headers say of it. */
    record Fetched(String name, String contentType, String address, long size) {}

    /** An item's text and what kind of item it is. */
    private record Item(String id, TextEdit.Kind kind, String text) {}

    /**
     * Uploads a file and adds its line to the item's text.
     *
     * @param project the project's checked name
     * @param id the issue's or story's id
     * @param version the version of the item the caller saw
     * @param name the file's name
     * @param type the file's type, one the tracker takes
     * @param file the file
     * @return the save and the attachment
     */
    Attached attach(
            final String project,
            final String id,
            final String version,
            final String name,
            final String type,
            final Path file) {
        if (name.startsWith(".")
                || name.getBytes(StandardCharsets.UTF_8).length > 255
                || !AttachmentLinks.cleanName(name).equals(name)) {
            throw refused("name", "The file's name is not taken.");
        }
        final BoardProjects.Given given = projects.given(project);
        final PlanningStore store = given.store();
        final AttachmentLimits limits = limits(project, store);
        final Board board = store.board();
        final Item item = item(board, id);
        final Basis seen = store.followed(new Basis(Map.of(id, new Version(version))));
        Edits.unchanged(board, seen, Set.of(id));
        // A text that can take no entry is refused before a file lies at the tracker for nobody.
        try {
            BodySections.edited(
                    id,
                    item.text(),
                    TextEdit.of(
                            item.kind(),
                            AttachmentLinks.add(
                                    limits,
                                    limits.addresses().getFirst() + ANY_FILE,
                                    name,
                                    type,
                                    size(file))),
                    board.takes().mostText());
        } catch (final TextEdit.Refused refused) {
            throw Edits.refused(refused, "");
        }
        final String address;
        try {
            address = offered(project, () -> store.upload(id, file, name, type));
        } catch (final StoreException.NotSavable refusal) {
            throw refusedByTracker(refusal);
        }
        RefusalAnswers.uploaded(address);
        final TextEdit edit =
                TextEdit.of(
                        item.kind(), AttachmentLinks.add(limits, address, name, type, size(file)));
        // The line holds a file's name and address, no words of a text to be confirmed.
        final BoardService.Saved saved = edits.setText(given, project, id, seen, edit, true);
        final AttachmentLinks.Attachment held =
                AttachmentLinks.of(item(saved.board(), id).text(), limits).stream()
                        .filter(each -> each.inSection() && each.address().equals(address))
                        .reduce((first, last) -> last)
                        .orElseThrow(
                                () ->
                                        new StoreException.Unreachable(
                                                project,
                                                "The file is attached, but the item could not be"
                                                        + " read back."));
        return new Attached(saved, AttachmentViews.attachment(limits, held));
    }

    /**
     * Fetches an item's attachment into a file.
     *
     * @param project the project's checked name
     * @param id the issue's or story's id
     * @param attachment the attachment's id
     * @param into the file to make, which must not exist
     * @return what its answer says of it
     */
    Fetched fetch(final String project, final String id, final String attachment, final Path into) {
        final PlanningStore store = projects.store(project);
        final AttachmentLimits limits = limits(project, store);
        final AttachmentLinks.Attachment held = held(limits, item(store.board(), id), attachment);
        final @Nullable FetchedAttachment fetched;
        try {
            fetched = offered(project, () -> store.fetch(id, held.address(), into));
        } catch (final StoreException.NotSavable refusal) {
            throw refusedByTracker(refusal);
        }
        if (fetched == null) {
            throw missing(id, attachment);
        }
        final String said = fetched.contentType();
        final String type = said != null && MediaTypes.plain(said) ? said : MediaTypes.BYTES;
        final long size = size(into);
        final boolean image = limits.images().contains(type);
        final long most = Math.min(AttachmentUploads.MOST, image ? limits.image() : limits.file());
        if (size > most) {
            throw new Refusal(
                    "AttachmentTooLarge",
                    HttpStatus.CONTENT_TOO_LARGE,
                    "The file has " + size + " bytes; at most " + most + " are answered.",
                    Map.of("contentType", type, "limit", most));
        }
        final String name = fetched.name();
        return new Fetched(
                AttachmentLinks.cleanName(name == null || name.isBlank() ? held.name() : name),
                type,
                held.address(),
                size);
    }

    /**
     * Takes an attachment's line out of the item's text.
     *
     * @param project the project's checked name
     * @param id the issue's or story's id
     * @param attachment the attachment's id
     * @param version the version of the item the caller saw
     * @return the save
     */
    BoardService.Saved remove(
            final String project, final String id, final String attachment, final String version) {
        final BoardProjects.Given given = projects.given(project);
        final AttachmentLimits limits = limits(project, given.store());
        final Board board = given.store().board();
        final Item item = item(board, id);
        final Basis seen = given.store().followed(new Basis(Map.of(id, new Version(version))));
        // An id holds for one version of the text, so an old one is told as that, not as missing.
        Edits.unchanged(board, seen, Set.of(id));
        final List<AttachmentLinks.Attachment> listed = AttachmentLinks.of(item.text(), limits);
        final AttachmentLinks.Attachment held = held(limits, item, attachment);
        if (!held.inSection()) {
            throw new Refusal(
                    "AttachmentInText",
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "The file is linked in the item's own words; edit the text to take it out.",
                    Map.of("item", id, "attachment", attachment));
        }
        return edits.setText(
                given,
                project,
                id,
                seen,
                TextEdit.of(item.kind(), AttachmentLinks.remove(listed, held)),
                true);
    }

    private static AttachmentLinks.Attachment held(
            final AttachmentLimits limits, final Item item, final String attachment) {
        return AttachmentLinks.of(item.text(), limits).stream()
                .filter(each -> each.id().equals(attachment))
                .findFirst()
                .orElseThrow(() -> missing(item.id(), attachment));
    }

    private static Item item(final Board board, final String id) {
        return board.issue(id)
                .map(issue -> new Item(id, TextEdit.Kind.ISSUE, issue.text()))
                .or(
                        () ->
                                board.story(id)
                                        .map(
                                                story ->
                                                        new Item(
                                                                id,
                                                                TextEdit.Kind.STORY,
                                                                story.description())))
                .orElseThrow(() -> new StoreException.NoSuchIssue(id));
    }

    private static AttachmentLimits limits(final String project, final PlanningStore store) {
        return store.attachmentLimits().orElseThrow(() -> notOffered(project));
    }

    private static <T extends @Nullable Object> T offered(
            final String project, final Supplier<T> call) {
        try {
            return call.get();
        } catch (final UnsupportedOperationException none) {
            throw notOffered(project);
        }
    }

    private static Refusal notOffered(final String project) {
        return new Refusal(
                "NotOffered",
                HttpStatus.NOT_IMPLEMENTED,
                "This project takes no attachments.",
                Map.of("project", project));
    }

    private static Refusal missing(final String item, final String attachment) {
        return new Refusal(
                "NoSuchAttachment",
                HttpStatus.NOT_FOUND,
                "The item holds no such attachment.",
                Map.of("item", item, "attachment", attachment));
    }

    /** The tracker's own refusal of a file, in its words. */
    private static Refusal refusedByTracker(final StoreException.NotSavable refusal) {
        return refused("tracker", BoardController.bounded(String.valueOf(refusal.getMessage())));
    }

    private static Refusal refused(final String reason, final String words) {
        return new Refusal(
                "AttachmentRefused",
                HttpStatus.UNPROCESSABLE_CONTENT,
                words,
                Map.of("reason", reason));
    }

    private static long size(final Path file) {
        try {
            return Files.size(file);
        } catch (final IOException unread) {
            throw new UncheckedIOException("A file in transfer cannot be read", unread);
        }
    }
}
