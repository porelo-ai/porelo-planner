package org.fuin.porelo.planner.core.query;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.query.Condition.Op;
import org.jspecify.annotations.Nullable;

/**
 * Checks a parsed select against the catalog: names first, in text order, then types; no row is
 * read. The result is a plan whose condition is a tree of closures over column indexes.
 */
final class Binder {

    /** The columns that hold an issue's or a story's id, sorted by repository and number. */
    private static final java.util.Set<String> IDENTITIES =
            java.util.Set.of("id", "issue", "story", "parent", "blocker", "openBlocker");

    /**
     * Whether a column holds ids, which sort by repository and then by number.
     *
     * @param column the column's name
     * @return true for a column of ids
     */
    static boolean identity(final String column) {
        return IDENTITIES.contains(column);
    }

    private final View view;
    private final Map<String, Integer> index = new HashMap<>();
    private final Counter counter;

    private Binder(final View view, final Counter counter) {
        this.view = view;
        this.counter = counter;
        for (int i = 0; i < view.columns().size(); i++) {
            index.put(view.columns().get(i).name(), i);
        }
    }

    static Plan bind(final Statement.Select select, final Catalog catalog, final Counter counter) {
        final View view =
                catalog.view(select.view().text())
                        .orElseThrow(
                                () ->
                                        QueryRefusal.unknownView(
                                                select.view().text(),
                                                catalog.views().stream().map(View::name).toList()));
        final Binder binder = new Binder(view, counter);
        final int[] selected = new int[select.columns().size()];
        final List<Column> columns = new ArrayList<>();
        for (int i = 0; i < selected.length; i++) {
            selected[i] = binder.resolve(select.columns().get(i));
            columns.add(view.columns().get(selected[i]));
        }
        if (select.where() != null) {
            binder.names(select.where());
        }
        for (final Statement.Key key : select.order()) {
            binder.resolve(key.column());
        }
        final Test where = select.where() == null ? null : binder.compile(select.where());
        final List<Plan.SortKey> order = new ArrayList<>();
        for (final Statement.Key key : select.order()) {
            final int at = binder.resolve(key.column());
            final Type type = view.columns().get(at).type();
            if (type == Type.LIST) {
                throw binder.operator(key.column(), type, "ORDER BY");
            }
            order.add(
                    new Plan.SortKey(
                            at,
                            key.descending(),
                            type == Type.STRING && identity(key.column().text())));
        }
        return new Plan(view, selected, List.copyOf(columns), where, List.copyOf(order));
    }

    private int resolve(final Name name) {
        final Integer at = index.get(name.text());
        if (at == null) {
            throw QueryRefusal.unknownColumn(
                    view.name(), name.text(), view.columns().stream().map(Column::name).toList());
        }
        return at;
    }

    private Type type(final Name name) {
        return view.columns().get(resolve(name)).type();
    }

    private void names(final Condition condition) {
        switch (condition) {
            case Condition.And and -> {
                names(and.left());
                names(and.right());
            }
            case Condition.Or or -> {
                names(or.left());
                names(or.right());
            }
            case Condition.Not not -> names(not.condition());
            case Condition.Compare compare -> {
                operandName(compare.left());
                operandName(compare.right());
            }
            case Condition.In in -> resolve(in.column());
            case Condition.Between between -> resolve(between.column());
            case Condition.IsNull isNull -> resolve(isNull.column());
            case Condition.Like like -> resolve(like.column());
        }
    }

    private void operandName(final Operand operand) {
        if (operand instanceof Name name) {
            resolve(name);
        }
    }

    private QueryRefusal operator(final Name column, final Type type, final String operation) {
        return QueryRefusal.wrongOperator(
                view.name(), column.text(), type, operation, column.position());
    }

    private Test compile(final Condition condition) {
        return switch (condition) {
            case Condition.And and -> {
                final Test left = compile(and.left());
                final Test right = compile(and.right());
                yield row -> {
                    final Truth first = left.test(row);
                    return first == Truth.FALSE ? Truth.FALSE : first.and(right.test(row));
                };
            }
            case Condition.Or or -> {
                final Test left = compile(or.left());
                final Test right = compile(or.right());
                yield row -> {
                    final Truth first = left.test(row);
                    return first == Truth.TRUE ? Truth.TRUE : first.or(right.test(row));
                };
            }
            case Condition.Not not -> {
                final Test inner = compile(not.condition());
                yield row -> inner.test(row).not();
            }
            case Condition.Compare compare -> compare(compare);
            case Condition.In in -> in(in);
            case Condition.Between between -> between(between);
            case Condition.IsNull isNull -> {
                final int at = resolve(isNull.column());
                final boolean negated = isNull.negated();
                yield row -> {
                    counter.count();
                    return Truth.of((row[at] == null) != negated);
                };
            }
            case Condition.Like like -> like(like);
        };
    }

    private Test compare(final Condition.Compare compare) {
        final Name column = (Name) compare.left();
        final int at = resolve(column);
        final Type type = view.columns().get(at).type();
        final Op op = compare.op();
        if (type == Type.LIST) {
            throw operator(column, type, "a comparison");
        }
        if (type == Type.BOOLEAN && op != Op.EQ && op != Op.NE) {
            throw operator(column, type, op.symbol());
        }
        if (compare.right() instanceof Literal literal) {
            final Object value = coerce(column, type, literal);
            return row -> {
                counter.count();
                final Object cell = row[at];
                return cell == null
                        ? Truth.UNKNOWN
                        : Truth.of(holds(op, Values.compare(cell, value)));
            };
        }
        final Name other = (Name) compare.right();
        final int otherAt = resolve(other);
        final Type otherType = view.columns().get(otherAt).type();
        if (otherType == Type.LIST) {
            throw operator(other, otherType, "a comparison");
        }
        if (group(type) != group(otherType)) {
            throw QueryRefusal.wrongType(view.name(), column.text(), type, other.position());
        }
        return row -> {
            counter.count();
            final Object cell = row[at];
            final Object otherCell = row[otherAt];
            return cell == null || otherCell == null
                    ? Truth.UNKNOWN
                    : Truth.of(holds(op, Values.compare(cell, otherCell)));
        };
    }

    private static boolean holds(final Op op, final int compared) {
        return switch (op) {
            case EQ -> compared == 0;
            case NE -> compared != 0;
            case LT -> compared < 0;
            case LE -> compared <= 0;
            case GT -> compared > 0;
            case GE -> compared >= 0;
        };
    }

    private static int group(final Type type) {
        return type == Type.INTEGER || type == Type.DECIMAL
                ? Type.DECIMAL.ordinal()
                : type.ordinal();
    }

    private Test in(final Condition.In in) {
        final int at = resolve(in.column());
        final Type type = view.columns().get(at).type();
        if (type == Type.LIST) {
            throw operator(in.column(), type, "IN");
        }
        final java.util.Set<Object> values = new java.util.HashSet<>();
        for (final Literal literal : in.values()) {
            final Object key = Values.key(coerce(in.column(), type, literal));
            if (key != null) {
                values.add(key);
            }
        }
        final boolean negated = in.negated();
        return row -> {
            counter.count();
            final Object cell = row[at];
            if (cell == null) {
                return Truth.UNKNOWN;
            }
            final Object key = Values.key(cell);
            return Truth.of((key != null && values.contains(key)) != negated);
        };
    }

    private Test between(final Condition.Between between) {
        final int at = resolve(between.column());
        final Type type = view.columns().get(at).type();
        if (type == Type.LIST || type == Type.BOOLEAN) {
            throw operator(between.column(), type, "BETWEEN");
        }
        final Object low = coerce(between.column(), type, between.low());
        final Object high = coerce(between.column(), type, between.high());
        final boolean negated = between.negated();
        return row -> {
            counter.count();
            final Object cell = row[at];
            if (cell == null) {
                return Truth.UNKNOWN;
            }
            final boolean inside =
                    Values.compare(cell, low) >= 0 && Values.compare(cell, high) <= 0;
            return Truth.of(inside != negated);
        };
    }

    private Test like(final Condition.Like like) {
        final int at = resolve(like.column());
        final Type type = view.columns().get(at).type();
        if (type != Type.STRING) {
            throw operator(like.column(), type, "LIKE");
        }
        final String pattern = (String) like.pattern().value();
        final boolean prefix = pattern.endsWith("%");
        final String rest = pattern.replace("%", "");
        final boolean negated = like.negated();
        return row -> {
            counter.count();
            final Object cell = row[at];
            if (cell == null) {
                return Truth.UNKNOWN;
            }
            final String text = (String) cell;
            final boolean matches = prefix ? text.startsWith(rest) : text.endsWith(rest);
            return Truth.of(matches != negated);
        };
    }

    /** Turns a literal into the class the column's cells hold, or refuses it as the wrong type. */
    private Object coerce(final Name column, final Type type, final Literal literal) {
        final Object value = literal.value();
        final boolean fits =
                switch (type) {
                    case STRING, TIME -> literal.kind() == Literal.Kind.STRING;
                    case INTEGER, DECIMAL ->
                            literal.kind() == Literal.Kind.INTEGER
                                    || literal.kind() == Literal.Kind.DECIMAL;
                    case BOOLEAN -> literal.kind() == Literal.Kind.BOOLEAN;
                    case LIST -> false;
                };
        if (fits && type == Type.TIME) {
            final @Nullable Instant instant = instant((String) value);
            if (instant != null) {
                return instant;
            }
        } else if (fits) {
            return value;
        }
        throw QueryRefusal.wrongType(view.name(), column.text(), type, literal.position());
    }

    private static @Nullable Instant instant(final String text) {
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (final DateTimeParseException e) {
            return null;
        }
    }
}
