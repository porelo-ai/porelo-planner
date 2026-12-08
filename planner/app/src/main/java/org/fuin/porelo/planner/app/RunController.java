package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers the run's bytes on the tasks' socket, for a task's signer to close its signature with;
 * over the person's socket the path is not there.
 */
@RestController
public class RunController {

    private final PlannerRun run;

    /**
     * Answers for the given run.
     *
     * @param run The planner's run.
     */
    public RunController(final PlannerRun run) {
        this.run = run;
    }

    /**
     * The run's 32 bytes.
     *
     * @param request The request, its socket marked.
     * @return The bytes over the tasks' socket, else not found with an empty body.
     */
    @GetMapping(path = AccessFilter.RUN_PATH, produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> run(final HttpServletRequest request) {
        if (PlannerSocket.of(request) != PlannerSocket.TASKS) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(run.bytes());
    }
}
