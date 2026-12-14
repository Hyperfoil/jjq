package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/**
 * Quarkus reads provided capabilities from the generated
 * {@code META-INF/quarkus-extension.properties}. Declaring them only in
 * {@code quarkus-extension.yaml} leaves {@code Capabilities.isPresent()}
 * false at augmentation time (#299).
 */
class JjqExtensionCapabilitiesTest {

    @Test
    void generatedDescriptorProvidesJsonCapabilities() throws IOException {
        Path descriptor = Path.of("target", "classes", "META-INF", "quarkus-extension.properties");
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(descriptor)) {
            properties.load(in);
        }
        String provides = properties.getProperty("provides-capabilities");
        Set<String> capabilities = provides == null
                ? Set.of()
                : Arrays.stream(provides.split(",")).map(String::trim)
                        .collect(Collectors.toSet());
        assertEquals(Set.of("io.quarkus.json", "io.quarkus.rest.json",
                "io.quarkus.resteasy.reactive.json"), capabilities);
    }
}
