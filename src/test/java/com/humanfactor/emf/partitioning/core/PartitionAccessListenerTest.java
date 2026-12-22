// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;
import com.humanfactor.emf.partitioning.uri.DefaultPartitionUriResolver;

/** {@link PartitionAccessListener}: told of lookups across partition boundaries, and of nothing else. */
class PartitionAccessListenerTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();
    private final List<URI> told = new ArrayList<>();
    private String modelId;
    private String branchId;

    /** Four branches with a shelf each, partitioned by branch and saved, then attached cold by a second manager. */
    private DefaultPartitionManager coldLibrary() {
        URI base = URI.createFileURI(tmp.toString());
        DefaultPartitionManager builder = manager(base);
        Resource mono = builder.resourceSet().createResource(base.appendSegment("monolith.xmi"));
        EObject library = mm.create(mm.library);
        for (int i = 0; i < 4; i++) {
            EObject branch = mm.create(mm.branch);
            mm.setName(branch, "B" + i);
            mm.add(branch, mm.shelves, mm.create(mm.shelf));
            mm.add(library, mm.branches, branch);
        }
        mono.getContents().add(library);
        modelId = builder.partition(mono).id();
        builder.save();
        branchId = builder.partitions().stream().map(Partition::id).filter(id -> !id.equals(modelId))
                .findFirst().orElseThrow();
        DefaultPartitionManager manager = manager(base);
        manager.attachModel(modelId);
        return manager;
    }

    private DefaultPartitionManager manager(URI base) {
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.resourceSet().getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        manager.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(mm.branches).build());
        return manager;
    }

    private EObject root(DefaultPartitionManager manager) {
        return manager.partitionById(modelId).root();
    }

    @Test
    void navigatingIntoAnotherPartitionIsToldWithTheObjectsUri() {
        DefaultPartitionManager manager = coldLibrary();
        EObject library = root(manager);
        manager.addAccessListener(told::add);

        @SuppressWarnings("unchecked")
        List<EObject> branches = (List<EObject>) library.eGet(mm.branches);
        EObject branch = branches.get(2); // a containment proxy, resolved: a lookup across the boundary

        assertFalse(branch.eIsProxy());
        assertEquals(1, told.size(), "one lookup: " + told);
        URI uri = told.get(0);
        assertEquals(manager.partitionOf(branch).resource().getURI(), uri.trimFragment());
        assertEquals(branch.eResource().getURIFragment(branch), uri.fragment(), "the object's ID");

        branches.get(2); // now loaded: no lookup
        assertEquals(1, told.size(), "a resolved reference is a plain read");
    }

    @Test
    void resolveIsToldOnce() {
        DefaultPartitionManager manager = coldLibrary();
        manager.addAccessListener(told::add);

        manager.resolve(new DefaultPartitionUriResolver(URI.createFileURI(tmp.toString()))
                .proxyUri(branchId, branchId));

        assertEquals(1, told.size(), "the application's resolve, not also its own lookup: " + told);
        assertEquals(branchId, told.get(0).fragment());
    }

    @Test
    void tesserasOwnWorkIsNotTold() {
        DefaultPartitionManager manager = coldLibrary();
        manager.addAccessListener(told::add);

        manager.statistics();
        manager.metrics();
        manager.save();

        assertTrue(told.isEmpty(), "no application lookups: " + told);
    }

    @Test
    void aRemovedListenerIsNotTold() {
        DefaultPartitionManager manager = coldLibrary();
        PartitionAccessListener listener = told::add;
        manager.addAccessListener(listener);
        manager.removeAccessListener(listener);

        @SuppressWarnings("unchecked")
        List<EObject> branches = (List<EObject>) root(manager).eGet(mm.branches);
        assertFalse(branches.get(1).eIsProxy());

        assertTrue(told.isEmpty(), "removed: " + told);
    }
}
