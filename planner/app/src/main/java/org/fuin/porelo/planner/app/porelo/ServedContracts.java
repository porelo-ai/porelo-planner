package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.daemon.taskcontrol.InfoRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;

/**
 * Whether this machine's Porelo serves a contract from a version on. An older one drops a member it
 * does not know and answers as if it had not been sent, so an answer that rests on such a member is
 * trusted only after this was asked.
 */
public final class ServedContracts {

    /**
     * How long the answer may take, before the factor {@code services}: Porelo gives it at once.
     */
    private static final Duration LIMIT = Duration.ofSeconds(10);

    private static final Pattern VERSION = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})(?:\\..*)?");

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public ServedContracts(final PoreloCalls calls) {
        this.calls = calls;
    }

    /**
     * Asks anew, since Porelo may have been replaced meanwhile.
     *
     * @param contract the contract's name
     * @param major the version's first number
     * @param minor its second number
     * @return whether Porelo names the contract at that version or a later one
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when it does not answer
     */
    public boolean from(final String contract, final int major, final int minor) {
        return calls
                .call(
                        Operation.INFO,
                        LIMIT,
                        (porelod, limits) ->
                                new TaskControlClient(porelod).info(new InfoRequest(), limits))
                .contracts()
                .stream()
                .filter(served -> contract.equals(served.contract()))
                .anyMatch(served -> reaches(served.version(), major, minor));
    }

    private static boolean reaches(final String version, final int major, final int minor) {
        final Matcher numbers = VERSION.matcher(version);
        if (!numbers.matches()) {
            return false;
        }
        final int first = Integer.parseInt(numbers.group(1));
        return first > major || first == major && Integer.parseInt(numbers.group(2)) >= minor;
    }
}
