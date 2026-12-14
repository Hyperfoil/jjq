package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/** Vert.x JsonCodec integration (#300). */
class JjqVertxJsonTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class));

    @Test
    void jsonObjectMapFromAndMapToUseJjq() {
        JsonObject json = JsonObject.mapFrom(new Greeting("hello", 2));
        assertEquals("hello", json.getString("message"));
        assertEquals(2, json.getInteger("count"));

        Greeting back = json.mapTo(Greeting.class);
        assertEquals(new Greeting("hello", 2), back);
    }

    @Test
    void jsonEncodeAndDecodeUseJjq() {
        String encoded = Json.encode(new Greeting("hi", 3));
        assertEquals("{\"message\":\"hi\",\"count\":3}", encoded);
        assertEquals(new Greeting("hi", 3), Json.decodeValue(encoded, Greeting.class));
    }

    @Test
    void genericObjectDecodingProducesVertxContainers() {
        Object object = Json.decodeValue("{\"a\":1}");
        assertInstanceOf(JsonObject.class, object);
        Object array = Json.decodeValue("[1,2]");
        assertInstanceOf(JsonArray.class, array);
        assertEquals(1, ((JsonObject) object).getInteger("a"));
        assertEquals(2, ((JsonArray) array).getInteger(1));
    }

    @Test
    void explicitVertxTargetsAreSupported() {
        JsonObject object = Json.decodeValue("{\"a\":1}", JsonObject.class);
        assertEquals(1, object.getInteger("a"));
        JsonArray array = Json.decodeValue("[1,2]", JsonArray.class);
        assertEquals(2, array.size());
    }

    @Test
    void nestedVertxContainersAndBuffersSerializeCorrectly() {
        JsonObject nested = new JsonObject()
                .put("child", new JsonObject().put("a", 1))
                .put("list", new JsonArray().add(new JsonObject().put("b", 2)))
                .put("buffer", Buffer.buffer("hi"));
        Object decoded = Json.decodeValue(Json.encode(nested), Object.class);
        JsonObject object = (JsonObject) decoded;
        assertEquals(1, object.getJsonObject("child").getInteger("a"));
        assertEquals(2, object.getJsonArray("list").getJsonObject(0).getInteger("b"));
        assertEquals("aGk=", object.getString("buffer"));
    }

    @Test
    void fromValueNormalizesNestedMapsWithPojos() {
        Map<String, Object> source = Map.of("greeting", new Greeting("nested", 5));
        JsonObject json = JsonObject.mapFrom(source);
        assertEquals("nested",
                json.getJsonObject("greeting").getString("message"));
        assertEquals(5, json.getJsonObject("greeting").getInteger("count"));
    }

    @Test
    void malformedJsonIsWrappedInDecodeException() {
        assertThrows(DecodeException.class, () -> new JsonObject("{bad"));
        assertThrows(DecodeException.class, () -> Json.decodeValue("{bad"));
    }

    @Test
    void numberShapesArePreserved() {
        Object decimal = Json.decodeValue("1.0", Object.class);
        assertInstanceOf(Double.class, decimal);
        Object big = Json.decodeValue("9223372036854775808", Object.class);
        assertInstanceOf(BigInteger.class, big);
        assertEquals("9223372036854775808", big.toString());
    }

    @Test
    void vertxJsonObjectsRoundTripThroughJjq() {
        JsonObject json = new JsonObject().put("message", "nested").put("count", 4);
        Greeting greeting = json.mapTo(Greeting.class);
        assertEquals(new Greeting("nested", 4), greeting);
        JsonObject mapped = JsonObject.mapFrom(greeting);
        assertEquals("nested", mapped.getString("message"));
        assertEquals(4, mapped.getInteger("count"));
    }

    @Test
    void collectionsDecodeToJavaLists() {
        Object decoded = Json.decodeValue("[1,2]", List.class);
        assertInstanceOf(List.class, decoded);
        assertEquals(2, ((List<?>) decoded).size());
        assertTrue(((List<?>) decoded).get(0) instanceof Number);
    }
}
