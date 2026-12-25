package org.fuin.porelo.planner.app;

import jakarta.servlet.DispatcherType;
import java.nio.file.Path;
import java.time.Clock;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.util.unit.DataSize;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** Who may reach the planner: its account, on its two sockets; a task only with its signature. */
@Configuration(proxyBeanMethods = false)
public class AccessConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(AccessConfiguration.class);

    /**
     * Logs each bean that takes 100 ms or more to make while the planner starts, so a slow start
     * names its step; static, so it exists before the beans it times.
     *
     * @return The start timer.
     */
    @Bean
    static StartSteps startSteps() {
        return new StartSteps(System::nanoTime);
    }

    /**
     * The planner's run, which a task's signature names so it holds for this start alone.
     *
     * @return A new run.
     */
    @Bean
    public PlannerRun plannerRun() {
        return PlannerRun.random();
    }

    /**
     * The private files, shared by the start's beans.
     *
     * @param lock The lock the start took before Spring's refresh, whose files it used; none when
     *     the context was made without {@link PlannerApplication#run}.
     * @return The files.
     */
    @Bean
    public PrivateFiles privateFiles(final ObjectProvider<StartLock> lock) {
        final StartLock taken = lock.getIfAvailable();
        return taken != null ? taken.files() : PrivateFiles.ofSystem();
    }

    /**
     * The sockets' folder, its lock taken at once, so a second planner stops before it listens.
     *
     * @param runtimeDirectory The account's runtime directory.
     * @param mode Present only in the mock mode, which never writes where the person's window
     *     looks.
     * @param files The start's files.
     * @param lock The lock the start took before Spring's refresh, whose folder is this one; none
     *     when the context was made without {@link PlannerApplication#run}.
     * @return The folder, whose sockets the server binds and which are deleted when the planner
     *     stops.
     */
    @Bean(destroyMethod = "close")
    public SocketFolder socketFolder(
            @Value("${planner.runtime-directory:${XDG_RUNTIME_DIR:}}")
                    final String runtimeDirectory,
            final ObjectProvider<MockMode> mode,
            final PrivateFiles files,
            final ObjectProvider<StartLock> lock) {
        final StartLock taken = lock.getIfAvailable();
        if (taken != null) {
            return taken.address();
        }
        if (mode.getIfAvailable() != null) {
            SocketFolder.requireApartFromTheAccount(runtimeDirectory, Path.of("/run/user"));
        }
        return SocketFolder.open(runtimeDirectory, Path.of("/run/user"), files);
    }

    /**
     * The log file, opened only once this planner holds the sockets' lock, so a second planner that
     * fails to start never writes the first one's log; none in the mock mode, which writes nothing
     * of the person's.
     *
     * @param address The sockets' folder, its lock taken.
     * @param mode Present only in the mock mode.
     * @param base A base for {@code porelo/logs} instead of the platform's, such as a test's own.
     * @param maxFileSize The size at which the file is rolled over.
     * @param history How many rolled-over files are kept.
     * @param files The start's files.
     * @return The open log file.
     */
    @Bean(destroyMethod = "close")
    public LogFile logFile(
            final SocketFolder address,
            final ObjectProvider<MockMode> mode,
            @Value("${planner.log.base:}") final String base,
            @Value("${planner.log.max-file-size:10MB}") final DataSize maxFileSize,
            @Value("${planner.log.max-history:3}") final int history,
            final PrivateFiles files) {
        if (mode.getIfAvailable() != null) {
            return LogFile.none();
        }
        return LogFile.open(
                LogFile.directory(files, System.getenv(), base),
                files,
                maxFileSize.toBytes(),
                history);
    }

    /**
     * The level of the planner's log, set once its file is open: the one kept in the state
     * directory, or INFO; in the mock mode kept nowhere.
     *
     * @param log The log file, open before its level is set.
     * @param mode Present only in the mock mode.
     * @param base A base for the state directory instead of the platform's, such as a test's own.
     * @param files The start's files.
     * @return The level in force.
     */
    @Bean
    public LogLevel logLevel(
            final LogFile log,
            final ObjectProvider<MockMode> mode,
            @Value("${planner.state.base:}") final String base,
            final PrivateFiles files) {
        final LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        if (mode.getIfAvailable() != null) {
            return LogLevel.inMemory(logging, files);
        }
        return LogLevel.kept(logging, files, System.getenv(), base);
    }

    /**
     * Logs where the planner listens once its sockets are bound.
     *
     * @param folder the sockets' folder
     * @return the listener
     */
    @Bean
    public ApplicationListener<WebServerInitializedEvent> listening(final SocketFolder folder) {
        return event ->
                LOG.info(
                        "The planner listens on {} and {}",
                        LogText.of(folder.planner()),
                        LogText.of(folder.tasks()));
    }

    /**
     * The planner's listeners: the person's socket and the tasks', and no port.
     *
     * @param folder the sockets' folder, its lock held
     * @return the listeners
     */
    @Bean
    static SocketListeners socketListeners(final SocketFolder folder) {
        return new SocketListeners(folder);
    }

    /**
     * The files in transfer between a caller and a tracker.
     *
     * @param folder the sockets' folder, which holds theirs
     * @return their folder
     */
    @Bean
    static TransferFolder transferFolder(final SocketFolder folder) {
        return folder.transfers();
    }

    /**
     * The description's operations, as the access check tells them apart.
     *
     * @return the operations
     */
    @Bean
    static AgentOperations agentOperations() {
        return AgentOperations.described();
    }

    /**
     * What a project's opened store takes as attachments; a project that is unknown or cannot be
     * read fails as a read of its board does.
     *
     * @param projects the projects the tracker has open
     * @return the limits by a project's name
     */
    static AttachmentUploads.Limits limits(final BoardProjects projects) {
        return project -> {
            final PlanningStore store = projects.store(ProjectName.checked(project));
            store.board();
            return store.attachmentLimits().map(AttachmentLimits::attach);
        };
    }

    /**
     * The access check, ahead of everything but the call's span, on every dispatch: the socket a
     * call came through, its one Host, and a task's signature, which Porelo judges.
     *
     * @param run The planner's run, which a task's signature names.
     * @param mode present only in the mock mode, which reaches no Porelo and lets no task in
     * @param calls the calls to porelod
     * @param operations the description's operations
     * @param projects the projects, whose stores say what files they take
     * @param transfers the files in transfer
     * @param assistants judges what a plan's assistant may call; asked for only once a task calls,
     *     since the server's filters are made before it
     * @param refusals answers a refusal as the controllers' are answered; asked for only once one
     *     is, since the server's filters are made before it
     * @return Its registration.
     */
    @Bean
    public FilterRegistrationBean<AccessFilter> accessFilter(
            final PlannerRun run,
            final ObjectProvider<MockMode> mode,
            final PoreloCalls calls,
            final AgentOperations operations,
            final TrackerProjects projects,
            final TransferFolder transfers,
            final ObjectProvider<AssistantCalls> assistants,
            @Qualifier("handlerExceptionResolver")
                    final ObjectProvider<HandlerExceptionResolver> refusals) {
        final TaskVerifier verifier =
                mode.getIfAvailable() != null
                        ? TaskVerifier.none("the mock mode reaches no Porelo")
                        : new PoreloTaskVerifier(calls);
        final FilterRegistrationBean<AccessFilter> registration =
                new FilterRegistrationBean<>(
                        new AccessFilter(
                                run,
                                Clock.systemUTC(),
                                verifier,
                                operations,
                                new AttachmentUploads(
                                        limits(projects),
                                        transfers::lend,
                                        (request, response, handler, refusal) ->
                                                refusals.getObject()
                                                        .resolveException(
                                                                request, response, handler,
                                                                refusal)),
                                (caller, operation, path) ->
                                        assistants.getObject().judge(caller, operation, path)));
        registration.addUrlPatterns("/*");
        registration.setDispatcherTypes(
                DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    /**
     * Makes a save with a caller's key once, right behind the access check, which names its caller.
     *
     * @param projects the projects, whose saves hold their keys
     * @param limits the factors of the time limits
     * @return its registration
     */
    @Bean
    public FilterRegistrationBean<KeyedSaves> keyedSaves(
            final TrackerProjects projects, final ObjectProvider<LimitFactors> limits) {
        final FilterRegistrationBean<KeyedSaves> registration =
                new FilterRegistrationBean<>(
                        new KeyedSaves(
                                projects::opened,
                                limits.getIfAvailable(() -> LimitFactors.DEFAULT)
                                        .services(java.time.Duration.ofMinutes(2))));
        registration.addUrlPatterns("/projects/*");
        registration.setDispatcherTypes(DispatcherType.REQUEST);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }
}
