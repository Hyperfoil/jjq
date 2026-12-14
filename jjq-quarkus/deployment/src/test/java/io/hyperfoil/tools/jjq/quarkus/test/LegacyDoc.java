package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqName;

/**
 * Plain REST model without {@code @JqMapped}: rest-replacement maps it, so
 * its native renames (including inherited fields) must reach OpenAPI.
 */
public class LegacyDoc extends BaseDoc {

    @JqName("legacy_name")
    private String name;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }
}
