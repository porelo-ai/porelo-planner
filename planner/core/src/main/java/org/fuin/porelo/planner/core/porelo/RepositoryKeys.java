package org.fuin.porelo.planner.core.porelo;

import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.jspecify.annotations.Nullable;

/**
 * What Porelo calls a project's repositories. The planner and its board name a repository as the
 * forge does, the last part of its address; Porelo names it by its key in {@code project.yml}, the
 * project's own repository by the project's name, and compares a key's release and a start by that
 * alone. A forge's name may be the key of another repository, so what is said to Porelo and what
 * Porelo says passes here, and a name not found is never taken for the other kind.
 */
public interface RepositoryKeys {

    /** The keys of repositories that Porelo calls as the forge does. */
    RepositoryKeys SAME =
            new RepositoryKeys() {
                @Override
                public String key(final String name) {
                    return name;
                }

                @Override
                public String name(final String key) {
                    return key;
                }
            };

    /** The keys of a project whose board is not read: none is known, and none is guessed. */
    RepositoryKeys NONE =
            new RepositoryKeys() {
                @Override
                public @Nullable String key(final String name) {
                    return null;
                }

                @Override
                public @Nullable String name(final String key) {
                    return null;
                }
            };

    /**
     * The key of a repository.
     *
     * @param name its name at the forge
     * @return its key, or null where the project names no such repository
     */
    @Nullable String key(String name);

    /**
     * The name of a repository.
     *
     * @param key its key
     * @return its name at the forge, or null where the project knows no such key
     */
    @Nullable String name(String key);

    /**
     * The keys of a board's repositories.
     *
     * @param board the board
     * @return the keys
     */
    static RepositoryKeys of(final Board board) {
        return new RepositoryKeys() {
            @Override
            public @Nullable String key(final String name) {
                return board.repositories().stream()
                        .filter(each -> each.name().equals(name))
                        .map(ProjectRepository::folder)
                        .findFirst()
                        .orElse(null);
            }

            @Override
            public @Nullable String name(final String key) {
                return board.repositories().stream()
                        .filter(each -> each.folder().equals(key))
                        .map(ProjectRepository::name)
                        .findFirst()
                        .orElse(null);
            }
        };
    }
}
