package org.fuin.porelo.planner.store.local;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/** Item files of a local directory laid down for a test, in the form the local store writes. */
public final class LocalItemFiles {

    private LocalItemFiles() {}

    /**
     * Lays down one item's file.
     *
     * @param directory the items directory
     * @param id the item's id
     * @param story whether it is a story
     * @param title its title
     * @param body its body
     * @param parent the story it stands under, or null
     * @param issues a story's issues
     * @param choices its fields that hold a word, by their names
     */
    public static void write(
            final Path directory,
            final String id,
            final boolean story,
            final String title,
            final String body,
            final @Nullable String parent,
            final List<String> issues,
            final Map<String, String> choices)
            throws IOException {
        final LocalItem item =
                LocalItem.fresh(
                        Ids.repositoryOf(id),
                        Integer.parseInt(id.substring(id.indexOf('#') + 1)),
                        story,
                        title,
                        body);
        item.parent(parent);
        item.links("issues", issues);
        choices.forEach(item::choice);
        Files.writeString(directory.resolve(item.fileName()), item.text());
    }
}
