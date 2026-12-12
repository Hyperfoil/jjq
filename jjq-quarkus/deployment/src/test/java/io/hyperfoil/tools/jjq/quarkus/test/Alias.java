package io.hyperfoil.tools.jjq.quarkus.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Custom wire-name annotation read by {@link AliasBridge} (issue #295). */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface Alias {

    /**
     * The JSON property name.
     *
     * @return the wire name
     */
    String value();
}
