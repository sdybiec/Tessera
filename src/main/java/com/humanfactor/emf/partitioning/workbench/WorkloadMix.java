// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * A parametric workload for the bench's {@code mix} workload: a mix of operations, how skewed their choice of
 * partition is, and how many run in each operation scope.
 *
 * <p>The operations, each on an object the skew picks:
 * <ul>
 *   <li>{@code read}: look the object up, loading its partition if it is not loaded;</li>
 *   <li>{@code follow}: as {@code read}, and resolve every cross-reference it holds;</li>
 *   <li>{@code update}: set one of its string attributes to a new value;</li>
 *   <li>{@code add}: create an object in one of its containment lists, a new partition if the list fragments;</li>
 *   <li>{@code delete}: remove an object an {@code add} of the same run created, so nothing else refers to it;</li>
 *   <li>{@code save}: close the scope, save, and open a new one.</li>
 * </ul>
 *
 * @param weights    each operation's weight; operations not named have none
 * @param zipf       the skew: 0 picks every partition alike; above 0, the partitions are ranked in an order drawn
 *                   once from the seed, and the {@code r}-th is picked in proportion to {@code 1 / r^zipf}
 * @param session    operations in each operation scope, as an application groups the steps of one user action
 * @param operations operations measured in a run
 * @since 2.7.0
 */
public record WorkloadMix(Map<String, Integer> weights, double zipf, int session, int operations) {

    /** The operations a mix can weigh, in the order a spec lists them. */
    public static final List<String> OPERATIONS = List.of("read", "follow", "update", "add", "delete", "save");

    /**
     * Named mixes, as starting points; each is only a guess at a kind of application, so measure a recorded trace
     * where one can be had.
     */
    public static final Map<String, String> PRESETS = presets();

    private static Map<String, String> presets() {
        Map<String, String> presets = new LinkedHashMap<>();
        presets.put("browse", "read=80,follow=20");
        presets.put("edit", "read=50,follow=10,update=30,save=10");
        presets.put("build", "read=20,add=60,update=10,save=10");
        presets.put("churn", "read=30,add=25,delete=25,update=10,save=10");
        return java.util.Collections.unmodifiableMap(presets);
    }

    /** Checks the mix. */
    public WorkloadMix {
        weights = Map.copyOf(weights);
        for (Map.Entry<String, Integer> weight : weights.entrySet()) {
            if (!OPERATIONS.contains(weight.getKey())) {
                throw new IllegalArgumentException("unknown operation " + weight.getKey() + "; known: " + OPERATIONS);
            }
            if (weight.getValue() < 0) {
                throw new IllegalArgumentException("a weight is 0 or more: " + weight);
            }
        }
        if (weights.values().stream().mapToInt(Integer::intValue).sum() == 0) {
            throw new IllegalArgumentException("a mix needs an operation with a weight above 0");
        }
        if (!(zipf >= 0) || session < 1 || operations < 1) {
            throw new IllegalArgumentException("the skew is 0 or more, the session and the operations at least 1");
        }
    }

    /**
     * A mix from a preset's name or a spec such as {@code read=60,follow=20,update=15,save=5}.
     *
     * @throws IllegalArgumentException if it is neither
     */
    public static WorkloadMix of(String specOrPreset, double zipf, int session, int operations) {
        String spec = PRESETS.getOrDefault(specOrPreset, specOrPreset);
        Map<String, Integer> weights = new LinkedHashMap<>();
        for (String part : spec.split(",")) {
            String[] pair = part.trim().split("=");
            if (pair.length != 2) {
                throw new IllegalArgumentException("not a preset " + PRESETS.keySet()
                        + " or a mix such as read=60,update=40: " + specOrPreset);
            }
            try {
                weights.merge(pair[0].trim(), Integer.parseInt(pair[1].trim()), Integer::sum);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("not a weight: " + part, e);
            }
        }
        return new WorkloadMix(weights, zipf, session, operations);
    }

    /** The weights as a spec, in {@link #OPERATIONS} order: {@link #of} reads it back. */
    public String spec() {
        return OPERATIONS.stream().filter(op -> weights.getOrDefault(op, 0) > 0)
                .map(op -> op + "=" + weights.get(op)).collect(Collectors.joining(","));
    }

    /** As the bench passes it to a fork: the spec, the skew, the session and the operations. */
    String argument() {
        return spec() + ";" + String.format(Locale.ROOT, "%s", zipf) + ";" + session + ";" + operations;
    }

    /** Reads {@link #argument} back. */
    static WorkloadMix fromArgument(String argument) {
        String[] parts = argument.split(";");
        return of(parts[0], Double.parseDouble(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
    }

    /** One operation, drawn by weight. */
    String draw(Random random) {
        int total = weights.values().stream().mapToInt(Integer::intValue).sum();
        int at = random.nextInt(total);
        for (String op : OPERATIONS) {
            at -= weights.getOrDefault(op, 0);
            if (at < 0) {
                return op;
            }
        }
        throw new AssertionError(at);
    }

    /** The cumulative probabilities of picking each of {@code n} ranked partitions under the skew. */
    double[] cumulative(int n) {
        double[] cumulative = new double[n];
        double sum = 0;
        for (int r = 0; r < n; r++) {
            sum += zipf == 0 ? 1 : 1 / Math.pow(r + 1, zipf);
            cumulative[r] = sum;
        }
        for (int r = 0; r < n; r++) {
            cumulative[r] /= sum;
        }
        return cumulative;
    }
}
