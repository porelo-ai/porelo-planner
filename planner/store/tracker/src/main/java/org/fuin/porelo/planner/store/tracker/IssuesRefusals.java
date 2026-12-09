package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.util.Collection;
import java.util.List;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.ForgeAnswer;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.wire.adapter.FunctionNotSupported;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The store's refusal for a failure of a tracker reached through an adapter's issues service: what
 * the contract's errors mean to the person, in the store's own refusals, never with the lent token
 * in their words.
 */
public final class IssuesRefusals implements AccessRefusals {

    private static final Logger LOG = LoggerFactory.getLogger(IssuesRefusals.class);

    private final String instance;

    /**
     * Makes the refusals of one tracker instance.
     *
     * @param instance the instance's origin, as the credential names it
     */
    public IssuesRefusals(final URI instance) {
        this.instance = TokenSource.checkedOrigin(instance).toString();
    }

    @Override
    public StoreException refusal(
            final String repository,
            final RuntimeException failure,
            final Collection<String> tokens) {
        if (failure instanceof BoardWriter.AfterWriting after) {
            final RuntimeException cause = after.failure();
            if (cause instanceof StoreException.PartlySaved partly) {
                return partly;
            }
            final String words;
            final boolean accessGone =
                    cause instanceof StoreException.NoForgeAccess
                            || cause instanceof ForgeIssuesRefused refused
                                    && accessRefused(refused);
            if (accessGone) {
                words =
                        "The tracker refused the person's access after a part of the save was written";
            } else if (cause instanceof ForgeIssuesRefused refused
                    && refused.reason() == ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN) {
                words =
                        "A part of the save was written, and the tracker did not say whether the"
                                + " next was written";
            } else if (cause instanceof StoreException known) {
                words =
                        "A part of the save was written before: "
                                + Scrubbed.text(String.valueOf(known.getMessage()), tokens);
            } else {
                // Another failure's words are the adapter's or a library's, so none are shown.
                words = "A part of the save was written before a call failed";
            }
            final StoreException partly =
                    new StoreException.PartlySaved(repository, List.of(), words);
            if (accessGone) {
                // Marked as a refused credential, so the store drops the token it holds and the
                // next call asks for it anew.
                partly.answered(ForgeAnswer.of(401, null, List.of(), null, tokens));
            }
            return partly;
        }
        if (failure instanceof FunctionNotSupported unsupported) {
            return new StoreException.Unreadable(
                    repository,
                    "The tracker's adapter does not serve the function "
                            + Scrubbed.text(unsupported.function(), tokens));
        }
        if (failure instanceof BuildReaderException broken) {
            // Its words may name the adapter's path on this computer, so they go to the person's
            // own log alone, never into the answer; the cause's words with them.
            LOG.warn(
                    "The adapter for {} failed: {}{}",
                    instance,
                    Scrubbed.text(String.valueOf(broken.getMessage()), tokens),
                    broken.getCause() == null
                            ? ""
                            : "; "
                                    + Scrubbed.text(
                                            String.valueOf(broken.getCause().getMessage()),
                                            tokens));
            return new StoreException.Unreadable(
                    repository,
                    "The tracker's adapter could not be started or did not answer as its contract"
                            + " says; it may not be installed for this account");
        }
        if (!(failure instanceof ForgeIssuesRefused refused)) {
            return DEFAULT.refusal(repository, failure, tokens);
        }
        return switch (refused.reason()) {
            case WRITE_OUTCOME_UNKNOWN ->
                    new StoreException.PartlySaved(
                            repository,
                            List.of(),
                            "The save was sent, and the tracker did not say whether it was"
                                    + " written");
            case RATE_LIMITED ->
                    new StoreException.Unreachable(
                            repository,
                            (refused.retryAfterSeconds() > 0
                                            ? "the tracker limits how often it is asked; it may be asked"
                                                    + " again in "
                                                    + refused.retryAfterSeconds()
                                                    + " seconds"
                                            : "the tracker limits how often it is asked and did not say"
                                                    + " when it may be asked again")
                                    + (refused.detail() == null
                                            ? ""
                                            : "; the tracker said: " + refused.detail()),
                            java.time.Duration.ofSeconds(refused.retryAfterSeconds()));
            case UNREACHABLE ->
                    new StoreException.Unreachable(repository, "the tracker did not answer");
            case NO_SUCH_SCOPE ->
                    new StoreException.Unreadable(
                            repository,
                            "The tracker knows no such board, or the person's access may not see"
                                    + " it");
            case NO_SUCH_ISSUE ->
                    new StoreException.NotSavable(
                            repository,
                            "The tracker knows no such issue, or the person's access may not see"
                                    + " it");
            case CONFLICT ->
                    new StoreException.NotSavable(
                            repository, "The item changed at the tracker since it was read");
            case REFUSED ->
                    new StoreException.NotSavable(
                            repository,
                            "The tracker would not hold "
                                    + Scrubbed.text(String.valueOf(refused.field()), tokens));
            case CREDENTIAL_REFUSED, NO_ACCOUNT -> new StoreException.NoForgeAccess(instance, null);
        };
    }

    private static boolean accessRefused(final ForgeIssuesRefused refused) {
        return refused.reason() == ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED
                || refused.reason() == ForgeIssuesRefused.Reason.NO_ACCOUNT;
    }
}
