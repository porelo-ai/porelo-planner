package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds the planner's and the screen's sources to the names Porelo dropped: the planner fetches no
 * issue through Porelo, so none of them may come back.
 */
class RemovedNamesGuardTest {

    private static final List<Pattern> EVERYWHERE =
            List.of(
                    Pattern.compile("--issue\\b"),
                    Pattern.compile("\\bIssueOrder\\b"),
                    Pattern.compile("\\bTrackedWork\\b"),
                    Pattern.compile("issue\\.md"));

    /** A project file's declaration, which Dart names for an argument too, so Java alone. */
    private static final Pattern DECLARATION = Pattern.compile("(?m)^\\s*issues:\\s*(\\[|$)");

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent().getParent();

    @Test
    void noSourceOfThePlannerOrTheScreenNamesWhatPoreloDropped() throws IOException {
        // Harm: a start that hands Porelo an issue to fetch, or a project file that declares
        // issues, reaches a Porelo that no longer takes either.
        for (final String folder : List.of("planner", "screen/lib", "screen-app/lib")) {
            assertThat(ROOT.resolve(folder))
                    .as("the checkout holds %s, so the search covers it", folder)
                    .isDirectory();
        }
        final List<String> hits = new ArrayList<>();
        for (final String folder : List.of("planner", "screen/lib", "screen-app/lib")) {
            hits.addAll(hits(ROOT, ROOT.resolve(folder)));
        }

        assertThat(hits).as("sources naming a dropped name").isEmpty();
    }

    @Test
    void theSearchFindsEachDroppedNameInAPlantedSource(@TempDir final Path temp)
            throws IOException {
        // Harm: a search that finds nothing because it looks in the wrong place would pass for
        // ever.
        final Path java = Files.createDirectories(temp.resolve("planner/app/src/main/java"));
        final Path dart = Files.createDirectories(temp.resolve("screen/lib"));
        Files.writeString(java.resolve("A.java"), "String a = \"task run --issue 12\";\n");
        Files.writeString(java.resolve("B.java"), "class IssueOrder {}\n");
        Files.writeString(java.resolve("C.java"), "String c = \"\"\"\n  issues: [A, B]\n\"\"\";\n");
        Files.writeString(dart.resolve("d.dart"), "final f = 'TrackedWork';\n");
        Files.writeString(dart.resolve("e.dart"), "final f = 'issue.md';\n");

        assertThat(hits(temp, temp))
                .as("each planted name, by file")
                .containsExactlyInAnyOrder(
                        "planner/app/src/main/java/A.java: --issue\\b",
                        "planner/app/src/main/java/B.java: \\bIssueOrder\\b",
                        "planner/app/src/main/java/C.java: declaration of issues",
                        "screen/lib/d.dart: \\bTrackedWork\\b",
                        "screen/lib/e.dart: issue\\.md");
    }

    @Test
    void theSearchLeavesAnArgumentNamedIssuesAndTestSourcesAlone(@TempDir final Path temp)
            throws IOException {
        // Harm: a search that flags every Dart named argument, or a test that shows the file a
        // project may still carry, is switched off in the end.
        final Path dart = Files.createDirectories(temp.resolve("screen/lib"));
        final Path tests = Files.createDirectories(temp.resolve("planner/app/src/test/java"));
        Files.writeString(dart.resolve("f.dart"), "final o = Offer(issues: [issue], x: 1);\n");
        Files.writeString(tests.resolve("T.java"), "String t = \"--issue and issue.md\";\n");

        assertThat(hits(temp, temp)).as("nothing named").isEmpty();
    }

    /** The sources of a folder that name a dropped name, as {@code path: what}. */
    private static List<String> hits(final Path root, final Path folder) throws IOException {
        final List<String> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(folder)) {
            for (final Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                final String path = root.relativize(file).toString().replace('\\', '/');
                final boolean java = path.endsWith(".java");
                final boolean dart = path.endsWith(".dart");
                // Tests may name what they show is refused; a build's output is not a source.
                if (!(java && path.contains("/src/main/") || dart)
                        || path.contains("/build/")
                        || path.contains("/.dart_tool/")) {
                    continue;
                }
                final String text = Files.readString(file, StandardCharsets.UTF_8);
                for (final Pattern name : EVERYWHERE) {
                    if (name.matcher(text).find()) {
                        hits.add(path + ": " + name.pattern());
                    }
                }
                if (java && DECLARATION.matcher(text).find()) {
                    hits.add(path + ": declaration of issues");
                }
            }
        }
        return hits;
    }
}
