package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.fuin.porelo.contracts.planner.StateMoves;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.junit.jupiter.api.Test;

/** Proves what a call's body is refused for before its members are read, and what is told of it. */
class SentBodyTest {

    private static final String MOVES = "{\"moves\":[{\"issue\":\"A1\",\"to\":\"Done\"}]}";

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aBodyThatIsNotOneStrictJsonObjectIsRefusedWithoutRepeatingIt() {
        // Harm: a body read otherwise than its sender meant it, or its own text in a refusal.
        final Map<String, byte[]> bodies = new LinkedHashMap<>();
        bodies.put("nothing", bytes(""));
        bodies.put("a list", bytes("[]"));
        bodies.put("null", bytes("null"));
        bodies.put("two documents", bytes(MOVES + MOVES));
        bodies.put("a member twice", bytes("{\"marker\":1,\"marker\":1}"));
        bodies.put("a member twice within", bytes("{\"a\":{\"marker\":null,\"marker\":1}}"));
        bodies.put("a byte order mark", bytes("\uFEFF" + MOVES));
        bodies.put("UTF-16", MOVES.getBytes(StandardCharsets.UTF_16));
        bodies.put("broken UTF-8", new byte[] {'{', '"', (byte) 0xC3, '"', ':', '1', '}'});
        bodies.put("a raw control character", bytes("{\"marker\":\"a\nb\"}"));
        bodies.forEach(
                (name, body) -> {
                    final WorkRefusal refused =
                            catchThrowableOfType(WorkRefusal.class, () -> SentBody.of(body));
                    assertThat(refused).as(name).isNotNull();
                    assertThat(refused.name()).as(name).isEqualTo("InvalidSettings");
                    assertThat(refused.toString()).as(name).doesNotContain("marker");
                });
    }

    @Test
    void whatIsWrongWithAMemberIsToldByItsPlace() {
        // Harm: a rule that takes a member left out, sent as null or of another type for another.
        final SentBody.Draft<StateMoves.Draft> body =
                SentBody.of(
                                bytes(
                                        "{\"moves\":[{\"issue\":5,\"reason\":null,\"more\":1},"
                                                + "7,{\"issue\":\"A1\",\"to\":\"Done\"}]}"))
                        .as(StateMoves::readDraft);

        assertThat(body.wrong("moves[0].issue")).as("another type").isTrue();
        assertThat(body.missing("moves[0].to")).as("left out").isTrue();
        assertThat(body.holds("moves[0].to")).as("left out is not held").isFalse();
        assertThat(body.isNull("moves[0].reason")).as("null").isTrue();
        assertThat(body.holds("moves[0].reason")).as("null is held").isTrue();
        assertThat(body.wrong("moves[0].reason")).as("null of a member left out").isFalse();
        assertThat(body.unknown("moves[0]")).as("a member not named").isTrue();
        assertThat(body.unknown("moves[2]")).as("none").isFalse();
        assertThat(body.wrong("moves[1]")).as("no object").isTrue();
        assertThat(body.read().moves()).as("each move keeps its place").hasSize(3);
        assertThat(body.whole()).as("the request as described").isFalse();
        assertThat(SentBody.of(bytes(MOVES)).as(StateMoves::readDraft).whole()).isTrue();
    }
}
