package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The projects the window gave the planner, kept in the planner's state directory so the planner
 * opens them again when it starts: one owner-only file of each project's name, own repository and
 * branch, kept durable as the work record is. The repository's address is one {@link CloneUrl}
 * takes, which holds no password. What a project's store keeps of its own, such as a local
 * project's directory of items, stays where that store keeps it.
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

    private static final Logger LOG = LoggerFactory.getLogger(GivenProjects.class);

    private static final String NOT_OWN = "the kept projects' file is not this account's alone";

    /** Strict as the work record's, so a key given twice or text after the document is refused. */
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();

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

    private final LimitFactors limits;

    private final DurableFile durable;

    private GivenProjects(
            final @Nullable Path file, final PrivateFiles files, final LimitFactors limits) {
        this.file = file;
        this.files = files;
        this.limits = limits;
        this.durable = new DurableFile(files, limits);
    }

    /**
     * The projects kept under the planner's state directory.
     *
     * @param files the planner's private files
     * @param environment the planner's environment
     * @param base a base for the state directory instead of the platform's, or blank
     * @param limits the planner's factors
     * @return the kept projects
     */
    public static GivenProjects kept(
            final PrivateFiles files,
            final Map<String, String> environment,
            final String base,
            final LimitFactors limits) {
        final Path directory =
                files.directories(
                        base.isBlank()
                                ? files.base(PrivateFiles.Kind.STATE, environment)
                                : Path.of(base),
                        true,
                        PrivateFiles.Kind.STATE,
                        files.steps(PrivateFiles.Kind.STATE));
        return new GivenProjects(directory.resolve(FILE), files, limits);
    }

    /**
     * Projects kept nowhere, as the mock mode keeps them.
     *
     * @param files the planner's private files
     * @return projects that keep nothing and read none
     */
    public static GivenProjects none(final PrivateFiles files) {
        return new GivenProjects(null, files, LimitFactors.DEFAULT);
    }

    /**
     * Reads the kept projects. A file that is not this account's own, a link, too large, not one
     * this planner wrote, or naming a project, repository or branch {@code putProject} would
     * refuse, gives no project at all and says why, as does one that cannot be read.
     *
     * @return the projects, or why none
     */
    public synchronized Read read() {
        try {
            return loaded();
        } catch (final IOException e) {
            return refused("the kept projects' file cannot be read");
        }
    }

    /**
     * Reads the file; what it holds is refused in the answer.
     *
     * @throws IOException when what the file holds cannot be told, as while another program has it
     *     open
     */
    private Read loaded() throws IOException {
        final Path kept = file;
        if (kept == null || !Files.exists(kept, LinkOption.NOFOLLOW_LINKS)) {
            return new Read(List.of(), null);
        }
        if (!own(kept)) {
            return refused(NOT_OWN);
        }
        final byte[][] read = {new byte[0]};
        try {
            SharedFiles.whileShared(
                    () -> {
                        try (InputStream input =
                                Files.newInputStream(kept, LinkOption.NOFOLLOW_LINKS)) {
                            read[0] = input.readNBytes(MOST_BYTES + 1);
                        }
                    },
                    limits);
        } catch (final NoSuchFileException e) {
            return new Read(List.of(), null);
        }
        final byte[] bytes = read[0];
        if (bytes.length > MOST_BYTES) {
            return refused("the kept projects' file is larger than " + MOST_BYTES + " bytes");
        }
        final List<Project> projects = parsed(bytes);
        return projects == null
                ? refused("the kept projects' file is not one this planner wrote")
                : new Read(projects, null);
    }

    /** Whether the file is this account's alone; a check that cannot be made is no answer. */
    private boolean own(final Path kept) throws IOException {
        try {
            files.requireOwnFile(kept, true);
            return true;
        } catch (final IllegalStateException e) {
            return false;
        } catch (final UncheckedIOException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Keeps a project given, replacing a kept one of the same name.
     *
     * @param project the project
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the file cannot be read or written;
     *     the file is then as it was
     */
    public synchronized void keep(final Project project) {
        final Map<String, Project> kept = current(project.name());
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
     * Answers whether the project is kept as given here.
     *
     * @param project the project
     * @return whether the file names it with this repository and branch
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the file cannot be read
     */
    public synchronized boolean keeps(final Project project) {
        return project.equals(current(project.name()).get(project.name()));
    }

    /**
     * Forgets a kept project; one not kept leaves the file as it is.
     *
     * @param name the project's name
     * @return whether the project was kept
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the file cannot be read or written;
     *     the file is then as it was
     */
    public synchronized boolean forget(final String name) {
        final Map<String, Project> kept = current(name);
        if (kept.remove(name) == null) {
            return false;
        }
        write(name, kept);
        return true;
    }

    /**
     * The kept projects by name. A file whose content is refused counts as none, so a write
     * replaces it; one that cannot be read is no answer, since a write would drop what it holds.
     */
    private Map<String, Project> current(final String name) {
        final Read read;
        try {
            read = loaded();
        } catch (final IOException e) {
            throw WorkRefusal.recordUnavailable(name, "the kept projects cannot be read");
        }
        final Map<String, Project> kept = new LinkedHashMap<>();
        for (final Project project : read.projects()) {
            kept.put(project.name(), project);
        }
        return kept;
    }

    private void write(final String name, final Map<String, Project> kept) {
        final Path target = file;
        if (target == null) {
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
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !own(target)) {
                // Removed, never written through: a link's target stays as it is.
                Files.delete(target);
            }
            durable.write(target, JSON.writeValueAsBytes(root));
        } catch (final DurableFile.NotSynced unsynced) {
            // The new file is in place, so the planner goes on by it.
            LOG.warn("The kept projects were written, but their directory could not be synced");
        } catch (final IOException | JacksonException e) {
            throw WorkRefusal.recordUnavailable(name, "the kept projects cannot be written");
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
        final Set<String> names = new HashSet<>();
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
            if (!GitProjects.isRepository(new CloneUrl(repository))) {
                return null;
            }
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
