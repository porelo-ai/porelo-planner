package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The projects the window gave the planner, kept in the planner's state directory so the planner
 * opens them again when it starts: one owner-only file of each project's name, own repository and
 * branch, written to a new file and moved into place. The repository's address is one {@link
 * CloneUrl} takes, which holds no password. What a project's store keeps of its own, such as a
 * local project's directory of items, stays where that store keeps it.
 */
public final class GivenProjects {

    /** The file's name in the state directory. */
    static final String FILE = "projects.json";

    /** The form of the file this planner writes and reads. */
    static final int VERSION = 1;

    /** The most projects the file keeps. */
    static final int MOST_PROJECTS = 64;

    /** The most bytes the file may hold. */
    static final int MOST_BYTES = 256 * 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * One kept project.
     *
     * @param name its name
     * @param repository its own repository's clone URL
     * @param branch its branch, or null for the remote's default
     */
    public record Project(String name, String repository, @Nullable String branch) {}

    /**
     * What the file holds when the planner starts.
     *
     * @param projects the projects, in the order they were given; empty when the file is missing or
     *     was refused
     * @param refused why the file was refused, in fixed words naming no path; null when it was read
     *     or is missing
     */
    public record Read(List<Project> projects, @Nullable String refused) {

        /** Copies the projects. */
        public Read {
            projects = List.copyOf(projects);
        }
    }

    private final @Nullable Path file;

    private final PrivateFiles files;

    private GivenProjects(final @Nullable Path file, final PrivateFiles files) {
        this.file = file;
        this.files = files;
    }

    /**
     * The projects kept under the planner's state directory.
     *
     * @param files the planner's private files
     * @param environment the planner's environment
     * @param base a base for the state directory instead of the platform's, or blank
     * @return the kept projects
     */
    public static GivenProjects kept(
            final PrivateFiles files, final Map<String, String> environment, final String base) {
        final Path directory =
                files.directories(
                        base.isBlank()
                                ? files.base(PrivateFiles.Kind.STATE, environment)
                                : Path.of(base),
                        true,
                        PrivateFiles.Kind.STATE,
                        files.steps(PrivateFiles.Kind.STATE));
        return new GivenProjects(directory.resolve(FILE), files);
    }

    /**
     * Projects kept nowhere, as the mock mode keeps them.
     *
     * @param files the planner's private files
     * @return projects that keep nothing and read none
     */
    public static GivenProjects none(final PrivateFiles files) {
        return new GivenProjects(null, files);
    }

    /**
     * Reads the kept projects. A file that is not this account's own, a link, too large, not one
     * this planner wrote, or naming a project, repository or branch {@code putProject} would
     * refuse, gives no project at all and says why.
     *
     * @return the projects, or why none
     */
    public synchronized Read read() {
        if (file == null || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Read(List.of(), null);
        }
        try {
            files.requireOwnFile(file, true);
        } catch (final IllegalStateException | UncheckedIOException e) {
            return refused("the kept projects' file is not this account's alone");
        }
        final byte[] bytes;
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MOST_BYTES + 1);
        } catch (final NoSuchFileException e) {
            return new Read(List.of(), null);
        } catch (final IOException e) {
            return refused("the kept projects' file cannot be read");
        }
        if (bytes.length > MOST_BYTES) {
            return refused("the kept projects' file is larger than " + MOST_BYTES + " bytes");
        }
        final List<Project> projects = parsed(bytes);
        return projects == null
                ? refused("the kept projects' file is not one this planner wrote")
                : new Read(projects, null);
    }

    /**
     * Keeps a project given, replacing a kept one of the same name.
     *
     * @param project the project
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the file cannot be written
     */
    public synchronized void keep(final Project project) {
        final Map<String, Project> kept = current();
        if (project.equals(kept.get(project.name()))) {
            return;
        }
        kept.put(project.name(), project);
        if (kept.size() > MOST_PROJECTS) {
            throw WorkRefusal.recordUnavailable(
                    project.name(), "the planner keeps at most " + MOST_PROJECTS + " projects");
        }
        write(project.name(), kept);
    }

    /**
     * Keeps each project given to the registry from now on, the same source given again included.
     *
     * @param projects the registry
     */
    public void keepEachGiven(final Projects projects) {
        projects.onGiven(
                (project, repository, branch) -> keep(new Project(project, repository, branch)));
    }

    /**
     * Forgets a kept project; one not kept leaves the file as it is.
     *
     * @param name the project's name
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the file cannot be written
     */
    public synchronized void forget(final String name) {
        final Map<String, Project> kept = current();
        if (kept.remove(name) != null) {
            write(name, kept);
        }
    }

    /** The kept projects by name; a file refused counts as none, so a write replaces it. */
    private Map<String, Project> current() {
        final Map<String, Project> kept = new LinkedHashMap<>();
        for (final Project project : read().projects()) {
            kept.put(project.name(), project);
        }
        return kept;
    }

    private void write(final String name, final Map<String, Project> kept) {
        if (file == null) {
            return;
        }
        final ObjectNode root = JSON.createObjectNode();
        root.put("version", VERSION);
        final ArrayNode list = root.putArray("projects");
        for (final Project project : kept.values()) {
            final ObjectNode entry = list.addObject();
            entry.put("name", project.name());
            entry.put("repository", project.repository());
            if (project.branch() != null) {
                entry.put("branch", project.branch());
            }
        }
        final Path temporary = file.resolveSibling(FILE + "-" + UUID.randomUUID() + ".tmp");
        try {
            try (SeekableByteChannel channel =
                    Files.newByteChannel(
                            temporary,
                            Set.of(
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE,
                                    LinkOption.NOFOLLOW_LINKS),
                            files.ownerOnlyFile())) {
                channel.write(java.nio.ByteBuffer.wrap(JSON.writeValueAsBytes(root)));
            }
            Files.move(
                    temporary,
                    file,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException | JacksonException e) {
            throw WorkRefusal.recordUnavailable(name, "the kept projects cannot be written");
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (final IOException ignored) {
                // Left only after a failed write, whose own failure is the one reported.
            }
        }
    }

    /** The projects of a file this planner wrote, or null for any other content. */
    private static @Nullable List<Project> parsed(final byte[] bytes) {
        final JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (final JacksonException e) {
            return null;
        }
        if (root == null
                || !root.isObject()
                || root.size() != 2
                || !root.path("version").isInt()
                || root.path("version").intValue() != VERSION
                || !root.path("projects").isArray()
                || root.path("projects").size() > MOST_PROJECTS) {
            return null;
        }
        final List<Project> projects = new ArrayList<>();
        final java.util.Set<String> names = new java.util.HashSet<>();
        for (final JsonNode entry : root.path("projects")) {
            final Project project = project(entry);
            if (project == null || !names.add(project.name())) {
                return null;
            }
            projects.add(project);
        }
        return projects;
    }

    /** One entry as putProject would take it, or null. */
    private static @Nullable Project project(final JsonNode entry) {
        if (!entry.isObject()
                || !entry.path("name").isString()
                || !entry.path("repository").isString()) {
            return null;
        }
        final boolean hasBranch = entry.has("branch");
        if (entry.size() != (hasBranch ? 3 : 2) || hasBranch && !entry.path("branch").isString()) {
            return null;
        }
        final String name = entry.path("name").asString();
        final String repository = entry.path("repository").asString();
        final @Nullable String branch = hasBranch ? entry.path("branch").asString() : null;
        try {
            if (!Ids.name(name).equals(name)) {
                return null;
            }
            new CloneUrl(repository);
        } catch (final IllegalArgumentException e) {
            return null;
        }
        if (branch != null && !GitProjects.isBranch(branch)) {
            return null;
        }
        return new Project(name, repository, branch);
    }

    private static Read refused(final String why) {
        return new Read(List.of(), why);
    }
}
