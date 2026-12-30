// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.granularity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.Partition;
import com.humanfactor.emf.partitioning.internal.FeatureMaps;

/**
 * Default adaptive-granularity controller (spec §14). Off by default. Decides
 * split/merge from the latest metrics with a cohesion gate (a large-but-cohesive
 * partition is not split, §14.4) and a dead band plus per-partition cooldown to
 * prevent thrashing; applies a split by promoting the largest separable child to
 * its own partition and a merge by inlining a partition back into its parent.
 */
public final class DefaultGranularityController implements GranularityController {

    private final DefaultPartitionManager manager;
    private final Map<String, PartitionMetrics> latest = new HashMap<>();
    private final Map<String, Integer> cooldown = new HashMap<>();

    private boolean enabled;
    private long splitThreshold = Long.MAX_VALUE; // bytes; never split until configured
    private long mergeThreshold = 0L;             // bytes; never merge until configured (< splitThreshold)
    private double cohesionCeiling = 1.0;         // split only if cohesion < ceiling
    private int cooldownTicks = 1;

    public DefaultGranularityController(DefaultPartitionManager manager) {
        this.manager = Objects.requireNonNull(manager, "manager");
    }

    @Override
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public void setSplitThreshold(long bytes) {
        this.splitThreshold = bytes;
    }

    public void setMergeThreshold(long bytes) {
        this.mergeThreshold = bytes;
    }

    public void setCohesionCeiling(double ceiling) {
        this.cohesionCeiling = ceiling;
    }

    public void setCooldownTicks(int ticks) {
        this.cooldownTicks = ticks;
    }

    @Override
    public void observe(Partition partition, PartitionMetrics metrics) {
        latest.put(partition.id(), metrics);
    }

    @Override
    public RepartitionAction evaluate(Partition partition) {
        if (!enabled) {
            return RepartitionAction.NONE;
        }
        if (decrementCooldown(partition.id())) {
            return RepartitionAction.NONE; // still cooling down (anti-thrash, §14.4)
        }
        PartitionMetrics metrics = latest.get(partition.id());
        if (metrics == null) {
            return RepartitionAction.NONE;
        }
        if (metrics.byteSize() > splitThreshold && metrics.cohesion() < cohesionCeiling) {
            return RepartitionAction.SPLIT; // large AND separable
        }
        if (metrics.byteSize() < mergeThreshold) {
            return RepartitionAction.MERGE;
        }
        return RepartitionAction.NONE;
    }

    @Override
    public void apply(Partition partition, RepartitionAction action) {
        switch (action) {
            case SPLIT -> {
                EObject child = largestSeparableChild(partition.root());
                if (child != null) {
                    manager.promoteToPartition(child); // saves
                    cooldown.put(partition.id(), cooldownTicks);
                }
            }
            case MERGE -> {
                manager.inlinePartition(partition); // saves
            }
            case REBALANCE -> throw new UnsupportedOperationException("REBALANCE not yet implemented");
            case NONE -> { }
        }
    }

    /** Whether the partition is cooling down; decrements the counter as a side effect. */
    private boolean decrementCooldown(String id) {
        Integer remaining = cooldown.get(id);
        if (remaining == null || remaining <= 0) {
            cooldown.remove(id);
            return false;
        }
        cooldown.put(id, remaining - 1);
        return true;
    }

    /** The contained child whose subtree is largest (largest-subtree promotion, §14.4). */
    private EObject largestSeparableChild(EObject root) {
        EObject best = null;
        int bestSize = -1;
        for (EReference containment : root.eClass().getEAllContainments()) {
            if (FeatureMaps.holds(containment)) {
                continue; // cannot be a partition
            }
            for (EObject child : children(root, containment)) {
                int size = subtreeSize(child);
                if (size > bestSize) {
                    bestSize = size;
                    best = child;
                }
            }
        }
        return best;
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> children(EObject object, EReference containment) {
        Object value = object.eGet(containment);
        if (containment.isMany()) {
            return (List<EObject>) value;
        }
        return value == null ? List.of() : List.of((EObject) value);
    }

    private static int subtreeSize(EObject object) {
        int count = 1;
        for (var it = FeatureMaps.allContents(object); it.hasNext(); it.next()) {
            count++;
        }
        return count;
    }
}
