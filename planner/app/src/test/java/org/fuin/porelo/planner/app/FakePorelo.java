package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** porelod's answers as a test gives them, and what was asked. */
final class FakePorelo implements PoreloCalls {

    /** One call. */
    record Asked(String method, Map<String, Object> parameters) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    final List<Asked> asked = new ArrayList<>();

    final List<Duration> limits = new ArrayList<>();

    private Function<Asked, Map<String, Object>> answer =
            call -> {
                throw new AssertionError("no answer is given for " + call);
            };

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

    static Refusal refusal(
            final String method, final String error, final Map<String, Object> parameters) {
        return new Refusal(method, error, parameters, new IllegalStateException(error));
    }

    static Map<String, Object> map(final String json) {
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (final JsonProcessingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    @Override
    public Map<String, Object> call(
            final String method, final Map<String, Object> parameters, final Duration limit) {
        final Asked call = new Asked(method, parameters);
        asked.add(call);
        limits.add(limit);
        return answer.apply(call);
    }

    @Override
    public void follow(
            final String method,
            final Map<String, Object> parameters,
            final Predicate<Map<String, Object>> reply) {
        throw new AssertionError("nothing is followed here");
    }
}
