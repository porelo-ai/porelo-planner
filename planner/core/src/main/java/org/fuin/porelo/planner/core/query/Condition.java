package org.fuin.porelo.planner.core.query;

import java.util.List;

/** A condition of a WHERE, as parsed. */
sealed interface Condition {

    /** The comparison operators. */
    enum Op {
        EQ("="),
        NE("<>"),
        LT("<"),
        LE("<="),
        GT(">"),
        GE(">=");

        private final String symbol;

        Op(final String symbol) {
            this.symbol = symbol;
        }

        String symbol() {
            return symbol;
        }

        /** Answers the operator that holds when the operands change sides. */
        Op turned() {
            return switch (this) {
                case LT -> GT;
                case LE -> GE;
                case GT -> LT;
                case GE -> LE;
                default -> this;
            };
        }
    }

    record And(Condition left, Condition right) implements Condition {}

    record Or(Condition left, Condition right) implements Condition {}

    record Not(Condition condition) implements Condition {}

    record Compare(Operand left, Op op, Operand right) implements Condition {}

    record In(Name column, boolean negated, List<Literal> values) implements Condition {}

    record Between(Name column, boolean negated, Literal low, Literal high) implements Condition {}

    record IsNull(Name column, boolean negated) implements Condition {}

    record Like(Name column, boolean negated, Literal pattern) implements Condition {}
}
