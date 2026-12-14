package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.adapter.JsonbAdapter;

public class JsonbBoxedAdapter implements JsonbAdapter<JsonbBoxed, String> {
    @Override
    public String adaptToJson(JsonbBoxed value) {
        return value.cents() + "c";
    }

    @Override
    public JsonbBoxed adaptFromJson(String value) {
        return new JsonbBoxed(Integer.parseInt(value.substring(0, value.length() - 1)));
    }
}
