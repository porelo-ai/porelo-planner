package org.fuin.porelo.planner.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Holds a long measurement between two runs while a file exists. */
final class RunHold {

    /** Lets a moment pass before the file is looked at again. */
    @FunctionalInterface
    interface Pause {

        /** Waits the moment. */
        void pass() throws InterruptedException;
    }

    private RunHold() {}

    /**
     * Waits while the file exists, and returns at once where it does not.
     *
     * @param file the file
     * @param pause waits between two looks
     * @param told takes one line when the wait begins, and none without a wait
     */
    static void await(final Path file, final Pause pause, final Consumer<String> told)
            throws InterruptedException {
        if (!Files.exists(file)) {
            return;
        }
        told.accept("Held until " + file + " is gone");
        while (Files.exists(file)) {
            pause.pass();
        }
    }
}
