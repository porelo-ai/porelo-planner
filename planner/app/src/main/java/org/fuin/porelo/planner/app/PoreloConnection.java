package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Predicate;
import jdk.net.ExtendedSocketOptions;
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.ContractException;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.contracts.http.HttpClient;
import org.fuin.porelo.contracts.http.Limits;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;

/**
 * Calls porelod over its socket, one connection per call. Whatever keeps it from answering is said
 * as {@link TaskRecords.Unanswered}, never as an empty answer.
 */
final class PoreloConnection implements PoreloCalls {

    /** Porelo's directory within a runtime directory. */
    private static final String DIRECTORY = "porelo";

    /** The daemon's socket within that directory. */
    private static final String SOCKET = "porelod.sock";

    /** How long porelod may take to accept a connection, before the factor {@code services}. */
    private static final Duration CONNECT = Duration.ofSeconds(10);

    private final Path directory;

    private final PrivateFiles files;

    private final LimitFactors limits;

    /**
     * Calls the daemon whose socket lies under a runtime directory.
     *
     * @param runtimeDirectory the account's runtime directory
     * @param files the platform's private files
     * @param limits the planner's factors
     */
    PoreloConnection(
            final Path runtimeDirectory, final PrivateFiles files, final LimitFactors limits) {
        this.directory = runtimeDirectory.resolve(DIRECTORY);
        this.files = files;
        this.limits = limits;
    }

    @Override
    public <A extends WireRecord> A call(
            final ContractOperation operation, final Duration limit, final Ask<A> ask) {
        return ClientSpans.porelod(operation, step -> called(operation, limit, ask, step));
    }

    private <A extends WireRecord> A called(
            final ContractOperation operation,
            final Duration limit,
            final Ask<A> ask,
            final Traces.Step step) {
        try (CallPhases.Span under = CallPhases.begin(CallPhases.Part.PORELO);
                HttpClient porelod = connected()) {
            return ask.of(porelod, Limits.within(limits.services(limit)));
        } catch (final ContractException refused) {
            step.failed(ClientSpans.word(refused.error()));
            throw new Refusal(operation, refused);
        } catch (final IOException | RuntimeException ex) {
            throw ex instanceof TaskRecords.Unanswered told ? told : unreachable(operation, ex);
        }
    }

    @Override
    public <A extends WireRecord> void follow(
            final ContractOperation operation, final Follow<A> follow, final Predicate<A> reply) {
        final FirstAnswer first = new FirstAnswer(ClientSpans.following(operation));
        try (HttpClient porelod = connected()) {
            final A last =
                    follow.of(
                            porelod,
                            Limits.none(),
                            answered -> {
                                first.came();
                                return reply.test(answered.value());
                            });
            first.came();
            if (last != null) {
                reply.test(last);
            }
        } catch (final ContractException refused) {
            first.failed(ClientSpans.word(refused.error()));
            throw new Refusal(operation, refused);
        } catch (final IOException | RuntimeException ex) {
            first.failed(ex.getClass().getSimpleName());
            throw ex instanceof TaskRecords.Unanswered told ? told : unreachable(operation, ex);
        } finally {
            first.came();
        }
    }

    private HttpClient connected() throws IOException {
        // Never made here: a missing directory is a daemon that does not run.
        files.requireExistingDirectory(directory);
        final Path socket = directory.resolve(SOCKET);
        if (Files.isSymbolicLink(socket)) {
            throw new IllegalStateException("porelod's socket is a link");
        }
        return HttpClient.of(
                new HttpClient.Settings(socket, limits.services(CONNECT), this::ownPeer),
                ClientSpans.told());
    }

    /** Refuses a listener of another account, judged on the open connection. */
    private void ownPeer(final SocketChannel channel) {
        try {
            final var peer = channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user();
            if (!peer.equals(Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS))) {
                throw new IllegalStateException("porelod's socket is another account's");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("porelod's socket names no account", ex);
        }
    }

    private static TaskRecords.Unanswered unreachable(
            final ContractOperation operation, final Exception ex) {
        if (ex instanceof CallFailedException failed
                && failed.why() == CallFailedException.Why.UNREADABLE) {
            // The library names the places at fault, never what stood there.
            return new TaskRecords.Unanswered(
                    "porelod's answer to " + operation.call() + " is not taken: " + ex.getMessage(),
                    ex);
        }
        return new TaskRecords.Unanswered("porelod does not answer " + operation.call(), ex);
    }
}
