package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** porelod's answers as a test gives them, and what was asked. */
final class FakePorelo extends ScriptedPorelo {

    /** One call. */
    record Asked(String method, Map<String, Object> parameters) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    final List<Asked> asked = new ArrayList<>();

    /** Whether an answer goes out as given, for a test of what it lacks. */
    private final boolean exact;

    final List<Duration> limits = new ArrayList<>();

    private Function<Asked, Map<String, Object>> answer =
            call -> {
                throw new AssertionError("no answer is given for " + call);
            };

    FakePorelo() {
        this(false);
    }

    FakePorelo(final boolean exact) {
        this.exact = exact;
    }

    /** Answers every call with a JSON object. */
    void answer(final String json) {
        answer = call -> map(json);
    }

    /** Answers each call as told. */
    void answers(final Function<Asked, Map<String, Object>> told) {
        answer = told;
    }

    /** Refuses every call. */
    void refuse(final String error, final Map<String, Object> parameters) {
        answer =
                call -> {
                    throw refusal(call.method(), error, parameters);
                };
    }

    static Map<String, Object> map(final String json) {
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (final JsonProcessingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    @Override
    protected boolean exact() {
        return exact;
    }

    @Override
    public Map<String, Object> call(
            final String method, final Map<String, Object> parameters, final Duration limit) {
        final Asked call = new Asked(method, parameters);
        asked.add(call);
        limits.add(limit);
        return answer.apply(call);
    }
}
