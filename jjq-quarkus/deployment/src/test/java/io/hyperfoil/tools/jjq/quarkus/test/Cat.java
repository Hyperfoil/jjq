package io.hyperfoil.tools.jjq.quarkus.test;

/** Jackson polymorphic subtype for the JSON column fixture (#298). */
public class Cat extends Animal {

    public String name;

    public Cat() {
    }

    public Cat(String name) {
        this.name = name;
    }
}
