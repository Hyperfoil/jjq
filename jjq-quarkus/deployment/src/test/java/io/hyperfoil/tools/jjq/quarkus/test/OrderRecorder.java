package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.inject.Singleton;

/** Records customizer invocation order for the issue #295 tests. */
@Singleton
public class OrderRecorder {

    private final List<String> order = new CopyOnWriteArrayList<>();

    /**
     * Append one customizer name.
     *
     * @param name the customizer label
     */
    public void record(String name) {
        order.add(name);
    }

    /**
     * The names recorded so far, in invocation order.
     *
     * @return an immutable snapshot
     */
    public List<String> order() {
        return List.copyOf(order);
    }
}
