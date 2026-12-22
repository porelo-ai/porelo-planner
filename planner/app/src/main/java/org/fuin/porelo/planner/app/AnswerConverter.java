package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.fuin.porelo.contracts.base.WireRecord;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractGenericHttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;

/**
 * Writes an answer that is a contract's record, or a list of them, as the record writes itself: a
 * plain answer and an event of a stream alike. It reads nothing.
 */
final class AnswerConverter extends AbstractGenericHttpMessageConverter<Object> {

    AnswerConverter() {
        super(MediaType.APPLICATION_JSON);
    }

    @Override
    public boolean canRead(final Class<?> type, final @Nullable MediaType media) {
        return false;
    }

    @Override
    public boolean canRead(
            final Type type, final @Nullable Class<?> context, final @Nullable MediaType media) {
        return false;
    }

    @Override
    public boolean canWrite(final Class<?> type, final @Nullable MediaType media) {
        return WireRecord.class.isAssignableFrom(type) && canWrite(media);
    }

    @Override
    public boolean canWrite(
            final @Nullable Type type, final Class<?> of, final @Nullable MediaType media) {
        return canWrite(of, media)
                || List.class.isAssignableFrom(of) && listed(type) && canWrite(media);
    }

    /** Whether a type is a list of a contract's records. */
    private static boolean listed(final @Nullable Type type) {
        return type instanceof ParameterizedType list
                && list.getActualTypeArguments().length == 1
                && list.getActualTypeArguments()[0] instanceof Class<?> entry
                && WireRecord.class.isAssignableFrom(entry);
    }

    @Override
    protected void writeInternal(
            final Object answer, final @Nullable Type type, final HttpOutputMessage output)
            throws IOException {
        output.getBody().write(AnswerJson.write(answer).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Object read(
            final Type type, final @Nullable Class<?> context, final HttpInputMessage input) {
        throw new HttpMessageNotReadableException("An answer is not read.", input);
    }

    @Override
    protected Object readInternal(final Class<?> type, final HttpInputMessage input) {
        throw new HttpMessageNotReadableException("An answer is not read.", input);
    }
}
