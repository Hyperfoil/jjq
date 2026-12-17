package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

import java.util.List;

/**
 * Record types used in mapper benchmarks.
 * Top-level class so the annotation processor can generate mappings correctly.
 */
public final class BenchmarkRecords {
    private BenchmarkRecords() {}

    @JqMapped
    public record SimpleRecord(String name, int age, double score, boolean active, String email) {}

    /** POJO equivalent of SimpleRecord for benchmarking POJO vs record mapping performance. */
    @JqMapped
    public static class SimplePojo {
        private String name;
        private int age;
        private double score;
        private boolean active;
        private String email;

        public SimplePojo() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getAge() { return age; }
        public void setAge(int age) { this.age = age; }
        public double getScore() { return score; }
        public void setScore(double score) { this.score = score; }
        public boolean isActive() { return active; }
        public void setActive(boolean active) { this.active = active; }
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }
    }

    @JqMapped
    public record Address(String city, String zip, String country) {}

    @JqMapped
    public record PersonRecord(String name, int age, Address address) {}

    @JqMapped
    public record Item(String name, double price, int quantity) {}

    @JqMapped
    public record OrderRecord(String id, String customer, List<Item> items) {}

    /**
     * Large-integer fixture: every numeric value sits outside the
     * {@code JqNumber} [-128, 1023] value cache, so each fresh parse
     * converts a new long-backed number (the coercion fast-path target).
     */
    @JqMapped
    public record GenIdsRecord(long id, long timestamp, int count, String tag) {}

    /**
     * REST-list fixture shaped like the rest-heroes OpenAPI {@code Hero}
     * model: {@code name} and {@code level} serialize unconditionally,
     * the other four carry {@code NON_NULL} inclusion, so generated
     * serializers exercise the inclusion path with mixed unconditional
     * and optional fields (issues #220/#221).
     */
    @JqMapped
    public record GenHero(
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long id,
            String name,
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String otherName,
            Integer level,
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String picture,
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String powers) {}

    /**
     * Generic-container fixture: {@code Map} and {@code Optional} fields,
     * which generated code binds through a per-call {@code TypeToken}
     * capture today.
     */
    @JqMapped
    public record GenGenericRecord(java.util.Map<String, Long> counts,
            java.util.Optional<Long> opt, java.util.List<String> tags) {}

    /**
     * Collection-heavy fixture: nested-record list (the generated twin of
     * the reflection {@code OrderRecord} ser rows).
     */
    @JqMapped
    public record GenOrderRecord(String id, String customer, List<Item> items) {}

    /**
     * Collection-kind fixture: scalar lists, a string-keyed map and an
     * optional — the shapes generated serializers route through the tree
     * fallback today.
     */
    @JqMapped
    public record GenCollectionsRecord(java.util.List<String> tags,
            java.util.List<Long> numbers, java.util.Map<String, Long> counts,
            java.util.Optional<String> nickname) {}

    /** Nested POJO fixture: nested values previously serialized via the tree. */
    @JqMapped
    public static class PojoAddress {
        private String city;
        private String zip;
        private String country;

        public PojoAddress() {}

        public String getCity() { return city; }
        public void setCity(String city) { this.city = city; }
        public String getZip() { return zip; }
        public void setZip(String zip) { this.zip = zip; }
        public String getCountry() { return country; }
        public void setCountry(String country) { this.country = country; }
    }

    /** Statically-plain enums for the wire-baking fixture. */
    public enum GenColor { RED, GREEN, BLUE }

    public enum GenTier {
        @io.hyperfoil.tools.jjq.mapper.JqName("pro-tier") PRO,
        BASIC
    }

    /** Enum fixture: plain and wire-named enum fields plus elements. */
    @JqMapped
    public record GenEnumsRecord(String name, GenColor color, GenTier tier,
            java.util.List<GenColor> colors, java.util.List<GenTier> tiers) {}

    /** Reflection twin of {@link GenEnumsRecord} (no generated mapping). */
    public record EnumsRecord(String name, GenColor color, GenTier tier,
            java.util.List<GenColor> colors, java.util.List<GenTier> tiers) {}

    /** Polymorphic family for the wrapper-streaming fixture. */
    public sealed interface GenShape permits GenCircle, GenSquare {}

    @JqMapped
    public record GenCircle(double radius, String label) implements GenShape {}

    @JqMapped
    public record GenSquare(double side, String label) implements GenShape {}

    @JqMapped
    public record GenDrawing(String title, java.util.List<GenShape> shapes) {}

    /** Reflection twin of the poly family (no generated mappings). */
    public sealed interface Shape permits Circle, Square {}

    public record Circle(double radius, String label) implements Shape {}

    public record Square(double side, String label) implements Shape {}

    public record Drawing(String title, java.util.List<Shape> shapes) {}

    /** POJO with a nested @JqMapped POJO field. */
    @JqMapped
    public static class PojoPerson {
        private String name;
        private int age;
        private PojoAddress address;

        public PojoPerson() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getAge() { return age; }
        public void setAge(int age) { this.age = age; }
        public PojoAddress getAddress() { return address; }
        public void setAddress(PojoAddress address) { this.address = address; }
    }

    /**
     * Compile-time generated POJO equivalent of {@link JsonbProviderBenchmark.Payload}
     * (carries {@code @JqName}, {@code @JsonProperty}, and {@code @JsonbProperty}
     * so every mapper binds the exact same {@code display_name} wire key).
     */
    @JqMapped
    public static class GenJsonbPayload {
        @io.hyperfoil.tools.jjq.mapper.JqName("display_name")
        @com.fasterxml.jackson.annotation.JsonProperty("display_name")
        @jakarta.json.bind.annotation.JsonbProperty("display_name")
        private String displayName;
        private int age;
        private double score;
        private boolean active;
        private String email;
        private List<String> tags;

        public GenJsonbPayload() {}

        public GenJsonbPayload(String displayName, int age, double score, boolean active,
                String email, List<String> tags) {
            this.displayName = displayName;
            this.age = age;
            this.score = score;
            this.active = active;
            this.email = email;
            this.tags = tags;
        }

        public String getDisplayName() { return displayName; }
        public void setDisplayName(String displayName) { this.displayName = displayName; }
        public int getAge() { return age; }
        public void setAge(int age) { this.age = age; }
        public double getScore() { return score; }
        public void setScore(double score) { this.score = score; }
        public boolean isActive() { return active; }
        public void setActive(boolean active) { this.active = active; }
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags; }
    }
}
