// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.observability;

import java.lang.management.ManagementFactory;
import java.util.Objects;
import java.util.function.Supplier;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * Registers a partition manager's {@link PartitioningMetrics} as a JMX bean, under
 * {@code com.humanfactor.emf.partitioning:type=PartitionManager,name=<name>}. Opt-in: Tessera registers nothing
 * itself.
 *
 * <pre>{@code
 * try (JmxMetrics.Registration jmx = JmxMetrics.register(manager::metrics, "orders")) {
 *     ... // the application runs; monitoring reads the bean
 * }
 * }</pre>
 *
 * @since 2.7.0
 */
public final class JmxMetrics {

    /** The JMX domain the beans are registered in. */
    public static final String DOMAIN = "com.humanfactor.emf.partitioning";

    private JmxMetrics() {
    }

    /** A registered bean: closing it unregisters it. */
    public interface Registration extends AutoCloseable {

        /** The bean's name. */
        ObjectName name();

        /** Unregister the bean; does nothing if it is already gone. */
        @Override
        void close();
    }

    /**
     * Register {@code metrics} with the platform's MBean server, as {@code name}.
     *
     * @param metrics where the bean reads each snapshot, usually {@code manager::metrics}
     * @param name    tells this manager's bean from others in the same JVM
     * @throws IllegalStateException if a bean of that name is already registered, or JMX refuses it
     */
    public static Registration register(Supplier<PartitioningMetrics> metrics, String name) {
        return register(metrics, name, ManagementFactory.getPlatformMBeanServer());
    }

    /** As {@link #register(Supplier, String)}, with {@code server}. */
    public static Registration register(Supplier<PartitioningMetrics> metrics, String name, MBeanServer server) {
        Objects.requireNonNull(metrics, "metrics");
        Objects.requireNonNull(server, "server");
        ObjectName objectName = objectName(name);
        try {
            server.registerMBean(new Bean(metrics), objectName);
        } catch (JMException e) {
            throw new IllegalStateException("could not register " + objectName, e);
        }
        return new Registration() {
            @Override
            public ObjectName name() {
                return objectName;
            }

            @Override
            public void close() {
                try {
                    if (server.isRegistered(objectName)) {
                        server.unregisterMBean(objectName);
                    }
                } catch (JMException e) {
                    throw new IllegalStateException("could not unregister " + objectName, e);
                }
            }
        };
    }

    /** The name {@link #register} gives the bean for {@code name}. */
    public static ObjectName objectName(String name) {
        Objects.requireNonNull(name, "name");
        try {
            return new ObjectName(DOMAIN + ":type=PartitionManager,name=" + ObjectName.quote(name));
        } catch (JMException e) {
            throw new IllegalArgumentException("not a usable bean name: " + name, e);
        }
    }

    private record Bean(Supplier<PartitioningMetrics> metrics) implements PartitioningMetricsMXBean {

        private PartitioningMetrics now() {
            return metrics.get();
        }

        @Override
        public int getPartitionCount() {
            return now().partitionCount();
        }

        @Override
        public int getResidentCount() {
            return now().residentCount();
        }

        @Override
        public long getLoads() {
            return now().loads();
        }

        @Override
        public double getLoadReadMillis() {
            return now().loadReadNanos() / 1e6;
        }

        @Override
        public double getLoadRegisterMillis() {
            return now().loadRegisterNanos() / 1e6;
        }

        @Override
        public double getMeanLoadMillis() {
            return now().meanLoadMillis();
        }

        @Override
        public long getObjectsLoaded() {
            return now().objectsLoaded();
        }

        @Override
        public long getResolves() {
            return now().resolves();
        }

        @Override
        public long getResolveMisses() {
            return now().resolveMisses();
        }

        @Override
        public double getResolveHitRatio() {
            return now().resolveHitRatio();
        }

        @Override
        public long getEvictions() {
            return now().evictions();
        }

        @Override
        public long getSaves() {
            return now().saves();
        }

        @Override
        public long getSidecarShardReads() {
            return now().sidecarShardReads();
        }

        @Override
        public long getSidecarShardHits() {
            return now().sidecarShardHits();
        }

        @Override
        public double getSidecarHitRatio() {
            return now().sidecarHitRatio();
        }

        @Override
        public long getSidecarMemoryHeld() {
            return now().sidecarMemoryHeld();
        }
    }
}
