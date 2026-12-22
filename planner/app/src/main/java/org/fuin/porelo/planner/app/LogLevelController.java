package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.fuin.porelo.contracts.planner.Level;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/** The level of the planner's log, as the window's settings set it. */
@RestController
public class LogLevelController {

    private final LogLevel level;

    /**
     * Makes the controller.
     *
     * @param level the level in force
     */
    public LogLevelController(final LogLevel level) {
        this.level = level;
    }

    /**
     * Answers the level in force.
     *
     * @return the level
     */
    @GetMapping("/log/level")
    public Level get() {
        return new Level(
                java.util.Objects.requireNonNull(
                        org.fuin.porelo.contracts.planner.LogLevel.of(level.level())));
    }

    /**
     * Sets the level, at once and from the next start too.
     *
     * @param request the request, whose body is the level the person chose
     * @return the level now in force
     */
    @PutMapping(
            path = "/log/level",
            consumes = {SentBody.JSON, SentBody.JSON_OF_A_KIND})
    public Level put(final HttpServletRequest request) {
        final org.fuin.porelo.contracts.planner.LogLevel chosen =
                SentBody.judged(
                                request,
                                Level::readDraft,
                                () ->
                                        new Refusal(
                                                "InvalidLevel",
                                                HttpStatus.BAD_REQUEST,
                                                "The body is no level of ERROR, WARN, INFO and"
                                                        + " DEBUG.",
                                                Map.of()))
                        .level();
        return new Level(
                java.util.Objects.requireNonNull(
                        org.fuin.porelo.contracts.planner.LogLevel.of(
                                level.set(chosen == null ? null : chosen.text()))));
    }
}
