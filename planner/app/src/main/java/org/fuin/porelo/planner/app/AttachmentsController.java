package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.AttachmentRemoved;
import org.fuin.porelo.contracts.planner.AttachmentSaved;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Attaches a file to an issue or a story, answers one and takes one out of the text. */
@RestController
public class AttachmentsController {

    /** An item's version as the description takes it. */
    private static final Pattern VERSION = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    private final AttachmentsService attachments;

    private final TransferFolder transfers;

    /**
     * Makes the controller.
     *
     * @param attachments the attachments of the projects' items
     * @param transfers lends the file a fetch is written into
     */
    AttachmentsController(final AttachmentsService attachments, final TransferFolder transfers) {
        this.attachments = attachments;
        this.transfers = transfers;
    }

    /**
     * Attaches the file the call brought, which the access check has written to disk.
     *
     * @param project the project's name
     * @param item the issue's or story's id
     * @param name the file's name
     * @param version the version of the item the caller saw
     * @param request the call
     * @return the save and the attachment
     */
    @PostMapping("/projects/{project}/items/{item}/attachments")
    public AttachmentSaved attachFile(
            @PathVariable("project") final String project,
            @PathVariable("item") final String item,
            @RequestParam(name = "name", required = false) final @Nullable String name,
            @RequestParam(name = "version", required = false) final @Nullable String version,
            final HttpServletRequest request) {
        final String checked = BoardController.name(project);
        final String id = item(checked, item);
        final String seen = version(checked, version);
        final AttachedFile file = AttachedFile.of(request);
        if (file == null) {
            throw new IllegalStateException("A call to attach a file came without its file");
        }
        final AttachmentsService.Attached attached =
                attachments.attach(
                        checked, id, seen, name == null ? "" : name, file.type(), file.path());
        return new AttachmentSaved(
                attached.saved().revision(), attached.saved().versions(), attached.attachment());
    }

    /**
     * Answers an attached file as its bytes, always as a file to be saved and never as a page.
     *
     * @param project the project's name
     * @param item the issue's or story's id
     * @param attachment the attachment's id
     * @param response the answer
     * @throws IOException when the caller went away
     */
    @GetMapping("/projects/{project}/items/{item}/attachments/{attachment}")
    public void fetchAttachment(
            @PathVariable("project") final String project,
            @PathVariable("item") final String item,
            @PathVariable("attachment") final String attachment,
            final HttpServletResponse response)
            throws IOException {
        final String checked = BoardController.name(project);
        final String id = item(checked, item);
        try (TransferFolder.Transfer into = transfers.lend()) {
            final AttachmentsService.Fetched file =
                    attachments.fetch(checked, id, attachment, into.path());
            response.setContentType(file.contentType());
            response.setContentLengthLong(file.size());
            response.setHeader(
                    HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment()
                            .filename(file.name(), StandardCharsets.UTF_8)
                            .build()
                            .toString());
            response.setHeader(HttpHeaders.CONTENT_LOCATION, bare(file.address()));
            response.setHeader("X-Content-Type-Options", "nosniff");
            Files.copy(into.path(), response.getOutputStream());
        }
    }

    /**
     * Takes an attachment's line out of the item's text; the file stays at the tracker.
     *
     * @param project the project's name
     * @param item the issue's or story's id
     * @param attachment the attachment's id
     * @param version the version of the item the caller saw
     * @return the save
     */
    @DeleteMapping("/projects/{project}/items/{item}/attachments/{attachment}")
    public AttachmentRemoved removeAttachment(
            @PathVariable("project") final String project,
            @PathVariable("item") final String item,
            @PathVariable("attachment") final String attachment,
            @RequestParam(name = "version", required = false) final @Nullable String version) {
        final String checked = BoardController.name(project);
        final BoardService.Saved saved =
                attachments.remove(
                        checked, item(checked, item), attachment, version(checked, version));
        return new AttachmentRemoved(saved.revision(), saved.versions(), true);
    }

    /** An address without its query and fragment, which may carry a signature. */
    private static String bare(final String address) {
        return address.replaceFirst("[?#].*", "");
    }

    private static String item(final String project, final String item) {
        try {
            return Ids.isIssue(item) ? item : Ids.story(item);
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The item's id is invalid.", Map.of("project", project));
        }
    }

    private static String version(final String project, final @Nullable String version) {
        if (version == null || !VERSION.matcher(version).matches()) {
            throw Refusal.invalidName(
                    "The query names no version of the item.", Map.of("project", project));
        }
        return version;
    }
}
