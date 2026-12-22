// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;

/**
 * {@link StructureProfiler#profile(DefaultPartitionManager, EObject, Map)}: a stored model profiled with the evicting
 * walk, under a budget, gives what the profiler gives on the same model in memory.
 */
class StoredProfileTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();

    private EObject library() {
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        Resource resource = set.createResource(URI.createFileURI(tmp.resolve("lib.xmi").toString()));
        EObject library = mm.create(mm.library);
        resource.getContents().add(library);
        List<EObject> books = new ArrayList<>();
        for (int b = 0; b < 10; b++) {
            EObject branch = mm.create(mm.branch);
            mm.add(library, mm.branches, branch);
            for (int s = 0; s < 1 + b % 4; s++) {
                EObject shelf = mm.create(mm.shelf);
                mm.add(branch, mm.shelves, shelf);
                for (int k = 0; k < 2 + s; k++) {
                    EObject book = mm.create(mm.book);
                    mm.setName(book, "book " + b + "." + s + "." + k);
                    mm.add(shelf, mm.books, book);
                    books.add(book);
                }
            }
        }
        for (int i = 0; i < books.size(); i += 2) {
            mm.add(books.get(i), mm.relatedBooks, books.get((i * 7 + 3) % books.size()));
        }
        return library;
    }

    private Map<String, Set<EReference>> candidates() {
        Map<String, Set<EReference>> candidates = new LinkedHashMap<>();
        candidates.put("branches", Set.of(mm.branches));
        candidates.put("shelves", Set.of(mm.branches, mm.shelves));
        candidates.put("books", Set.of(mm.books));
        return candidates;
    }

    /** The model partitioned by branch into a store; returns the model's ID. */
    private String store(EObject model, Path store) throws IOException {
        DefaultPartitionManager builder = manager(store);
        Resource mono = builder.resourceSet().createResource(URI.createFileURI(store.resolve("m.xmi").toString()));
        WorkloadBench.copyWithIds(model, mono);
        String id = builder.partition(mono).id();
        builder.save();
        return id;
    }

    private DefaultPartitionManager manager(Path store) {
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        manager.resourceSet().getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        manager.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(mm.branches).build());
        return manager;
    }

    @Test
    void aStoredModelUnderABudgetProfilesAsTheSameModelInMemory() throws IOException {
        EObject model = library();
        Path store = tmp.resolve("store");
        String modelId = store(model, store);
        StructureProfiler profiler = new StructureProfiler(3, 8);

        DefaultPartitionManager manager = manager(store);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(2);
        manager.installEviction(eviction);
        List<StructureProfiler.Profile> stored = profiler.profile(manager, manager.attachModel(modelId).root(),
                candidates());

        assertEquals(3, stored.size());
        int c = 0;
        for (Map.Entry<String, Set<EReference>> candidate : candidates().entrySet()) {
            StructureProfiler.Profile expected = profiler.profile(candidate.getKey(), List.of(model),
                    candidate.getValue());
            StructureProfiler.Profile actual = stored.get(c++);
            assertEquals(expected.name(), actual.name());
            assertArrayEquals(expected.sizes(), actual.sizes(), candidate.getKey());
            assertEquals(expected.references(), actual.references(), candidate.getKey());
            assertEquals(expected.crossing(), actual.crossing(), candidate.getKey());
            assertEquals(0, actual.outside(), "every target is in the model");
        }
        assertTrue(manager.metrics().residentCount() <= 3, "the walk let the partitions go behind it: "
                + manager.metrics().residentCount());
        assertTrue(manager.metrics().evictions() > 0, "a budget of two evicted during the walks");
    }

    @Test
    void theCommandLineProfilesAStoreAsItProfilesAFile() throws IOException {
        EObject model = library();
        Path store = tmp.resolve("store");
        store(model, store);
        Path file = tmp.resolve("model.xmi");
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        Resource whole = set.createResource(URI.createFileURI(file.toString()));
        WorkloadBench.copyWithIds(model, whole);
        whole.save(Map.of());
        Path ecore = tmp.resolve("library.ecore");
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        Resource metamodel = set.createResource(URI.createFileURI(ecore.toString()));
        metamodel.getContents().add(mm.pkg);
        metamodel.save(Map.of());

        String fromStore = profile(store.toString(), ecore.toString(), "--budget", "2");
        String fromFile = profile(file.toString(), ecore.toString());

        assertEquals(fromFile, fromStore, "the same report");
        assertTrue(fromStore.contains("shelves"), fromStore);
    }

    private static String profile(String... head) {
        List<String> args = new ArrayList<>(List.of("profile"));
        args.addAll(List.of(head));
        args.addAll(List.of("--candidate", "branches=Library.branches", "--candidate",
                "shelves=Library.branches,Branch.shelves"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int status = Workbench.run(args.toArray(String[]::new), new PrintStream(out), new PrintStream(err));
        assertEquals(0, status, err.toString());
        return out.toString();
    }
}
