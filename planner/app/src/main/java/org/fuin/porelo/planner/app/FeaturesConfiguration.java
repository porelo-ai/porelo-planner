package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The holds on this computer's features while the planner's plans need them. */
@Configuration(proxyBeanMethods = false)
public class FeaturesConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(FeatureHolder.class);

    /** The shortest wait for a plan's end, so a clock set back never makes the alarm spin. */
    private static final Duration SHORTEST = Duration.ofSeconds(1);

    /**
     * The one holder of the planner; in the mock mode one that holds nothing.
     *
     * @param mode present only in the mock mode
     * @return the holder
     */
    @Bean(destroyMethod = "close")
    FeatureHolder featureHolder(final ObjectProvider<MockMode> mode) {
        if (mode.getIfAvailable() != null) {
            return FeatureHolder.none();
        }
        return new FeatureHolder(
                new FileFeatureLocks(FileFeatureLocks.DIRECTORY),
                look -> Thread.ofVirtual().name("feature-look").start(look),
                FeaturesConfiguration::alarm,
                line -> LOG.warn("{}", LogText.of(line)));
    }

    /** A thread that sleeps until then; no bean, since Spring Boot makes way for any executor. */
    private static Runnable alarm(final Instant when, final Runnable then) {
        final Duration left = Duration.between(Instant.now(), when).plusMillis(1);
        final Thread sleeper =
                Thread.ofVirtual()
                        .name("feature-alarm")
                        .start(
                                () -> {
                                    try {
                                        Thread.sleep(
                                                left.compareTo(SHORTEST) < 0 ? SHORTEST : left);
                                    } catch (final InterruptedException takenBack) {
                                        return;
                                    }
                                    then.run();
                                });
        return sleeper::interrupt;
    }
}
