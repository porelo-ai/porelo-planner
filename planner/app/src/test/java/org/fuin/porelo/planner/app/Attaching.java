package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.AttachmentLimits;

/** A small description with an operation that takes a file, and a tracker's limits for it. */
final class Attaching {

    /** The path of the operation, its item's {@code #} encoded. */
    static final String PATH = "/projects/alpha/items/porelo-store%237/attachments";

    /** The most bytes of an MP4 the limits take. */
    static final long MP4 = 25_000_000;

    /** The most bytes of a PNG the limits take. */
    static final long PNG = 10;

    /** A type declared with more bytes than any file may have. */
    static final long WEBM = 100_000_000;

    static final AttachmentLimits LIMITS =
            new AttachmentLimits(
                    Map.of(
                            "video/mp4",
                            MP4,
                            "image/png",
                            PNG,
                            "image/svg+xml",
                            PNG,
                            "Video/WebM",
                            WEBM),
                    PNG,
                    MP4,
                    List.of("image/png", "image/svg+xml"),
                    List.of("https://files.example.org/a/"),
                    null);

    private Attaching() {}

    /** The operations of the description. */
    static AgentOperations operations() {
        try {
            return AgentOperations.of(
                    new ObjectMapper()
                            .readTree(
                                    """
                                    {"paths": {
                                      "/projects/{project}/items/{item}/attachments": {"post":
                                        {"operationId": "attachFile", "x-mcp": true,
                                         "x-mcp-access": "write",
                                         "x-porelo-task": "false it sends a file out",
                                         "requestBody": {"content":
                                           {"application/octet-stream": {}}}}},
                                      "/projects/{project}/ideas": {"post":
                                        {"operationId": "createIdea", "x-mcp": "false the window",
                                         "requestBody": {"content": {"application/json": {}}}}}}}
                                    """));
        } catch (final JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
