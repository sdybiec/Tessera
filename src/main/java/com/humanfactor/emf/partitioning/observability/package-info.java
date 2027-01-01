// SPDX-License-Identifier: EPL-2.0

/**
 * Statistics for performance-tuning the partitioning scheme (spec §12, §14).
 *
 * <p>{@link com.humanfactor.emf.partitioning.observability.PartitioningStatistics}
 * is a cheap, load-safe snapshot of the manager's state — global counters plus a
 * per-partition row built from on-disk size, residency, and access counters, never
 * by walking (and thus loading) a partition.
 * {@link com.humanfactor.emf.partitioning.observability.StatisticsReport} renders it
 * for developers/administrators, including largest/hottest rankings and advisory
 * split/merge hints.
 *
 * <p>{@link com.humanfactor.emf.partitioning.observability.PartitioningMetrics} is the
 * manager's run-time counters (loads and their time, objects loaded, {@code resolve} calls,
 * evictions, saves, sidecar shard reads and hits), with no per-partition rows, cheap enough to
 * poll; {@link com.humanfactor.emf.partitioning.observability.JmxMetrics} exports them as an
 * opt-in JMX bean. Micrometer and OpenTelemetry binders can read the same snapshot.
 */
package com.humanfactor.emf.partitioning.observability;
