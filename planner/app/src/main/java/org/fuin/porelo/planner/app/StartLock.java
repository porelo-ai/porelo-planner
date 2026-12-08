package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.env.PropertyResolver;

/**
 * The account's one planner lock, taken before Spring reads a bean, so a second start ends before
 * Spring writes a line: the sockets' folder with its lock and the private files it was checked
 * with, which the start's beans then take as they are. Closing it lets the lock go, as a start that
 * fails after it needs.
 */
final class StartLock implements DisposableBean {

    /** The bean's name. */
    static final String NAME = "startLock";

    private final PrivateFiles files;

    private final SocketFolder address;

    private StartLock(final PrivateFiles files, final SocketFolder address) {
        this.files = files;
        this.address = address;
    }

    /**
     * Checks the runtime directory and takes the lock, with the properties the start's beans read.
     *
     * @param properties the start's environment, its command line included
     * @param mock whether the planner runs in the mock mode, which needs a runtime directory apart
     *     from the account's own
     * @return the lock
     * @throws SocketFolder.AlreadyRuns when a planner already runs for the account
     * @throws IllegalStateException when the directory is not the account's alone
     */
    static StartLock take(final PropertyResolver properties, final boolean mock) {
        final String runtimeDirectory =
                properties.resolvePlaceholders("${planner.runtime-directory:${XDG_RUNTIME_DIR:}}");
        final PrivateFiles files = PrivateFiles.ofSystem();
        if (mock) {
            SocketFolder.requireApartFromTheAccount(runtimeDirectory, Path.of("/run/user"));
        }
        return new StartLock(
                files, SocketFolder.open(runtimeDirectory, Path.of("/run/user"), files));
    }

    /** The private files the lock was taken with. */
    PrivateFiles files() {
        return files;
    }

    /** The sockets' folder, its lock held. */
    SocketFolder address() {
        return address;
    }

    /**
     * Lets the lock go: on an ordinary stop the folder bean closed it first, and a second close
     * does nothing.
     */
    @Override
    public void destroy() {
        address.close();
    }
}
