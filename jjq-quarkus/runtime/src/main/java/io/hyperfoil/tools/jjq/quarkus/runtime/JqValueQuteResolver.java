package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.concurrent.CompletionStage;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.qute.CompletedStage;
import io.quarkus.qute.EvalContext;
import io.quarkus.qute.Results;
import io.quarkus.qute.ValueResolver;
import io.quarkus.qute.ValueResolvers;
import jakarta.inject.Singleton;

/**
 * Qute {@link ValueResolver} for native jjq values (issue #300).
 *
 * <p>Lets templates navigate parsed JSON without converting it to Java
 * objects: object fields, array indexes, {@code size}/{@code length},
 * {@code empty}/{@code isEmpty}, {@code keys}/{@code fields}, and
 * {@code get(key)} work on {@link JqValue} directly.</p>
 */
@Singleton
public class JqValueQuteResolver implements ValueResolver {

    @Override
    public boolean appliesTo(EvalContext context) {
        return ValueResolvers.matchClass(context, JqValue.class);
    }

    @Override
    public CompletionStage<Object> resolve(EvalContext context) {
        JqValue base = (JqValue) context.getBase();
        String name = context.getName();
        if (context.getParams().isEmpty()) {
            return switch (name) {
                case "size", "length" -> CompletedStage.of(size(base));
                case "empty", "isEmpty" -> CompletedStage.of(base.isEmpty());
                case "keys", "fields", "fieldNames" -> base instanceof JqObject object
                        ? CompletedStage.of(object.keys()) : Results.notFound(context);
                case "first" -> base instanceof JqArray array
                        ? CompletedStage.of(array.first()) : Results.notFound(context);
                case "last" -> base instanceof JqArray array
                        ? CompletedStage.of(array.last()) : Results.notFound(context);
                case "stringValue", "asString" -> base.isString()
                        ? CompletedStage.of(base.stringValue()) : Results.notFound(context);
                case "json", "toJson" -> CompletedStage.of(base.toJsonString());
                default -> property(context, base, name);
            };
        }
        if ("get".equals(name) && context.getParams().size() == 1) {
            return context.evaluate(context.getParams().get(0))
                    .thenCompose(key -> get(context, base, key));
        }
        return Results.notFound(context);
    }

    private static CompletionStage<Object> property(EvalContext context, JqValue base,
            String name) {
        if (base instanceof JqObject object && object.has(name)) {
            return CompletedStage.of(object.get(name));
        }
        if (base instanceof JqArray array) {
            int index = index(name);
            if (index >= 0) {
                return array.has(index)
                        ? CompletedStage.of(array.get(index))
                        : Results.notFound(context);
            }
        }
        return Results.notFound(context);
    }

    private static CompletionStage<Object> get(EvalContext context, JqValue base, Object key) {
        if (base instanceof JqObject object && key != null) {
            return CompletedStage.of(object.get(key.toString()));
        }
        if (base instanceof JqArray array && key instanceof Number number) {
            int index = number.intValue();
            return array.has(index)
                    ? CompletedStage.of(array.get(index))
                    : Results.notFound(context);
        }
        return Results.notFound(context);
    }

    private static int size(JqValue value) {
        if (value instanceof JqObject object) {
            return object.size();
        }
        if (value instanceof JqArray array) {
            return array.size();
        }
        return value.isString() ? value.stringValue().length() : 1;
    }

    private static int index(String name) {
        if (name.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < name.length(); i++) {
            if (!Character.isDigit(name.charAt(i))) {
                return -1;
            }
        }
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
