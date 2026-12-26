package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Holds the server's code to ids as the tracker gives them: none is taken apart, built or known by
 * the form one tracker gives its ids, but where the planner makes the ids itself.
 */
class IdFormGuardTest {

    /** What code that knows one tracker's ids looks like, by what it does. */
    private static final Map<String, Pattern> FORMS = forms();

    /** The files that make their ids themselves, and two whose # is a report's or a heading's. */
    private static final List<String> OWN_IDS =
            List.of(
                    "LocalItem.java",
                    "LocalReader.java",
                    "HandedIdeas.java",
                    "MockStore.java",
                    "TextEdit.java");

    private static final Path PLANNER = Path.of("").toAbsolutePath().getParent();

    private static Map<String, Pattern> forms() {
        final Map<String, Pattern> forms = new LinkedHashMap<>();
        forms.put(
                "matches a # before a number",
                Pattern.compile("#\"?\\s*\\+?\\s*\"?\\(*\\[[01]-9]"));
        forms.put(
                "matches capital letters before a number",
                Pattern.compile("(\\[A-Z][^\"\\s]{0,6}|\"\\(?ST)-?\\(?\\[[01]-9]"));
        forms.put(
                "searches an id for a #",
                Pattern.compile("(indexOf|lastIndexOf|split|contains|replace)\\(\\s*['\"]#['\"]"));
        forms.put("builds an id with a #", Pattern.compile("\\+\\s*['\"]#['\"]\\s*\\+"));
        return forms;
    }

    private static List<String> hits(final String name, final String source) {
        final List<String> hits = new ArrayList<>();
        FORMS.forEach(
                (what, form) -> {
                    if (form.matcher(source).find()) {
                        hits.add(name + " " + what);
                    }
                });
        return hits;
    }

    // Harm: a project of another tracker can no longer be read, planned or worked, because one
    // place again takes only the ids of the tracker it was written for.
    @Test
    void noCodeOfTheServerKnowsTheFormOfOneTrackersIds() throws IOException {
        final List<String> hits = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(PLANNER)) {
            for (final Path file :
                    files.filter(each -> each.toString().contains("/src/main/java/"))
                            .filter(each -> each.toString().endsWith(".java"))
                            .toList()) {
                read++;
                if (!OWN_IDS.contains(file.getFileName().toString())) {
                    hits.addAll(hits(file.getFileName().toString(), Files.readString(file)));
                }
            }
        }

        assertThat(read).as("the sources read").isGreaterThan(300);
        assertThat(hits).as("code that knows one tracker's ids").isEmpty();
    }

    // Harm: a search that finds nothing because its patterns match nothing would pass for ever.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Pattern.compile(\"ST[0-9]{1,5}\")",
                "Pattern.compile(\"[A-Z]{1,4}[0-9]{1,5}(\\\\.[0-9]{1,3})?\")",
                "Pattern.compile(\"(\" + NAME.pattern() + \")#([1-9][0-9]{0,8})\")",
                "+ \"#[1-9][0-9]{0,8}\")",
                "Pattern.compile(\"[A-Z]+-[1-9][0-9]*\")",
                "reference.substring(0, reference.indexOf('#'))",
                "a.lastIndexOf('#')",
                "issue.replace('#', '-')",
                "id.split(\"#\")",
                "issue.repository() + \"#\" + number"
            })
    void eachWayAnIdWasTakenApartIsFound(final String code) {
        assertThat(hits("Planted.java", code)).as(code).isNotEmpty();
    }
}
