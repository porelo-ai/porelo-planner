package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Discovered by the application's component scan for both Spring tests and direct test starts. */
@Configuration(proxyBeanMethods = false)
class EmbeddedTomcatTestConfiguration {

    /** Keeps each server's leftovers under target without moving private planner runtime files. */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> testTomcatDirectories()
            throws IOException {
        final Path target = Files.createDirectories(Path.of("target").toAbsolutePath());
        final Path base = Files.createTempDirectory(target, "tomcat.");
        final Path documentRoot = Files.createDirectory(base.resolve("docbase"));
        return factory -> {
            factory.setBaseDirectory(base.toFile());
            factory.setDocumentRoot(documentRoot.toFile());
        };
    }
}
