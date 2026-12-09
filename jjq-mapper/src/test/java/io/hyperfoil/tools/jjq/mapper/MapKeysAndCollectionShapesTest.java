package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * Standard collection/map shapes that previously misbehaved (issue #284):
 * non-String map keys ({@code Map<Integer, V>}, enums, {@code UUID},
 * {@code java.time.*}) silently produced String keys;
 * {@code EnumMap} targets had no constructor branch; and any
 * {@code Collection} outside {@code List}/{@code Set} —
 * {@code Queue}/{@code Deque}/{@code ArrayDeque} — serialized as
 * {@code toString()} text ({@code "[a, b]"}) instead of a JSON array.
 */
class MapKeysAndCollectionShapesTest {

    private final JqMapper mapper = JqMapper.create();

    enum Txn { DEPOSIT, WITHDRAWAL }

    enum Status {
        @JqName("wire-open") OPEN,
        @JqName("wire-closed") CLOSED;
    }

    @Test
    void integerAndLongKeysConvertFromTheirWireForm() {
        Map<Integer, Integer> ints = mapper.fromJson("{\"1\":10,\"2\":20}",
                new TypeToken<Map<Integer, Integer>>() {}.getType());
        assertEquals(Map.of(1, 10, 2, 20), ints);
        Map<Long, String> longs = mapper.fromJson("{\"9007199254740993\":\"x\"}",
                new TypeToken<Map<Long, String>>() {}.getType());
        assertEquals(Map.of(9007199254740993L, "x"), longs);
    }

    @Test
    void nonNumericScalarKeysMismatchLikeValuesDo() {
        assertThrows(Exception.class, () -> mapper.fromJson("{\"abc\":1}",
                new TypeToken<Map<Integer, Integer>>() {}.getType()),
                "a non-numeric key mismatches, never silently binds null");
    }

    @Test
    void enumKeysResolveThroughWireNamesBothDirections() {
        Map<Status, Integer> statuses = mapper.fromJson(
                "{\"wire-open\":1,\"wire-closed\":2}",
                new TypeToken<Map<Status, Integer>>() {}.getType());
        assertEquals(Map.of(Status.OPEN, 1, Status.CLOSED, 2), statuses);
        // Serialization mirrors: wire names on keys, exactly like values.
        Map<Status, Integer> out = new EnumMap<>(Status.class);
        out.put(Status.OPEN, 1);
        out.put(Status.CLOSED, 2);
        assertEquals("{\"wire-open\":1,\"wire-closed\":2}", mapper.toJson(out));
    }

    @Test
    void uuidAndDateKeysConvert() {
        Map<UUID, String> uuids = mapper.fromJson(
                "{\"550e8400-e29b-41d4-a716-446655440000\":\"u\"}",
                new TypeToken<Map<UUID, String>>() {}.getType());
        assertEquals(UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
                uuids.keySet().iterator().next());
        Map<LocalDate, Integer> dates = mapper.fromJson("{\"2026-12-09\":3}",
                new TypeToken<Map<LocalDate, Integer>>() {}.getType());
        assertEquals(Map.of(LocalDate.of(2026, 12, 9), 3), dates);
    }

    @Test
    void enumMapTargetsConstructWithTheirKeyClass() {
        EnumMap<Txn, Integer> tallies = mapper.fromJson("{\"DEPOSIT\":5}",
                new TypeToken<EnumMap<Txn, Integer>>() {}.getType());
        assertInstanceOf(EnumMap.class, tallies);
        assertEquals(Map.of(Txn.DEPOSIT, 5), tallies);
    }

    @Test
    void mapImplementationsKeepTheirIdentity() {
        java.util.TreeMap<Integer, Integer> tree = mapper.fromJson("{\"3\":3,\"1\":1}",
                new TypeToken<TreeMap<Integer, Integer>>() {}.getType());
        assertInstanceOf(TreeMap.class, tree);
        assertEquals(List.of(1, 3), List.copyOf(tree.keySet()));
        ConcurrentHashMap<Integer, Integer> chm = mapper.fromJson(
                "{\"7\":7}", new TypeToken<ConcurrentHashMap<Integer, Integer>>() {}.getType());
        assertInstanceOf(ConcurrentHashMap.class, chm);
    }

    @Test
    void everyCollectionSerializesAsAJsonArray() {
        Deque<String> deque = new ArrayDeque<>(List.of("a", "b"));
        assertEquals("[\"a\",\"b\"]", mapper.toJson(deque));
        Queue<Integer> queue = new ArrayDeque<>(List.of(1, 2));
        assertEquals("[1,2]", mapper.toJson(queue));
        // A TRUE non-Collection Iterable gets the same array shape (a
        // List-of would exercise the Collection branch, not this one).
        Iterable<String> iterable = () -> java.util.Arrays.asList("x", "y").iterator();
        assertEquals("[\"x\",\"y\"]", mapper.toJson(iterable));
        // Bean fields serialize the same way (through toJqValue).
        WithQueues holder = new WithQueues();
        holder.queue = new ArrayDeque<>(List.of("q1"));
        assertEquals("{\"queue\":[\"q1\"],\"nums\":[]}", mapper.toJson(holder));
    }

    public static class WithQueues {
        public ArrayDeque<String> queue;
        public Queue<Integer> nums = new ArrayDeque<>();
    }

    @Test
    void collectionsDeserializeAndSerializeThroughBeanFields() {
        WithQueues holder = mapper.fromJson(
                "{\"queue\":[\"a\",\"b\"],\"nums\":[4,5]}", WithQueues.class);
        // ArrayDeque does not override equals: compare through List copy.
        assertEquals(List.of("a", "b"), List.copyOf(holder.queue));
        assertInstanceOf(ArrayDeque.class, holder.nums);
        assertEquals(List.of(4, 5), List.copyOf(holder.nums));
        assertEquals("{\"queue\":[\"a\",\"b\"],\"nums\":[4,5]}", mapper.toJson(holder));
    }

    @Test
    void mapKeysRoundTripInsideBeanFields() {
        WithMaps bean = mapper.fromJson(
                "{\"byId\":{\"1\":\"one\"},\"byTxn\":{\"DEPOSIT\":9}}", WithMaps.class);
        assertEquals(Map.of(1, "one"), bean.byId);
        assertEquals(Map.of(Txn.DEPOSIT, 9), bean.byTxn);
        assertEquals("{\"byId\":{\"1\":\"one\"},\"byTxn\":{\"DEPOSIT\":9}}", mapper.toJson(bean));
    }

    public static class WithMaps {
        public Map<Integer, String> byId = new LinkedHashMap<>();
        public Map<Txn, Integer> byTxn = new HashMap<>();
    }

    /** A mapped record that also implements Iterable: object shape, not array. */
    @JqMapped
    public record IterableRecord(String name, List<String> tags) implements Iterable<String> {
        @Override
        public java.util.Iterator<String> iterator() {
            return tags.iterator();
        }
    }

    @Test
    void mappedRecordsImplementingIterableStayObjects() {
        IterableRecord record = new IterableRecord("n", List.of("a", "b"));
        String json = mapper.toJson(record);
        assertEquals("{\"name\":\"n\",\"tags\":[\"a\",\"b\"]}", json);
        // toJqValue and toJson agree for every shape that is both mapped
        // and iterable.
        assertEquals(json, TypeConverter.toJqValue(record, mapper).toJsonString());
        assertEquals(record, mapper.fromJson(json, IterableRecord.class));
    }

    /** Generated mappings honor enum wire names as map keys (issue #284 review). */
    @JqMapped
    public record WithEnumKeyMap(Map<Status, Integer> rates) {}

    @Test
    void generatedMappingsUseWireKeysForEnumKeyMaps() {
        WithEnumKeyMap bean = new WithEnumKeyMap(Map.of(Status.OPEN, 1));
        String json = mapper.toJson(bean);
        assertEquals("{\"rates\":{\"wire-open\":1}}", json,
                "the generated mapping routes map keys through mapWireKey");
        assertEquals(bean, mapper.fromJson(json, WithEnumKeyMap.class));
    }
}
