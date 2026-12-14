package io.hyperfoil.tools.jjq.mapper.jsonb.nillpkg;

import jakarta.json.bind.annotation.JsonbNillable;

public class PackageNillable {
    public String present;
    public String absent;

    public PackageNillable() {}

    public PackageNillable(String present, String absent) {
        this.present = present;
        this.absent = absent;
    }

    @JsonbNillable(true)
    public static class ClassOverride {
        public String absent;

        public ClassOverride() {}

        public ClassOverride(String absent) {
            this.absent = absent;
        }
    }
}
