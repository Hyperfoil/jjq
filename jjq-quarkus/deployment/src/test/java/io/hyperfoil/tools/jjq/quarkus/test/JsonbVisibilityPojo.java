package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.annotation.JsonbVisibility;
import jakarta.json.bind.config.PropertyVisibilityStrategy;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

@JsonbVisibility(JsonbVisibilityPojo.MethodsOnly.class)
public class JsonbVisibilityPojo {
    public String value = "initial";

    public JsonbVisibilityPojo() {}

    public String getValue() {
        return "get:" + value;
    }

    public void setValue(String value) {
        this.value = "set:" + value;
    }

    public static class MethodsOnly implements PropertyVisibilityStrategy {
        @Override public boolean isVisible(Field field) { return false; }
        @Override public boolean isVisible(Method method) { return true; }
    }
}
