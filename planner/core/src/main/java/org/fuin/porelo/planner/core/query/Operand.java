package org.fuin.porelo.planner.core.query;

/** What a predicate compares: a column or a literal. */
sealed interface Operand permits Name, Literal {

    int position();
}
