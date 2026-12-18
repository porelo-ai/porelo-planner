package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import org.fuin.porelo.planner.core.features.FeatureLocks;

/** Another planner in miniature: holds the homeserver until it is ended. */
final class FeatureHolderProcess {

    private FeatureHolderProcess() {}

    /**
     * Prints what became of the hold, then waits for its input to close.
     *
     * @param args the features' directory
     * @throws Exception when the input cannot be read
     */
    public static void main(final String[] args) throws Exception {
        System.out.println(
                new FileFeatureLocks(Path.of(args[0])).hold(FeatureLocks.Feature.MATRIX, "marker")
                                instanceof FeatureLocks.Held
                        ? "held"
                        : "not held");
        System.out.flush();
        System.in.readAllBytes();
    }
}
