package org.fuin.porelo.planner.store.issues;

import java.net.URI;
import org.jspecify.annotations.Nullable;

/**
 * An issue an item's issue is blocked by that is no item of the project.
 *
 * @param repository its repository with its owner, as the tracker names it
 * @param number its number in its repository
 * @param link where a person reads it, as the tracker names it
 * @param closed whether the tracker has it closed, or null when the person's token could not read
 *     it
 */
public record Waited(String repository, int number, URI link, @Nullable Boolean closed) {}
