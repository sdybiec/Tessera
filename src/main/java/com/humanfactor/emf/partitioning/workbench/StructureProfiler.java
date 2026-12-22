// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.eclipse.emf.common.util.TreeIterator;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.util.EcoreUtil;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.PartitionWalk;

/**
 * Profiles how a model would partition under a candidate set of fragmenting containment references, without
 * partitioning it: how many partitions there would be, how many objects each would hold, and what share of the
 * model's cross-references would cross a partition boundary. Nothing is loaded, saved or changed; the model is only
 * read.
 *
 * <p>A partition starts at the model's root and at every object held by one of the candidate references, as Tessera's
 * {@code DefaultPartitioningStrategy} would split it. An object belongs to the partition of its nearest such
 * ancestor. A cross-reference is any non-containment, non-container, non-derived, non-transient reference value; it
 * crosses a boundary when its target sits in another partition, or outside the profiled model.
 *
 * <p>The flags use thresholds that are a starting point, not a rule: in Tessera's study read latency was best near
 * 89 objects a partition and several times worse at 10, while saves favoured 1,000. Measure your own workload before
 * choosing.
 *
 * @since 2.3.0
 */
public final class StructureProfiler {

    /** Partitions below this many objects are flagged as fine, by default. */
    public static final int DEFAULT_FINE = 30;

    /** Partitions above this many objects are flagged as coarse, by default. */
    public static final int DEFAULT_COARSE = 1_000;

    private final int fine;
    private final int coarse;

    /** A profiler with the default thresholds, {@value #DEFAULT_FINE} and {@value #DEFAULT_COARSE} objects. */
    public StructureProfiler() {
        this(DEFAULT_FINE, DEFAULT_COARSE);
    }

    /**
     * A profiler with the given thresholds.
     *
     * @param fine   partitions with fewer objects than this are flagged as fine
     * @param coarse partitions with more objects than this are flagged as coarse
     */
    public StructureProfiler(int fine, int coarse) {
        if (fine < 1 || coarse < fine) {
            throw new IllegalArgumentException("need 1 <= fine <= coarse, got " + fine + " and " + coarse);
        }
        this.fine = fine;
        this.coarse = coarse;
    }

    /**
     * Profiles one candidate.
     *
     * @param name       a label for the candidate, shown in reports
     * @param roots      the model's root objects, each the root of a partition
     * @param fragmenting the candidate's fragmenting references; each must be a containment reference
     * @return the candidate's profile
     */
    public Profile profile(String name, Collection<? extends EObject> roots, Set<EReference> fragmenting) {
        Objects.requireNonNull(name, "name");
        for (EReference reference : fragmenting) {
            if (!reference.isContainment()) {
                throw new IllegalArgumentException(label(reference) + " is not a containment reference");
            }
        }
        Map<EObject, Integer> partitionOf = new IdentityHashMap<>();
        List<int[]> sizes = new ArrayList<>(); // one counter per partition, in discovery order
        for (EObject root : roots) {
            int rootPartition = start(sizes);
            partitionOf.put(root, rootPartition);
            sizes.get(rootPartition)[0]++;
            TreeIterator<EObject> all = root.eAllContents();
            while (all.hasNext()) {
                EObject object = all.next();
                int partition = fragmenting.contains(object.eContainmentFeature())
                        ? start(sizes)
                        : partitionOf.get(object.eContainer());
                partitionOf.put(object, partition);
                sizes.get(partition)[0]++;
            }
        }
        long references = 0;
        long crossing = 0;
        long outside = 0;
        for (Map.Entry<EObject, Integer> entry : partitionOf.entrySet()) {
            EObject source = entry.getKey();
            for (EReference reference : source.eClass().getEAllReferences()) {
                if (!isCrossReference(reference) || !source.eIsSet(reference)) {
                    continue;
                }
                for (EObject target : targets(source, reference)) {
                    references++;
                    Integer targetPartition = partitionOf.get(target);
                    if (targetPartition == null) {
                        outside++;
                        crossing++;
                    } else if (!targetPartition.equals(entry.getValue())) {
                        crossing++;
                    }
                }
            }
        }
        int[] counts = sizes.stream().mapToInt(s -> s[0]).sorted().toArray();
        return new Profile(name, fragmenting.stream().map(StructureProfiler::label).sorted().toList(), counts,
                references, crossing, outside, fine, coarse);
    }

    /**
     * The size, in objects, of each partition the candidate makes, in the order a walk of the model finds them:
     * the first is the first root's partition.
     *
     * @since 2.7.0
     */
    public static int[] partitionSizes(Collection<? extends EObject> roots, Set<EReference> fragmenting) {
        Map<EObject, Integer> partitionOf = new IdentityHashMap<>();
        List<int[]> sizes = new ArrayList<>();
        for (EObject root : roots) {
            int rootPartition = start(sizes);
            partitionOf.put(root, rootPartition);
            sizes.get(rootPartition)[0]++;
            TreeIterator<EObject> all = root.eAllContents();
            while (all.hasNext()) {
                EObject object = all.next();
                int partition = fragmenting.contains(object.eContainmentFeature())
                        ? start(sizes)
                        : partitionOf.get(object.eContainer());
                partitionOf.put(object, partition);
                sizes.get(partition)[0]++;
            }
        }
        return sizes.stream().mapToInt(s -> s[0]).toArray();
    }

    /**
     * Profiles each candidate on a stored model, which need not fit in the heap: two walks with the manager's evicting
     * walk ({@link DefaultPartitionManager#walk}), the first to find which partition each candidate puts each object
     * in, the second to count the cross-references that cross them. It holds each object's ID and its partition under
     * each candidate, not the objects; install an eviction manager with a budget on {@code manager} to bound the
     * partitions loaded at once.
     *
     * @param manager    the manager the model is attached to
     * @param root       the model's root
     * @param candidates each candidate's name and fragmenting references, containment references all
     * @return a profile for each candidate, in the candidates' order
     * @since 2.7.0
     */
    public List<Profile> profile(DefaultPartitionManager manager, EObject root,
            Map<String, Set<EReference>> candidates) {
        List<String> names = new ArrayList<>(candidates.keySet());
        List<Set<EReference>> fragmenting = new ArrayList<>();
        for (String name : names) {
            Set<EReference> references = candidates.get(name);
            for (EReference reference : references) {
                if (!reference.isContainment()) {
                    throw new IllegalArgumentException(label(reference) + " is not a containment reference");
                }
            }
            fragmenting.add(references);
        }
        int k = names.size();
        Map<String, int[]> partitionOf = new HashMap<>();
        List<List<int[]>> sizes = new ArrayList<>();
        int[] rootPartitions = new int[k];
        for (int c = 0; c < k; c++) {
            sizes.add(new ArrayList<>());
            rootPartitions[c] = start(sizes.get(c));
            sizes.get(c).get(rootPartitions[c])[0]++;
        }
        partitionOf.put(id(root), rootPartitions);
        try (PartitionWalk walk = manager.walk(root)) {
            while (walk.hasNext()) {
                EObject object = walk.next();
                int[] parent = partitionOf.get(id(object.eContainer()));
                int[] partitions = new int[k];
                for (int c = 0; c < k; c++) {
                    partitions[c] = fragmenting.get(c).contains(object.eContainmentFeature())
                            ? start(sizes.get(c)) : parent[c];
                    sizes.get(c).get(partitions[c])[0]++;
                }
                partitionOf.put(id(object), partitions);
            }
        }
        long references = 0;
        long[] crossing = new long[k];
        long outside = 0;
        try (PartitionWalk walk = manager.walk(root)) {
            EObject object = root;
            while (object != null) {
                int[] source = partitionOf.get(id(object));
                for (EReference reference : object.eClass().getEAllReferences()) {
                    if (!isCrossReference(reference) || !object.eIsSet(reference)) {
                        continue;
                    }
                    for (EObject target : targets(object, reference)) {
                        references++;
                        int[] to = partitionOf.get(id(target));
                        if (to == null) {
                            outside++;
                        }
                        for (int c = 0; c < k; c++) {
                            if (to == null || to[c] != source[c]) {
                                crossing[c]++;
                            }
                        }
                    }
                }
                object = walk.hasNext() ? walk.next() : null;
            }
        }
        List<Profile> profiles = new ArrayList<>();
        for (int c = 0; c < k; c++) {
            int[] counts = sizes.get(c).stream().mapToInt(s -> s[0]).sorted().toArray();
            profiles.add(new Profile(names.get(c), fragmenting.get(c).stream().map(StructureProfiler::label).sorted()
                    .toList(), counts, references, crossing[c], outside, fine, coarse));
        }
        return profiles;
    }

    /** An object's ID: its URI's fragment, which a proxy keeps too. */
    private static String id(EObject object) {
        return EcoreUtil.getURI(object).fragment();
    }

    private static int start(List<int[]> sizes) {
        sizes.add(new int[1]);
        return sizes.size() - 1;
    }

    private static boolean isCrossReference(EReference reference) {
        return !reference.isContainment() && !reference.isContainer() && !reference.isDerived()
                && !reference.isTransient();
    }

    @SuppressWarnings("unchecked")
    private static Iterable<EObject> targets(EObject source, EStructuralFeature reference) {
        Object value = source.eGet(reference, false);
        if (value instanceof EObject single) {
            return List.of(single);
        }
        return value instanceof Collection<?> many ? (Collection<EObject>) many : List.of();
    }

    /** {@code Class.reference}, the form the command line takes. */
    static String label(EReference reference) {
        return reference.getEContainingClass().getName() + "." + reference.getName();
    }

    /**
     * One candidate's profile.
     *
     * @param name          the candidate's label
     * @param fragmenting   its fragmenting references, as {@code Class.reference}, sorted
     * @param sizes         objects in each partition, ascending
     * @param references    cross-reference values in the model
     * @param crossing      how many of them cross a partition boundary (including those that leave the model)
     * @param outside       how many point outside the profiled model
     * @param fine          the fine threshold used
     * @param coarse        the coarse threshold used
     */
    public record Profile(String name, List<String> fragmenting, int[] sizes, long references, long crossing,
            long outside, int fine, int coarse) {

        /** The number of partitions. */
        public int partitions() {
            return sizes.length;
        }

        /** The number of objects. */
        public long objects() {
            return Arrays.stream(sizes).asLongStream().sum();
        }

        /** The given percentile of partition size, by nearest rank. */
        public int percentile(double p) {
            if (sizes.length == 0) {
                return 0;
            }
            int rank = (int) Math.ceil(p / 100.0 * sizes.length);
            return sizes[Math.max(0, Math.min(sizes.length - 1, rank - 1))];
        }

        /** The mean partition size. */
        public double mean() {
            return sizes.length == 0 ? 0 : (double) objects() / sizes.length;
        }

        /** Partitions smaller than the fine threshold. */
        public int fineCount() {
            return (int) Arrays.stream(sizes).filter(s -> s < fine).count();
        }

        /** Partitions larger than the coarse threshold. */
        public int coarseCount() {
            return (int) Arrays.stream(sizes).filter(s -> s > coarse).count();
        }

        /** The share of cross-references that cross a partition boundary, 0 when there are none. */
        public double crossingShare() {
            return references == 0 ? 0 : (double) crossing / references;
        }

        /** Plain-language observations about this candidate. */
        public List<String> flags() {
            List<String> flags = new ArrayList<>();
            int median = percentile(50);
            if (median < fine) {
                flags.add("median partition has " + objects(median) + ", under " + fine
                        + ": loads will be frequent and each pays Tessera's fixed per-load cost");
            } else if (fineCount() * 2L > partitions()) {
                flags.add(fineCount() + " of " + partitions() + " partitions are under " + fine + " objects");
            }
            if (median > coarse) {
                flags.add("median partition has " + objects(median) + ", over " + coarse
                        + ": a read loads and holds many objects it may not need");
            } else if (coarseCount() > 0) {
                flags.add(coarseCount() + " partition(s) over " + coarse + " objects, the largest "
                        + sizes[sizes.length - 1]);
            }
            if (references > 0 && crossingShare() > 0.5) {
                flags.add(String.format("%.0f%% of cross-references cross a partition boundary", crossingShare() * 100)
                        + ": following them loads other partitions");
            }
            if (partitions() == 1) {
                flags.add("the model would be a single partition");
            }
            return flags;
        }

        private static String objects(int n) {
            return n + (n == 1 ? " object" : " objects");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Profile p && name.equals(p.name) && fragmenting.equals(p.fragmenting)
                    && Arrays.equals(sizes, p.sizes) && references == p.references && crossing == p.crossing
                    && outside == p.outside && fine == p.fine && coarse == p.coarse;
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, fragmenting, Arrays.hashCode(sizes), references, crossing, outside);
        }

        @Override
        public String toString() {
            return "Profile[" + name + ", " + partitions() + " partitions, " + objects() + " objects]";
        }
    }
}
