package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.List;
import org.fuin.porelo.contracts.daemon.taskcontrol.CanStartAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.CanStartRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartRuleBroken;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.ServerTools;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;

/** Whether a project releases a role's tools, as this machine's Porelo judges it by CanStart. */
public final class ToolReleasesOverCalls implements ToolReleases {

    /** How long the call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    private final ToolSupport support;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public ToolReleasesOverCalls(final PoreloCalls calls) {
        this.calls = calls;
        this.support = new ToolSupport(calls);
    }

    @Override
    public Answer judged(final String project, final List<ServerTools> tools) {
        try {
            final @Nullable String lacking = support.lacking();
            if (lacking != null) {
                return new Answer.NotJudged(lacking);
            }
            final CanStartRequest request =
                    CanStartRequest.builder()
                            .project(project)
                            .toolGrants(DaemonWords.grants(tools))
                            .build();
            final CanStartAnswer answer =
                    calls.call(
                            Operation.CAN_START,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod).canStart(request, limits));
            // The tools come before anything else that may stand against a start, but after the
            // machine's kind and the project's file.
            return switch (answer.outcome()) {
                case "NO_PROJECT_FILE" ->
                        new Answer.NotJudged(
                                "Porelo does not find the project's file or cannot read it.");
                case "HOST_UNREAD" ->
                        new Answer.NotJudged("Porelo cannot read what kind of machine this is.");
                default -> new Answer.Released();
            };
        } catch (final PoreloCalls.Refusal refused) {
            final @Nullable Answer named =
                    refused.answer() instanceof StartRuleBroken broken ? notReleased(broken) : null;
            return named != null
                    ? named
                    : new Answer.NotJudged(
                            "Porelo refused the question (" + refused.error() + ").");
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Answer.NotJudged(
                    "Porelo did not answer: "
                            + LogText.of(String.valueOf(unanswered.getMessage())));
        }
    }

    /** What a broken rule says is not released, or null where it says nothing of tools. */
    private static @Nullable Answer notReleased(final StartRuleBroken broken) {
        final String detail = broken.detail();
        if ("serverNotListed".equals(broken.rule())) {
            return new Answer.NotReleased(detail, null);
        }
        // The server's name ends at the first blank; the entry may hold more of them.
        final int blank = detail.indexOf(' ');
        return "toolNotReleased".equals(broken.rule()) && blank > 0
                ? new Answer.NotReleased(detail.substring(0, blank), detail.substring(blank + 1))
                : null;
    }
}
