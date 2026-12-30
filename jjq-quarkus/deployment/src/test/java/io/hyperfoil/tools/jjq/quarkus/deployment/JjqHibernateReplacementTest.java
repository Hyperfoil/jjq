package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Animal;
import io.hyperfoil.tools.jjq.quarkus.test.Cat;
import io.hyperfoil.tools.jjq.quarkus.test.NoteReplacement;
import io.hyperfoil.tools.jjq.quarkus.test.PlainPayload;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;

/** REST replacement mode accepts arbitrary JSONB column shapes (#298). */
class JjqHibernateReplacementTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    NoteReplacement.class, PlainPayload.class, Animal.class, Cat.class))
            .overrideConfigKey("quarkus.jjq.rest-replacement", "true")
            .overrideConfigKey("quarkus.hibernate-orm.enabled", "true")
            .overrideConfigKey("quarkus.datasource.db-kind", "h2")
            .overrideConfigKey("quarkus.datasource.jdbc.url", "jdbc:h2:mem:jjqreplacement")
            .overrideConfigKey("quarkus.hibernate-orm.schema-management.strategy", "drop-and-create");

    @Inject
    EntityManager em;

    @Inject
    UserTransaction tx;

    @Test
    void arbitraryJsonColumnShapesRoundTrip() throws Exception {
        UUID uuid = UUID.randomUUID();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("count", 2);
        metadata.put("nested", Map.of("x", "y"));
        NoteReplacement note = new NoteReplacement();
        note.plain = new PlainPayload("plain", 7);
        note.metadata = metadata;
        note.tags = List.of("a", "b");
        note.numbers = new int[]{1, 2, 3};
        note.uuid = uuid;
        note.animal = new Cat("Tom");

        tx.begin();
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteReplacement found = em.find(NoteReplacement.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals(new PlainPayload("plain", 7), found.plain);
        assertEquals(List.of("a", "b"), found.tags);
        assertArrayEquals(new int[]{1, 2, 3}, found.numbers);
        assertEquals(uuid, found.uuid);
        assertTrue(found.animal instanceof Cat);
        assertEquals("Tom", ((Cat) found.animal).name);
        assertEquals(2, ((Number) found.metadata.get("count")).intValue());
        assertEquals(Map.of("x", "y"), found.metadata.get("nested"));
    }
}
