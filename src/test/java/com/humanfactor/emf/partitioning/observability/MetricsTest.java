// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.Partition;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;
import com.humanfactor.emf.partitioning.uri.DefaultPartitionUriResolver;
import com.humanfactor.emf.partitioning.uri.PartitionUriResolver;

/** The run-time counters (proposal-workbench §5.2) and their JMX bean. */
class MetricsTest {

    private static final int BRANCHES = 4;
    private static final int BOOKS = 3;

    @TempDir
    Path tmp;

    private LibraryMetamodel mm;
    private DefaultPartitionManager mgr;
    private Partition root;

    /** A library of four branches, each with a shelf of three books, partitioned and saved, its branches then unloaded. */
    private void coldLibrary() {
        mm = new LibraryMetamodel();
        URI base = URI.createFileURI(tmp.toString());
        mgr = new DefaultPartitionManager(base);
        mgr.resourceSet().getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        mgr.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(mm.branches).build());
        Resource mono = mgr.resourceSet().createResource(base.appendSegment("monolith.xmi"));
        EObject library = mm.create(mm.library);
        for (int i = 0; i < BRANCHES; i++) {
            EObject branch = mm.create(mm.branch);
            mm.setName(branch, "B" + i);
            EObject shelf = mm.create(mm.shelf);
            mm.add(branch, mm.shelves, shelf);
            for (int j = 0; j < BOOKS; j++) {
                mm.add(shelf, mm.books, mm.create(mm.book));
            }
            mm.add(library, mm.branches, branch);
        }
        mono.getContents().add(library);
        root = mgr.partition(mono);
        mgr.save();
        for (Partition p : mgr.partitions()) {
            if (!p.id().equals(root.id())) {
                p.resource().unload();
            }
        }
    }

    private List<String> branchIds() {
        return mgr.partitions().stream().map(Partition::id).filter(id -> !id.equals(root.id())).toList();
    }

    @Test
    void loadsAreCountedTimedAndSizedAndResolvesSplitIntoHitsAndMisses() {
        coldLibrary();
        PartitioningMetrics before = mgr.metrics();
        assertEquals(BRANCHES + 1, before.partitionCount());
        assertEquals(1, before.residentCount(), "only the root is loaded");

        PartitionUriResolver resolver = new DefaultPartitionUriResolver(URI.createFileURI(tmp.toString()));
        String branch = branchIds().get(0);
        mgr.resolve(resolver.proxyUri(branch, branch)); // a miss: loads the branch
        mgr.resolve(resolver.proxyUri(branch, branch)); // a hit

        PartitioningMetrics delta = mgr.metrics().minus(before);
        assertEquals(1, delta.loads(), "one partition read");
        assertEquals(2 + BOOKS, delta.objectsLoaded(), "the branch, its shelf and its books");
        assertEquals(2 + BOOKS, delta.meanObjectsPerLoad(), 1e-9);
        assertTrue(delta.loadReadNanos() > 0, "reading took time");
        assertTrue(delta.loadRegisterNanos() > 0, "registering took time");
        assertTrue(delta.meanLoadMillis() > 0);
        assertEquals(2, delta.resolves());
        assertEquals(1, delta.resolveMisses());
        assertEquals(0.5, delta.resolveHitRatio(), 1e-9);
        assertEquals(2, mgr.metrics().residentCount(), "the root and the branch");
    }

    @Test
    void sidecarLookupsAreCountedAsReadsOrHits() {
        coldLibrary();
        PartitionUriResolver resolver = new DefaultPartitionUriResolver(URI.createFileURI(tmp.toString()));
        PartitioningMetrics before = mgr.metrics();
        for (String branch : branchIds()) {
            mgr.resolve(resolver.proxyUri(branch, branch));
        }
        PartitioningMetrics delta = mgr.metrics().minus(before);
        assertEquals(BRANCHES, delta.loads());
        assertTrue(delta.sidecarShardReads() + delta.sidecarShardHits() > 0, "loads look the sidecars up");
        assertTrue(delta.sidecarHitRatio() >= 0 && delta.sidecarHitRatio() <= 1);
        assertTrue(mgr.metrics().sidecarMemoryHeld() >= 0);
    }

    @Test
    void savesAndEvictionsAreCounted() {
        coldLibrary();
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setSizeEstimator(p -> 100);
        eviction.setResidentBudget(200); // two partitions
        mgr.installEviction(eviction);
        PartitionUriResolver resolver = new DefaultPartitionUriResolver(URI.createFileURI(tmp.toString()));
        PartitioningMetrics before = mgr.metrics();
        for (String branch : branchIds()) {
            mgr.resolve(resolver.proxyUri(branch, branch));
        }
        PartitioningMetrics delta = mgr.metrics().minus(before);
        assertEquals(BRANCHES, delta.loads());
        assertTrue(delta.evictions() >= BRANCHES - 1, "the budget holds two: evictions " + delta.evictions());
        assertTrue(mgr.metrics().residentCount() <= 2);

        EObject branch = mgr.resolve(resolver.proxyUri(branchIds().get(0), branchIds().get(0)));
        PartitioningMetrics beforeSave = mgr.metrics();
        mm.setName(branch, "renamed");
        mgr.save();
        assertTrue(mgr.metrics().minus(beforeSave).saves() >= 1, "the changed partition saved");
    }

    @Test
    void ratiosAndMeansAreDefinedWithNothingCounted() {
        PartitioningMetrics none = new PartitioningMetrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        assertEquals(1.0, none.resolveHitRatio());
        assertEquals(1.0, none.sidecarHitRatio());
        assertEquals(0.0, none.meanLoadMillis());
        assertEquals(0.0, none.meanObjectsPerLoad());
    }

    @Test
    void theJmxBeanReadsTheManagersMetricsAndUnregistersOnClose() throws Exception {
        coldLibrary();
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        ObjectName name;
        try (JmxMetrics.Registration jmx = JmxMetrics.register(mgr::metrics, "metrics-test")) {
            name = jmx.name();
            assertEquals(JmxMetrics.DOMAIN, name.getDomain());
            assertTrue(server.isRegistered(name));
            assertEquals(BRANCHES + 1, server.getAttribute(name, "PartitionCount"));
            assertEquals(0L, server.getAttribute(name, "Loads"));

            PartitionUriResolver resolver = new DefaultPartitionUriResolver(URI.createFileURI(tmp.toString()));
            String branch = branchIds().get(0);
            mgr.resolve(resolver.proxyUri(branch, branch));
            assertEquals(1L, server.getAttribute(name, "Loads"), "each read is a fresh snapshot");
            assertEquals(0.0, (double) server.getAttribute(name, "ResolveHitRatio"), 1e-9);

            assertThrows(IllegalStateException.class, () -> JmxMetrics.register(mgr::metrics, "metrics-test"),
                    "a second bean of the same name is refused");
        }
        assertFalse(server.isRegistered(name), "closing unregisters");
    }

    @Test
    void beanNamesAreQuotedSoAnyNameIsUsable() {
        ObjectName name = JmxMetrics.objectName("orders, eu=west:1");
        assertEquals("PartitionManager", name.getKeyProperty("type"));
        assertEquals("orders, eu=west:1", ObjectName.unquote(name.getKeyProperty("name")));
    }
}
