package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.quarkus.arc.ClientProxy;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;

/**
 * JSON-B CDI edge cases: produced interface/Concrete dependencies are
 * resolved through ArC without duplicate auto-beans (review of #317).
 */
class JjqJsonbCdiEdgeTest {

    public interface Greeting {
        String greet(String value);
    }

    public static class ConcreteHelper {
        private final String prefix;

        public ConcreteHelper(String prefix) {
            this.prefix = prefix;
        }

        public String wrap(String value) {
            return prefix + value;
        }
    }

    public static class GreetingImpl implements Greeting {
        private final String prefix;

        GreetingImpl(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public String greet(String value) {
            return prefix + value;
        }
    }

    @Singleton
    public static class EdgeProducer {
        @Produces
        @Singleton
        public ConcreteHelper helper() {
            return new ConcreteHelper("concrete:");
        }

        @Produces
        @Singleton
        public Greeting greeting(ConcreteHelper helper) {
            return new GreetingImpl(helper.wrap("iface:"));
        }
    }

    public static class EdgeBox {
        public String raw;

        public EdgeBox() {}

        public EdgeBox(String raw) {
            this.raw = raw;
        }
    }

    public static class EdgeAdapter implements JsonbAdapter<EdgeBox, String> {
        @Inject
        Greeting greeting;

        @Inject
        ConcreteHelper helper;

        @Override
        public String adaptToJson(EdgeBox value) {
            return greeting.greet(helper.wrap(value.raw));
        }

        @Override
        public EdgeBox adaptFromJson(String value) {
            String prefix = greeting.greet(helper.wrap(""));
            return new EdgeBox(value.substring(prefix.length()));
        }
    }

    public static class EdgePayload {
        @JsonbTypeAdapter(EdgeAdapter.class)
        public EdgeBox value;

        public EdgePayload() {}

        public EdgePayload(EdgeBox value) {
            this.value = value;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, ConcreteHelper.class, GreetingImpl.class,
                    EdgeProducer.class, EdgeBox.class, EdgeAdapter.class,
                    EdgePayload.class));

    @Inject
    Jsonb jsonb;

    @Test
    void adapterInjectsProducedInterfaceAndConcreteDependency() {
        Object unwrapped = ClientProxy.unwrap(jsonb);
        assertEquals("io.hyperfoil.tools.jjq.jsonb.JjqJsonb", unwrapped.getClass().getName());
        String json = jsonb.toJson(new EdgePayload(new EdgeBox("x")));
        assertEquals("{\"value\":\"concrete:iface:concrete:x\"}", json);
        EdgePayload parsed = jsonb.fromJson("{\"value\":\"concrete:iface:concrete:y\"}",
                EdgePayload.class);
        assertEquals("y", parsed.value.raw);
    }
}
