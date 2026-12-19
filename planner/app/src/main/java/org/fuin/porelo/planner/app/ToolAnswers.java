package org.fuin.porelo.planner.app;

/** What every work tool of the executable answers alike: its exit code and a text fit to print. */
final class ToolAnswers {

    /** The exit code when there is no answer: an input or an output failed, or no command. */
    static final int UNANSWERED = 2;

    private ToolAnswers() {}

    /**
     * A text from a repository as it may reach a terminal: every control, format and line or
     * paragraph separator character written as its escape, so no file can move the cursor, hide a
     * line or turn the text around.
     *
     * @param text the text
     * @return the text, each such character as {@code \\uXXXX}
     */
    static String shown(final String text) {
        final StringBuilder shown = new StringBuilder(text.length());
        text.codePoints()
                .forEach(
                        point -> {
                            final int type = Character.getType(point);
                            if (Character.isISOControl(point)
                                    || type == Character.FORMAT
                                    || type == Character.LINE_SEPARATOR
                                    || type == Character.PARAGRAPH_SEPARATOR) {
                                for (final char unit : Character.toChars(point))
                                    shown.append(String.format("\\u%04x", (int) unit));
                            } else shown.appendCodePoint(point);
                        });
        return shown.toString();
    }
}
