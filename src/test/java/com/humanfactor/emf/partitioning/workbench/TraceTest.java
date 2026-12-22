// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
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
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMLResource;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;

/**
 * {@link TraceRecorder} and {@link Trace}: an application's lookups across partitions, recorded while it runs, and
 * replayed by the bench against other partitionings of the same model.
 */
class TraceTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();

    /** Twelve branches of three shelves of four books, some books related, every object with an XMI ID. */
    private EObject library() {
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        XMLResource resource = (XMLResource) set.createResource(URI.createFileURI(tmp.resolve("lib.xmi").toString()));
        EObject library = mm.create(mm.library);
        resource.getContents().add(library);
        List<EObject> books = new ArrayList<>();
        for (int b = 0; b < 12; b++) {
            EObject branch = mm.create(mm.branch);
            mm.add(library, mm.branches, branch);
            for (int s = 0; s < 3; s++) {
                EObject shelf = mm.create(mm.shelf);
                mm.add(branch, mm.shelves, shelf);
                for (int k = 0; k < 4; k++) {
                    EObject book = mm.create(mm.book);
                    mm.setName(book, "book " + b + "." + s + "." + k);
                    mm.add(shelf, mm.books, book);
                    books.add(book);
                }
            }
        }
        for (int i = 0; i < books.size(); i += 3) {
            mm.add(books.get(i), mm.relatedBooks, books.get((i * 7 + 5) % books.size()));
        }
        int n = 0;
        for (var all = resource.getAllContents(); all.hasNext(); ) {
            resource.setID(all.next(), "o" + n++);
        }
        return library;
    }

    private Path metamodel() throws IOException {
        Path ecore = tmp.resolve("library.ecore");
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        Resource resource = set.createResource(URI.createFileURI(ecore.toString()));
        resource.getContents().add(mm.pkg);
        resource.save(Map.of());
        return ecore;
    }

    /**
     * The application: the model partitioned by branch, then opened cold under a budget of three partitions, its
     * first six branches navigated with their books' related books followed, and saved.
     */
    private Path recordedTrace(EObject model) throws IOException {
        URI base = URI.createFileURI(tmp.resolve("app").toString());
        DefaultPartitionManager builder = manager(base);
        Resource mono = builder.resourceSet().createResource(base.appendSegment("model.xmi"));
        WorkloadBench.copyWithIds(model, mono);
        String rootId = builder.partition(mono).id();
        builder.save();

        DefaultPartitionManager manager = manager(base);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(3);
        manager.installEviction(eviction);
        Path file = tmp.resolve("app.trace");
        try (TraceRecorder trace = TraceRecorder.start(manager, file)) {
            EObject library = manager.attachModel(rootId).root();
            @SuppressWarnings("unchecked")
            List<EObject> branches = (List<EObject>) library.eGet(mm.branches);
            for (int b = 0; b < 6; b++) {
                try (DefaultEvictionManager.Operation operation = manager.operation()) {
                    EObject branch = branches.get(b);
                    for (EObject shelf : list(branch, mm.shelves)) {
                        for (EObject book : list(shelf, mm.books)) {
                            for (EObject related : list(book, mm.relatedBooks)) {
                                EcoreUtil.resolve(related, book).eClass();
                            }
                        }
                    }
                }
            }
            manager.save();
            assertTrue(trace.accesses() > 6, "at least the six branches: " + trace.accesses());
        }
        return file;
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> list(EObject owner, EReference reference) {
        return (List<EObject>) owner.eGet(reference);
    }

    private DefaultPartitionManager manager(URI base) {
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.resourceSet().getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        manager.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(mm.branches).build());
        return manager;
    }

    @Test
    void theRecorderWritesTheApplicationsLookupsAndSavesAsATrace() throws IOException {
        Path file = recordedTrace(library());

        Trace trace = Trace.read(file);
        assertTrue(Files.readAllLines(file).get(0).equals(Trace.HEADER));
        assertTrue(trace.accesses() >= 6, "the branches navigated into: " + trace.accesses());
        assertTrue(trace.distinctObjects() <= trace.accesses());
        assertEquals(1, trace.saves());
        assertTrue(trace.evictions() > 0, "a budget of three partitions evicted behind the navigation");
        for (Trace.Event event : trace.events()) {
            if (event.kind() == Trace.ACCESS) {
                assertTrue(event.value().matches("o[0-9]+"), "an object's ID, not its values: " + event.value());
            }
        }
        double previous = -1;
        for (Trace.Event event : trace.events()) {
            assertTrue(event.millis() >= previous, "in order");
            previous = event.millis();
        }
    }

    @Test
    void theBenchReplaysATraceOnEachCandidate() throws IOException {
        EObject model = library();
        Path file = recordedTrace(model);
        Trace trace = Trace.read(file);
        Map<String, Set<EReference>> candidates = new LinkedHashMap<>();
        candidates.put("branches", Set.of(mm.branches));
        candidates.put("shelves", Set.of(mm.branches, mm.shelves));
        WorkloadBench.Settings settings = new WorkloadBench.Settings(candidates, List.of(0L, 3L), false,
                List.of(WorkloadBench.REPLAY), 2, 1, 0, 1, 0, Set.of(), false, "256m", 1, false, null, file);

        List<WorkloadBench.Cell> cells = WorkloadBench.run(model, metamodel(), tmp.resolve("work"), settings,
                line -> { });

        assertEquals(2 * 2, cells.size());
        for (WorkloadBench.Cell cell : cells) {
            assertEquals(trace.accesses(), cell.median("lookups"), "every lookup replayed: " + cell);
            assertEquals(0, cell.median("lookups unmatched"), "the IDs are the model's: " + cell);
            assertEquals(1, cell.median("saves"));
            assertTrue(cell.median("lookup p95 ms") >= cell.median("lookup p50 ms"));
            assertTrue(cell.median("loads") > 0, "the replay loads partitions: " + cell);
        }
    }

    @Test
    void exportWritesAStoredModelWithItsIdsSoATraceFromTheStoreReplaysOnIt() throws IOException {
        Path file = recordedTrace(library()); // the application's store is tmp/app
        Path ecore = metamodel();
        Path exported = tmp.resolve("exported.xmi");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();

        int status = Workbench.run(new String[] {"export", tmp.resolve("app").toString(), ecore.toString(), "--out",
            exported.toString()}, new java.io.PrintStream(out), new java.io.PrintStream(err));

        assertEquals(0, status, err.toString());
        assertTrue(out.toString().contains("objects"), out.toString());
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        set.getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        XMLResource read = (XMLResource) set.getResource(URI.createFileURI(exported.toString()), true);
        int objects = 0;
        for (var all = read.getAllContents(); all.hasNext(); ) {
            assertTrue(read.getID(all.next()).matches("o[0-9]+"), "the store's IDs");
            objects++;
        }
        assertEquals(1 + 12 * (1 + 3 * (1 + 4)), objects, "the whole model");

        Map<String, Set<EReference>> candidates = Map.of("shelves", Set.of(mm.branches, mm.shelves));
        List<WorkloadBench.Cell> cells = WorkloadBench.run(read.getContents().get(0), ecore, tmp.resolve("work"),
                new WorkloadBench.Settings(candidates, List.of(0L), false, List.of(WorkloadBench.REPLAY), 1, 1, 0, 1,
                        0, Set.of(), false, "256m", 1, false, null, file), line -> { });
        assertEquals(0, cells.get(0).median("lookups unmatched"), "the exported model has the trace's IDs");
        assertEquals(Trace.read(file).accesses(), cells.get(0).median("lookups"));
    }

    @Test
    void aTraceIsCheckedWhenRead() throws IOException {
        Path notATrace = tmp.resolve("x.trace");
        Files.writeString(notATrace, "a\t1.0\to1\n");
        assertThrows(IOException.class, () -> Trace.read(notATrace), "no header");
        Path badEvent = tmp.resolve("y.trace");
        Files.writeString(badEvent, Trace.HEADER + "\nq\t1.0\n");
        assertThrows(IOException.class, () -> Trace.read(badEvent), "unknown kind");
    }

    @Test
    void replayAndATraceGoTogether() {
        Map<String, Set<EReference>> candidates = Map.of("branches", Set.of(mm.branches));
        assertThrows(IllegalArgumentException.class, () -> new WorkloadBench.Settings(candidates, List.of(0L), false,
                List.of(WorkloadBench.REPLAY), 1, 1, 0, 1, 0, Set.of(), false, "256m", 1, false, null, null));
        assertThrows(IllegalArgumentException.class, () -> new WorkloadBench.Settings(candidates, List.of(0L), false,
                List.of("read"), 1, 1, 0, 1, 0, Set.of(), false, "256m", 1, false, null, tmp.resolve("t")));
    }
}
