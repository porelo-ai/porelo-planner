package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.jspecify.annotations.Nullable;

/**
 * Tells which of the tracker's scopes is which repository of the project, both ways, by the scopes
 * the board's schema names. A scope that is the repository's own https address is it; on a tracker
 * whose scopes have another form it is the one scope that ends in the repository's name. A name two
 * scopes end in tells neither, and a repository of another owner or forge is never taken for one of
 * the project's.
 */
final class Scopes {

    private Scopes() {}

    /**
     * The scope a repository's issues and labels are kept in.
     *
     * @param config what the board is read with, the schema's scopes included
     * @param repository the repository's name, alone or with its owner before it
     * @return the scope the schema names for it, else its https address, as a tracker may name only
     *     the scopes its board has issues of
     */
    static ScopeRef of(final ProjectConfig config, final String repository) {
        final String named =
                repository.contains("/")
                        ? address(config.forge()) + "/" + repository
                        : address(config, repository);
        for (final ScopeRef scope : config.scopes()) {
            if (same(scope, named)) {
                return scope;
            }
        }
        final ScopeRef only =
                only(config, repository.substring(repository.lastIndexOf('/') + 1), null);
        return only == null ? new ScopeRef(named) : only;
    }

    /**
     * A scope's repository, owner and name, as the board names one. A scope that is none of the
     * project's keeps the tracker's words, without the forge's address before them, so the mapping
     * leaves its issues out as outside the project.
     *
     * @param config what the board is read with, the schema's scopes included
     * @param scope the scope
     * @return the repository, {@code <owner>/<name>} for one of the project's
     */
    static String repository(final ProjectConfig config, final ScopeRef scope) {
        final String value = scope.value();
        final String forge = address(config.forge()) + "/";
        final String own = forge + config.owner() + "/";
        if (!starts(value, own)) {
            for (final String name : config.names()) {
                final ScopeRef only = only(config, name, scope);
                if (scope.equals(only)) {
                    return config.owner() + "/" + name;
                }
            }
        }
        if (!starts(value, forge)) {
            return value;
        }
        final String path = value.substring(forge.length());
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /**
     * The one scope of another form that ends in a repository's name, or null for none or more.
     *
     * @param met a scope an issue was met in, which the schema may not name yet; or null
     */
    private static @Nullable ScopeRef only(
            final ProjectConfig config, final String name, final @Nullable ScopeRef met) {
        final Set<ScopeRef> known = new LinkedHashSet<>(config.scopes());
        if (met != null) {
            known.add(met);
        }
        final List<ScopeRef> ending =
                known.stream().filter(scope -> endsIn(config, scope, name)).toList();
        return ending.size() == 1 ? ending.getFirst() : null;
    }

    /** Whether a scope of another form than a repository's address ends in the name. */
    private static boolean endsIn(
            final ProjectConfig config, final ScopeRef scope, final String name) {
        final String value = scope.value();
        final int start = value.length() - name.length();
        if (start < 0
                || !value.regionMatches(true, start, name, 0, name.length())
                || start > 0 && partOfAName(value.charAt(start - 1))) {
            return false;
        }
        if (!value.contains("://")) {
            return true;
        }
        final String forge = address(config.forge()) + "/";
        // An address elsewhere, or one of the form of the project's own repositories, which
        // differs from them by its owner, names a repository that is not the project's.
        return starts(value, forge)
                && start > forge.length()
                && value.substring(forge.length(), start - 1).indexOf('/') >= 0;
    }

    private static boolean partOfAName(final char c) {
        return Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-';
    }

    private static boolean same(final ScopeRef scope, final String address) {
        final String value = scope.value();
        return value.equalsIgnoreCase(address) || value.equalsIgnoreCase(address + "/");
    }

    private static boolean starts(final String value, final String with) {
        return value.toLowerCase(Locale.ROOT).startsWith(with.toLowerCase(Locale.ROOT));
    }

    private static String address(final ProjectConfig config, final String repository) {
        return address(config.forge()) + "/" + config.owner() + "/" + repository;
    }

    private static String address(final URI forge) {
        final String text = forge.toString();
        return text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
    }
}
