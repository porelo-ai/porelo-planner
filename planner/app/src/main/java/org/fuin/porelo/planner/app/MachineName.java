package org.fuin.porelo.planner.app;

import java.net.InetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The name of the machine the planner and its tasks run on, read once. */
final class MachineName {

    private static final Logger LOG = LoggerFactory.getLogger(MachineName.class);

    private static final class Held {
        static final String NAME = read();
    }

    private MachineName() {}

    /**
     * @return the host's name, or {@code localhost} where it has none or cannot be read
     */
    static String get() {
        return Held.NAME;
    }

    private static String read() {
        try {
            final String name = InetAddress.getLocalHost().getHostName();
            final String known = name.isBlank() ? "localhost" : name;
            LOG.info("The planner starts and follows its tasks as machine {}", known);
            return known;
        } catch (final java.io.IOException unknown) {
            return "localhost";
        }
    }
}
