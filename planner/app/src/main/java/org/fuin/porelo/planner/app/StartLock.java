package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.env.PropertyResolver;

/**
 * The account's one planner lock, taken before Spring reads a bean, so a second start ends before
 * Spring writes a line: the address file with its lock and the private files it was checked with,
 * which the start's beans then take as they are. Closing it lets the lock go, as a start that fails
 * after it needs.
 */
final class StartLock implements DisposableBean {

    /** The bean's name. */
    static final String NAME = "startLock";

    private final PrivateFiles files;

    private final AddressFile address;

    private StartLock(final PrivateFiles files, final AddressFile address) {
        this.files = files;
        this.address = address;
    }

    /**
     * Checks the runtime directory and takes the lock, with the properties the start's beans read.
     *
     * @param properties the start's environment, its command line included
     * @param limits the factors every time limit follows
     * @param mock whether the planner runs in the mock mode, which needs a runtime directory apart
     *     from the account's own
     * @return the lock
     * @throws AddressFile.AlreadyRuns when a planner already runs for the account
     * @throws IllegalStateException when the directory is not the account's alone
     */
    static StartLock take(
            final PropertyResolver properties, final LimitFactors limits, final boolean mock) {
        final String runtimeDirectory =
                properties.resolvePlaceholders("${planner.runtime-directory:${XDG_RUNTIME_DIR:}}");
        final PrivateFiles files =
                AccessConfiguration.startFiles(
                        runtimeDirectory,
                        properties.getProperty("planner.log.base", ""),
                        properties.getProperty("planner.state.base", ""),
                        mock,
                        limits);
        if (mock) {
            AddressFile.requireApartFromTheAccount(runtimeDirectory, Path.of("/run/user"));
        }
        return new StartLock(
                files, AddressFile.open(runtimeDirectory, Path.of("/run/user"), files, limits));
    }

    /** The private files the lock was taken with. */
    PrivateFiles files() {
        return files;
    }

    /** The address file, its lock held. */
    AddressFile address() {
        return address;
    }

    /**
     * Lets the lock go: on an ordinary stop the address file bean closed it first, and a second
     * close does nothing.
     */
    @Override
    public void destroy() {
        address.close();
    }
}
