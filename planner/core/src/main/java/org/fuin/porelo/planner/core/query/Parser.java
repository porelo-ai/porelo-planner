package org.fuin.porelo.planner.core.query;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.query.Condition.Op;
import org.jspecify.annotations.Nullable;

/** Reads tokens into one statement; every refusal names its position and what was expected. */
final class Parser {

    private static final int MOST_DEPTH = 32;
    private static final int MOST_PREDICATES = 200;
    private static final int MOST_VALUES = 200;

    /** Words the language uses itself; none of them is a name. */
    private static final Set<String> KEYWORDS =
            Set.of(
                    "SELECT", "FROM", "WHERE", "ORDER", "BY", "AND", "OR", "NOT", "IN", "BETWEEN",
                    "IS", "NULL", "LIKE", "TRUE", "FALSE", "ASC", "DESC", "SHOW");

    /** Words of other query languages, refused by name. */
    private static final Set<String> RESERVED =
            Set.of(
                    "JOIN",
                    "INNER",
                    "LEFT",
                    "RIGHT",
                    "OUTER",
                    "CROSS",
                    "UNION",
                    "INTERSECT",
                    "EXCEPT",
                    "GROUP",
                    "HAVING",
                    "LIMIT",
                    "OFFSET",
                    "DISTINCT",
                    "INSERT",
                    "UPDATE",
                    "DELETE",
                    "DROP",
                    "CREATE",
                    "ALTER",
                    "TRUNCATE",
                    "MERGE",
                    "GRANT",
                    "CALL",
                    "WITH",
                    "AS",
                    "EXISTS");

    private final List<Token> tokens;
    private int at;
    private int depth;
    private int predicates;

    private Parser(final List<Token> tokens) {
        this.tokens = tokens;
    }

    static Statement parse(final String text) {
        return new Parser(Tokenizer.tokens(text)).statement();
    }

    private Token peek() {
        return tokens.get(at);
    }

    private Token next() {
        final Token token = tokens.get(at);
        if (token.kind() != Token.Kind.END) {
            at++;
        }
        return token;
    }

    /** Refuses the token: a reserved word or a second SELECT by name, else by what was expected. */
    private QueryRefusal refuse(final Token token, final List<String> expected) {
        if (token.kind() == Token.Kind.WORD) {
            final String word = token.text().toUpperCase(Locale.ROOT);
            if (RESERVED.contains(word)) {
                return QueryRefusal.notPartOfLanguage(
                        token.position(), word + " is not part of the language", token.text());
            }
            if (word.equals("SELECT") && token != tokens.get(0)) {
                return QueryRefusal.notPartOfLanguage(
                        token.position(),
                        "a second SELECT, a subquery or a second statement is not part of the language",
                        token.text());
            }
        }
        if (token.isSymbol("(")
                && tokens.get(Math.min(at + 1, tokens.size() - 1)).isWord("SELECT")) {
            final Token select = tokens.get(at + 1);
            return QueryRefusal.notPartOfLanguage(
                    select.position(),
                    "a second SELECT, a subquery or a second statement is not part of the language",
                    select.text());
        }
        return QueryRefusal.syntax(token.position(), expected, token.found());
    }

    private Token expectWord(final String word, final List<String> expected) {
        final Token token = peek();
        if (!token.isWord(word)) {
            throw refuse(token, expected);
        }
        return next();
    }

    private Token expectSymbol(final String symbol) {
        final Token token = peek();
        if (!token.isSymbol(symbol)) {
            throw refuse(token, List.of("'" + symbol + "'"));
        }
        return next();
    }

    private Name identifier(final String what) {
        final Token token = peek();
        if (token.kind() != Token.Kind.WORD
                || KEYWORDS.contains(token.text().toUpperCase(Locale.ROOT))
                || RESERVED.contains(token.text().toUpperCase(Locale.ROOT))) {
            throw refuse(token, List.of(what));
        }
        next();
        if (peek().isSymbol("(")) {
            throw QueryRefusal.notPartOfLanguage(
                    token.position(), "functions are not part of the language", token.text());
        }
        return new Name(token.text(), token.position());
    }

    private Statement statement() {
        final Token first = peek();
        final Statement statement;
        if (first.isWord("SELECT")) {
            statement = select();
        } else if (first.isWord("SHOW")) {
            statement = show();
        } else {
            throw refuse(first, List.of("SELECT", "SHOW"));
        }
        return statement;
    }

    private Statement show() {
        next();
        final Token token = peek();
        final Statement statement;
        if (token.isWord("VIEWS")) {
            next();
            statement = new Statement.ShowViews();
        } else if (token.isWord("COLUMNS")) {
            next();
            expectWord("FROM", List.of("FROM"));
            statement = new Statement.ShowColumns(identifier("a view name"));
        } else {
            throw refuse(token, List.of("VIEWS", "COLUMNS"));
        }
        ending(List.of());
        return statement;
    }

    private Statement select() {
        next();
        final List<Name> columns = new ArrayList<>();
        final Set<String> named = new HashSet<>();
        do {
            columns.add(newName(identifier("a column name"), named));
        } while (peek().isSymbol(",") && next() != null);
        expectWord("FROM", List.of("','", "FROM"));
        final Name view = identifier("a view name");
        if (peek().isSymbol(",")) {
            throw QueryRefusal.notPartOfLanguage(
                    peek().position(), "a join is not part of the language", ",");
        }
        @Nullable Condition where = null;
        List<String> rest = new ArrayList<>(List.of("WHERE", "ORDER BY"));
        if (peek().isWord("WHERE")) {
            next();
            where = condition();
            rest = new ArrayList<>(List.of("ORDER BY"));
        }
        final List<Statement.Key> order = new ArrayList<>();
        if (peek().isWord("ORDER")) {
            next();
            expectWord("BY", List.of("BY"));
            final Set<String> keyed = new HashSet<>();
            do {
                final Name column = newName(identifier("a column name"), keyed);
                final boolean descending;
                if (peek().isWord("DESC")) {
                    next();
                    descending = true;
                } else {
                    if (peek().isWord("ASC")) {
                        next();
                    }
                    descending = false;
                }
                order.add(new Statement.Key(column, descending));
            } while (peek().isSymbol(",") && next() != null);
            rest = new ArrayList<>(List.of("','"));
        }
        ending(rest);
        return new Statement.Select(columns, view, where, order);
    }

    private Name newName(final Name name, final Set<String> seen) {
        if (!seen.add(name.text())) {
            throw QueryRefusal.syntax(
                    name.position(), List.of("a column not named before"), name.text());
        }
        return name;
    }

    /** Takes the one trailing ";" and then the end of the text. */
    private void ending(final List<String> rest) {
        final List<String> expected = new ArrayList<>(rest);
        expected.add("';'");
        expected.add("end of text");
        boolean semicolon = false;
        if (peek().isSymbol(";")) {
            next();
            semicolon = true;
        }
        if (peek().kind() != Token.Kind.END) {
            throw refuse(peek(), semicolon ? List.of("end of text") : expected);
        }
    }

    private Condition condition() {
        Condition left = and();
        while (peek().isWord("OR")) {
            next();
            left = new Condition.Or(left, and());
        }
        return left;
    }

    private Condition and() {
        Condition left = not();
        while (peek().isWord("AND")) {
            next();
            left = new Condition.And(left, not());
        }
        return left;
    }

    private void enter(final Token token) {
        depth++;
        if (depth > MOST_DEPTH) {
            throw QueryRefusal.bound(
                    token.position(),
                    "more than 32 levels of parentheses or NOT are not taken",
                    token.text());
        }
    }

    private Condition not() {
        final Token token = peek();
        if (token.isWord("NOT")) {
            next();
            enter(token);
            final Condition inner = not();
            depth--;
            return new Condition.Not(inner);
        }
        if (token.isSymbol("(")) {
            next();
            enter(token);
            final Condition inner = condition();
            expectSymbol(")");
            depth--;
            return inner;
        }
        return predicate();
    }

    private static final List<String> OPERAND = List.of("a column name", "a value");

    private Condition predicate() {
        final Token first = peek();
        if (++predicates > MOST_PREDICATES) {
            throw QueryRefusal.bound(
                    first.position(), "more than 200 predicates are not taken", first.text());
        }
        final Operand left = operand(OPERAND);
        final Token token = peek();
        final Op op = comparison(token);
        if (op != null) {
            next();
            final Operand right = operand(OPERAND);
            return compare(left, op, right);
        }
        final Name column = column(left);
        boolean negated = false;
        Token word = token;
        if (word.isWord("NOT")) {
            next();
            negated = true;
            word = peek();
            if (!(word.isWord("IN") || word.isWord("BETWEEN") || word.isWord("LIKE"))) {
                throw refuse(word, List.of("IN", "BETWEEN", "LIKE"));
            }
        }
        if (word.isWord("IN")) {
            next();
            return in(column, negated);
        }
        if (word.isWord("BETWEEN")) {
            next();
            final Literal low = literal();
            expectWord("AND", List.of("AND"));
            return new Condition.Between(column, negated, low, literal());
        }
        if (word.isWord("LIKE")) {
            next();
            return like(column, negated);
        }
        if (word.isWord("IS") && !negated) {
            next();
            boolean not = false;
            if (peek().isWord("NOT")) {
                next();
                not = true;
            }
            expectWord("NULL", List.of("NULL"));
            return new Condition.IsNull(column, not);
        }
        throw refuse(
                word,
                List.of(
                        "'='", "'<>'", "'!='", "'<'", "'<='", "'>'", "'>='", "IN", "NOT", "BETWEEN",
                        "IS", "LIKE"));
    }

    private static @Nullable Op comparison(final Token token) {
        if (token.kind() != Token.Kind.SYMBOL) {
            return null;
        }
        return switch (token.text()) {
            case "=" -> Op.EQ;
            case "<>", "!=" -> Op.NE;
            case "<" -> Op.LT;
            case "<=" -> Op.LE;
            case ">" -> Op.GT;
            case ">=" -> Op.GE;
            default -> null;
        };
    }

    private Condition compare(final Operand left, final Op op, final Operand right) {
        if (left instanceof Literal l) {
            if (right instanceof Literal) {
                throw QueryRefusal.syntax(l.position(), List.of("a column name"), l.text());
            }
            return new Condition.Compare(right, op.turned(), left);
        }
        return new Condition.Compare(left, op, right);
    }

    private Name column(final Operand operand) {
        if (operand instanceof Name name) {
            return name;
        }
        final Literal literal = (Literal) operand;
        throw QueryRefusal.syntax(literal.position(), List.of("a column name"), literal.text());
    }

    private Operand operand(final List<String> expected) {
        final Token token = peek();
        if (token.isWord("NULL")) {
            throw QueryRefusal.syntax(token.position(), List.of("IS [NOT] NULL"), token.text());
        }
        final Literal literal = literalOrNull();
        if (literal != null) {
            return literal;
        }
        if (token.kind() == Token.Kind.WORD) {
            return identifier(expected.get(0));
        }
        throw refuse(token, expected);
    }

    private Literal literal() {
        final Token token = peek();
        if (token.isWord("NULL")) {
            throw QueryRefusal.syntax(token.position(), List.of("IS [NOT] NULL"), token.text());
        }
        final Literal literal = literalOrNull();
        if (literal == null) {
            throw refuse(token, List.of("a value"));
        }
        return literal;
    }

    private @Nullable Literal literalOrNull() {
        final Token token = peek();
        final Literal literal =
                switch (token.kind()) {
                    case STRING ->
                            new Literal(
                                    Literal.Kind.STRING,
                                    Objects.requireNonNull(token.value()),
                                    token.text(),
                                    token.position());
                    case INTEGER ->
                            new Literal(
                                    Literal.Kind.INTEGER,
                                    Objects.requireNonNull(token.value()),
                                    token.text(),
                                    token.position());
                    case DECIMAL ->
                            new Literal(
                                    Literal.Kind.DECIMAL,
                                    Objects.requireNonNull(token.value()),
                                    token.text(),
                                    token.position());
                    case WORD ->
                            token.isWord("TRUE") || token.isWord("FALSE")
                                    ? new Literal(
                                            Literal.Kind.BOOLEAN,
                                            token.isWord("TRUE"),
                                            token.text(),
                                            token.position())
                                    : null;
                    default -> null;
                };
        if (literal != null) {
            next();
        }
        return literal;
    }

    private Condition in(final Name column, final boolean negated) {
        expectSymbol("(");
        final List<Literal> values = new ArrayList<>();
        do {
            final Token token = peek();
            if (values.size() >= MOST_VALUES) {
                throw QueryRefusal.bound(
                        token.position(),
                        "more than 200 values in one IN are not taken",
                        token.text());
            }
            values.add(literal());
        } while (peek().isSymbol(",") && next() != null);
        expectSymbol(")");
        return new Condition.In(column, negated, values);
    }

    private Condition like(final Name column, final boolean negated) {
        final Token token = peek();
        if (token.kind() != Token.Kind.STRING) {
            throw refuse(token, List.of("a string"));
        }
        final String pattern = (String) Objects.requireNonNull(token.value());
        final long percents = pattern.chars().filter(c -> c == '%').count();
        if (percents != 1 || !(pattern.startsWith("%") || pattern.endsWith("%"))) {
            throw QueryRefusal.syntax(
                    token.position(),
                    List.of("a pattern with one % only at its start or its end"),
                    token.text());
        }
        final Literal literal = literalOrNull();
        return new Condition.Like(column, negated, Objects.requireNonNull(literal));
    }
}
