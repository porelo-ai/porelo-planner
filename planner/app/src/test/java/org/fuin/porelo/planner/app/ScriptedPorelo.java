package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.base.Fault;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.Reading;
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.http.ContractException;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.contracts.http.standin.Answering;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.contracts.http.standin.Received;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * A porelod that answers as a test tells it. Each call goes through the generated client over a
 * real socket to the HTTP library's stand-in, so what a caller asks and reads is what porelod's
 * contract says; a test names only the members it is about, and the required ones it leaves out are
 * filled in empty.
 */
public abstract class ScriptedPorelo implements PoreloCalls {

    private static final Map<String, ContractOperation> OPERATIONS = operations();

    private static @Nullable Path root;

    private static int made;

    /** The calls under way, by their path, each taken by the request it sends. */
    private final Map<String, Queue<Exchange>> underWay = new ConcurrentHashMap<>();

    private @Nullable PoreloConnection connection;

    /** One call, seen from both sides. */
    private static final class Exchange {
        final Duration limit;
        final BlockingQueue<Boolean> readOn = new LinkedBlockingQueue<>();
        volatile @Nullable Throwable failure;
        volatile boolean over;
        volatile boolean nothingSaid;

        Exchange(final Duration limit) {
            this.limit = limit;
        }
    }

    /**
     * Answers a call.
     *
     * @param method the call's name
     * @param parameters its request
     * @param limit how long the caller waits
     * @return the answer's members the test is about
     */
    public abstract Map<String, Object> call(
            String method, Map<String, Object> parameters, Duration limit);

    /**
     * Answers a stream; returning ends it as porelod does, with the last answer given.
     *
     * @param method the call's name
     * @param parameters its request
     * @param reply takes each answer; {@code false} once the caller reads no further
     */
    public void follow(
            final String method,
            final Map<String, Object> parameters,
            final Predicate<Map<String, Object>> reply) {
        throw new AssertionError("nothing is followed here");
    }

    /**
     * Whether an answer goes out as the test gives it, for a test of what an answer lacks.
     *
     * @return {@code false} where each required member left out is filled in empty
     */
    protected boolean exact() {
        return false;
    }

    /**
     * An error porelod answers with, for a script to throw.
     *
     * @param method the call's name
     * @param error the error's name
     * @param parameters its parameters
     * @return the refusal
     */
    public static Refusal refusal(
            final String method, final String error, final Map<String, Object> parameters) {
        final ContractOperation operation =
                OPERATIONS.values().stream()
                        .filter(each -> each.call().equals(method))
                        .findFirst()
                        .orElseThrow();
        return new Refusal(operation, new ContractException(error, 409, parameters));
    }

    @Override
    public final <A extends WireRecord> A call(
            final ContractOperation operation, final Duration limit, final Ask<A> ask) {
        final Exchange exchange = begun(operation, limit);
        try {
            return connection().call(operation, limit, ask);
        } catch (final TaskRecords.Unanswered unanswered) {
            throw told(exchange, unanswered);
        }
    }

    @Override
    public final <A extends WireRecord> void follow(
            final ContractOperation operation, final Follow<A> follow, final Predicate<A> reply) {
        final Exchange exchange = begun(operation, Duration.ZERO);
        try {
            connection()
                    .<A>follow(
                            operation,
                            follow,
                            answer -> {
                                if (exchange.over) {
                                    // The last answer again, which only ends the stream.
                                    return true;
                                }
                                boolean on = false;
                                try {
                                    on = reply.test(answer);
                                    return on;
                                } finally {
                                    exchange.readOn.add(on);
                                }
                            });
        } catch (final TaskRecords.Unanswered unanswered) {
            if (!exchange.nothingSaid) {
                throw told(exchange, unanswered);
            }
        } finally {
            exchange.readOn.add(false);
        }
    }

    private static RuntimeException told(
            final Exchange exchange, final TaskRecords.Unanswered unanswered) {
        final Throwable failure = exchange.failure;
        if (failure instanceof Error error) {
            throw error;
        }
        return failure instanceof RuntimeException thrown ? thrown : unanswered;
    }

    private Exchange begun(final ContractOperation operation, final Duration limit) {
        final Exchange exchange = new Exchange(limit);
        underWay.computeIfAbsent(operation.path(), any -> new ConcurrentLinkedQueue<>())
                .add(exchange);
        return exchange;
    }

    private void answer(final Received received, final Answering answering) throws IOException {
        final ContractOperation operation = OPERATIONS.get(received.target());
        final Exchange exchange = underWay.get(received.target()).remove();
        final boolean streams =
                String.valueOf(received.header("Accept")).contains("text/event-stream");
        final List<Map<String, Object>> given = new ArrayList<>();
        try {
            if (!streams) {
                answering.document(
                        sent(
                                operation,
                                call(operation.call(), received.document(), exchange.limit)));
                return;
            }
            follow(
                    operation.call(),
                    received.document(),
                    reply -> {
                        try {
                            given.add(sent(operation, reply));
                            answering.more(given.getLast());
                            return exchange.readOn.take();
                        } catch (final IOException gone) {
                            return false;
                        } catch (final InterruptedException stopped) {
                            throw new IllegalStateException(stopped);
                        }
                    });
        } catch (final Refusal refused) {
            answering.error(refused.error(), refused.answer().status(), refused.parameters());
            return;
        } catch (final RuntimeException | Error failed) {
            exchange.failure = failed;
            answering.breakOff();
            return;
        }
        exchange.over = true;
        if (given.isEmpty()) {
            exchange.nothingSaid = true;
            answering.breakOff();
        } else {
            answering.last(given.getLast());
        }
    }

    private Map<String, Object> sent(
            final ContractOperation operation, final Map<String, Object> answer) {
        return exact() ? answer : whole(operation, answer);
    }

    private synchronized PoreloConnection connection() {
        if (connection == null) {
            try {
                final Path runtime = runtime();
                final Path directory = privately(runtime.resolve("porelo"));
                HttpStandIn.at(directory.resolve("porelod.sock")).otherwise(this::answer);
                connection =
                        new PoreloConnection(
                                runtime,
                                org.fuin.porelo.planner.store.files.PrivateFiles.ofSystem(),
                                LimitFactors.DEFAULT);
            } catch (final IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return connection;
    }

    /** A directory of this stand-in's own, gone with the test's JVM. */
    private static Path runtime() throws IOException {
        synchronized (ScriptedPorelo.class) {
            if (root == null) {
                final Path all = RuntimeDirectories.create();
                Runtime.getRuntime()
                        .addShutdownHook(
                                new Thread(
                                        () -> {
                                            try {
                                                RuntimeDirectories.delete(all);
                                            } catch (final IOException left) {
                                                // It lies in the test's own temporary directory.
                                            }
                                        }));
                root = all;
            }
            return privately(root.resolve(String.valueOf(made++)));
        }
    }

    private static Path privately(final Path directory) throws IOException {
        return Files.createDirectory(
                directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static Map<String, ContractOperation> operations() {
        final Map<String, ContractOperation> operations = new LinkedHashMap<>();
        Stream.<ContractOperation[]>of(
                        org.fuin.porelo.contracts.daemon.taskcontrol.Operation.values(),
                        org.fuin.porelo.contracts.daemon.taskcare.Operation.values(),
                        org.fuin.porelo.contracts.daemon.taskhistory.Operation.values(),
                        org.fuin.porelo.contracts.daemon.taskreports.Operation.values(),
                        org.fuin.porelo.contracts.daemon.taskcertificates.Operation.values(),
                        org.fuin.porelo.contracts.daemon.projects.Operation.values(),
                        org.fuin.porelo.contracts.daemon.agents.Operation.values(),
                        org.fuin.porelo.contracts.daemon.machine.Operation.values(),
                        org.fuin.porelo.contracts.daemon.messaging.Operation.values(),
                        org.fuin.porelo.contracts.daemon.gate.Operation.values())
                .flatMap(Stream::of)
                .forEach(each -> operations.put(each.path(), each));
        return operations;
    }

    /**
     * An answer with each required member a test left out filled in empty.
     *
     * @param operation the call it answers
     * @param named the members the test names
     * @return the whole answer
     */
    public static Map<String, Object> whole(
            final ContractOperation operation, final Map<String, Object> named) {
        try {
            final Class<?> type =
                    Class.forName(
                            ((Enum<?>) operation).getDeclaringClass().getPackageName()
                                    + "."
                                    + operation.call()
                                    + "Answer");
            final Map<String, Object> whole = map(changeable(Json.parse(Json.write(named))));
            while (true) {
                final Reading<?> read =
                        (Reading<?>) type.getMethod("read", Object.class).invoke(null, whole);
                final List<Fault> missing =
                        read.faults().stream()
                                .filter(fault -> fault.kind() == Fault.Kind.MISSING)
                                .toList();
                if (missing.isEmpty()) {
                    return whole;
                }
                for (final Fault fault : missing) {
                    fill(whole, type, fault.place());
                }
            }
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void fill(final Map<String, Object> whole, final Type type, final String place) {
        Object at = whole;
        Type of = type;
        final String[] steps = place.replace("[", ".[").split("\\.");
        for (int i = 0; i < steps.length; i++) {
            final String step = steps[i];
            if (step.startsWith("[")) {
                at = ((List<?>) at).get(Integer.parseInt(step.substring(1, step.length() - 1)));
                of = ((ParameterizedType) of).getActualTypeArguments()[0];
                continue;
            }
            of =
                    of instanceof ParameterizedType entries
                            ? entries.getActualTypeArguments()[1]
                            : component((Class<?>) of, step);
            if (i == steps.length - 1) {
                map(at).put(step, empty(of));
                return;
            }
            at = map(at).get(step);
        }
    }

    private static Type component(final Class<?> record, final String name) {
        for (final RecordComponent each : record.getRecordComponents()) {
            if (each.getName().equals(name) || each.getName().equals(name + "_")) {
                return each.getGenericType();
            }
        }
        throw new IllegalStateException(record + " has no " + name);
    }

    private static Object empty(final Type type) {
        if (type instanceof ParameterizedType many) {
            return many.getRawType() == List.class ? List.of() : new LinkedHashMap<>();
        }
        if (type == String.class) {
            return "";
        }
        if (type == boolean.class || type == Boolean.class) {
            return false;
        }
        if (type == long.class || type == Long.class) {
            return 0L;
        }
        if (type == double.class || type == Double.class) {
            return 0.0;
        }
        // A record, whose own required members the next round fills in.
        return new LinkedHashMap<>();
    }

    private static @Nullable Object changeable(final @Nullable Object value) {
        return switch (value) {
            case Map<?, ?> map -> {
                final Map<String, @Nullable Object> copy = new LinkedHashMap<>();
                map.forEach((name, member) -> copy.put((String) name, changeable(member)));
                yield copy;
            }
            case List<?> list -> {
                final List<@Nullable Object> copy = new ArrayList<>();
                list.forEach(entry -> copy.add(changeable(entry)));
                yield copy;
            }
            case null -> null;
            default -> value;
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final @Nullable Object value) {
        return (Map<String, Object>) value;
    }
}
