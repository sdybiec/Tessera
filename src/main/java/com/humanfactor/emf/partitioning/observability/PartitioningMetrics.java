// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.observability;

/**
 * The partition manager's run-time counters: what the study found decides granularity, kept as it runs and read
 * without loading, walking or listing anything. Every count is cumulative from the manager's creation; take two
 * snapshots and subtract to measure an interval ({@link #minus}).
 *
 * <p>Unlike {@link PartitioningStatistics} this has no per-partition rows and reads no file sizes, so it is cheap
 * enough to poll, as a monitoring system does through {@link PartitioningMetricsMXBean}.
 *
 * @param partitionCount    partitions the manager knows now
 * @param residentCount     of those, loaded now
 * @param loads             partition loads that succeeded, on demand or by Tessera itself
 * @param loadReadNanos     time those loads spent reading and parsing the partition
 * @param loadRegisterNanos time they spent registering it afterwards: the sidecar lookups a load makes, and any
 *                          eviction it starts
 * @param objectsLoaded     objects those loads brought into memory
 * @param resolves          calls to the manager's {@code resolve}; navigation that follows EMF's own proxies is not
 *                          counted here, but the partitions it loads are in {@code loads}
 * @param resolveMisses     of those, the ones that had to load their target partition
 * @param evictions         partitions unloaded by Tessera's eviction manager
 * @param saves             partition saves
 * @param sidecarShardReads sidecar shard files read from the store
 * @param sidecarShardHits  sidecar shard lookups served from memory, with no read
 * @param sidecarMemoryHeld an estimate of the heap the sidecars hold now, in bytes
 * @since 2.7.0
 */
public record PartitioningMetrics(
        int partitionCount,
        int residentCount,
        long loads,
        long loadReadNanos,
        long loadRegisterNanos,
        long objectsLoaded,
        long resolves,
        long resolveMisses,
        long evictions,
        long saves,
        long sidecarShardReads,
        long sidecarShardHits,
        long sidecarMemoryHeld) {

    /** Share of resolutions that found their partition already loaded; 1.0 if there were none. */
    public double resolveHitRatio() {
        return resolves == 0 ? 1.0 : (double) (resolves - resolveMisses) / resolves;
    }

    /** Share of sidecar shard lookups served from memory; 1.0 if there were none. */
    public double sidecarHitRatio() {
        long lookups = sidecarShardReads + sidecarShardHits;
        return lookups == 0 ? 1.0 : (double) sidecarShardHits / lookups;
    }

    /** Mean time of a load, reading and registering, in milliseconds; 0 if there were none. */
    public double meanLoadMillis() {
        return loads == 0 ? 0 : (loadReadNanos + loadRegisterNanos) / 1e6 / loads;
    }

    /** Mean objects a load brought into memory; 0 if there were none. */
    public double meanObjectsPerLoad() {
        return loads == 0 ? 0 : (double) objectsLoaded / loads;
    }

    /**
     * What happened between {@code earlier} and this snapshot: the counts' differences. The partition and resident
     * counts and the sidecar memory are this snapshot's, since they are levels, not counts.
     */
    public PartitioningMetrics minus(PartitioningMetrics earlier) {
        return new PartitioningMetrics(partitionCount, residentCount,
                loads - earlier.loads,
                loadReadNanos - earlier.loadReadNanos,
                loadRegisterNanos - earlier.loadRegisterNanos,
                objectsLoaded - earlier.objectsLoaded,
                resolves - earlier.resolves,
                resolveMisses - earlier.resolveMisses,
                evictions - earlier.evictions,
                saves - earlier.saves,
                sidecarShardReads - earlier.sidecarShardReads,
                sidecarShardHits - earlier.sidecarShardHits,
                sidecarMemoryHeld);
    }
}
