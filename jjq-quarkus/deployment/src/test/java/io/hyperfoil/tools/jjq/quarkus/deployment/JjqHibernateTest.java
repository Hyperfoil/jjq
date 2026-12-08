package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.runtime.JjqFormatMapper;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.Note;
import io.hyperfoil.tools.jjq.quarkus.test.NoteList;
import io.hyperfoil.tools.jjq.quarkus.test.NoteMapped;
import io.hyperfoil.tools.jjq.quarkus.test.NoteText;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import java.util.List;

/**
 * Extension integration test: Hibernate {@code FormatMapper} wiring.
 * {@code JqValue}, {@code String}, {@code @JqMapped}, and homogeneous
 * {@code List<@JqMapped>} JSON columns round-trip with no Jackson on the
 * classpath and no user-written mapper.
 */
class JjqHibernateTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Note.class, NoteText.class, NoteMapped.class, NoteList.class,
                    Greeting.class, Greeting_JqMapping.class))
            .overrideConfigKey("quarkus.datasource.db-kind", "h2")
            .overrideConfigKey("quarkus.datasource.jdbc.url", "jdbc:h2:mem:jjqtest")
            .overrideConfigKey("quarkus.hibernate-orm.schema-management.strategy", "drop-and-create");

    @Inject
    EntityManager em;

    @Inject
    UserTransaction tx;

    @Inject
    @Any
    Instance<JjqFormatMapper> formatMappers;

    @Test
    void jsonColumnRoundTrip() throws Exception {
        tx.begin();
        Note note = new Note();
        note.payload = JqValues.parse("{\"a\":[1,2,{\"b\":true}]}");
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        Note found = em.find(Note.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals("{\"a\":[1,2,{\"b\":true}]}", found.payload.toJsonString());
    }

    @Test
    void stringColumnYieldsRawText() throws Exception {
        tx.begin();
        NoteText note = new NoteText();
        note.doc = "{\"a\":[1,2,{\"b\":true}]}";
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteText found = em.find(NoteText.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals("{\"a\":[1,2,{\"b\":true}]}", found.doc);
    }

    @Test
    void mappedRecordJsonColumnRoundTrip() throws Exception {
        tx.begin();
        NoteMapped note = new NoteMapped();
        note.greeting = new Greeting("hello hibernate", 7);
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteMapped found = em.find(NoteMapped.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals(new Greeting("hello hibernate", 7), found.greeting);
    }

    @Test
    void mappedListJsonColumnRoundTrip() throws Exception {
        tx.begin();
        NoteList note = new NoteList();
        note.greetings = List.of(new Greeting("alpha", 1), new Greeting("beta", 2));
        em.persist(note);
        em.flush();
        em.clear();
        tx.commit();

        tx.begin();
        NoteList found = em.find(NoteList.class, note.id);
        tx.commit();
        assertNotNull(found);
        assertEquals(List.of(new Greeting("alpha", 1), new Greeting("beta", 2)), found.greetings);
    }

    /**
     * Issue #273: the format mapper is {@code @Singleton}, so Hibernate's
     * per-column access calls the mapper directly — no ArC {@code ClientProxy}
     * subclass in between (an {@code @ApplicationScoped} bean would inject
     * as a proxy subclass, visible as a different runtime class).
     */
    @Test
    void formatMapperIsInjectedWithoutClientProxy() {
        JjqFormatMapper mapper = formatMappers.get();
        assertEquals(JjqFormatMapper.class, mapper.getClass(),
                "@Singleton bean must not be wrapped in an ArC client proxy");
    }
}
