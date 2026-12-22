package org.fuin.porelo.planner.app;

import org.apache.catalina.connector.Connector;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.boot.tomcat.TomcatProtocolHandlerCustomizer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.Ordered;

/**
 * Lets the planner listen on its two sockets and on no port: the main connector on the person's
 * socket, a second one on the tasks', each made for the account alone, and the mark of the socket
 * on every request. Both run {@link SocketProtocol}, which takes its socket through the endpoint's
 * own setters; Tomcat makes the main connector's by its class name, which the hints keep.
 */
@ImportRuntimeHints(SocketListeners.ProtocolHints.class)
final class SocketListeners
        implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {

    private final SocketFolder folder;

    /**
     * Makes the listeners.
     *
     * @param folder The sockets' folder, its lock held.
     */
    SocketListeners(final SocketFolder folder) {
        this.folder = folder;
    }

    @Override
    public void customize(final TomcatServletWebServerFactory factory) {
        final String planner = folder.planner().toString();
        final String tasks = folder.tasks().toString();
        factory.setProtocol(SocketProtocol.class.getName());
        factory.addProtocolHandlerCustomizers(
                (TomcatProtocolHandlerCustomizer<SocketProtocol>)
                        protocol -> protocol.listenOn(planner));
        // On the connector, after Spring's own customizers, which set their limits there.
        factory.addConnectorCustomizers(
                connector -> ((SocketProtocol) connector.getProtocolHandler()).keepConnections());
        final SocketProtocol second = new SocketProtocol();
        second.listenOn(tasks);
        second.keepConnections();
        second.setMaxConnections(SocketProtocol.TASK_CONNECTIONS);
        final Connector tasksConnector = new Connector(second);
        // As the main connector: a socket that cannot open fails the start, saying so.
        tasksConnector.setThrowOnFailure(true);
        factory.addAdditionalConnectors(tasksConnector);
        factory.addContextValves(new SocketMark(planner, tasks));
    }

    @Override
    public int getOrder() {
        // After Spring's own customizers, so no port they set takes the connector back.
        return Ordered.LOWEST_PRECEDENCE;
    }

    /** Keeps the protocol's constructor, by which Tomcat makes the main connector's. */
    static final class ProtocolHints implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader loader) {
            hints.reflection()
                    .registerType(SocketProtocol.class, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
    }
}
