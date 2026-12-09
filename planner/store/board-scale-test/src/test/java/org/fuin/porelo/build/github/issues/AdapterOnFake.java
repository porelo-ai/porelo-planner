package org.fuin.porelo.build.github.issues;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import org.fuin.porelo.build.github.tracker.GitHubIssueTracker;
import org.fuin.porelo.forge.github.fake.FakeGitHub;
import org.fuin.porelo.issues.api.IssueTrackers;

/**
 * The GitHub adapter's issue tracker as its factory puts it together, reaching a fake GitHub in
 * place of github.com, its board copies and list marks kept under a folder of the case.
 *
 * <p>It lies in the adapter's package because the time a change takes to settle is not public. This
 * is the one place the tracker's factory is named.
 */
public final class AdapterOnFake {

    /** The web address the planner names its project by; the fake answers in GitHub's place. */
    public static final String WEB = "https://github.com/";

    /** The time that lets a change of GitHub's settle for the adapter's change tokens. */
    public static final Duration SETTLED = BoardChanges.SETTLING.plusSeconds(1);

    private AdapterOnFake() {}

    /**
     * Opens the adapter's tracker anew for each access, on the same files, as the planner opens it
     * for each call: what the adapter keeps between calls lies on those files alone.
     *
     * @param github the fake GitHub
     * @param files where the tracker's board copies and list marks lie
     * @return the trackers, each reaching the fake at the access's API address
     */
    public static IssueTrackers trackers(final FakeGitHub github, final Path files) {
        final HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        return (access, board) -> {
            final URI api = access.api();
            return GitHubIssueTracker.open(
                    api == null ? github.base() : api,
                    URI.create(WEB),
                    http,
                    files,
                    access::token,
                    board);
        };
    }
}
