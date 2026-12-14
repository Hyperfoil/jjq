package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.adapter.JsonbAdapter;

public class JsonbRichValueAdapter implements JsonbAdapter<JsonbRichValue, String> {
    @Override
    public String adaptToJson(JsonbRichValue value) {
        return value.cents() + "c";
    }

    @Override
    public JsonbRichValue adaptFromJson(String value) {
        return new JsonbRichValue(Integer.parseInt(
                value.substring(0, value.length() - 1)));
    }
}
