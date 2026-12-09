package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.quarkus.builder.item.MultiBuildItem;

import java.util.List;

/**
 * The REST model-graph closure discovered once per augmentation (issue
 * #280): {@link RestModelDiscovery#discover} scans every JAX-RS HTTP
 * method annotation in the combined index and computes the transitive
 * closure over endpoint parameter and return types — work that three
 * build steps previously repeated.
 *
 * <p>Produced only while {@code quarkus.jjq.rest-replacement} is enabled;
 * absent otherwise, and {@link #single(List)} serves an empty result to
 * consumers that run in both modes.</p>
 */
public final class JjqRestModelsBuildItem extends MultiBuildItem {

    private final RestModelDiscovery.Result result;

    public JjqRestModelsBuildItem(RestModelDiscovery.Result result) {
        this.result = result;
    }

    /** The discovered model types and read-target classification. */
    public RestModelDiscovery.Result getResult() {
        return result;
    }

    /**
     * The single discovered result, or {@link RestModelDiscovery#EMPTY}
     * when rest-replacement is off (no item produced).
     */
    static RestModelDiscovery.Result single(List<JjqRestModelsBuildItem> items) {
        return items.isEmpty() ? RestModelDiscovery.EMPTY : items.get(0).getResult();
    }
}
