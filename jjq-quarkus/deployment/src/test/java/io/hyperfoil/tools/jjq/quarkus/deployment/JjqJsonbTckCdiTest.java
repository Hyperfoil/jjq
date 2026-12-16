package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;

/**
 * Mirrors the Jakarta JSON-B 3.0 TCK CDI scenarios under Quarkus ArC via
 * {@link JsonbBuilder#create()} (not just {@code @Inject Jsonb}):
 * <ul>
 *   <li>Chained {@code @Inject} adapter resolution ({@code ListAdapter -> ItemAdapter -> Helper}).</li>
 *   <li>{@code @JsonbTypeSerializer} / {@code @JsonbTypeDeserializer} with {@code @Inject} dependencies.</li>
 *   <li>{@code @Dependent} component {@code @PreDestroy} release on {@link Jsonb#close()} without
 *       destroying {@code @Singleton} components.</li>
 * </ul>
 */
class JjqJsonbTckCdiTest {

    static final AtomicInteger DEPENDENT_DESTROYED = new AtomicInteger();
    static final AtomicInteger SINGLETON_DESTROYED = new AtomicInteger();

    public static class TagHelper {
        public String tag() {
            return "arc:";
        }
    }

    public static class Item {
        public String name;

        public Item() {}

        public Item(String name) {
            this.name = name;
        }
    }

    public static class ItemAdapter implements JsonbAdapter<Item, String> {
        @Inject
        TagHelper helper;

        @Override
        public String adaptToJson(Item obj) {
            return helper.tag() + obj.name;
        }

        @Override
        public Item adaptFromJson(String obj) {
            return new Item(obj.substring(helper.tag().length()));
        }
    }

    public static class ItemListAdapter implements JsonbAdapter<List<Item>, List<String>> {
        @Inject
        ItemAdapter itemAdapter;

        @Override
        public List<String> adaptToJson(List<Item> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Item item : list) {
                out.add(itemAdapter.adaptToJson(item));
            }
            return out;
        }

        @Override
        public List<Item> adaptFromJson(List<String> list) {
            List<Item> out = new ArrayList<>(list.size());
            for (String s : list) {
                out.add(itemAdapter.adaptFromJson(s));
            }
            return out;
        }
    }

    public static class ChainedAdapterPayload {
        @JsonbTypeAdapter(ItemListAdapter.class)
        public List<Item> items;

        public ChainedAdapterPayload() {}

        public ChainedAdapterPayload(List<Item> items) {
            this.items = items;
        }
    }

    public static class ItemBuilder {
        public Item build(String raw) {
            return new Item("built:" + raw);
        }
    }

    public static class ItemSerializer implements JsonbSerializer<Item> {
        @Inject
        TagHelper helper;

        @Override
        public void serialize(Item obj, JsonGenerator generator, SerializationContext ctx) {
            generator.write(helper.tag() + obj.name);
        }
    }

    public static class ItemDeserializer implements JsonbDeserializer<Item> {
        @Inject
        ItemBuilder builder;

        @Override
        public Item deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            parser.next();
            return builder.build(parser.getString());
        }
    }

    public static class SerializerPayload {
        @JsonbTypeSerializer(ItemSerializer.class)
        @JsonbTypeDeserializer(ItemDeserializer.class)
        public Item item;

        public SerializerPayload() {}

        public SerializerPayload(Item item) {
            this.item = item;
        }
    }

    @Dependent
    public static class DependentAdapter implements JsonbAdapter<String, String> {
        @Inject
        TagHelper helper;

        @Override
        public String adaptToJson(String obj) {
            return helper.tag() + obj;
        }

        @Override
        public String adaptFromJson(String obj) {
            return obj.substring(helper.tag().length());
        }

        @PreDestroy
        void onDestroy() {
            DEPENDENT_DESTROYED.incrementAndGet();
        }
    }

    @Singleton
    public static class SingletonAdapter implements JsonbAdapter<String, String> {
        @Inject
        TagHelper helper;

        @Override
        public String adaptToJson(String obj) {
            return helper.tag() + obj;
        }

        @Override
        public String adaptFromJson(String obj) {
            return obj.substring(helper.tag().length());
        }

        @PreDestroy
        void onDestroy() {
            SINGLETON_DESTROYED.incrementAndGet();
        }
    }

    public static class LifecyclePayload {
        @JsonbTypeAdapter(DependentAdapter.class)
        public String dep;

        @JsonbTypeAdapter(SingletonAdapter.class)
        public String sing;

        public LifecyclePayload() {}

        public LifecyclePayload(String dep, String sing) {
            this.dep = dep;
            this.sing = sing;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar
                    .addClasses(
                            TagHelper.class, Item.class, ItemAdapter.class, ItemListAdapter.class,
                            ChainedAdapterPayload.class, ItemBuilder.class, ItemSerializer.class,
                            ItemDeserializer.class, SerializerPayload.class,
                            DependentAdapter.class, SingletonAdapter.class, LifecyclePayload.class)
                    // Ensure ServiceLoader resolves jjq-jsonb ahead of test-classpath Yasson.
                    .addAsResource(new StringAsset(JjqJsonbProvider.class.getName() + "\n"),
                            "META-INF/services/jakarta.json.bind.spi.JsonbProvider"));

    @Test
    void jsonbBuilderResolvesChainedAdaptersSerializersAndReleasesDependentBeans() throws Exception {
        DEPENDENT_DESTROYED.set(0);
        SINGLETON_DESTROYED.set(0);

        Jsonb jsonb = JsonbBuilder.create();
        assertInstanceOf(JjqJsonb.class, jsonb,
                "JsonbBuilder.create() must resolve to JjqJsonb under Quarkus");

        ChainedAdapterPayload adapted = new ChainedAdapterPayload(List.of(new Item("a"), new Item("b")));
        String adaptedJson = jsonb.toJson(adapted);
        assertEquals("{\"items\":[\"arc:a\",\"arc:b\"]}", adaptedJson);
        ChainedAdapterPayload adaptedBack = jsonb.fromJson(adaptedJson, ChainedAdapterPayload.class);
        assertEquals(2, adaptedBack.items.size());
        assertEquals("a", adaptedBack.items.get(0).name);
        assertEquals("b", adaptedBack.items.get(1).name);

        String serJson = jsonb.toJson(new SerializerPayload(new Item("x")));
        assertEquals("{\"item\":\"arc:x\"}", serJson);
        SerializerPayload deserBack = jsonb.fromJson("{\"item\":\"y\"}", SerializerPayload.class);
        assertEquals("built:y", deserBack.item.name);

        String lcJson = jsonb.toJson(new LifecyclePayload("d", "s"));
        assertEquals("{\"dep\":\"arc:d\",\"sing\":\"arc:s\"}", lcJson);
        assertEquals(0, DEPENDENT_DESTROYED.get());
        assertEquals(0, SINGLETON_DESTROYED.get());

        jsonb.close();
        assertEquals(1, DEPENDENT_DESTROYED.get(),
                "@Dependent adapter must be destroyed when Jsonb.close() is called");
        assertEquals(0, SINGLETON_DESTROYED.get(),
                "@Singleton adapter must remain alive across Jsonb.close()");
    }
}
