package io.hyperfoil.tools.jjq.quarkus.test;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/** Jackson-only polymorphic JSON column base (#298). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY,
        property = "kind")
@JsonSubTypes(@JsonSubTypes.Type(value = Cat.class, name = "cat"))
public abstract class Animal {
}
