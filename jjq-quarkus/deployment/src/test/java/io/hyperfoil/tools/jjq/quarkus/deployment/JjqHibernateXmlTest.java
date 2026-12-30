package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.NoteXml;
import io.hyperfoil.tools.jjq.quarkus.test.PlainPayload;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;

/** SQLXML columns round-trip through the optional jjq-xml FormatMapper (#298). */
class JjqHibernateXmlTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(NoteXml.class, PlainPayload.class))
            .overrideConfigKey("quarkus.hibernate-orm.enabled", "true")
            .overrideConfigKey("quarkus.datasource.db-kind", "h2")
            .overrideConfigKey("quarkus.datasource.jdbc.url", "jdbc:h2:mem:jjqxml")
            .overrideConfigKey("quarkus.hibernate-orm.schema-management.strategy", "drop-and-create");

    @Inject
    EntityManager em;

    @Inject
    UserTransaction tx;

    @Test
    void typedXmlColumnRoundTrip() throws Exception {
        NoteXml note = new NoteXml();
        note.payload = new PlainPayload("xml", 9);

        tx.begin();
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteXml found = em.find(NoteXml.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals(new PlainPayload("xml", 9), found.payload);
    }
}
