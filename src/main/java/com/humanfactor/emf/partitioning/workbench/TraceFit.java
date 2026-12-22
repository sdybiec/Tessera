// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.util.EcoreUtil;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.PartitionWalk;

/**
 * A {@link WorkloadMix} fitted to a recorded {@link Trace}, so that a short recording can drive a mix of any length,
 * on a twin of any size.
 *
 * <p>What a trace shows, and so what is fitted: the share of lookups and saves, and how the lookups concentrate on
 * partitions. The skew is the {@code zipf} exponent whose ranked partitions best match the trace's cumulative share of
 * lookups at the busiest 1, 2, 5, 10, 20 and 50% of partitions. What a trace cannot show is fixed: lookups become
 * {@code read}s (a {@code follow} is a read and the lookups it makes, which the trace records as reads), there are no
 * updates, adds or deletes (the trace records saves, not changes), and the session length is 1 (the trace does not
 * record operation scopes).
 *
 * @param mix               the fitted mix
 * @param lookups           lookups in the trace of objects the store has
 * @param unmatched         lookups of objects the store does not have, left out
 * @param saves             saves in the trace
 * @param partitions        partitions in the store
 * @param touched           of those, the partitions the lookups touched
 * @param topTenthShare     the share of lookups that went to the busiest tenth of partitions
 * @param fittedTenthShare  the same share under the fitted skew
 * @since 2.7.0
 */
public record TraceFit(WorkloadMix mix, long lookups, long unmatched, long saves, int partitions, int touched,
        double topTenthShare, double fittedTenthShare) {

    /** The fractions of partitions, busiest first, at which the fitted skew is matched to the trace. */
    private static final double[] AT = {0.01, 0.02, 0.05, 0.10, 0.20, 0.50};

    /**
     * Fits a mix to {@code trace}, the partition of each object as the store holds it.
     *
     * @param trace       the trace
     * @param partitionOf each object's partition, by the object's ID
     * @param partitions  the store's partitions, all of them, touched or not
     * @throws IllegalArgumentException if no lookup in the trace is of an object the store has
     */
    public static TraceFit fit(Trace trace, Map<String, String> partitionOf, int partitions) {
        Map<String, Long> byPartition = new HashMap<>();
        long lookups = 0;
        long unmatched = 0;
        for (Trace.Event event : trace.events()) {
            if (event.kind() == Trace.ACCESS) {
                String partition = partitionOf.get(event.value());
                if (partition == null) {
                    unmatched++;
                } else {
                    lookups++;
                    byPartition.merge(partition, 1L, Long::sum);
                }
            }
        }
        if (lookups == 0) {
            throw new IllegalArgumentException("no lookup in the trace is of an object in the store ("
                    + unmatched + " of others)");
        }
        int n = Math.max(partitions, byPartition.size());
        long[] counts = new long[n];
        int i = 0;
        for (long count : byPartition.values()) {
            counts[i++] = count;
        }
        Arrays.sort(counts); // ascending; read from the end for busiest first
        double[] observed = new double[AT.length];
        for (int a = 0; a < AT.length; a++) {
            int top = Math.max(1, (int) Math.round(AT[a] * n));
            long sum = 0;
            for (int r = 0; r < top; r++) {
                sum += counts[n - 1 - r];
            }
            observed[a] = (double) sum / lookups;
        }
        double best = 0;
        double bestError = Double.MAX_VALUE;
        for (int step = 0; step <= 400; step++) {
            double zipf = step / 100.0;
            double[] model = shares(zipf, n);
            double error = 0;
            for (int a = 0; a < AT.length; a++) {
                double d = model[a] - observed[a];
                error += d * d;
            }
            if (error < bestError) {
                bestError = error;
                best = zipf;
            }
        }
        long saves = trace.saves();
        Map<String, Integer> weights = new LinkedHashMap<>();
        long total = lookups + saves;
        weights.put("read", (int) Math.max(1, Math.round(1000.0 * lookups / total)));
        if (saves > 0) {
            weights.put("save", (int) Math.max(1, Math.round(1000.0 * saves / total)));
        }
        WorkloadMix mix = new WorkloadMix(weights, best, 1, (int) Math.min(Integer.MAX_VALUE, total));
        return new TraceFit(mix, lookups, unmatched, saves, n, byPartition.size(), observed[3],
                shares(best, n)[3]);
    }

    /** Under {@code zipf} over {@code n} ranked partitions, the share of the busiest at each fraction in {@link #AT}. */
    private static double[] shares(double zipf, int n) {
        double[] cumulative = WorkloadMix.of("read=1", zipf, 1, 1).cumulative(n);
        double[] shares = new double[AT.length];
        for (int a = 0; a < AT.length; a++) {
            int top = Math.max(1, (int) Math.round(AT[a] * n));
            shares[a] = cumulative[top - 1];
        }
        return shares;
    }

    /**
     * Each object's partition, by its ID, as the store holds it: a walk of the model with the manager's evicting walk,
     * holding the IDs, not the objects.
     */
    public static Map<String, String> partitionsOf(DefaultPartitionManager manager, EObject root) {
        Map<String, String> partitionOf = new HashMap<>();
        partitionOf.put(EcoreUtil.getURI(root).fragment(), manager.partitionOf(root).id());
        try (PartitionWalk walk = manager.walk(root)) {
            while (walk.hasNext()) {
                EObject object = walk.next();
                partitionOf.put(EcoreUtil.getURI(object).fragment(), manager.partitionOf(object).id());
            }
        }
        return partitionOf;
    }

    /** The bench options that run the fitted mix. */
    public String benchOptions() {
        return String.format(Locale.ROOT, "--mix %s --zipf %.2f --session %d --operations %d", mix.spec(),
                mix.zipf(), mix.session(), mix.operations());
    }

    /** A report of the fit, for a person. */
    public String text() {
        StringBuilder text = new StringBuilder();
        text.append(String.format(Locale.ROOT, "Trace: %,d lookups, %,d saves", lookups, saves));
        if (unmatched > 0) {
            text.append(String.format(Locale.ROOT, "; %,d lookups of objects not in the store, left out",
                    unmatched));
        }
        text.append('\n');
        text.append(String.format(Locale.ROOT, "Partitions: %,d in the store, %,d of them looked up%n", partitions,
                touched));
        text.append(String.format(Locale.ROOT, "Busiest tenth of partitions: %.1f%% of lookups in the trace, %.1f%% "
                + "under the fitted skew%n", 100 * topTenthShare, 100 * fittedTenthShare));
        text.append("Fitted mix: ").append(benchOptions()).append('\n');
        text.append("Not in a trace, so not fitted: updates, adds and deletes (it records saves, not changes), and\n"
                + "operation scopes (the session is 1). Add them to the mix by hand if the application makes them.\n");
        return text.toString();
    }
}
