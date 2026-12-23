package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/** What a task's call is judged as is what Spring's own routing serves, however it is spelled. */
class AgentOperationsRoutingTest {

    /** The planner's controllers, routed without being made. */
    private static final class Routes extends RequestMappingHandlerMapping {

        void add(final Class<?> controller) {
            for (final Method method : controller.getDeclaredMethods()) {
                final @Nullable RequestMappingInfo info = getMappingForMethod(method, controller);
                if (info != null) {
                    // The routing alone is asked, so no controller is made.
                    registerHandlerMethod(new Object(), method, info);
                }
            }
        }

        /** The path template a request is served by, or null where none serves it. */
        @Nullable String serves(final String method, final String path) {
            final MockHttpServletRequest request = new MockHttpServletRequest(method, path);
            ServletRequestPathUtils.parseAndCache(request);
            try {
                if (getHandlerInternal(request) == null) {
                    return null;
                }
            } catch (final Exception refused) {
                return null;
            }
            final Object pattern =
                    request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            return String.valueOf(pattern);
        }
    }

    private static final Routes ROUTES = new Routes();

    /** Each operation's name by its method and path, the parameters' names left out. */
    private static final Map<String, String> NAMES = new TreeMap<>();

    @BeforeAll
    static void routes() throws Exception {
        ROUTES.setApplicationContext(
                new org.springframework.web.context.support.StaticWebApplicationContext());
        ROUTES.afterPropertiesSet();
        final ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        for (final BeanDefinition found :
                scanner.findCandidateComponents("org.fuin.porelo.planner.app")) {
            ROUTES.add(Class.forName(found.getBeanClassName()));
        }
        try (var in =
                AgentOperationsRoutingTest.class.getResourceAsStream(
                        "/" + DescriptionController.RESOURCE)) {
            final JsonNode paths = new ObjectMapper().readTree(in).path("paths");
            for (final var path : paths.properties()) {
                for (final var method : path.getValue().properties()) {
                    NAMES.put(
                            nameless(method.getKey().toUpperCase(Locale.ROOT), path.getKey()),
                            method.getValue().path("operationId").asText());
                }
            }
        }
    }

    private static String nameless(final String method, final String path) {
        return method + " " + path.replaceAll("\\{[^/}]+\\}", "{}");
    }

    @Test
    void noSpellingIsJudgedAsAnotherOperationThanTheOneThatIsServed() {
        // Harm: a task granted one operation reaches another by spelling the path so that the
        // planner's check and Spring's routing read it differently.
        final AgentOperations operations = AgentOperations.described();
        final List<String> wrong = new ArrayList<>();
        int named = 0;
        int served = 0;
        for (final String operation : NAMES.keySet()) {
            final String method = operation.substring(0, operation.indexOf(' '));
            final String plain =
                    operation.substring(operation.indexOf(' ') + 1).replace("{}", "value");
            for (final String path : spellings(plain)) {
                final @Nullable AgentOperation judged = operations.named(method, path);
                final @Nullable String template = ROUTES.serves(method, path);
                served += template == null ? 0 : 1;
                if (judged == null || judged.name() == null) {
                    continue;
                }
                named++;
                final String name = template == null ? null : NAMES.get(nameless(method, template));
                if (template != null && !judged.name().equals(name)) {
                    wrong.add(method + " " + path + ": judged " + judged + ", served " + name);
                }
            }
        }
        assertThat(wrong).isEmpty();
        assertThat(named).as("the spellings judged as an operation").isGreaterThan(40);
        assertThat(served).as("the spellings served").isGreaterThan(80);
        assertThat(ROUTES.serves("GET", "/projects/p/stories/%66inished"))
                .as("the routing reads an encoded letter as the letter")
                .isEqualTo("/projects/{project}/stories/finished");
    }

    /**
     * The path as it is, and with each of its segments spelled oddly or replaced by a fixed one.
     */
    private static List<String> spellings(final String plain) {
        final List<String> all = new ArrayList<>(List.of(plain, plain + "/", "/" + plain));
        final String[] parts = plain.substring(1).split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            final String part = parts[i];
            final String encoded = "%" + Integer.toHexString(part.charAt(0)) + part.substring(1);
            final List<String> odd =
                    new ArrayList<>(
                            List.of(
                                    encoded,
                                    part + ";x",
                                    part + ";x=1",
                                    ";x" + part,
                                    part + "%2F..",
                                    part + "%3Bx",
                                    ".",
                                    "..",
                                    "%2e%2e",
                                    "",
                                    part.toUpperCase(Locale.ROOT),
                                    part + "%20",
                                    part + "."));
            for (final String fixed :
                    List.of("finished", "preview", "rules", "fields", "plans", "events")) {
                odd.add(fixed);
                odd.add("%" + Integer.toHexString(fixed.charAt(0)) + fixed.substring(1));
                odd.add(fixed + ";x");
            }
            for (final String spelled : odd) {
                final String[] changed = parts.clone();
                changed[i] = spelled;
                all.add("/" + String.join("/", changed));
            }
        }
        return all;
    }
}
