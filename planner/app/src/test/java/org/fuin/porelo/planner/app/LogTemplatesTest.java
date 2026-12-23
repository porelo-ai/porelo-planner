package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** A line's template leaves the planner as it stands, so no value may be part of one. */
class LogTemplatesTest {

    /** One text written out, or several put together, with nothing else before the next value. */
    private static final String WRITTEN_OUT =
            "\"(?:[^\"\\\\]|\\\\.)*+\"(?:\\s*+\\+\\s*+\"(?:[^\"\\\\]|\\\\.)*+\")*+\\s*+[,)]";

    private static final Pattern MADE =
            Pattern.compile(
                    "\\b(?:LOG|log)\\.(?:trace|debug|info|warn|error)\\(\\s*+(?!"
                            + WRITTEN_OUT
                            + ")[^;]*;");

    /** Put together from fixed words and placeholders alone, each value beside it. */
    private static final List<String> FIXED = List.of("(format.toString(), values.toArray());");

    private static List<String> made(final String source) {
        return MADE.matcher(source)
                .results()
                .map(found -> found.group())
                .filter(line -> FIXED.stream().noneMatch(line::endsWith))
                .toList();
    }

    @Test
    void aTemplateWithAValuePutIntoItIsFound() {
        // Harm: a line that begins with fixed words and goes on with a title passes the check.
        final String made = "LOG.warn(\"Story \" + title + \" failed\");";
        final String late = "log.info(\"Story {}\" + title, id);";
        assertThat(made(made + late)).containsExactly(made, late);
        assertThat(made("LOG.warn(\"Story \\\"{}\\\"; \"\n + \"failed\", LogText.of(title));"))
                .as("fixed words in two parts, the value beside them")
                .isEmpty();
        assertThat(made("LOG.info(\"Started\");")).as("words alone").isEmpty();
    }

    @Test
    void everyTemplateIsAFixedText() throws IOException {
        // Harm: a title or address put into a template itself leaves with it.
        final List<String> made = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(Path.of(".."))) {
            for (final Path file :
                    files.filter(each -> each.toString().endsWith(".java"))
                            .filter(each -> each.toString().contains("/src/main/"))
                            .toList()) {
                read++;
                made(Files.readString(file)).forEach(line -> made.add(file + ": " + line));
            }
        }
        assertThat(read).as("the sources read").isGreaterThan(100);
        assertThat(made).as("templates not written out").isEmpty();
    }
}
