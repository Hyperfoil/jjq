package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.hibernate.type.format.FormatMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.runtime.JjqXmlFormatMapper;
import io.quarkus.hibernate.orm.PersistenceUnitExtension;
import io.quarkus.hibernate.orm.XmlFormat;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/** The optional @XmlFormat mapper is registered when jjq-xml is present (#298). */
class JjqXmlFormatMapperRegistrationTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses());

    @Inject
    @XmlFormat
    @PersistenceUnitExtension
    FormatMapper xmlMapper;

    @Test
    void xmlFormatMapperIsAvailable() {
        assertFalse(xmlMapper == null);
        assertEquals(JjqXmlFormatMapper.class, xmlMapper.getClass());
    }
}
