package io.hyperfoil.tools.jjq.jakarta;

import org.hibernate.annotations.AttributeBinderType;
import org.hibernate.annotations.JdbcType;
import org.hibernate.annotations.JavaType;
import org.hibernate.annotations.Mutability;
import org.hibernate.boot.spi.BootstrapContext;
import org.hibernate.boot.spi.MetadataBuildingContext;
import org.hibernate.engine.config.spi.ConfigurationService;
import org.hibernate.mapping.BasicValue;
import org.hibernate.mapping.Property;
import org.hibernate.type.descriptor.java.Immutability;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JqValueColumnTest {

    @SuppressWarnings("unused")
    private static class SampleEntity {
        @JqValueColumn
        Object defaultCol;

        @JqValueColumn(lazy = true)
        Object lazyCol;
    }

    @Test
    void hasJdbcTypeAnnotation() {
        JdbcType jdbcType = JqValueColumn.class.getAnnotation(JdbcType.class);
        assertNotNull(jdbcType);
        assertEquals(JqValueJdbcType.class, jdbcType.value());
    }

    @Test
    void hasJavaTypeAnnotation() {
        JavaType javaType = JqValueColumn.class.getAnnotation(JavaType.class);
        assertNotNull(javaType);
        assertEquals(JqValueJavaType.class, javaType.value());
    }

    @Test
    void hasMutabilityAnnotation() {
        Mutability mutability = JqValueColumn.class.getAnnotation(Mutability.class);
        assertNotNull(mutability);
        assertEquals(Immutability.class, mutability.value());
    }

    @Test
    void hasAttributeBinderTypeAndLazyDefaultsFalse() throws Exception {
        AttributeBinderType binderType = JqValueColumn.class.getAnnotation(AttributeBinderType.class);
        assertNotNull(binderType);
        assertEquals(JqValueColumnBinder.class, binderType.binder());

        JqValueColumn defaultAnn = SampleEntity.class.getDeclaredField("defaultCol")
                .getAnnotation(JqValueColumn.class);
        assertFalse(defaultAnn.lazy());

        JqValueColumn lazyAnn = SampleEntity.class.getDeclaredField("lazyCol")
                .getAnnotation(JqValueColumn.class);
        assertTrue(lazyAnn.lazy());
    }

    @Test
    void allThreeMetaAnnotationsPresent() {
        Annotation[] annotations = JqValueColumn.class.getAnnotations();
        // Should have at least JdbcType, JavaType, Mutability, plus the meta-annotations
        boolean hasJdbc = false, hasJava = false, hasMut = false, hasBinder = false;
        for (Annotation a : annotations) {
            if (a instanceof JdbcType) hasJdbc = true;
            if (a instanceof JavaType) hasJava = true;
            if (a instanceof Mutability) hasMut = true;
            if (a instanceof AttributeBinderType) hasBinder = true;
        }
        assertTrue(hasJdbc, "Missing @JdbcType");
        assertTrue(hasJava, "Missing @JavaType");
        assertTrue(hasMut, "Missing @Mutability");
        assertTrue(hasBinder, "Missing @AttributeBinderType");
    }

    @Test
    void binderSwitchesBasicValueToLazyJavaType() throws Exception {
        JqValueColumnBinder binder = new JqValueColumnBinder();
        JqValueColumn defaultAnn = SampleEntity.class.getDeclaredField("defaultCol")
                .getAnnotation(JqValueColumn.class);
        JqValueColumn lazyAnn = SampleEntity.class.getDeclaredField("lazyCol")
                .getAnnotation(JqValueColumn.class);

        MetadataBuildingContext eagerCtx = contextWithSettings(Map.of());
        BasicValue eagerBv = new BasicValue(eagerCtx);
        Property eagerProp = new Property();
        eagerProp.setValue(eagerBv);
        binder.bind(defaultAnn, eagerCtx, null, eagerProp);
        assertNull(eagerBv.getExplicitJavaTypeAccess(),
                "Default @JqValueColumn without lazy property should leave JavaType unchanged");

        BasicValue lazyBv = new BasicValue(eagerCtx);
        Property lazyProp = new Property();
        lazyProp.setValue(lazyBv);
        binder.bind(lazyAnn, eagerCtx, null, lazyProp);
        assertNotNull(lazyBv.getExplicitJavaTypeAccess());
        assertSame(JqValueLazyJavaType.INSTANCE, lazyBv.getExplicitJavaTypeAccess().apply(null));

        MetadataBuildingContext globalLazyCtx = contextWithSettings(
                Map.of(JqValueJavaType.LAZY_PARSE_PROPERTY, "true"));
        BasicValue propLazyBv = new BasicValue(globalLazyCtx);
        Property propLazyProp = new Property();
        propLazyProp.setValue(propLazyBv);
        binder.bind(defaultAnn, globalLazyCtx, null, propLazyProp);
        assertNotNull(propLazyBv.getExplicitJavaTypeAccess());
        assertSame(JqValueLazyJavaType.INSTANCE, propLazyBv.getExplicitJavaTypeAccess().apply(null));
    }

    private static MetadataBuildingContext contextWithSettings(Map<String, Object> settings) {
        ConfigurationService config = (ConfigurationService) Proxy.newProxyInstance(
                ConfigurationService.class.getClassLoader(),
                new Class<?>[]{ConfigurationService.class},
                (proxy, method, args) -> "getSettings".equals(method.getName()) ? settings : null);
        BootstrapContext bootstrap = (BootstrapContext) Proxy.newProxyInstance(
                BootstrapContext.class.getClassLoader(),
                new Class<?>[]{BootstrapContext.class},
                (proxy, method, args) -> "getConfigurationService".equals(method.getName()) ? config : null);
        var collector = (org.hibernate.boot.spi.InFlightMetadataCollector) Proxy.newProxyInstance(
                org.hibernate.boot.spi.InFlightMetadataCollector.class.getClassLoader(),
                new Class<?>[]{org.hibernate.boot.spi.InFlightMetadataCollector.class},
                (proxy, method, args) -> null);
        return (MetadataBuildingContext) Proxy.newProxyInstance(
                MetadataBuildingContext.class.getClassLoader(),
                new Class<?>[]{MetadataBuildingContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBootstrapContext" -> bootstrap;
                    case "getMetadataCollector" -> collector;
                    default -> null;
                });
    }
}
