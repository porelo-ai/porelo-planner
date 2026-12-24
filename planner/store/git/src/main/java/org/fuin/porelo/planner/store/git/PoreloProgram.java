package org.fuin.porelo.planner.store.git;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import org.fuin.porelo.planner.store.ScrubbedText;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's executable, as {@code PORELO_EXECUTABLE} names it, passed by the same check the login
 * the planner lends passes it by, for the planner's own reads of Porelo.
 */
public final class PoreloProgram {

    private PoreloProgram() {}

    /**
     * The checked executable.
     *
     * @param environment the planner's environment
     * @return its path, or null without the variable
     * @throws IllegalStateException when the check refuses it or cannot run, its words scrubbed
     */
    public static @Nullable Path of(final Map<String, String> environment) {
        return of(environment, PoreloExecutable.ofSystem());
    }

    static @Nullable Path of(final Map<String, String> environment, final PoreloExecutable check) {
        final String value = LentLogin.variable(environment);
        if (value == null) {
            return null;
        }
        try {
            return Path.of(check.checked(value));
        } catch (final IllegalStateException | IllegalArgumentException | UncheckedIOException e) {
            throw new IllegalStateException(
                    "Porelo's executable is refused: " + ScrubbedText.of(e.getMessage()), e);
        }
    }

    /**
     * Answers the executable the variable names, checked.
     *
     * @param environment the planner's environment
     * @return the executable's path
     * @throws IllegalStateException without the variable, or when the check refuses the program or
     *     cannot run, saying why in words free of secrets
     */
    public static Path checked(final Map<String, String> environment) {
        return checked(environment, PoreloExecutable.ofSystem());
    }

    /**
     * Answers the executable the variable names, checked by the check given.
     *
     * @param environment the planner's environment
     * @param check the check
     * @return the executable's path
     * @throws IllegalStateException without the variable, or when the check refuses the program or
     *     cannot run
     */
    static Path checked(final Map<String, String> environment, final PoreloExecutable check) {
        final Path program = of(environment, check);
        if (program == null) {
            throw new IllegalStateException(
                    LentLogin.VARIABLE + " is not set, so Porelo cannot be asked");
        }
        return program;
    }
}
