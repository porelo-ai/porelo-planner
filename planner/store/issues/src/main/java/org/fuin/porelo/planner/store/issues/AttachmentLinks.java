package org.fuin.porelo.planner.store.issues;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The attachments an item's text links: found in the text, written as entries of the section
 * Attachments, their names cleaned and their sizes put in words. The one place for these rules;
 * whose address a link names is decided by the beginnings its tracker declares.
 */
public final class AttachmentLinks {

    /** The most bytes of UTF-8 a name holds, as a file system takes it. */
    private static final int MOST_NAME = 255;

    /** The longest ending kept when a long name is cut, in bytes with its dot. */
    private static final int MOST_ENDING = 16;

    /** The name of a file that brought none. */
    private static final String UNNAMED = "attachment";

    /** How deep parentheses may nest in a link's address, as Markdown readers bound it. */
    private static final int MOST_NESTED = 32;

    /** The longest tag read, so that many opened and never closed cost no square of the text. */
    private static final int MOST_TAG = 4_096;

    /** What before an address lets it stand by itself, as Markdown readers link one. */
    private static final String BEFORE_ADDRESS = "*_~(>";

    /** What at an address's end belongs to the sentence around it. */
    private static final String AFTER_ADDRESS = "?!.,:;*_~'\"\\";

    /** The characters of a name Markdown would read as more than text; {@code <} is an entity. */
    private static final String ESCAPED = "\\`*_~[]()&";

    /** What at a name's beginning opens a list, a heading or a quote, up to the sign to escape. */
    private static final Pattern OPENS_BLOCK = Pattern.compile("[-+#>]|[0-9]{1,9}[.)](?= |$)");

    private static final Pattern SIZE =
            Pattern.compile("(\\d{1,3}) B|(\\d{1,3})(?:\\.(\\d))? (KB|MB)");

    private static final Pattern LIST_ITEM =
            Pattern.compile("[ \\t]*(?:[-*+]|[0-9]{1,9}[.)])(?:[ \\t]+|$)");

    private static final Pattern HEADING = Pattern.compile(" {0,3}#{1,6}(?:[ \\t].*)?");

    private static final Pattern PRE_CLOSED = Pattern.compile("(?i)</pre\\s*>");

    private static final Pattern ENTITY = Pattern.compile("&(lt|gt|amp|quot);");

    private static final Pattern NUMBERED =
            Pattern.compile("&(?:(lt|gt|amp|quot)|#(?:([0-9]{1,7})|[xX]([0-9a-fA-F]{1,6})));");

    private AttachmentLinks() {}

    /**
     * An attachment a text links.
     *
     * @param id names this one link of the text; opaque, and never holds the address
     * @param name the file's name as the text gives it, cleaned
     * @param address the address as the text links it
     * @param image whether it is linked as an image
     * @param size its bytes as the text says them, rounded, or null when it says none
     * @param inSection whether it is an entry of the section Attachments, which can be taken out,
     *     or a link in a person's words
     * @param entry the whole entry, its lines parted by line feeds; empty for a link in a person's
     *     words
     */
    public record Attachment(
            String id,
            String name,
            String address,
            boolean image,
            @Nullable Long size,
            boolean inSection,
            String entry) {}

    /**
     * A link of any address.
     *
     * @param start where it starts in the text
     * @param first the index of its entry's first line
     * @param at the index of the line it starts in, its entry's last
     * @param whole whether its entry holds nothing else, so it can be taken out
     * @param entry the entry, empty for a link among other words: a line of many links would be
     *     held once for each of them
     */
    record Link(
            int start,
            int first,
            int at,
            boolean image,
            String name,
            String address,
            @Nullable Long size,
            boolean whole,
            String entry) {}

    /**
     * Finds the attachments of a text: the entries of its section Attachments, and links, image
     * tags and addresses standing by themselves elsewhere, outside code blocks, inline code and
     * comments.
     *
     * @param text the item's text as held
     * @param limits what the tracker declares, whose addresses alone are attachments
     * @return the attachments in the text's order
     * @throws IllegalArgumentException for a text longer than the planner reads
     */
    public static List<Attachment> of(final String text, final AttachmentLimits limits) {
        final BodySections body = BodySections.read(text);
        final int[] section = body.attachmentLines();
        final Map<String, Integer> seen = new HashMap<>();
        final List<Attachment> found = new ArrayList<>();
        for (final Link link : body.links()) {
            if (!named(link.address(), limits)) {
                continue;
            }
            found.add(
                    new Attachment(
                            id(link.address(), seen.merge(link.address(), 1, Integer::sum)),
                            cleanName(link.name()),
                            link.address(),
                            link.image(),
                            link.size(),
                            link.whole() && link.at() >= section[0] && link.at() < section[1],
                            link.entry()));
        }
        return List.copyOf(found);
    }

    /**
     * Makes the change that links an uploaded file.
     *
     * @param limits what the tracker declares
     * @param address the address the tracker gave the file
     * @param name the file's name, cleaned here
     * @param contentType the file's type, which says whether it is linked as an image
     * @param size the file's bytes
     * @return the change
     * @throws IllegalArgumentException for an address that is none of the tracker's, since its
     *     entry would never be listed
     */
    public static AttachmentEdit.Add add(
            final AttachmentLimits limits,
            final String address,
            final String name,
            final String contentType,
            final long size) {
        if (!named(address, limits)) {
            throw new IllegalArgumentException(
                    "The address is none the tracker serves its attachments under");
        }
        return new AttachmentEdit.Add(
                address,
                Form.written(
                        escaped(cleanName(name)),
                        address.replace("(", "\\(").replace(")", "\\)"),
                        limits.images().contains(contentType),
                        size));
    }

    /**
     * Makes the change that takes out one listed attachment, leaving every other equal entry.
     *
     * @param listed every attachment of the text, as {@link #of} answers them
     * @param one the one to take out
     * @return the change
     * @throws IllegalArgumentException for a link in a person's words, which no removal touches
     */
    public static AttachmentEdit.Remove remove(
            final List<Attachment> listed, final Attachment one) {
        if (!one.inSection() || !listed.contains(one)) {
            throw new IllegalArgumentException(
                    "Only an entry of the section Attachments is removed");
        }
        final long equal =
                listed.stream()
                        .filter(each -> each.inSection() && each.entry().equals(one.entry()))
                        .count();
        return new AttachmentEdit.Remove(one.address(), one.entry(), (int) equal - 1);
    }

    /**
     * The name of the file a change links or takes out, for a message.
     *
     * @param edit the change
     * @return the cleaned name
     */
    public static String name(final AttachmentEdit edit) {
        final List<String> lines = List.of(edit.entry().split("\n", -1));
        final List<Link> links = links(lines, new boolean[lines.size()]);
        return cleanName(links.isEmpty() ? "" : links.getFirst().name());
    }

    /**
     * Cleans a file's name: one line without control, text-turning or invisible characters and
     * without a path, at most 255 bytes of UTF-8 with its ending kept, and never empty.
     *
     * @param name the name as given
     * @return the name to show, to write and to save under
     */
    public static String cleanName(final String name) {
        final StringBuilder clean = new StringBuilder();
        boolean broken = false;
        for (final int point : name.codePoints().toArray()) {
            final int type = Character.getType(point);
            if (point >= '\t' && point <= '\r'
                    || point == 0x85
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR) {
                if (!broken) {
                    clean.append(' ');
                }
                broken = true;
                continue;
            }
            if (Writes.Reason.unshown(point) || invisible(point)) {
                continue;
            }
            broken = false;
            if (point == '/' || point == '\\') {
                clean.append('_');
            } else {
                clean.appendCodePoint(type == Character.SPACE_SEPARATOR ? ' ' : point);
            }
        }
        final String whole = clean.toString().strip();
        // The two names a folder gives itself and its parent.
        if (whole.isEmpty() || whole.equals(".") || whole.equals("..")) {
            return UNNAMED;
        }
        if (bytes(whole) <= MOST_NAME) {
            return whole;
        }
        final int dot = whole.lastIndexOf('.');
        final String ending =
                dot > 0 && bytes(whole.substring(dot)) <= MOST_ENDING ? whole.substring(dot) : "";
        return cut(whole.substring(0, whole.length() - ending.length()), MOST_NAME - bytes(ending))
                        .stripTrailing()
                + ending;
    }

    /** The characters shown as nothing that are no format character. */
    private static boolean invisible(final int point) {
        return point == 0x34F
                || point == 0x1160
                || point == 0x17B4
                || point == 0x17B5
                || point >= 0x180B && point <= 0x180F
                || point >= 0xFE00 && point <= 0xFE0F
                || point == 0xFFA0
                || point >= 0xE0100 && point <= 0xE01EF;
    }

    private static int bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** The longest beginning of whole characters that takes no more bytes than given. */
    private static String cut(final String text, final int most) {
        int held = 0;
        int end = 0;
        while (end < text.length()) {
            final int next = text.offsetByCodePoints(end, 1);
            held += bytes(text.substring(end, next));
            if (held > most) {
                break;
            }
            end = next;
        }
        return text.substring(0, end);
    }

    /**
     * Writes a name as Markdown shows it, so that it neither ends a link nor opens anything.
     *
     * @param name the cleaned name
     * @return the name with what Markdown would read escaped
     */
    public static String escaped(final String name) {
        final Matcher opens = OPENS_BLOCK.matcher(name);
        final int opening = opens.lookingAt() ? opens.end() - 1 : -1;
        final StringBuilder text = new StringBuilder();
        for (int at = 0; at < name.length(); at++) {
            final char each = name.charAt(at);
            if (each == '<') {
                // Behind a backslash the body's own check would still read a tag or a comment.
                text.append("&lt;");
                continue;
            }
            final boolean host = each == '.' && name.regionMatches(true, at - 3, "www", 0, 3);
            if (ESCAPED.indexOf(each) >= 0 || at == opening || host) {
                text.append('\\');
            }
            text.append(each);
        }
        return text.toString();
    }

    private static String unescaped(final String text) {
        final StringBuilder plain = new StringBuilder();
        final Matcher entity = ENTITY.matcher(text);
        int at = 0;
        while (at < text.length()) {
            final char each = text.charAt(at);
            if (each == '\\' && at + 1 < text.length() && punctuation(text.charAt(at + 1))) {
                plain.append(text.charAt(at + 1));
                at += 2;
            } else if (each == '&' && entity.region(at, text.length()).lookingAt()) {
                plain.append(sign(entity.group(1)));
                at = entity.end();
            } else {
                plain.append(each);
                at++;
            }
        }
        return plain.toString();
    }

    /** An attribute's value as a browser reads it, where a backslash is only itself. */
    private static String attribute(final String value) {
        return NUMBERED.matcher(value)
                .replaceAll(found -> Matcher.quoteReplacement(character(found)));
    }

    /** The character an entity stands for, or the entity as written for a number of none. */
    private static String character(final java.util.regex.MatchResult entity) {
        if (entity.group(1) != null) {
            return sign(entity.group(1));
        }
        final int point =
                entity.group(2) != null
                        ? Integer.parseInt(entity.group(2))
                        : Integer.parseInt(entity.group(3), 16);
        final boolean stands =
                point != 0
                        && Character.isValidCodePoint(point)
                        && Character.getType(point) != Character.SURROGATE;
        return stands ? Character.toString(point) : entity.group();
    }

    private static String sign(final String entity) {
        return switch (entity) {
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            default -> "&";
        };
    }

    /** The name an address gives its file: its path's last part. */
    private static String fileName(final String address) {
        final URI parsed = https(address);
        final String path = parsed == null ? "" : parsed.getPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static boolean punctuation(final char each) {
        return each > ' ' && each < 0x7F && !Character.isLetterOrDigit(each);
    }

    /** A size in decimal units, with one decimal from a thousand bytes on. */
    private static String words(final long size) {
        if (size < 0) {
            throw new IllegalArgumentException("A file has no fewer than no bytes");
        }
        if (size < 1_000) {
            return size + " B";
        }
        // A size that rounds up to a thousand of the smaller unit is one of the larger.
        final boolean small = size < 999_950;
        final long tenths = small ? (size + 50) / 100 : (size + 50_000) / 100_000;
        return String.format(
                Locale.ROOT, "%d.%d %s", tenths / 10, tenths % 10, small ? "KB" : "MB");
    }

    private static @Nullable Long size(final @Nullable String words) {
        final Matcher size = SIZE.matcher(words == null ? "" : words);
        if (!size.matches()) {
            return null;
        }
        if (size.group(1) != null) {
            return Long.valueOf(size.group(1));
        }
        final long tenths =
                Long.parseLong(size.group(2)) * 10
                        + (size.group(3) == null ? 0 : Long.parseLong(size.group(3)));
        return tenths * (size.group(4).equals("KB") ? 100 : 100_000);
    }

    /** Differs for each link of one address and shows nothing of it. */
    private static String id(final String address, final int occurrence) {
        try {
            final byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest((occurrence + " " + address).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Whether an address is one the tracker serves attachments under. It is parsed before it is
     * compared: a beginning alone would let a longer host, or a path that climbs out, through.
     */
    private static boolean named(final String address, final AttachmentLimits limits) {
        if (address.codePoints()
                .anyMatch(
                        point ->
                                Character.isWhitespace(point)
                                        || Character.isSpaceChar(point)
                                        || Writes.Reason.unshown(point)
                                        || invisible(point)
                                        || point == '\\')) {
            return false;
        }
        final URI parsed = https(address);
        if (parsed == null) {
            return false;
        }
        final String path = parsed.getRawPath().toLowerCase(Locale.ROOT);
        if (path.contains("%2e") || path.contains("%2f") || path.contains("%5c")) {
            return false;
        }
        for (final String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        for (final String beginning : limits.addresses()) {
            final URI served = https(beginning);
            if (served != null
                    && address.startsWith(beginning)
                    && served.getHost().equals(parsed.getHost())
                    && served.getPort() == parsed.getPort()) {
                return true;
            }
        }
        return false;
    }

    /** The address parsed, or null when it is no https address of a host without a user. */
    private static @Nullable URI https(final String address) {
        try {
            final URI parsed = new URI(address);
            return "https".equals(parsed.getScheme())
                            && parsed.getHost() != null
                            && parsed.getRawUserInfo() == null
                            && parsed.getRawPath() != null
                    ? parsed
                    : null;
        } catch (final URISyntaxException e) {
            return null;
        }
    }

    /**
     * Finds every inline link and image, image tag and address standing by itself outside code and
     * comments, whatever its address.
     *
     * @param lines the text's lines without their endings
     * @param fenced which lines stand in a closed code block of the text's own level
     * @return the links in the text's order
     */
    static List<Link> links(final List<String> lines, final boolean[] fenced) {
        final boolean[] code = code(lines, fenced);
        final int[] starts = new int[lines.size()];
        final StringBuilder text = new StringBuilder();
        for (int at = 0; at < lines.size(); at++) {
            starts[at] = text.length();
            text.append(lines.get(at)).append('\n');
        }
        final Scan scan = new Scan(text.toString(), lines, starts, code);
        int at = 0;
        while (at < lines.size()) {
            if (code[at] || lines.get(at).isBlank()) {
                at++;
                continue;
            }
            final int first = at++;
            // Neither a link nor inline code runs past its paragraph, list item or heading.
            while (at < lines.size()
                    && !code[at]
                    && !lines.get(at).isBlank()
                    && !HEADING.matcher(lines.get(at - 1)).matches()
                    && !HEADING.matcher(lines.get(at)).matches()
                    && !LIST_ITEM.matcher(lines.get(at)).lookingAt()) {
                at++;
            }
            scan.block(starts[first], at < lines.size() ? starts[at] : text.length());
        }
        scan.found.addAll(scan.bare);
        scan.found.sort(Comparator.comparingInt(Link::start));
        return scan.found;
    }

    /**
     * Which lines are code: those of the text's own closed blocks, those of a block in a list item
     * or a quote, those after a fence that never closes, and those set in by four columns outside a
     * list.
     */
    private static boolean[] code(final List<String> lines, final boolean[] fenced) {
        final boolean[] code = fenced.clone();
        BodySections.@Nullable Fence open = null;
        int column = 0;
        boolean quoted = false;
        boolean list = false;
        boolean paragraph = false;
        for (int at = 0; at < code.length; at++) {
            final String line = lines.get(at);
            if (fenced[at]) {
                paragraph = false;
                continue;
            }
            final boolean blank = line.isBlank();
            final int indent = indent(line);
            if (open != null) {
                final boolean left =
                        quoted ? !line.stripLeading().startsWith(">") : !blank && indent < column;
                if (!left) {
                    code[at] = true;
                    open.inside(unquoted(line).strip());
                    if (!open.open()) {
                        open = null;
                    }
                    continue;
                }
                open = null;
            }
            if (blank) {
                paragraph = false;
                continue;
            }
            final Matcher item = LIST_ITEM.matcher(line);
            final boolean opensItem = item.lookingAt() && (list || indent < 4);
            if (!list && !opensItem && indent >= 4 && !paragraph) {
                code[at] = true;
                continue;
            }
            list = opensItem || list && (indent > 0 || paragraph);
            String rest = unquoted(line);
            Matcher marker = LIST_ITEM.matcher(rest);
            while (marker.lookingAt() && marker.end() > 0) {
                rest = unquoted(rest.substring(marker.end()));
                marker = LIST_ITEM.matcher(rest);
            }
            final BodySections.Fence fence = new BodySections.Fence();
            if (fence.inside(rest.strip())) {
                code[at] = true;
                open = fence;
                quoted = line.stripLeading().startsWith(">");
                final int before = line.length() - rest.stripLeading().length();
                // A fence at the text's own level runs on whatever stands left of it.
                column = list ? before : 0;
                paragraph = false;
                continue;
            }
            paragraph = !HEADING.matcher(line).matches();
        }
        return code;
    }

    private static int indent(final String line) {
        int columns = 0;
        for (int at = 0; at < line.length(); at++) {
            if (line.charAt(at) == '\t') {
                columns += 4 - columns % 4;
            } else if (line.charAt(at) == ' ') {
                columns++;
            } else {
                break;
            }
        }
        return columns;
    }

    /** The line without the marks of the quotes it stands in. */
    private static String unquoted(final String line) {
        String rest = line;
        while (rest.stripLeading().startsWith(">")) {
            rest = rest.stripLeading().substring(1);
        }
        return rest;
    }

    /**
     * An entry of the section around one link.
     *
     * @param first the index of its first line; its last is the link's
     * @param size the bytes it says, or null
     */
    private record Entry(int first, @Nullable Long size) {}

    /**
     * The form of an entry, written and read here alone. An image is a list line. Any other file is
     * a list line with its name and size and, below a blank line, its link alone in a paragraph: a
     * tracker may show a video, and let it be fetched, only where its link stands alone.
     */
    private static final class Form {

        private static final Pattern BEFORE = Pattern.compile("[ \\t]*(?:[-*+][ \\t]+)?");

        private static final Pattern AFTER = Pattern.compile("(?: \\(([^()]*)\\))?[ \\t]*");

        private static final Pattern NAMED =
                Pattern.compile("[ \\t]*[-*+][ \\t]+(.*) \\(([^()]*)\\)[ \\t]*");

        /** Writes an entry from a name and an address escaped already. */
        static String written(
                final String name, final String address, final boolean image, final long size) {
            final String link = "[" + name + "](" + address + ")";
            return image ? "- !" + link : "- " + name + " (" + words(size) + ")\n\n  " + link;
        }

        /**
         * Reads the entry a link of one line makes: its line alone, as a person writes it, or with
         * the line that names it.
         *
         * @param at the index of the link's line
         * @param from where the link starts in it
         * @param to where the link ends in it
         * @param name the link's text as written
         * @return the entry, or null for a link among other words
         */
        static @Nullable Entry read(
                final List<String> lines,
                final boolean[] code,
                final int at,
                final int from,
                final int to,
                final String name,
                final boolean image) {
            final String line = lines.get(at);
            final Matcher before = BEFORE.matcher(line).region(0, from);
            final Matcher after = AFTER.matcher(line).region(to, line.length());
            if (!before.matches() || !after.matches()) {
                return null;
            }
            final boolean alone = after.group(1) == null && line.substring(0, from).isBlank();
            if (!image && alone && at >= 2 && !code[at - 2] && lines.get(at - 1).isBlank()) {
                final Matcher named = NAMED.matcher(lines.get(at - 2));
                final Long size = named.matches() ? size(named.group(2)) : null;
                // Another bullet above a person's link is no part of it.
                if (size != null && name.equals(named.group(1))) {
                    return new Entry(at - 2, size);
                }
            }
            return new Entry(at, size(after.group(1)));
        }
    }

    /** Reads the links of a text block by block, each character a bounded number of times. */
    private static final class Scan {

        /** A bracket opened and not closed yet. */
        private record Opener(int start, int name, boolean image) {}

        /** Where a link's address ends and what it is. */
        private record Target(String address, int end) {}

        private final String text;

        private final List<String> lines;

        private final int[] starts;

        private final boolean[] code;

        private final List<Link> found = new ArrayList<>();

        /** The addresses standing by themselves, in the text's order. */
        private final List<Link> bare = new ArrayList<>();

        /** Where the last comment or pre block ends, which may lie behind its own paragraph. */
        private int hidden;

        Scan(
                final String text,
                final List<String> lines,
                final int[] starts,
                final boolean[] code) {
            this.text = text;
            this.lines = lines;
            this.starts = starts;
            this.code = code;
        }

        void block(final int from, final int end) {
            final List<Opener> openers = new ArrayList<>();
            // A link holds no other: once one closed, the brackets around it open none.
            int spent = 0;
            int at = Math.max(from, hidden);
            while (at < end) {
                switch (text.charAt(at)) {
                    case '\\' -> at += 2;
                    case '`' -> at = afterCode(at, end);
                    case '<' -> at = afterTag(at, end);
                    case 'h' -> at = afterAddress(at, from, end);
                    case '!' -> {
                        if (text.startsWith("![", at)) {
                            openers.add(new Opener(at, at + 2, true));
                            at++;
                        }
                        at++;
                    }
                    case '[' -> {
                        openers.add(new Opener(at, at + 1, false));
                        at++;
                    }
                    case ']' -> {
                        if (openers.isEmpty()) {
                            at++;
                            break;
                        }
                        final Opener opener = openers.removeLast();
                        final boolean opens = opener.image() || openers.size() >= spent;
                        spent = Math.min(spent, openers.size());
                        final Target target =
                                opens && text.startsWith("(", at + 1) ? target(at + 2, end) : null;
                        if (target == null) {
                            at++;
                            break;
                        }
                        add(opener, at, target);
                        if (!opener.image()) {
                            spent = openers.size();
                        }
                        at = target.end();
                    }
                    default -> at++;
                }
            }
        }

        private void add(final Opener opener, final int close, final Target target) {
            // An address in a link's own words is no second one.
            while (!bare.isEmpty() && bare.getLast().start() > opener.start()) {
                bare.removeLast();
            }
            final int at = line(opener.start());
            final int from = opener.start() - starts[at];
            final int to = target.end() - starts[at];
            final String shown = text.substring(opener.name(), close);
            final Entry entry =
                    to <= lines.get(at).length()
                            ? Form.read(lines, code, at, from, to, shown, opener.image())
                            : null;
            final int first = entry == null ? at : entry.first();
            // An image inside a link is all the link shows, so its name is the link's.
            final Link inner = found.isEmpty() ? null : found.getLast();
            final String name =
                    inner != null && inner.start() > opener.start()
                            ? inner.name()
                            : unescaped(shown);
            found.add(
                    new Link(
                            opener.start(),
                            first,
                            at,
                            opener.image(),
                            name,
                            target.address(),
                            entry == null ? null : entry.size(),
                            entry != null,
                            entry == null ? "" : String.join("\n", lines.subList(first, at + 1))));
        }

        /** The index of the line a place of the text stands in. */
        private int line(final int start) {
            final int at = java.util.Arrays.binarySearch(starts, start);
            return at >= 0 ? at : -at - 2;
        }

        /** A link in a person's own words, which is no entry of the section. */
        private Link words(
                final int start, final boolean image, final String name, final String address) {
            final int at = line(start);
            return new Link(start, at, at, image, name, address, null, false, "");
        }

        /**
         * Reads an address that starts here and stands by itself.
         *
         * @return where it ends, or the next character where none stands
         */
        private int afterAddress(final int at, final int from, final int end) {
            if (!text.startsWith("https://", at) || at > from && !parted(at)) {
                return at + 1;
            }
            int to = at;
            int open = 0;
            while (to < end
                    && !Character.isWhitespace(text.charAt(to))
                    && "<[]`".indexOf(text.charAt(to)) < 0) {
                open += text.charAt(to) == '(' ? 1 : text.charAt(to) == ')' ? -1 : 0;
                to++;
            }
            final int read = to;
            while (AFTER_ADDRESS.indexOf(text.charAt(to - 1)) >= 0
                    || text.charAt(to - 1) == ')' && open < 0) {
                open += text.charAt(to - 1) == ')' ? 1 : 0;
                to--;
            }
            final String address = text.substring(at, to);
            final String name = fileName(address);
            // One that ends in a slash names a folder, no file.
            if (!name.isEmpty()) {
                bare.add(words(at, false, name, address));
            }
            return read;
        }

        /** Whether what stands before a place lets an address stand by itself there. */
        private boolean parted(final int at) {
            final char before = text.charAt(at - 1);
            return Character.isWhitespace(before)
                    || BEFORE_ADDRESS.indexOf(before) >= 0 && !text.startsWith("](", at - 2);
        }

        /**
         * Reads a comment, a pre block or a tag that opens here, and the image of an image's tag.
         *
         * @return where it ends, or the next character where none opens
         */
        private int afterTag(final int from, final int blockEnd) {
            final int after = afterHidden(from);
            if (after > from + 1) {
                return after;
            }
            final int end = Math.min(blockEnd, from + MOST_TAG);
            int at = from + 1;
            while (at < end && Character.isLetterOrDigit(text.charAt(at))) {
                at++;
            }
            final boolean image = text.substring(from + 1, at).equalsIgnoreCase("img");
            final Map<String, String> held = new HashMap<>();
            while (at > from + 1 && at < end) {
                final int next = blanks(at, end);
                if (next < end && (text.startsWith(">", next) || text.startsWith("/>", next))) {
                    final String address = held.getOrDefault("src", "");
                    if (image && !address.isEmpty()) {
                        final String name = held.getOrDefault("alt", "");
                        found.add(
                                words(
                                        from,
                                        true,
                                        name.isBlank() ? fileName(address) : name,
                                        address));
                    }
                    return text.indexOf('>', next) + 1;
                }
                at = next == at ? -1 : afterAttribute(next, end, held);
            }
            return from + 1;
        }

        /** Reads one attribute of a tag, the first of its name held; -1 where none stands. */
        private int afterAttribute(final int from, final int end, final Map<String, String> held) {
            final int named = until(from, end, "\"'<>/=");
            if (named == from) {
                return -1;
            }
            final String name = text.substring(from, named).toLowerCase(Locale.ROOT);
            int at = blanks(named, end);
            if (at >= end || text.charAt(at) != '=') {
                held.putIfAbsent(name, "");
                return named;
            }
            at = blanks(at + 1, end);
            final boolean quoted = at < end && "\"'".indexOf(text.charAt(at)) >= 0;
            int to = at;
            if (quoted) {
                final char quote = text.charAt(at++);
                to = at;
                while (to < end && text.charAt(to) != quote) {
                    to++;
                }
            } else {
                to = until(at, end, "\"'<>=`");
            }
            if (to >= end || !quoted && to == at) {
                return -1;
            }
            held.putIfAbsent(name, attribute(text.substring(at, to)));
            return quoted ? to + 1 : to;
        }

        /** Where whitespace or one of the characters given stands next. */
        private int until(final int from, final int end, final String stops) {
            int at = from;
            while (at < end
                    && !Character.isWhitespace(text.charAt(at))
                    && stops.indexOf(text.charAt(at)) < 0) {
                at++;
            }
            return at;
        }

        /** Where inline code ends that opens here, or the end of its ticks when none closes it. */
        private int afterCode(final int from, final int end) {
            final int ticks = ticks(from);
            int at = ticks;
            while (at < end) {
                if (text.charAt(at) != '`') {
                    at++;
                    continue;
                }
                final int close = ticks(at);
                if (close - at == ticks - from) {
                    return close;
                }
                at = close;
            }
            return ticks;
        }

        private int ticks(final int from) {
            int at = from;
            while (text.charAt(at) == '`') {
                at++;
            }
            return at;
        }

        /** Where a comment or a pre block ends that opens here, else the next character. */
        private int afterHidden(final int at) {
            if (text.startsWith("<!--", at)) {
                final int close = text.indexOf("-->", at + 4);
                hidden = close < 0 ? text.length() : close + 3;
                return hidden;
            }
            if (text.regionMatches(true, at, "<pre", 0, 4)
                    && (text.charAt(at + 4) == '>'
                            || Character.isWhitespace(text.charAt(at + 4)))) {
                final Matcher close = PRE_CLOSED.matcher(text);
                hidden = close.find(at) ? close.end() : text.length();
                return hidden;
            }
            return at + 1;
        }

        /** Reads a link's address, an optional title and the parenthesis that closes it. */
        private @Nullable Target target(final int from, final int end) {
            int at = blanks(from, end);
            final StringBuilder address = new StringBuilder();
            final boolean angled = text.startsWith("<", at);
            int depth = 0;
            at += angled ? 1 : 0;
            while (at < end) {
                final char each = text.charAt(at);
                if (each == '\\' && punctuation(text.charAt(at + 1))) {
                    address.append(text.charAt(at + 1));
                    at += 2;
                    continue;
                }
                if (angled ? each == '>' || each == '<' || each == '\n' : each <= ' ') {
                    break;
                }
                if (!angled && each == '(' && ++depth > MOST_NESTED) {
                    return null;
                }
                if (!angled && each == ')' && --depth < 0) {
                    break;
                }
                address.append(each);
                at++;
            }
            if (at >= end || (angled ? text.charAt(at) != '>' : depth > 0)) {
                return null;
            }
            at = blanks(angled ? at + 1 : at, end);
            if (at < end && (text.charAt(at) == '"' || text.charAt(at) == '\'')) {
                final int close = text.indexOf(text.charAt(at), at + 1);
                if (close < 0 || close >= end) {
                    return null;
                }
                at = blanks(close + 1, end);
            }
            return at < end && text.charAt(at) == ')'
                    ? new Target(address.toString(), at + 1)
                    : null;
        }

        private int blanks(final int from, final int end) {
            int at = from;
            while (at < end && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
            return at;
        }
    }
}
