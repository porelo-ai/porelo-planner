package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The limits line a planner started without one takes from Porelo itself, as {@code porelo limits
 * --line} prints it for the account: the line the window would have handed it.
 */
final class PoreloLimits {

    /** How long Porelo may take to print the line; it reads one file and needs no daemon. */
    static final Duration WAIT = Duration.ofSeconds(10);

    /** The most a line may be: four factors and their names, with room to spare. */
    private static final int MOST = 512;

    private PoreloLimits() {}

    /**
     * The account's limits line, asked of the Porelo executable {@code PORELO_EXECUTABLE} names.
     *
     * @param environment the planner's environment
     * @return the factors, or null when the variable is not set and there is no Porelo to ask
     * @throws IllegalArgumentException saying {@code --limits: <what is wrong>} when the executable
     *     is refused, cannot be run, ends with anything but 0, or prints no line the planner takes
     */
    static @Nullable LimitFactors asked(final Map<String, String> environment) {
        final Path porelo;
        try {
            porelo = PoreloProgram.of(environment, LimitFactors.DEFAULT);
        } catch (final IllegalStateException refused) {
            throw refusal(PoreloProgram.scrubbed(refused.getMessage()));
        }
        if (porelo == null) {
            return null;
        }
        return asked(porelo.toString(), WAIT);
    }

    /**
     * The line the executable given prints for {@code limits --line}.
     *
     * @param porelo the checked executable
     * @param wait how long it may take
     * @return the factors
     * @throws IllegalArgumentException saying {@code --limits: <what is wrong>}
     */
    static LimitFactors asked(final String porelo, final Duration wait) {
        final Process process;
        try {
            process =
                    new ProcessBuilder(porelo, "limits", "--line")
                            .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
        } catch (final IOException e) {
            throw refusal("Porelo could not be started to ask for the limits line");
        }
        try {
            // Read on a thread of its own, so a Porelo that holds its output open is bounded too.
            final java.util.concurrent.FutureTask<byte[]> reading =
                    new java.util.concurrent.FutureTask<>(
                            () -> readAtMost(process.getInputStream()));
            Thread.ofVirtual().name("porelo-limits").start(reading);
            final long deadline = System.nanoTime() + wait.toNanos();
            final byte[] out;
            try {
                out = reading.get(wait.toNanos(), TimeUnit.NANOSECONDS);
            } catch (final java.util.concurrent.TimeoutException late) {
                throw late(process, wait);
            } catch (final java.util.concurrent.ExecutionException failed) {
                throw new IOException("unreadable", failed.getCause());
            }
            if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw late(process, wait);
            }
            final int exit = process.exitValue();
            if (exit != 0) {
                throw refusal("'porelo limits --line' ended with " + exit);
            }
            final String text = new String(out, UTF_8);
            if (!text.endsWith("\n") || text.indexOf('\n') != text.length() - 1) {
                throw refusal("'porelo limits --line' printed no single line");
            }
            try {
                return LimitFactors.parse(text.substring(0, text.length() - 1));
            } catch (final IllegalArgumentException bad) {
                throw refusal("'porelo limits --line' printed a line the planner does not take");
            }
        } catch (final InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw refusal("the planner was stopped while it asked Porelo for the limits line");
        } catch (final IOException e) {
            process.destroyForcibly();
            throw refusal("Porelo's limits line could not be read");
        }
    }

    private static IllegalArgumentException late(final Process process, final Duration wait) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        return refusal("Porelo did not print the limits line within " + wait.toMillis() + " ms");
    }

    private static byte[] readAtMost(final InputStream in) throws IOException {
        final byte[] out = in.readNBytes(MOST + 1);
        if (out.length > MOST) {
            throw new IOException("longer than " + MOST + " bytes");
        }
        return out;
    }

    private static java.io.File nullDevice() {
        return new java.io.File(
                System.getProperty("os.name", "").startsWith("Windows") ? "NUL" : "/dev/null");
    }

    private static IllegalArgumentException refusal(final String why) {
        return new IllegalArgumentException(LimitFactors.OPTION + ": " + why);
    }
}
