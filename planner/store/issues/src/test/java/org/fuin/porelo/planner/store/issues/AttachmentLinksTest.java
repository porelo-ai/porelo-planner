package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.issues.AttachmentLinks.Attachment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The attachments a text links, read and written for a tracker with invented addresses. */
class AttachmentLinksTest {

    private static final String AT = "https://files.example.org/a/";

    private static final AttachmentLimits LIMITS =
            new AttachmentLimits(
                    Map.of("image/png", 10_000_000L, "video/mp4", 25_000_000L),
                    10_000_000L,
                    25_000_000L,
                    List.of("image/png"),
                    // The second has no slash at its end, so a longer host begins with it too.
                    List.of(AT, "https://more.example.org"),
                    null);

    private static List<Attachment> listed(final String text) {
        return AttachmentLinks.of(text, LIMITS);
    }

    @Test
    void bothFormsInTheSectionAndALinkInTheTextAreListedInOrder() {
        // Harm: files of a tracker the planner does not know by name are never seen.
        final List<Attachment> found =
                listed(
                        "Covers it, see [the log]("
                                + AT
                                + "0).\n\n## Attachments\n\n![shot.png]("
                                + AT
                                + "1)\n[walk.mp4]("
                                + AT
                                + "2) (1.2 MB)\n[by hand]("
                                + AT
                                + "3)\nSee ![this]("
                                + AT
                                + "4) too.\n\n## Findings\n\n- ![x](https://more.example.org/5)\n");

        assertThat(found)
                .extracting(
                        Attachment::name,
                        Attachment::address,
                        Attachment::image,
                        Attachment::size,
                        Attachment::inSection)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "the log", AT + "0", false, null, false),
                        org.assertj.core.groups.Tuple.tuple("shot.png", AT + "1", true, null, true),
                        org.assertj.core.groups.Tuple.tuple(
                                "walk.mp4", AT + "2", false, 1_200_000L, true),
                        org.assertj.core.groups.Tuple.tuple("by hand", AT + "3", false, null, true),
                        org.assertj.core.groups.Tuple.tuple("this", AT + "4", true, null, false),
                        org.assertj.core.groups.Tuple.tuple(
                                "x", "https://more.example.org/5", true, null, false));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://other.example.org/a/1",
                "https://evil.example.net/?to=https://files.example.org/a/1",
                "http://files.example.org/a/1",
                "https://files.example.org.evil.example/a/1",
                "https://more.example.org.evil.example/1",
                "https://more.example.org@evil.example/1",
                "https://more.example.org:8443/1",
                "https://someone@files.example.org/a/1",
                "https://files.example.org/a/../secret",
                "https://files.example.org/a/./1",
                "https://files.example.org/a/..",
                "https://files.example.org/a/%2e%2E/secret",
                "https://files.example.org/a/..%2Fsecret",
                "https://files.example.org/a/..%5csecret",
                "https://files.example.org/a/..\\secret",
                "https://files.example.org/a/1\u00012",
                "https://files.example.org/a/1\u00a02",
                "https://files.example.org/a/1\u202e2"
            })
    void anAddressThatIsNotTheTrackersIsNeverListed(final String address) {
        // Harm: a text makes the planner fetch, with the person's login, an address of its choice.
        assertThat(listed("## Attachments\n\n![a.png](" + address + ")\n"))
                .as("in the section")
                .isEmpty();
        assertThat(listed("See [a](" + address + ").")).as("in the text").isEmpty();
        assertThat(listed("<img alt=\"a.png\" src=\"" + address + "\" />\n"))
                .as("as an image tag")
                .isEmpty();
        assertThat(listed(address + "\n")).as("standing by itself").isEmpty();
        assertThatThrownBy(() -> AttachmentLinks.add(LIMITS, address, "a.png", "image/png", 1))
                .as("nor is a line written for it")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "```\n%s\n```\n",
                "~~~~ text\n```\n%s\n~~~~\n",
                "```\n%s\n",
                "> ```\n> %s\n> ```\n",
                "- An item\n\n      ```\n      %s\n      ```\n",
                "Text.\n\n    %s\n",
                "See `%s` there.\n",
                "See ``a ` %s`` there.\n",
                "A `span over\n%s lines` here.\n",
                "<!-- %s -->\n",
                "<!--\n\n%s\n\n-->\n",
                "<pre>\n%s\n</pre>\n",
                "\\[a.png](" + AT + "1)\n"
            })
    void aLinkInACodeBlockInlineCodeOrACommentIsNotListed(final String around) {
        // Harm: an example in a text is shown, and fetched, as if somebody had attached it.
        final String link = "![a.png](" + AT + "1)";

        assertThat(listed(around.replace("%s", link))).as("alone").isEmpty();
        assertThat(listed("## Attachments\n\n" + around.replace("%s", link)))
                .as("in the section")
                .isEmpty();
        assertThat(listed(around.replace("%s", "<img alt=\"a.png\" src=\"" + AT + "1\" />")))
                .as("an image tag")
                .isEmpty();
        assertThat(listed(around.replace("%s", AT + "1"))).as("a bare address").isEmpty();
    }

    @Test
    void anImageTagAndABareAddressAreListedAsLinksInAPersonsWords() {
        // Harm: a picture or a video everybody sees on the tracker is missing here.
        final List<Attachment> found =
                listed(
                        "<img width=\"1200\" height=\"630\" alt=\"The &quot;new&quot; page\" src=\""
                                + AT
                                + "1\" />\n\n"
                                + AT
                                + "2\n\nSee **"
                                + AT
                                + "3** and ("
                                + AT
                                + "a%20(b).mp4).\n<IMG src='"
                                + AT
                                + "5/plan%20b.png'><img src="
                                + AT
                                + "6 alt=\"\">\n\n## Attachments\n\n<img alt=\"in.png\" src=\""
                                + AT
                                + "7\">\n\n"
                                + AT
                                + "8\n");

        assertThat(found)
                .extracting(Attachment::name, Attachment::address, Attachment::image)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("The \"new\" page", AT + "1", true),
                        org.assertj.core.groups.Tuple.tuple("2", AT + "2", false),
                        org.assertj.core.groups.Tuple.tuple("3", AT + "3", false),
                        org.assertj.core.groups.Tuple.tuple("a (b).mp4", AT + "a%20(b).mp4", false),
                        org.assertj.core.groups.Tuple.tuple(
                                "plan b.png", AT + "5/plan%20b.png", true),
                        org.assertj.core.groups.Tuple.tuple("6", AT + "6", true),
                        org.assertj.core.groups.Tuple.tuple("in.png", AT + "7", true),
                        org.assertj.core.groups.Tuple.tuple("8", AT + "8", false));
        assertThat(found)
                .as("a person's own words, which no removal touches")
                .allSatisfy(
                        each -> {
                            assertThat(each.inSection()).isFalse();
                            assertThat(each.entry()).isEmpty();
                        });
    }

    @Test
    void anImageTagsNumberedCharactersAreReadAsABrowserReadsThem() {
        // Harm: a picture is fetched from a wrong address and saved under a wrong name.
        assertThat(
                        listed(
                                "<img alt=\"Bob&#39;s &#x1F4f7;.png\" src=\""
                                        + AT
                                        + "1?x=1&#38;y=2&#x26;z=3\">\n"))
                .extracting(Attachment::name, Attachment::address)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "Bob's \ud83d\udcf7.png", AT + "1?x=1&y=2&z=3"));
        final String none = "&#0; &#xD800; &#1114112; &#99999999999; &#x; &#39.png";
        assertThat(listed("<img alt=\"" + none + "\" src=\"" + AT + "1\">\n"))
                .as("a number of no character stays as written")
                .extracting(Attachment::name)
                .containsExactly(none);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "<a href=\"%s\">the file</a>",
                "<img alt=\"%s\">",
                "<img src=\"https://other.example.org/1\" alt=\"%s\">",
                "x%s",
                "https://other.example.org/?to=%s"
            })
    void anAddressInsideAnotherTagOrAddressStandsNotByItself(final String around) {
        // Harm: what a text only mentions in passing is shown as a file somebody attached.
        assertThat(listed(around.replace("%s", AT + "1") + "\n")).isEmpty();
    }

    @Test
    void anEntryOfTheSectionIsListedOnceThoughItsWordsAreAnAddress() {
        // Harm: one file stands twice in the list, or its entry can no longer be taken out.
        final String file = "- m.mp4 (1.2 MB)\n\n  [m.mp4](" + AT + "1)";
        final String image = "- ![a.png](" + AT + "2)";
        final String own = "- [" + AT + "3](" + AT + "3)";
        final List<Attachment> found =
                listed("## Attachments\n\n" + image + "\n" + own + "\n" + file + "\n");

        assertThat(found)
                .extracting(Attachment::address, Attachment::entry)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(AT + "2", image),
                        org.assertj.core.groups.Tuple.tuple(AT + "3", own),
                        org.assertj.core.groups.Tuple.tuple(AT + "1", file));
        assertThat(found)
                .allSatisfy(
                        each ->
                                assertThat(AttachmentLinks.remove(found, each).entry())
                                        .as("still removable")
                                        .isEqualTo(each.entry()));
    }

    @Test
    void whatOnlyLooksLikeCodeOrACommentHidesNoLink() {
        // Harm: a file somebody attached is not seen because of a stray character before it.
        for (final String text :
                List.of(
                        "A ` alone.\n\n%s\n",
                        "An \\`escaped %s` tick.\n",
                        "`<!--` is code, %s\n",
                        "<!-- done --> %s\n",
                        "```\ncode\n```\n%s\n",
                        "- An item\n\n    %s\n",
                        "[open %s\n",
                        "[b [c] %s\n")) {
            assertThat(listed(text.replace("%s", "![a.png](" + AT + "1)")))
                    .as(text)
                    .extracting(Attachment::address)
                    .containsExactly(AT + "1");
        }
    }

    @Test
    void aThumbnailThatLinksItsFileNamesBothAddresses() {
        // Harm: one of two files a text links is left out.
        assertThat(listed("[![small.png](" + AT + "s)](" + AT + "b \"Big\")\n"))
                .extracting(Attachment::name, Attachment::address, Attachment::image)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("small.png", AT + "b", false),
                        org.assertj.core.groups.Tuple.tuple("small.png", AT + "s", true));
    }

    @Test
    void eachOccurrenceHasAnIdOfItsOwnThatRepeatsNoAddress() {
        // Harm: a person removes or fetches another file than the one chosen, or a caller makes up
        // an id that names an address no text links.
        final String line = "![a.png](" + AT + "1)\n";
        final List<Attachment> found =
                listed(line + "\n## Attachments\n\n" + line + line + "![b.png](" + AT + "2)\n");

        assertThat(found).hasSize(4);
        assertThat(found).extracting(Attachment::id).doesNotHaveDuplicates();
        assertThat(found)
                .extracting(Attachment::id)
                .allSatisfy(id -> assertThat(id).matches("[0-9a-f]{32}"));
        assertThat(listed(line)).extracting(Attachment::id).containsExactly(found.getFirst().id());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "a](https://x) [b.png",
                "a](https://files.example.org/a/9) ![b.png",
                "plain name (2).png",
                "[x].png",
                "a`b`c.png",
                "one ` tick.png",
                "*b* _u_ ~s~.png",
                "&lt;b&gt; & <i>.png",
                "<!-- x.png",
                "<pre x.png",
                "<details open>.png",
                "<h1 x>.png",
                "caf\u00e9 \ud83d\udcf7.png",
                "!.png",
                "# x.png",
                "- x.png",
                "+ x.png",
                "> x.png",
                "1. x.png",
                "2026) x.png",
                "www.example.net.png",
                "a  b.png"
            })
    void aNameComesBackAsItWasGivenAndMakesOneLink(final String given) {
        // Harm: a file's name ends its link and starts another, so a click opens a foreign page.
        // A name holds no path, so its slashes alone are written otherwise.
        final String name = given.replace('/', '_');
        for (final String type : List.of("image/png", "video/mp4")) {
            final AttachmentEdit.Add add =
                    AttachmentLinks.add(LIMITS, AT + "1(2)", given, type, 1_234_567);
            final String text =
                    BodySections.edited(
                            "AA1",
                            "Covers it.\n",
                            org.fuin.porelo.planner.store.TextEdit.of(
                                    org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE, add));

            assertThat(listed(text))
                    .as(add.entry())
                    .singleElement()
                    .satisfies(
                            each -> {
                                assertThat(each.name()).isEqualTo(name);
                                assertThat(each.address()).isEqualTo(AT + "1(2)");
                                assertThat(each.image()).isEqualTo(type.equals("image/png"));
                                assertThat(each.inSection()).isTrue();
                            });
            assertThat(AttachmentLinks.name(add)).as("as a message names it").isEqualTo(name);
        }
    }

    @Test
    void aSizeIsReadBackAsItWasWrittenInWords() {
        // Harm: a file is shown a thousand times larger or smaller than it is.
        for (final Map.Entry<Long, Long> size :
                Map.of(
                                0L, 0L,
                                999L, 999L,
                                1_000L, 1_000L,
                                830_049L, 830_000L,
                                999_949L, 999_900L,
                                999_950L, 1_000_000L,
                                1_234_567L, 1_200_000L,
                                25_000_000L, 25_000_000L)
                        .entrySet()) {
            final String line =
                    AttachmentLinks.add(LIMITS, AT + "1", "a.mp4", "video/mp4", size.getKey())
                            .entry();
            assertThat(listed("## Attachments\n\n" + line))
                    .as(line)
                    .singleElement()
                    .extracting(Attachment::size)
                    .isEqualTo(size.getValue());
        }
    }

    @Test
    void aNameIsOneShortLineWithNothingHiddenAndNoPath() {
        // Harm: a file's name shows another ending than it has, or names a place outside the
        // folder it is saved to.
        assertThat(AttachmentLinks.cleanName("photo\u202egnp.exe")).isEqualTo("photognp.exe");
        assertThat(AttachmentLinks.cleanName("a\r\nb\u0000\u200b\u2028c\ud800.png"))
                .isEqualTo("a b c.png");
        assertThat(AttachmentLinks.cleanName("../../etc/passwd")).doesNotContain("/");
        assertThat(AttachmentLinks.cleanName("C:\\x\\a.png")).doesNotContain("\\");
        for (final String nothing : List.of("", "  ", ".", "..", "\u200b", " .. ", "\n")) {
            assertThat(AttachmentLinks.cleanName(nothing)).as("of nothing").isEqualTo("attachment");
        }
        for (final String longest :
                List.of(
                        "\u00e4".repeat(300) + ".png",
                        "\ud83d\udcf7".repeat(100) + ".png",
                        "a." + "b".repeat(400),
                        "a" + " ".repeat(400) + "b.png")) {
            final String name = AttachmentLinks.cleanName(longest);
            assertThat(name.getBytes(StandardCharsets.UTF_8).length).isBetween(1, 255);
            assertThat(name).doesNotContain("\ufffd").doesNotContain("?");
            assertThat(AttachmentLinks.cleanName(name)).as("cleaned again").isEqualTo(name);
        }
        assertThat(AttachmentLinks.cleanName("\u00e4".repeat(300) + ".png")).endsWith("\u00e4.png");
    }

    @Test
    void aVideoIsOneEntryWhoseLinkStandsAlone() {
        // Harm: a video the planner attached cannot be fetched from a private repository, since
        // its page shows none; or it is listed twice, once for each of its parts.
        final AttachmentEdit.Add add =
                AttachmentLinks.add(LIMITS, AT + "1", "m.mp4", "video/mp4", 1_234_567);

        assertThat(add.entry()).isEqualTo("- m.mp4 (1.2 MB)\n\n  [m.mp4](" + AT + "1)");
        assertThat(listed("## Attachments\n\n" + add.entry() + "\n"))
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.size()).isEqualTo(1_200_000L);
                            assertThat(each.inSection()).isTrue();
                            assertThat(each.entry()).isEqualTo(add.entry());
                        });
        assertThat(AttachmentLinks.add(LIMITS, AT + "1", "a.png", "image/png", 1).entry())
                .as("an image")
                .isEqualTo("- ![a.png](" + AT + "1)");
    }

    @Test
    void aLinkAPersonWroteIsAnEntryOfItsOwnLineAlone() {
        // Harm: a file a person linked cannot be taken out, or takes the person's words with it.
        final String link = "[m.mp4](" + AT + "1)";
        for (final Map.Entry<String, Boolean> line :
                Map.of(
                                link + " (1.2 MB)",
                                true,
                                "- " + link + " (1.2 MB)",
                                true,
                                "* " + link,
                                false,
                                link,
                                false,
                                "- See the talk (1.2 MB)\n\n  " + link,
                                false,
                                "- m.mp4 (long)\n\n  " + link,
                                false)
                        .entrySet()) {
            final String written = line.getKey();
            assertThat(listed("## Attachments\n\n" + written + "\n"))
                    .as(written)
                    .singleElement()
                    .satisfies(
                            each -> {
                                assertThat(each.inSection()).isTrue();
                                assertThat(each.size())
                                        .isEqualTo(line.getValue() ? 1_200_000L : null);
                                assertThat(each.entry())
                                        .isEqualTo(
                                                written.substring(written.lastIndexOf('\n') + 1));
                            });
        }
    }

    @Test
    void aRemovalNamesTheWholeEntryAndHowManyEqualOnesStay() {
        // Harm: one of two equal lines taken out takes the other with it.
        final String line = "![a.png](" + AT + "1)";
        final List<Attachment> found =
                listed(line + "\n\n## Attachments\n\n" + line + "\n" + line + "\n");

        assertThat(AttachmentLinks.remove(found, found.get(1)))
                .isEqualTo(new AttachmentEdit.Remove(AT + "1", line, 1));
        assertThatThrownBy(() -> AttachmentLinks.remove(found, found.getFirst()))
                .as("a link in the text is a person's words")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void manyLinksInOneLineHoldNoCopyOfItEach() {
        // Harm: one issue anybody may open fills the planner's memory once somebody looks at it.
        final String text = ("[a](" + AT + "1) ").repeat(1_000);
        final List<Attachment> found = listed(text);
        assertThat(found).hasSize(1_000);
        assertThat(found.stream().mapToLong(each -> each.entry().length()).sum())
                .as("characters held beside the text's own")
                .isLessThanOrEqualTo(text.length());
    }

    @Test
    void aTextOfNothingButOpenedLinksIsReadInTime() {
        // Harm: one text somebody wrote holds the planner's processor for minutes.
        for (final String piece :
                List.of(
                        "[",
                        "![",
                        "[a](",
                        "](",
                        "[a](<",
                        "`",
                        "<!--",
                        "[]",
                        "<img ",
                        "<img a=\"",
                        "<img src='\" a=\"' ",
                        "https://",
                        "https://a)",
                        "[https://a ")) {
            final String text = piece.repeat(BodySections.LONGEST / piece.length());
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(20), () -> listed(text), piece);
        }
    }
}
