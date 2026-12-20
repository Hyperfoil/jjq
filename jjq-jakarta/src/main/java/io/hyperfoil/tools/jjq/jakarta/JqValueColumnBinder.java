package io.hyperfoil.tools.jjq.jakarta;

import org.hibernate.binder.AttributeBinder;
import org.hibernate.boot.spi.MetadataBuildingContext;
import org.hibernate.engine.config.spi.ConfigurationService;
import org.hibernate.mapping.BasicValue;
import org.hibernate.mapping.PersistentClass;
import org.hibernate.mapping.Property;

/**
 * Hibernate {@link AttributeBinder} for {@link JqValueColumn} (issue #329).
 *
 * <p>Switches the column's {@link org.hibernate.type.descriptor.java.JavaType}
 * descriptor to {@link JqValueLazyJavaType#INSTANCE} when
 * {@code @JqValueColumn(lazy = true)} is declared or when the Hibernate
 * boot-time property {@value JqValueJavaType#LAZY_PARSE_PROPERTY} is enabled.</p>
 */
public class JqValueColumnBinder implements AttributeBinder<JqValueColumn> {

    /** Creates a new JqValueColumnBinder (instantiated reflectively by Hibernate). */
    public JqValueColumnBinder() {}

    @Override
    public void bind(JqValueColumn annotation, MetadataBuildingContext buildingContext,
                     PersistentClass persistentClass, Property property) {
        if (property == null || !(property.getValue() instanceof BasicValue basicValue)) {
            return;
        }
        if (annotation.lazy() || isLazyConfigured(buildingContext)) {
            basicValue.setExplicitJavaTypeAccess(tc -> JqValueLazyJavaType.INSTANCE);
        }
    }

    private static boolean isLazyConfigured(MetadataBuildingContext buildingContext) {
        if (buildingContext == null || buildingContext.getBootstrapContext() == null) {
            return false;
        }
        ConfigurationService config = buildingContext.getBootstrapContext().getConfigurationService();
        if (config == null || config.getSettings() == null) {
            return false;
        }
        return JqValueJavaType.parseBooleanSetting(
                config.getSettings().get(JqValueJavaType.LAZY_PARSE_PROPERTY));
    }
}
