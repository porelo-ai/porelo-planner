package org.fuin.porelo.planner.core.query;

/** A column or view name as written, with where it stands. */
record Name(String text, int position) implements Operand {}
