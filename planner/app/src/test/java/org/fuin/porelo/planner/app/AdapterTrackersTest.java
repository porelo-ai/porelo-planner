package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.view.View;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** An adapter's issue trackers, started at the first question and the API address they get. */
class AdapterTrackersTest {

    private static final String PATH = "/home/someone/.local/share/porelo/adapters/github/adapter";

    private final AtomicInteger starts = new AtomicInteger();

    private String reason = "The adapter " + PATH + " did not answer";

    private final AdapterTrackers trackers =
            new AdapterTrackers(
                    "github",
                    () -> {
                        starts.incrementAndGet();
                        throw new BuildReaderException(reason);
                    });

    private IssueTracker opened() {
        return trackers.open(
                new Access(null, "github_pat_example_0123456789"),
                new BoardRef("https://github.com/orgs/example-org/projects/7"));
    }

    @Test
    void anAdapterStartsAtTheFirstQuestionNotWhenABoardIsOpened() {
        // Harm: every project opened starts its adapter, even while the vault is locked and no
        // board is asked.
        final IssueTracker tracker = opened();

        assertThat(starts).as("no start at the open").hasValue(0);
        assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                .as("the first question")
                .isInstanceOf(TrackerException.class);
        assertThat(starts).as("one start at the first question").hasValue(1);
    }

    @Test
    void anAdapterThatDidNotStartIsUnreachableWithoutItsPathAndIsTriedAgain() {
        // Harm: one failed start makes the board unreadable until the planner restarts, or the
        // window is shown the path below the person's account.
        final IssueTracker tracker = opened();

        assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                .as("the first question")
                .isInstanceOfSatisfying(
                        TrackerException.class,
                        e ->
                                assertThat(e.failure())
                                        .as("unreachable, without the adapter's path")
                                        .isInstanceOfSatisfying(
                                                Failure.Unreachable.class,
                                                failure ->
                                                        assertThat(failure.message())
                                                                .contains("github")
                                                                .doesNotContain(PATH)));
        assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                .as("the second question")
                .isInstanceOf(TrackerException.class);
        assertThat(starts).as("a start at each question").hasValue(2);
    }

    @Test
    void whyAnAdapterDidNotStartIsLoggedOnceUntilTheReasonChanges() {
        // Harm: the log fills with one line at every look at the board, or hides a new reason.
        final Logger log = (Logger) LoggerFactory.getLogger(AdapterTrackers.class);
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try {
            final IssueTracker tracker = opened();
            for (final String told : List.of("exit code 134", "exit code 134", "exit code 1")) {
                reason = PATH + " ended with " + told;
                assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                        .isInstanceOf(TrackerException.class);
            }
        } finally {
            log.detachAppender(lines);
        }

        assertThat(lines.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .as("each reason once")
                .containsExactly(
                        "The issue tracker adapter github did not start: "
                                + PATH
                                + " ended with exit code 134",
                        "The issue tracker adapter github did not start: "
                                + PATH
                                + " ended with exit code 1");
    }

    @Test
    void attachmentsReachTheAdapterToo() {
        // Harm: the board's tracker falls to the interface's default, so every file is refused as
        // not offered.
        final IssueTracker tracker = opened();
        final org.fuin.porelo.issues.api.model.IssueRef issue =
                new org.fuin.porelo.issues.api.model.IssueRef("https://github.com/o/r/issues/1");
        final java.nio.file.Path file = java.nio.file.Path.of("/none/such");

        assertThatThrownBy(() -> tracker.attach(issue, file, "a.png", "image/png"))
                .as("an upload")
                .isInstanceOf(TrackerException.class);
        assertThatThrownBy(
                        () ->
                                tracker.fetch(
                                        issue,
                                        java.net.URI.create("https://files.example.org/a/1"),
                                        file))
                .as("a download")
                .isInstanceOf(TrackerException.class);
        assertThat(starts).as("a start at each question").hasValue(2);
    }

    @Test
    void closedTrackersStartNoAdapter() {
        // Harm: a question during the planner's stop starts an adapter nothing ends.
        final IssueTracker tracker = opened();
        trackers.close();

        assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                .as("a question after the close")
                .isInstanceOf(TrackerException.class);
        assertThat(starts).as("no start after the close").hasValue(0);
    }
}
