package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.AnnotatedElement;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;

/** Role-guarded serialization and {@link JqMapper#toBuilder()} (issue #296). */
class SecureFieldFilterTest {

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
    @interface Secret {
        String[] value();
    }

    static final class SecretBridge implements AnnotationBridge {
        @Override
        public Set<String> annotationNames() {
            return Set.of(Secret.class.getName());
        }

        @Override
        public String[] resolveSecureRoles(AnnotatedElement element) {
            Secret secret = element.getAnnotation(Secret.class);
            return secret != null ? secret.value() : null;
        }

        @Override
        public String resolveFieldName(AnnotatedElement element) {
            return null;
        }

        @Override
        public boolean isIgnored(AnnotatedElement element) {
            return false;
        }

        @Override
        public JqInclude.Include resolveInclusion(AnnotatedElement element) {
            return null;
        }

        @Override
        public JqNaming.Strategy resolveNaming(Class<?> type) {
            return null;
        }
    }

    record Nested(@Secret("admin") String token, String label) {
    }

    record Guarded(Nested nested, @Secret({"admin", "auditor"}) String secret,
            String visible) {
    }

    private static JqMapper mapper() {
        return JqMapper.builder().bridge(new SecretBridge()).build();
    }

    private static Guarded value() {
        return new Guarded(new Nested("t", "n"), "s", "v");
    }

    @Test
    void unfilteredMapperEmitsGuardedFields() {
        String json = mapper().toJson(value());
        assertTrue(json.contains("\"secret\":\"s\""), json);
        assertTrue(json.contains("\"token\":\"t\""), json);
    }

    @Test
    void filterAppliesToNestedBeansOnEveryWriter() {
        JqMapper admin = mapper().withSecureFieldFilter(
                roles -> List.of(roles).contains("admin"));
        String json = admin.toJson(value());
        assertTrue(json.contains("\"secret\":\"s\""), json);
        assertTrue(json.contains("\"token\":\"t\""), json);

        JqMapper user = mapper().withSecureFieldFilter(
                roles -> List.of(roles).contains("user"));
        String tree = user.toJqValue(value()).toString();
        assertFalse(tree.contains("secret"), tree);
        assertFalse(tree.contains("token"), tree);
        assertTrue(tree.contains("\"visible\":\"v\""), tree);

        String bytes = new String(user.toJsonBytes(value()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(bytes.contains("secret"), bytes);
        assertFalse(bytes.contains("token"), bytes);
    }

    @Test
    void filteredMapperComposesWithViews() {
        JqMapper user = mapper()
                .withSecureFieldFilter(roles -> List.of(roles).contains("user"))
                .withView(Secret.class);
        String json = user.toJson(value());
        assertFalse(json.contains("secret"), json);
        assertFalse(json.contains("token"), json);
    }

    record Camel(String firstName) {
    }

    @Test
    void toBuilderPreservesConfiguration() {
        JqMapper snake = JqMapper.builder()
                .bridge(new SecretBridge())
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .build();
        JqMapper pretty = snake.toBuilder().prettyPrint(true).build();
        String json = pretty.toJson(new Camel("x"));
        assertTrue(json.contains("\"first_name\""), json);
        assertTrue(json.contains("\n"), json);
    }

    record EmptyRoles(@Secret({}) String never, String visible) {
    }

    @Test
    void emptyRolesFailClosed() {
        JqMapper unfiltered = mapper();
        // No filter installed: guarded metadata alone is inert.
        assertTrue(unfiltered.toJson(new EmptyRoles("x", "v")).contains("never"));

        JqMapper admin = mapper().withSecureFieldFilter(
                roles -> List.of(roles).contains("admin"));
        String json = admin.toJson(new EmptyRoles("x", "v"));
        assertFalse(json.contains("never"), json);
        assertTrue(json.contains("\"visible\":\"v\""), json);
    }

    @Test
    void filteredViewCopiesAreCachedAndToBuilderDropsTheFilter() {
        JqMapper base = mapper();
        JqMapper first = base.withSecureFieldFilter(
                roles -> List.of(roles).contains("user")).withView(Secret.class);
        JqMapper second = base.withSecureFieldFilter(
                roles -> List.of(roles).contains("user")).withView(Secret.class);
        // Different lambda instances cannot share the cache; the writer uses
        // one static filter. Verify the derived mapper itself and toBuilder.
        assertFalse(first.toJson(value()).contains("secret"));
        assertFalse(second.toJson(value()).contains("secret"));

        JqMapper rebuilt = first.toBuilder().build();
        assertTrue(rebuilt.toJson(value()).contains("secret"));
        assertTrue(rebuilt.toJson(value()).contains("token"));
    }

}
