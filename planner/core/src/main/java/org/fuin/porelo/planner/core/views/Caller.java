package org.fuin.porelo.planner.core.views;

/**
 * Who asks.
 *
 * @param person the caller's person
 * @param member whether the person is a member of the project
 */
public record Caller(String person, boolean member) {}
