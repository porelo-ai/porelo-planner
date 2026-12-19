package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.answers.Tracker;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Serves where a local project's stories and issues are kept, as {@code openapi/planner.yaml}
 * describes it: the body is read here, and {@link TrackerService} keeps the directory.
 */
@RestController
public class TrackerController {

    /** The largest body taken, in bytes. */
    static final int MOST_BODY = 8192;

    private static final Set<String> MEMBERS = Set.of("directory", "seen");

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
     * The body as the window sends it, read by hand so that a member missing, added or given twice
     * is refused.
     *
     * @param directory the directory, or null for the default
     * @param seen the versions the person saw; the call has no target
     */
    public record ItemsDirectoryRequest(@Nullable String directory, Basis seen) {}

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
        final ItemsDirectoryRequest body = body(name, request);
        final @Nullable Path chosen;
        try {
            chosen = service.checked(body.directory());
        } catch (final StoreException.ItemsDirectoryRefused refused) {
            throw refused(name, refused);
        }
        return BoardController.tracker(service.setItemsDirectory(name, chosen));
    }

    /** The body, or refused naming no directory. */
    private static ItemsDirectoryRequest body(final String name, final HttpServletRequest request) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request, MOST_BODY);
        } catch (final WorkRefusal invalid) {
            throw malformed(name);
        }
        if (!MEMBERS.equals(Set.copyOf(body.propertyNames()))) {
            throw malformed(name);
        }
        final Basis seen = TrackerRequests.seen(body.get("seen"));
        final JsonNode directory = body.get("directory");
        if (seen == null || !(directory.isNull() || directory.isString())) {
            throw malformed(name);
        }
        return new ItemsDirectoryRequest(directory.isNull() ? null : directory.asString(), seen);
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
