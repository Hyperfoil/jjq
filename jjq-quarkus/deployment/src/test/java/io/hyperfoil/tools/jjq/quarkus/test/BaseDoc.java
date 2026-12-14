package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqName;

/** Superclass of a plain (non-{@code @JqMapped}) REST model. */
public class BaseDoc {

    @JqName("base_id")
    private String id;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }
}
