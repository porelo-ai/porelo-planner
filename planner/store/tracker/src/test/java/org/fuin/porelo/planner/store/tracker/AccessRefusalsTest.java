package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;

/** Which failures of a tracker's call the store tells as an unreachable tracker, and which not. */
class AccessRefusalsTest {

    /** A token's shape, made of parts so that no scan takes this file for one that leaked. */
    private static final String TOKEN = "ghp" + "_" + "abcdefghijklmnopqrstuvwxyz0123456789";

    private static RuntimeException refusal(final RuntimeException failure) {
        return AccessRefusals.DEFAULT.refusal("porelo-store", failure, List.of(TOKEN));
    }

    @Test
    void theTrackersOwnFailuresAreUnreachableInScrubbedWordsWithTheFailureAsTheirCause() {
        // Harm: a broken connection told as a fault of the planner, or its words handing the
        // window the token, or the failure dropped so the log cannot say what broke.
        for (final RuntimeException failure :
                List.of(
                        new TrackerException(new Failure.Unreachable("Cut off at " + TOKEN + ".")),
                        new BuildReaderException("The adapter broke off at " + TOKEN + "."),
                        new UncheckedIOException(
                                new IOException("The socket closed at " + TOKEN + ".")))) {
            final RuntimeException told = refusal(failure);

            assertThat(told)
                    .as("told for " + failure.getClass().getSimpleName())
                    .isInstanceOf(StoreException.Unreachable.class)
                    .hasCause(failure);
            assertThat(told.getMessage()).as("its words").doesNotContain(TOKEN);
        }
    }

    @Test
    void aFaultOfThePlannersOwnIsAnsweredAsItIs() {
        // Harm: a planner bug told as an unreachable tracker, so it reads as a network fault.
        final IllegalStateException fault = new IllegalStateException("A rule broke.");

        assertThat(refusal(fault)).as("told").isSameAs(fault);
    }

    @Test
    void aRefusalOfTheStoreStaysItself() {
        // Harm: a refusal the store gave turned into another kind on its way out.
        final StoreException.Busy busy = new StoreException.Busy("porelo-store");

        assertThat(refusal(busy)).as("told").isSameAs(busy);
    }
}
