package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.ForgeAnswer;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.wire.adapter.FunctionNotSupported;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class IssuesRefusalsTest {

    private static final String TOKEN = "invented-token-0123456789";

    private final IssuesRefusals refusals = new IssuesRefusals(URI.create("https://github.com"));

    private StoreException refusal(final RuntimeException failure) {
        return refusals.refusal("example-project", failure, TOKEN);
    }

    // Harm: a token the tracker refused is shown as an unreachable tracker, so the window offers
    // no new token and the person waits for a tracker that answers.
    @ParameterizedTest
    @EnumSource(
            value = ForgeIssuesRefused.Reason.class,
            names = {"CREDENTIAL_REFUSED", "NO_ACCOUNT"})
    void aRefusedTokenIsNoAccessToTheTrackersInstance(final ForgeIssuesRefused.Reason reason) {
        assertThat(refusal(new ForgeIssuesRefused(reason)))
                .as("the instance's access is missing or refused")
                .isInstanceOfSatisfying(
                        StoreException.NoForgeAccess.class,
                        refused -> assertThat(refused.getMessage()).contains("https://github.com"));
    }

    // Harm: a save whose write the tracker may have made is shown as not made, so it is resent
    // and written twice.
    @Test
    void aWriteOfUnknownOutcomeIsAPartlySavedSave() {
        assertThat(refusal(new ForgeIssuesRefused(ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN)))
                .as("held as partly saved, never resent blindly")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly ->
                                assertThat(partly.getMessage())
                                        .contains("did not say whether it was written"));
    }

    // Harm: a failure after a part of the save was written is shown as a save not made at all.
    @Test
    void aFailureAfterWritingIsAPartlySavedSave() {
        assertThat(
                        refusal(
                                new BoardWriter.AfterWriting(
                                        new ForgeIssuesRefused(
                                                ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED))))
                .as("partly saved, naming the refused access")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly ->
                                assertThat(partly.getMessage())
                                        .contains("refused the person's access"));
    }

    // Harm: a rate limit is shown without when the tracker may be asked again, so the person
    // retries at once and is limited longer.
    @Test
    void aRateLimitSaysWhenTheTrackerMayBeAskedAgain() {
        assertThat(refusal(ForgeIssuesRefused.rateLimited(42)))
                .as("unreachable for now, with the wait")
                .isInstanceOfSatisfying(
                        StoreException.Unreachable.class,
                        unreachable -> assertThat(unreachable.getMessage()).contains("42 seconds"));
    }

    // Harm: the tracker's own words on its limit are swallowed, so the person cannot tell a
    // secondary limit, which needs fewer writes, from the hourly one, which needs only waiting.
    @Test
    void aRateLimitCarriesWhatTheTrackerSaidOfIt() {
        assertThat(
                        refusal(
                                        ForgeIssuesRefused.rateLimited(
                                                42, "You have exceeded a secondary rate limit"))
                                .getMessage())
                .as("the wait and the tracker's words")
                .contains("42 seconds")
                .contains("You have exceeded a secondary rate limit");
    }

    // Harm: a token refused after a part of the save was written stays held, so every later call
    // sends the refused token again and the window offers no new one.
    @Test
    void aTokenRefusedAfterWritingIsMarkedRefused() {
        for (final RuntimeException cause :
                new RuntimeException[] {
                    new ForgeIssuesRefused(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED),
                    new StoreException.NoForgeAccess("https://github.com", null)
                }) {
            assertThat(refusal(new BoardWriter.AfterWriting(cause)).answer())
                    .as("marked as a refused credential: " + cause.getClass().getSimpleName())
                    .map(ForgeAnswer::status)
                    .contains(401);
        }
        assertThat(
                        refusal(
                                        new BoardWriter.AfterWriting(
                                                new ForgeIssuesRefused(
                                                        ForgeIssuesRefused.Reason.UNREACHABLE)))
                                .answer())
                .as("another failure after writing drops no token")
                .isEmpty();
    }

    // Harm: a rate limit without a wait tells the person to ask again in 0 seconds.
    @Test
    void aRateLimitWithoutAWaitNamesNone() {
        assertThat(refusal(ForgeIssuesRefused.rateLimited(0)).getMessage())
                .doesNotContain("0 seconds")
                .contains("did not say when");
    }

    // Harm: the person reads the adapter's missing function twice over, or not at all.
    @Test
    void aFunctionTheAdapterLeavesOutIsNamedOnce() {
        assertThat(refusal(new FunctionNotSupported("board")))
                .isInstanceOfSatisfying(
                        StoreException.Unreadable.class,
                        unreadable ->
                                assertThat(unreadable.getMessage())
                                        .contains("does not serve the function board")
                                        .doesNotContain("does not serve the function The"));
    }

    // Harm: an adapter that cannot start is shown as a tracker that does not answer, and its
    // path on this computer reaches the window.
    @Test
    void anAdapterThatCannotStartIsUnreadableWithoutItsPath() {
        assertThat(
                        refusal(
                                new BuildReaderException(
                                        "The adapter /home/someone/.local/share/porelo/adapters/github/adapter"
                                                + " did not answer")))
                .isInstanceOfSatisfying(
                        StoreException.Unreadable.class,
                        unreadable ->
                                assertThat(unreadable.getMessage())
                                        .doesNotContain("/home/someone")
                                        .contains("adapter"));
    }

    // Harm: the lent token stands in a refusal's words, which reach the window and the log.
    @Test
    void noRefusalCarriesTheToken() {
        for (final ForgeIssuesRefused.Reason reason : ForgeIssuesRefused.Reason.values()) {
            final ForgeIssuesRefused failure =
                    switch (reason) {
                        case CONFLICT -> ForgeIssuesRefused.conflict("v-" + TOKEN);
                        case REFUSED -> ForgeIssuesRefused.refused("field " + TOKEN, null);
                        case RATE_LIMITED -> ForgeIssuesRefused.rateLimited(1);
                        default -> new ForgeIssuesRefused(reason);
                    };
            assertThat(refusal(failure).getMessage()).as(reason.name()).doesNotContain(TOKEN);
        }
    }
}
