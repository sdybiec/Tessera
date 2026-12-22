// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.observability;

/**
 * {@link PartitioningMetrics} as a Java Management Extensions (JMX) bean, for monitoring that reads JMX: JConsole,
 * VisualVM, or an agent that exports to Prometheus or similar. Register one with {@link JmxMetrics#register}.
 *
 * <p>Each attribute reads a fresh snapshot, so a monitor that reads several sees them a moment apart.
 *
 * @since 2.7.0
 */
public interface PartitioningMetricsMXBean {

    /** {@link PartitioningMetrics#partitionCount}. */
    int getPartitionCount();

    /** {@link PartitioningMetrics#residentCount}. */
    int getResidentCount();

    /** {@link PartitioningMetrics#loads}. */
    long getLoads();

    /** {@link PartitioningMetrics#loadReadNanos}, in milliseconds. */
    double getLoadReadMillis();

    /** {@link PartitioningMetrics#loadRegisterNanos}, in milliseconds. */
    double getLoadRegisterMillis();

    /** {@link PartitioningMetrics#meanLoadMillis}. */
    double getMeanLoadMillis();

    /** {@link PartitioningMetrics#objectsLoaded}. */
    long getObjectsLoaded();

    /** {@link PartitioningMetrics#resolves}. */
    long getResolves();

    /** {@link PartitioningMetrics#resolveMisses}. */
    long getResolveMisses();

    /** {@link PartitioningMetrics#resolveHitRatio}. */
    double getResolveHitRatio();

    /** {@link PartitioningMetrics#evictions}. */
    long getEvictions();

    /** {@link PartitioningMetrics#saves}. */
    long getSaves();

    /** {@link PartitioningMetrics#sidecarShardReads}. */
    long getSidecarShardReads();

    /** {@link PartitioningMetrics#sidecarShardHits}. */
    long getSidecarShardHits();

    /** {@link PartitioningMetrics#sidecarHitRatio}. */
    double getSidecarHitRatio();

    /** {@link PartitioningMetrics#sidecarMemoryHeld}. */
    long getSidecarMemoryHeld();
}
