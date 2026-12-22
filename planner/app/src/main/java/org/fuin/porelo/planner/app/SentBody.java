package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.base.DraftReading;
import org.fuin.porelo.contracts.base.Fault;
import org.fuin.porelo.contracts.base.JsonException;
import org.fuin.porelo.contracts.base.Reading;
import org.fuin.porelo.contracts.base.StrictJson;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;

/**
 * A call's body, bounded and parsed strictly as one JSON object, no member twice. The contract's
 * own reading makes the draft of it; a refusal never repeats what was sent.
 */
final class SentBody {

    /** The most bytes a body holds unless its call names another bound. */
    static final int MOST = 65536;

    /** The media type of a body, and those of JSON of a kind of its own. */
    static final String JSON = "application/json";

    static final String JSON_OF_A_KIND = "application/*+json";

    private final Map<?, ?> document;

    private final int size;

    private SentBody(final Map<?, ?> document, final int size) {
        this.document = document;
        this.size = size;
    }

    /**
     * Reads a body whose missing and null members its own rules judge.
     *
     * @param <D> the request's draft
     * @param request the request
     * @param reading the request's own reading
     * @param unreadable what refuses a body that cannot be read
     * @return the draft
     */
    static <D> D judged(
            final HttpServletRequest request,
            final Function<@Nullable Object, DraftReading<D>> reading,
            final Supplier<RuntimeException> unreadable) {
        final Draft<D> body;
        try {
            body = of(request, AccessFilter.MOST_TEXT_BODY).as(reading);
        } catch (final WorkRefusal invalid) {
            throw unreadable.get();
        }
        if (body.faults().stream().anyMatch(fault -> body.misread(fault, "seen"))) {
            throw unreadable.get();
        }
        return body.read();
    }

    /**
     * Reads a call's body.
     *
     * @param request the request
     * @param most the most bytes it may hold
     * @return the body
     * @throws WorkRefusal {@code InvalidSettings} for a body that is larger or no JSON object
     */
    static SentBody of(final HttpServletRequest request, final int most) {
        return of(bytes(request, most));
    }

    /**
     * Reads the bytes of a call's body.
     *
     * @param bytes the bytes
     * @return the body
     * @throws WorkRefusal {@code InvalidSettings} for bytes that are no JSON object
     */
    static SentBody of(final byte[] bytes) {
        try {
            if (StrictJson.parse(bytes) instanceof final Map<?, ?> members) {
                return new SentBody(members, bytes.length);
            }
        } catch (final JsonException unreadable) {
            throw WorkRefusal.invalidSettings();
        }
        throw WorkRefusal.invalidSettings();
    }

    /**
     * Takes a call's body as it is.
     *
     * @param request the request
     * @param most the most bytes it may hold
     * @return the bytes
     * @throws WorkRefusal {@code InvalidSettings} for a body that is larger
     */
    static byte[] bytes(final HttpServletRequest request, final int most) {
        try {
            if (request.getContentLengthLong() > most) {
                throw WorkRefusal.invalidSettings();
            }
            final byte[] bytes = request.getInputStream().readNBytes(most + 1);
            if (bytes.length > most) {
                throw WorkRefusal.invalidSettings();
            }
            return bytes;
        } catch (final IOException broken) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /**
     * Tells how large the body is.
     *
     * @return its bytes
     */
    int size() {
        return size;
    }

    /**
     * Tells whether the body names a member, for a call whose body has one of two forms.
     *
     * @param name the member's name
     * @return whether it is there, null included
     */
    boolean names(final String name) {
        return document.containsKey(name);
    }

    /**
     * Reads the body as one of the contract's requests.
     *
     * @param <D> the request's draft
     * @param reading the request's own reading
     * @return the draft with what was wrong with it
     */
    <D> Draft<D> as(final Function<@Nullable Object, DraftReading<D>> reading) {
        return new Draft<>(document, reading.apply(document));
    }

    /**
     * Reads the body as one of the contract's requests whose every fault is refused alike.
     *
     * @param <T> the request
     * @param reading the request's own reading
     * @param refused what refuses a body with a fault, a member the request does not name or a null
     *     where it takes none
     * @return the request
     */
    <T> T whole(
            final Function<@Nullable Object, Reading<T>> reading,
            final Supplier<RuntimeException> refused) {
        final Reading<T> read = reading.apply(document);
        final @Nullable T request = read.value();
        if (request == null || !read.unknown().isEmpty() || !read.nulls().isEmpty()) {
            throw refused.get();
        }
        return request;
    }

    /**
     * A request's draft beside what was wrong with it, asked for by a member's place, so each rule
     * of the planner refuses in its own order and its own words.
     *
     * @param <D> the draft
     */
    static final class Draft<D> {

        private final Map<?, ?> document;

        private final D read;

        private final List<Fault> faults;

        private final Map<String, Fault.Kind> kinds = new HashMap<>();

        private final Set<String> unknown;

        private final List<String> nulls;

        private Draft(final Map<?, ?> document, final DraftReading<D> reading) {
            this.document = document;
            this.read = reading.draft();
            this.faults = reading.faults();
            this.faults.forEach(fault -> kinds.putIfAbsent(fault.place(), fault.kind()));
            this.unknown = new HashSet<>(reading.unknown());
            this.nulls = reading.nulls();
        }

        /** What could be read of the request. */
        D read() {
            return read;
        }

        /** Every fault of the request, in the order of its members. */
        List<Fault> faults() {
            return faults;
        }

        /** The places of the members left out by a null where the request takes none. */
        List<String> nulls() {
            return nulls;
        }

        /**
         * Whether the body is the request as described: nothing missing, wrong, null or unknown.
         */
        boolean whole() {
            return faults.isEmpty() && nulls.isEmpty() && unknown.isEmpty();
        }

        /** The places of the objects that hold a member the request does not name. */
        Set<String> unknown() {
            return unknown;
        }

        /** Whether the object at a place holds a member the request does not name. */
        boolean unknown(final String place) {
            return unknown.contains(place);
        }

        /** Whether a member that must be there is not. */
        boolean missing(final String place) {
            return kinds.get(place) == Fault.Kind.MISSING;
        }

        /** Whether what stands at a place is not what the request takes there. */
        boolean wrong(final String place) {
            return kinds.containsKey(place) && !missing(place);
        }

        /** Whether a text stands at a place that is none of its member's words. */
        boolean noSuchWord(final String place) {
            return kinds.get(place) == Fault.Kind.NO_SUCH_VALUE;
        }

        /** Whether null stands at a place. */
        boolean isNull(final String place) {
            return at(place) instanceof final Found found && found.value() == null;
        }

        /** Whether anything stands at a place, null and what cannot be read included. */
        boolean holds(final String place) {
            return at(place) != null;
        }

        /**
         * Whether another type stands where the request takes a value; a member left out or null is
         * none, for a call that judges those itself.
         *
         * @param fault the fault
         * @param versions the place of the versions seen, whose own values are looked at, since a
         *     fault of one of them names the map alone
         */
        boolean misread(final Fault fault, final String versions) {
            if (fault.kind() != Fault.Kind.WRONG_TYPE || isNull(fault.place())) {
                return false;
            }
            return !fault.place().equals(versions)
                    || !(sent(versions) instanceof final Map<?, ?> seen)
                    || seen.values().stream()
                            .anyMatch(version -> version != null && !(version instanceof String));
        }

        /** The names of the members of the object at a place, in the order sent. */
        List<String> names(final String place) {
            final List<String> names = new ArrayList<>();
            if (at(place) instanceof final Found found
                    && found.value() instanceof final Map<?, ?> members) {
                members.keySet().forEach(name -> names.add(String.valueOf(name)));
            }
            return names;
        }

        /**
         * What stands at a place as it was parsed, for a rule that judges a value the request's own
         * type leaves out.
         */
        @Nullable Object sent(final String place) {
            return at(place) instanceof final Found found ? found.value() : null;
        }

        /** A value that stands at a place. */
        private record Found(@Nullable Object value) {}

        private @Nullable Found at(final String place) {
            Object value = document;
            for (final String step : place.isEmpty() ? new String[0] : place.split("[.\\[]")) {
                if (step.endsWith("]")) {
                    final int index = Integer.parseInt(step.substring(0, step.length() - 1));
                    if (!(value instanceof final List<?> list) || index >= list.size()) {
                        return null;
                    }
                    value = list.get(index);
                } else if (value instanceof final Map<?, ?> members && members.containsKey(step)) {
                    value = members.get(step);
                } else {
                    return null;
                }
            }
            return new Found(value);
        }
    }
}
