package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.quarkus.test.Note;
import io.hyperfoil.tools.jjq.quarkus.test.NoteBinary;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Extension integration test: build-time {@code quarkus.jjq.hibernate.lazy-parse=true}
 * enables lazy {@code JqDocument} deserialization across {@code @JqValueColumn} and
 * JSON {@code JqValue} columns without per-column {@code lazy = true} (issue #329).
 */
class JjqHibernateLazyParseConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(Note.class, NoteBinary.class))
            .overrideConfigKey("quarkus.hibernate-orm.enabled", "true")
            .overrideConfigKey("quarkus.datasource.db-kind", "h2")
            .overrideConfigKey("quarkus.datasource.jdbc.url", "jdbc:h2:mem:jjqlazytest")
            .overrideConfigKey("quarkus.hibernate-orm.schema-management.strategy", "drop-and-create")
            .overrideConfigKey("quarkus.jjq.hibernate.lazy-parse", "true");

    @Inject
    EntityManager em;

    @Inject
    UserTransaction tx;

    @Test
    void buildTimePropertyEnablesLazyParsingForDefaultColumns() throws Exception {
        String json = "{\"run\":\"r1\",\"metrics\":[10,20,30]}";
        tx.begin();
        NoteBinary bin = new NoteBinary();
        bin.eagerData = JqValues.parse(json);
        bin.lazyData = JqValues.parse(json);
        bin.explicitLazyData = JqValues.parse(json);
        em.persist(bin);

        Note note = new Note();
        note.payload = JqValues.parse(json);
        em.persist(note);

        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteBinary foundBin = em.find(NoteBinary.class, bin.id);
        Note foundNote = em.find(Note.class, note.id);
        tx.commit();

        assertNotNull(foundBin);
        assertEquals(json, foundBin.eagerData.toJsonString());
        assertSame(JqValues.serializeToByteOutput(foundBin.eagerData).data(),
                JqValues.serializeToByteOutput(foundBin.eagerData).data(),
                "quarkus.jjq.hibernate.lazy-parse=true must make plain @JqValueColumn lazy");
        assertEquals(20, JqProgram.compile(".metrics[1]").apply(foundBin.eagerData).intValue());

        assertNotNull(foundNote);
        assertEquals(json, foundNote.payload.toJsonString());
        assertSame(JqValues.serializeToByteOutput(foundNote.payload).data(),
                JqValues.serializeToByteOutput(foundNote.payload).data(),
                "quarkus.jjq.hibernate.lazy-parse=true must also apply to JSON JqValue columns");
    }
}
