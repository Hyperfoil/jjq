package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.ArrayList;
import java.util.List;

import jakarta.enterprise.inject.Instance;

/** CDI {@link Instance} to list helper for generated registries. */
final class JjqRegistries {

    private JjqRegistries() {
    }

    static <T> List<T> list(Instance<T> instance) {
        if (instance == null || instance.isUnsatisfied()) return List.of();
        List<T> result = new ArrayList<>();
        for (T item : instance) {
            result.add(item);
        }
        return result;
    }
}
