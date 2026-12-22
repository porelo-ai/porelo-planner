package org.fuin.porelo.planner.app;

import java.util.stream.StreamSupport;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Answers written in a test as the app writes them. */
final class AnswerMvc {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private AnswerMvc() {}

    /** The converters the app's own configuration sets up. */
    static HttpMessageConverter<?>[] converters() {
        final HttpMessageConverters.ServerBuilder builder =
                HttpMessageConverters.forServer().registerDefaults();
        new AnswerConfiguration().configureMessageConverters(builder);
        return StreamSupport.stream(builder.build().spliterator(), false)
                .toArray(HttpMessageConverter<?>[]::new);
    }

    /** An answer's JSON, read back. */
    static JsonNode tree(final Object answer) {
        return JSON.readTree(AnswerJson.write(answer));
    }
}
