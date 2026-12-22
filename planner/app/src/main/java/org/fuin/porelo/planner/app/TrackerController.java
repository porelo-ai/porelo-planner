package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.fuin.porelo.contracts.planner.ItemsDirectoryRequest;
import org.fuin.porelo.contracts.planner.Tracker;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves where a local project's stories and issues are kept, as the contract describes it: the
 * body is read here, and {@link TrackerService} keeps the directory.
 */
@RestController
public class TrackerController {

    /** The largest body taken, in bytes. */
    static final int MOST_BODY = 8192;

    /** Why a body is refused, in the fixed words the description gives. */
    static final String BODY_REFUSED =
            "The body is not one JSON object of at most "
                    + MOST_BODY
                    + " bytes with exactly the members directory and seen.";

    private final TrackerService service;

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param directories the directories the person chose, by project
     */
    public TrackerController(final BoardProjects projects, final ItemsDirectories directories) {
        this(new TrackerService(projects, directories));
    }

    /**
     * Makes the controller.
     *
     * @param service where a local project's stories and issues are kept
     */
    @Autowired
    public TrackerController(final TrackerService service) {
        this.service = service;
    }

    /**
     * Keeps the directory a local project's stories and issues are kept in, or the default again,
     * and opens the project's store on it; nothing is kept on a refusal, and the directory in use
     * chosen again changes nothing.
     *
     * @param project the project's name
     * @param request the request, whose body is the directory and the versions seen
     * @return where the project's stories and issues are kept now
     */
    @PutMapping("/projects/{project}/tracker/items")
    public Tracker setItemsDirectory(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        service.keepsItemsDirectory(name);
        final @Nullable String directory = directory(name, request);
        final @Nullable Path chosen;
        try {
            chosen = service.checked(directory);
        } catch (final StoreException.ItemsDirectoryRefused refused) {
            throw refused(name, refused);
        }
        return BoardController.tracker(service.setItemsDirectory(name, chosen));
    }

    /**
     * The directory the body names, null for the default; refused naming no directory. The versions
     * seen are checked alone, since the call has no target.
     */
    private static @Nullable String directory(final String name, final HttpServletRequest request) {
        final SentBody.Draft<ItemsDirectoryRequest.Draft> body;
        try {
            body = SentBody.of(request, MOST_BODY).as(ItemsDirectoryRequest::readDraft);
        } catch (final WorkRefusal invalid) {
            throw malformed(name);
        }
        if (!body.faults().isEmpty()
                || body.unknown("")
                || TrackerRequests.seen(body.read().seen()) == null) {
            throw malformed(name);
        }
        return body.read().directory();
    }

    private static Refusal malformed(final String name) {
        return new Refusal(
                "ItemsDirectoryRefused",
                HttpStatus.BAD_REQUEST,
                BODY_REFUSED,
                Map.of("project", name));
    }

    private static Refusal refused(
            final String name, final StoreException.ItemsDirectoryRefused refused) {
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("project", name);
        parameters.putAll(Problems.itemsDirectory(refused));
        return new Refusal(
                "ItemsDirectoryRefused",
                HttpStatus.BAD_REQUEST,
                String.valueOf(refused.getMessage()),
                parameters);
    }
}
