package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * An open issue of one of the project's repositories that is no item of the project, as one made by
 * hand on the forge is; it is not on the board.
 *
 * @param id its id, as its tracker's adapter gives it
 * @param repository the name of the repository that holds it
 * @param title its title, as the forge holds it
 * @param kind whether the forge marks it as a story or as an issue
 * @param link where a person reads it on the forge
 * @param author the login of the account that opened it, or null when the forge named none of a
 *     login's form
 * @param authorAssociation how that account stands to the repository, one of {@link #ASSOCIATIONS},
 *     or null when its tracker told none
 * @param version its own edit basis: its id, title, kind, author and the author's standing, an
 *     unlisted issue being open
 * @param created when it was made on its tracker, or null when its store cannot tell: never a read
 *     time or a guess; no part of its version
 * @param mention the name a commit uses so that its tracker finds it; no part of its version
 */
public record UnlistedIssue(
        String id,
        String repository,
        String title,
        Kind kind,
        URI link,
        @Nullable String author,
        @Nullable String authorAssociation,
        Version version,
        @Nullable Instant created,
        String mention) {

    /**
     * A login as a forge gives it: letters, digits and single hyphens inside, at most 39, and an
     * app's account ending in {@code [bot]}.
     */
    private static final Pattern LOGIN =
            Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}(?:\\[bot])?");

    /** The ways an author can stand to a repository, in the planner's own words. */
    public static final Set<String> ASSOCIATIONS =
            Set.of("owner", "member", "collaborator", "contributor", "none");

    /** What an issue made outside the project stands for. */
    public enum Kind {

        /** An issue of work. */
        ISSUE,

        /** A story, as the forge's issue type says. */
        STORY
    }

    /** Requires an id, the name a commit uses, and every part. */
    public UnlistedIssue {
        Ids.name(repository);
        Ids.issue(id);
        if (!ItemNames.isMention(mention)) {
            throw new IllegalArgumentException("A mention is out of its bounds");
        }
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(link, "link");
        if (author != null && !isLogin(author)) {
            throw new IllegalArgumentException("An author is named by a login");
        }
        if (authorAssociation != null && !ASSOCIATIONS.contains(authorAssociation)) {
            throw new IllegalArgumentException("An author's standing is none the planner knows");
        }
    }

    /**
     * An issue whose store cannot tell when it was made, named in a commit by its id.
     *
     * @param id its id, as its tracker's adapter gives it
     * @param repository the name of the repository that holds it
     * @param title its title, as the forge holds it
     * @param kind whether the forge marks it as a story or as an issue
     * @param link where a person reads it on the forge
     * @param author the login of the account that opened it, or null
     * @param authorAssociation how that account stands to the repository, or null
     * @param version its own edit basis
     */
    public UnlistedIssue(
            final String id,
            final String repository,
            final String title,
            final Kind kind,
            final URI link,
            final @Nullable String author,
            final @Nullable String authorAssociation,
            final Version version) {
        this(id, repository, title, kind, link, author, authorAssociation, version, null, id);
    }

    /**
     * This issue with when it was made on its tracker given.
     *
     * @param made when it was made, or null when it cannot be told
     * @return the issue
     */
    public UnlistedIssue withCreated(final @Nullable Instant made) {
        return new UnlistedIssue(
                id,
                repository,
                title,
                kind,
                link,
                author,
                authorAssociation,
                version,
                made,
                mention);
    }

    /**
     * This issue with the name a commit uses.
     *
     * @param given the name its tracker's adapter gives it
     * @return the issue
     */
    public UnlistedIssue withMention(final String given) {
        return new UnlistedIssue(
                id,
                repository,
                title,
                kind,
                link,
                author,
                authorAssociation,
                version,
                created,
                given);
    }

    /**
     * An issue whose version is taken over its id, title, kind and author.
     *
     * @param id its id, as its tracker's adapter gives it
     * @param repository the name of the repository that holds it
     * @param title its title, as the forge holds it
     * @param kind whether the forge marks it as a story or as an issue
     * @param link where a person reads it on the forge
     * @param author the login of the account that opened it, or null
     * @param authorAssociation how that account stands to the repository, or null
     */
    public UnlistedIssue(
            final String id,
            final String repository,
            final String title,
            final Kind kind,
            final URI link,
            final @Nullable String author,
            final @Nullable String authorAssociation) {
        this(
                id,
                repository,
                title,
                kind,
                link,
                author,
                authorAssociation,
                Version.of("unlisted", id, title, kind, author, authorAssociation, "open"));
    }

    /**
     * An issue whose author is not known.
     *
     * @param id its id, as its tracker's adapter gives it
     * @param repository the name of the repository that holds it
     * @param title its title, as the forge holds it
     * @param kind whether the forge marks it as a story or as an issue
     * @param link where a person reads it on the forge
     */
    public UnlistedIssue(
            final String id,
            final String repository,
            final String title,
            final Kind kind,
            final URI link) {
        this(id, repository, title, kind, link, null, null);
    }

    /**
     * Whether a text has a login's form.
     *
     * @param login the text
     * @return true for a login a forge can give
     */
    public static boolean isLogin(final String login) {
        return LOGIN.matcher(login).matches();
    }
}
