package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The plan's file steps through the system's own calls, each file checked as the account's own. */
final class SystemPlanDisk implements PlanDisk {

    private final Path directory;
    private final PrivateFiles files;

    /**
     * Steps in one private directory.
     *
     * @param directory the project's own directory, already checked
     * @param files the platform's private files
     */
    SystemPlanDisk(final Path directory, final PrivateFiles files) {
        this.directory = directory;
        this.files = files;
    }

    @Override
    public List<String> list() throws IOException {
        final List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path entry : entries) {
                names.add(entry.getFileName().toString());
            }
        }
        return names;
    }

    @Override
    public boolean exists(final String name) {
        return Files.exists(directory.resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public byte[] read(final String name, final int most) throws IOException {
        return files.readItemFile(own(name), most);
    }

    @Override
    public long size(final String name) throws IOException {
        return Files.size(own(name));
    }

    @Override
    public Instant modified(final String name) throws IOException {
        return Files.getLastModifiedTime(own(name), LinkOption.NOFOLLOW_LINKS).toInstant();
    }

    @Override
    public void append(final String name, final byte[] bytes) throws IOException {
        final Path path = directory.resolve(name);
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            own(name);
        }
        try (FileChannel channel =
                FileChannel.open(
                        path,
                        Set.of(
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                StandardOpenOption.APPEND,
                                LinkOption.NOFOLLOW_LINKS),
                        files.ownerOnlyFile())) {
            final ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
    }

    @Override
    public void force(final String name) throws IOException {
        try (FileChannel channel =
                FileChannel.open(own(name), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    @Override
    public void truncate(final String name, final long length) throws IOException {
        try (FileChannel channel =
                FileChannel.open(own(name), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.truncate(length);
            channel.force(true);
        }
    }

    @Override
    public void replace(final String name, final byte[] bytes) throws IOException {
        final Path target = directory.resolve(name);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            own(name);
        }
        final Path temporary = directory.resolve(name + "-" + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel =
                    FileChannel.open(
                            temporary,
                            Set.of(
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE,
                                    LinkOption.NOFOLLOW_LINKS),
                            files.ownerOnlyFile())) {
                final ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void delete(final String name) throws IOException {
        own(name);
        Files.delete(directory.resolve(name));
    }

    @Override
    public void forceDirectory() throws IOException {
        try (FileChannel channel =
                FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    /** Refuses a file that is a link, another account's, open to others or linked twice. */
    private Path own(final String name) throws IOException {
        final Path path = directory.resolve(name);
        try {
            files.requireOwnFile(path, true);
        } catch (final IllegalStateException | UncheckedIOException refused) {
            throw new IOException(refused.getMessage(), refused);
        }
        return path;
    }
}
