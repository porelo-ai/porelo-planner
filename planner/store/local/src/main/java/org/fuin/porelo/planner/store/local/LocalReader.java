package org.fuin.porelo.planner.store.local;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;

/**
 * Reads the items directory: only regular files of an item's name, none followed through a link,
 * each read with a bound; and the digest of their names, sizes, times and contents, which is the
 * board's revision.
 */
final class LocalReader {

    /** The largest item file read. */
    static final int MOST_BYTES = 1 << 20;

    /** The most bytes one read holds of all item files together; past it, none is read. */
    static final long MOST_TOTAL = 64L << 20;

    /** The most item files a directory may hold; one with more is not read. */
    static final int MOST_ITEMS = 10_000;

    /** An item file's name: the repository, and the number without leading zeros. */
    static final Pattern NAME =
            Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]{0,99})-([1-9][0-9]{0,8})\\.md");

    /**
     * One item file as one look found it.
     *
     * @param parts what of it goes into the board's revision: its size, time and digest, or why it
     *     was not read
     * @param content its bytes, where it may be read
     * @param fault why it is left out, where it is
     * @param unsettled whether it was written, emptied or replaced while the look read it
     */
    record Look(
            List<String> parts,
            byte @Nullable [] content,
            @Nullable String fault,
            boolean unsettled) {

        /** Copies the parts. */
        Look {
            parts = List.copyOf(parts);
        }
    }

    /**
     * What one look at the directory found.
     *
     * @param commit the project's files' commit
     * @param marks what the look found of the directory as a whole, such as too many files
     * @param files each item file as the look found it, by its name, in the order of the names
     * @param faults what is left out of the directory as a whole, and why
     * @param numbers the highest number of each repository among the item files' names, by the
     *     repository's name in lower case
     */
    record Scan(
            String commit,
            List<String> marks,
            SortedMap<String, Look> files,
            List<String> faults,
            Map<String, Integer> numbers) {

        /** Copies the collections. */
        Scan {
            marks = List.copyOf(marks);
            files = Collections.unmodifiableSortedMap(new TreeMap<>(files));
            faults = List.copyOf(faults);
            numbers = Map.copyOf(numbers);
        }

        /**
         * The names of the item files written, emptied or replaced while the look read them.
         *
         * @return the names
         */
        Set<String> unsettled() {
            final Set<String> names = new TreeSet<>();
            files.forEach(
                    (name, look) -> {
                        if (look.unsettled()) {
                            names.add(name);
                        }
                    });
            return names;
        }

        /**
         * The digest of the project's files and of each item file as this look found it.
         *
         * @return the revision
         */
        Revision revision() {
            final Map<String, List<String>> parts = new TreeMap<>();
            files.forEach((name, look) -> parts.put(name, look.parts()));
            return LocalReader.revision(commit, marks, parts);
        }
    }

    /**
     * One read of the directory.
     *
     * @param board the board
     * @param items every item on it, by its id
     * @param numbers the highest number of each repository among the item files' names
     * @param parts what of each item file went into the board's revision, by its name
     * @param kept the names of the item files still being written, whose items are those the read
     *     before found
     */
    record Snapshot(
            Board board,
            Map<String, LocalItem> items,
            Map<String, Integer> numbers,
            Map<String, List<String>> parts,
            Set<String> kept) {

        /** Copies the collections. */
        Snapshot {
            items = Collections.unmodifiableMap(new LinkedHashMap<>(items));
            numbers = Map.copyOf(numbers);
            parts = Map.copyOf(parts);
            kept = Set.copyOf(kept);
        }

        /**
         * This read with the board of another whose revision is the same.
         *
         * @param board the board answered before
         * @return the read over that board
         */
        Snapshot over(final Board board) {
            return new Snapshot(board, items, numbers, parts, kept);
        }

        /** The item read from the file of the name, or null for none. */
        @Nullable LocalItem ofFile(final String name) {
            for (final LocalItem item : items.values()) {
                if (item.fileName().equals(name)) {
                    return item;
                }
            }
            return null;
        }
    }

    /** A look that would hold more than one read may: none is read. */
    private static final class TooMuch extends Exception {
        private static final long serialVersionUID = 1L;

        TooMuch() {
            super(null, null, false, false);
        }
    }

    private LocalReader() {}

    /**
     * Looks at the directory: every item file's name, size and time, and the contents of those that
     * may be read.
     *
     * @param directory the items directory, checked already
     * @param files the account's checks
     * @param project the project as its files name it now
     * @return what was found
     * @throws UncheckedIOException when the directory cannot be listed
     */
    static Scan scan(final Path directory, final PrivateFiles files, final TrackedProject project) {
        final String commit = project.filesCommit();
        final List<Path> candidates = new ArrayList<>();
        final Map<String, Integer> numbers = new HashMap<>();
        final SortedMap<String, Look> looks = new TreeMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path file : entries) {
                final Matcher name = NAME.matcher(file.getFileName().toString());
                if (!name.matches()) {
                    continue;
                }
                final BasicFileAttributes attributes;
                try {
                    attributes =
                            Files.readAttributes(
                                    file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (final NoSuchFileException e) {
                    // Removed since it was listed, as an editor's save does; a look again sees
                    // what took its place.
                    looks.put(name.group(), new Look(List.of("gone"), null, null, true));
                    continue;
                }
                // A directory, a pipe or a device of an item's name is no item; a link is one
                // refused.
                if (!attributes.isRegularFile() && !attributes.isSymbolicLink()) {
                    continue;
                }
                numbers.merge(
                        name.group(1).toLowerCase(Locale.ROOT),
                        Integer.parseInt(name.group(2)),
                        Math::max);
                candidates.add(file);
                if (candidates.size() > MOST_ITEMS) {
                    return new Scan(
                            commit,
                            List.of("more than the most items"),
                            new TreeMap<>(),
                            List.of(
                                    "The items directory holds more than "
                                            + MOST_ITEMS
                                            + " item files; none is read"),
                            numbers);
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("The items directory cannot be listed", e);
        }
        candidates.sort(Comparator.comparing(path -> path.getFileName().toString()));
        final Map<String, Integer> cases = cases(candidates.stream().map(LocalReader::nameOf));
        long total = 0;
        for (final Path file : candidates) {
            final Look look;
            try {
                look = look(file, files, cases, total);
            } catch (final TooMuch e) {
                return tooLarge(commit, numbers);
            }
            total += look.content() == null ? 0 : look.content().length;
            looks.put(nameOf(file), look);
        }
        return new Scan(commit, List.of(), looks, List.of(), numbers);
    }

    /**
     * Looks again at the item files a look found unsettled, and at those alone: one found removed
     * is no item file any more.
     *
     * @param scan the look before
     * @param directory the items directory, checked already
     * @param files the account's checks
     * @return the look with those files looked at again
     */
    static Scan again(final Scan scan, final Path directory, final PrivateFiles files) {
        if (!scan.marks().isEmpty()) {
            return scan;
        }
        final SortedMap<String, Look> looks = new TreeMap<>(scan.files());
        final Map<String, Integer> numbers = new HashMap<>(scan.numbers());
        final Set<String> unsettled = scan.unsettled();
        long total = 0;
        for (final Map.Entry<String, Look> each : looks.entrySet()) {
            if (!unsettled.contains(each.getKey()) && each.getValue().content() != null) {
                total += each.getValue().content().length;
            }
        }
        final Map<String, Integer> cases = cases(looks.keySet().stream());
        for (final String name : unsettled) {
            final Path file = directory.resolve(name);
            final BasicFileAttributes attributes;
            try {
                attributes =
                        Files.readAttributes(
                                file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (final NoSuchFileException e) {
                looks.remove(name);
                continue;
            } catch (final IOException e) {
                looks.put(name, new Look(List.of("unread"), null, unread(name), false));
                continue;
            }
            if (!attributes.isRegularFile() && !attributes.isSymbolicLink()) {
                looks.remove(name);
                continue;
            }
            final Matcher matched = NAME.matcher(name);
            if (matched.matches()) {
                numbers.merge(
                        matched.group(1).toLowerCase(Locale.ROOT),
                        Integer.parseInt(matched.group(2)),
                        Math::max);
            }
            final Look look;
            try {
                look = look(file, files, cases, total);
            } catch (final TooMuch e) {
                return tooLarge(scan.commit(), numbers);
            }
            total += look.content() == null ? 0 : look.content().length;
            looks.put(name, look);
        }
        return new Scan(scan.commit(), List.of(), looks, List.of(), numbers);
    }

    /** How many of the names are each name in lower case. */
    private static Map<String, Integer> cases(final java.util.stream.Stream<String> names) {
        final Map<String, Integer> cases = new HashMap<>();
        names.forEach(name -> cases.merge(name.toLowerCase(Locale.ROOT), 1, Integer::sum));
        return cases;
    }

    private static String nameOf(final Path file) {
        return file.getFileName().toString();
    }

    private static String unread(final String name) {
        return name + " is left out: it cannot be read";
    }

    /**
     * Looks at one item file: its size and time, and its bytes where it may be read.
     *
     * @param file the item file
     * @param files the account's checks
     * @param cases how many item files' names are each name in lower case
     * @param total the bytes the look read of the other item files
     * @return what it found
     * @throws TooMuch when the bytes read would pass what one read may hold
     */
    private static Look look(
            final Path file,
            final PrivateFiles files,
            final Map<String, Integer> cases,
            final long total)
            throws TooMuch {
        final String name = nameOf(file);
        final List<String> parts = new ArrayList<>();
        try {
            final BasicFileAttributes attributes =
                    Files.readAttributes(
                            file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            parts.add(Long.toString(attributes.size()));
            parts.add(attributes.lastModifiedTime().toString());
            if (attributes.size() > MOST_BYTES) {
                throw new Refused("it is larger than 1 MiB");
            }
            if (total + attributes.size() > MOST_TOTAL) {
                throw new TooMuch();
            }
            final byte[] content;
            try {
                // Judged on the file opened itself, so the file read is the one judged.
                content = files.readItemFile(file, MOST_BYTES);
            } catch (final IllegalStateException e) {
                throw new Refused(
                        "it is no plain file, a link, another account's or has a second name");
            }
            if (content.length > MOST_BYTES) {
                throw new Refused("it is larger than 1 MiB");
            }
            final BasicFileAttributes after =
                    Files.readAttributes(
                            file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (content.length != attributes.size()
                    || after.size() != attributes.size()
                    || !after.lastModifiedTime().equals(attributes.lastModifiedTime())
                    || !Objects.equals(after.fileKey(), attributes.fileKey())) {
                // Written while it was read; a look again sees it whole.
                parts.add("changed");
                return new Look(parts, null, null, true);
            }
            if (content.length == 0) {
                // Emptied, as a writer does before it writes the file anew; no item file is empty.
                parts.add("empty");
                return new Look(parts, null, null, true);
            }
            if (total + content.length > MOST_TOTAL) {
                throw new TooMuch();
            }
            parts.add(HexFormat.of().formatHex(sha256(content)));
            if (Objects.requireNonNull(cases.get(name.toLowerCase(Locale.ROOT))) > 1) {
                throw new Refused("another item file's name differs from it only in case");
            }
            return new Look(parts, content, null, false);
        } catch (final Refused e) {
            parts.add("refused: " + e.getMessage());
            return new Look(parts, null, name + " is left out: " + e.getMessage(), false);
        } catch (final NoSuchFileException e) {
            // Removed since it was listed; a look again sees what took its place.
            parts.add("gone");
            return new Look(parts, null, null, true);
        } catch (final IOException e) {
            parts.add("unread");
            return new Look(parts, null, unread(name), false);
        }
    }

    /** What a look answers when the item files hold more together than one read may hold. */
    private static Scan tooLarge(final String commit, final Map<String, Integer> numbers) {
        return new Scan(
                commit,
                List.of("more than the most bytes"),
                new TreeMap<>(),
                List.of("The item files hold more than 64 MiB together; none is read"),
                numbers);
    }

    /**
     * Maps what a look found to the board, as the tracker store maps its items. An item file still
     * being written keeps the item the read before found, once: where that read found none, or kept
     * it already, it is a fault, and the item is left out.
     *
     * @param scan what the look found
     * @param project the project as its files name it now
     * @param before the read before, or null for none
     * @return the board and its items
     */
    static Snapshot read(
            final Scan scan, final TrackedProject project, final @Nullable Snapshot before) {
        final Map<String, LocalItem> items = new LinkedHashMap<>();
        final List<String> faults = new ArrayList<>(scan.faults());
        final Map<String, List<String>> parts = new TreeMap<>();
        final Set<String> kept = new TreeSet<>();
        for (final Map.Entry<String, Look> file : scan.files().entrySet()) {
            final String fileName = file.getKey();
            final Look look = file.getValue();
            if (look.unsettled()) {
                final @Nullable LocalItem held =
                        before == null || before.kept().contains(fileName)
                                ? null
                                : before.ofFile(fileName);
                final @Nullable List<String> heldParts =
                        before == null ? null : before.parts().get(fileName);
                if (held != null && heldParts != null) {
                    // The item as the board last held it, with the revision's part it had.
                    items.put(held.id(), held);
                    parts.put(fileName, heldParts);
                    kept.add(fileName);
                } else {
                    parts.put(fileName, look.parts());
                    faults.add(fileName + " is left out: it is being written");
                }
                continue;
            }
            parts.put(fileName, look.parts());
            final byte @Nullable [] content = look.content();
            if (look.fault() != null) {
                faults.add(look.fault());
            }
            if (content == null) {
                continue;
            }
            final Matcher name = NAME.matcher(fileName);
            if (!name.matches()) {
                throw new IllegalStateException("An item file's name was not checked");
            }
            if (!org.fuin.porelo.planner.store.ProjectRepository.names(project.repositories())
                    .contains(name.group(1))) {
                faults.add(fileName + " is left out: its repository is none of the project's");
                continue;
            }
            try {
                final String text =
                        StandardCharsets.UTF_8
                                .newDecoder()
                                .decode(ByteBuffer.wrap(content))
                                .toString()
                                .replace("\r\n", "\n");
                final LocalItem item =
                        LocalItem.read(text, name.group(1), Integer.parseInt(name.group(2)));
                items.put(item.id(), item);
            } catch (final CharacterCodingException e) {
                faults.add(fileName + " is left out: it is not UTF-8");
            } catch (final IllegalArgumentException e) {
                faults.add(fileName + " is left out: " + e.getMessage());
            }
        }
        final Revision revision = revision(scan.commit(), scan.marks(), parts);
        final Map<String, List<String>> listedBy = new HashMap<>();
        for (final LocalItem item : items.values()) {
            if (item.story()) {
                for (final String issue : item.links("issues")) {
                    listedBy.computeIfAbsent(issue, any -> new ArrayList<>()).add(item.id());
                }
            }
        }
        final List<ItemView> views = new ArrayList<>();
        for (final LocalItem item : items.values()) {
            views.add(
                    item.view(project.workflow(), item.story() ? item.links("issues") : List.of()));
        }
        final IssueMapping.Mapped mapped =
                IssueMapping.local(
                        views,
                        project.workflow(),
                        org.fuin.porelo.planner.store.ProjectRepository.names(
                                project.repositories()),
                        // The whole rule, its warnings and its fault with it, as the tracker store
                        // takes it.
                        org.fuin.porelo.planner.store.issues.StoryStates.following(
                                project::storyStates));
        faults.addAll(mapped.faults());
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : mapped.issues()) {
            final LocalItem item = Objects.requireNonNull(items.get(issue.id()));
            final List<Warning> warnings = new ArrayList<>(issue.warnings());
            warnings.addAll(item.warnings());
            if (!agrees(item, items, listedBy.getOrDefault(item.id(), List.of()))) {
                warnings.add(
                        new Warning(
                                "LocalParentDisagrees",
                                "Its parent and the issues its story lists disagree.",
                                Set.of(Warning.Concern.PARENT)));
            }
            issues.add(
                    new Issue(
                                    issue.id(),
                                    issue.repository(),
                                    issue.title(),
                                    issue.state(),
                                    issue.size(),
                                    issue.blockedBy(),
                                    issue.parent(),
                                    null,
                                    issue.text(),
                                    issue.worker(),
                                    issue.risk(),
                                    issue.estimate(),
                                    issue.minutes(),
                                    issue.priority(),
                                    warnings,
                                    issue.waitsOn(),
                                    issue.labels())
                            .withTokens(issue.tokens()));
        }
        final List<Story> stories = new ArrayList<>();
        for (final Story story : mapped.stories()) {
            final LocalItem item = Objects.requireNonNull(items.get(story.id()));
            final List<Warning> warnings = new ArrayList<>(story.warnings());
            warnings.addAll(item.warnings());
            stories.add(
                    // Its version is taken over its own values, a closed story's state among them.
                    new Story(
                            story.id(),
                            story.title(),
                            story.state(),
                            project.workflow().closed().contains(story.state()),
                            story.priority(),
                            story.size(),
                            story.issues(),
                            story.description(),
                            null,
                            story.issuesWhole(),
                            story.closedAt(),
                            warnings,
                            story.labels()));
        }
        // No tracker keeps it: a local id must never reach a forge as an issue's reference.
        return new Snapshot(
                new Board(
                        revision,
                        project.workflow(),
                        stories,
                        issues,
                        project.repositories(),
                        faults,
                        false),
                items,
                scan.numbers(),
                parts,
                kept);
    }

    /**
     * Whether an issue's parent and the stories listing it agree: a story parent lists it and no
     * other story does; an issue under no story or under an issue is listed by none.
     */
    private static boolean agrees(
            final LocalItem item, final Map<String, LocalItem> items, final List<String> listing) {
        final String parent = item.parent();
        final LocalItem above = parent == null ? null : items.get(parent);
        if (above != null && above.story()) {
            return listing.equals(List.of(above.id()));
        }
        return listing.isEmpty();
    }

    /** The digest of the project's files' commit, the marks and each item file's parts. */
    private static Revision revision(
            final String commit, final List<String> marks, final Map<String, List<String>> parts) {
        final MessageDigest digest = digest();
        add(digest, commit);
        marks.forEach(mark -> add(digest, mark));
        new TreeMap<>(parts)
                .forEach(
                        (name, of) -> {
                            add(digest, name);
                            of.forEach(part -> add(digest, part));
                        });
        return new Revision(HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("The JVM has no SHA-256", e);
        }
    }

    private static byte[] sha256(final byte[] content) {
        return digest().digest(content);
    }

    /** Adds a text with its length before it, so no two lists of texts digest alike. */
    private static void add(final MessageDigest digest, final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    /** Why an item file is left out, in fixed words. */
    private static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;

        Refused(final String why) {
            super(why);
        }
    }
}
