package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.view.View;
import org.junit.jupiter.api.Test;

/** An adapter's issue trackers, started at the first question and the API address they get. */
class AdapterTrackersTest {

    private static final String PATH = "/home/someone/.local/share/porelo/adapters/github/adapter";

    private final AtomicInteger starts = new AtomicInteger();

    private final AdapterTrackers trackers =
            new AdapterTrackers(
                    "github",
                    () -> {
                        starts.incrementAndGet();
                        throw new BuildReaderException("The adapter " + PATH + " did not answer");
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
    void closedTrackersStartNoAdapter() {
        // Harm: a question during the planner's stop starts an adapter nothing ends.
        final IssueTracker tracker = opened();
        trackers.close();

        assertThatThrownBy(() -> tracker.read(new View.WholeBoard()))
                .as("a question after the close")
                .isInstanceOf(TrackerException.class);
        assertThat(starts).as("no start after the close").hasValue(0);
    }

    @Test
    void githubComIsNamedByNoAddressAndAnotherInstanceByItsWebRoot() {
        // Harm: the token sent to an API address the adapter does not take, or to github.com's
        // web host, so every read of the board is refused.
        assertThat(StoreConfiguration.api(URI.create("https://github.com")))
                .as("github.com: its own public API")
                .isNull();
        assertThat(StoreConfiguration.api(URI.create("https://GitHub.com/")))
                .as("github.com named otherwise")
                .isNull();
        assertThat(StoreConfiguration.api(URI.create("https://git.example.org")))
                .as("an Enterprise Server")
                .isEqualTo(URI.create("https://git.example.org/"));
        assertThat(StoreConfiguration.api(URI.create("https://git.example.org:8443/")))
                .as("an Enterprise Server on a port of its own")
                .isEqualTo(URI.create("https://git.example.org:8443/"));
    }
}
