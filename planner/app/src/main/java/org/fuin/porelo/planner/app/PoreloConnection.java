package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import jdk.net.ExtendedSocketOptions;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkClient;
import org.fuin.porelo.wire.varlink.VarlinkException;

/**
 * Calls porelod over its Varlink socket, one connection per call. Whatever keeps it from answering
 * is said as {@link TaskRecords.Unanswered}, never as an empty answer.
 */
final class PoreloConnection implements PoreloCalls {

    /** Porelo's directory within a runtime directory. */
    private static final String DIRECTORY = "porelo";

    /** The daemon's socket within that directory. */
    private static final String SOCKET = "porelod.sock";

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
    public Map<String, Object> call(
            final String method, final Map<String, Object> parameters, final Duration limit) {
        try (CallPhases.Span under = CallPhases.begin(CallPhases.Part.PORELO);
                VarlinkClient client = connected()) {
            return client.call(named(method), parameters, limits.services(limit));
        } catch (final VarlinkException ex) {
            throw failed(method, ex);
        } catch (final IOException | RuntimeException ex) {
            throw ex instanceof TaskRecords.Unanswered told ? told : unreachable(method, ex);
        }
    }

    @Override
    public void follow(
            final String method,
            final Map<String, Object> parameters,
            final Predicate<Map<String, Object>> reply) {
        try (VarlinkClient client = connected()) {
            client.callMore(named(method), parameters, reply);
        } catch (final VarlinkException ex) {
            throw failed(method, ex);
        } catch (final IOException | RuntimeException ex) {
            throw ex instanceof TaskRecords.Unanswered told ? told : unreachable(method, ex);
        }
    }

    private VarlinkClient connected() throws IOException {
        // Never made here: a missing directory is a daemon that does not run.
        files.requireExistingDirectory(directory);
        final Path socket = directory.resolve(SOCKET);
        if (Files.isSymbolicLink(socket)) {
            throw new IllegalStateException("porelod's socket is a link");
        }
        return new VarlinkClient(socket, this::ownPeer, limits);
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

    private static String named(final String method) {
        return TasksContract.INTERFACE + "." + method;
    }

    private static RuntimeException failed(final String method, final VarlinkException ex) {
        final String error = ex.getErrorName();
        return error == null
                ? unreachable(method, ex)
                : new Refusal(
                        method,
                        shortName(error),
                        Objects.requireNonNullElse(ex.getParameters(), Map.of()),
                        ex);
    }

    /** An error's name without its interface where it is one of Porelo's; else its whole name. */
    private static String shortName(final String error) {
        final String prefix = TasksContract.INTERFACE + ".";
        return error.startsWith(prefix) ? error.substring(prefix.length()) : error;
    }

    private static TaskRecords.Unanswered unreachable(final String method, final Exception ex) {
        return new TaskRecords.Unanswered("porelod does not answer " + method, ex);
    }
}
