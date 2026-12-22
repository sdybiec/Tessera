// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;

/**
 * {@link WorkloadBench}: each candidate gets a store of its own, every workload reports its metrics, updates really
 * write, budgets apply, and a forked run reports the same metrics as one in this JVM.
 */
class WorkloadBenchTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();

    private EObject library() {
        EObject library = mm.create(mm.library);
        List<EObject> books = new ArrayList<>();
        for (int b = 0; b < 12; b++) {
            EObject branch = mm.create(mm.branch);
            mm.setName(branch, "branch " + b);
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

    private WorkloadBench.Settings settings(List<Long> budgets, List<String> workloads, boolean forked) {
        Map<String, Set<EReference>> candidates = new LinkedHashMap<>();
        candidates.put("branches", Set.of(mm.branches));
        candidates.put("shelves", Set.of(mm.branches, mm.shelves));
        return new WorkloadBench.Settings(candidates, budgets, workloads, 2, 30, 5, 4, "256m", 3, forked);
    }

    @Test
    void everyWorkloadReportsItsMetricsForEveryCandidateAndBudget() throws IOException {
        Path ecore = metamodel();
        EObject model = library();
        List<String> done = new ArrayList<>();

        List<WorkloadBench.Cell> cells = WorkloadBench.run(model, ecore, tmp.resolve("work"),
                settings(List.of(0L, 4L), WorkloadBench.WORKLOADS, false), done::add);

        assertEquals(2 * 2 * 6, cells.size());
        assertEquals(2 * 2 * 6 * 2, done.size(), "every repeat is reported");
        for (WorkloadBench.Cell cell : cells) {
            if (cell.workload().equals("persist")) {
                assertTrue(cell.median("persist ms") > 0);
                assertTrue(cell.median("bytes written") > 0, "partitioning writes every partition");
                continue;
            }
            assertEquals(2, cell.metrics().get("open ms").length, cell.toString());
            assertTrue(cell.median("open ms") > 0);
            assertTrue(cell.median("heap MiB") > 0);
        }
        WorkloadBench.Cell walk = find(cells, "shelves", 4, "walk");
        assertEquals(1 + 12 * (1 + 3 * 5), walk.median("objects visited"), "the walk visits every object");
        WorkloadBench.Cell read = find(cells, "branches", 0, "read");
        assertTrue(read.median("p95 ms") >= read.median("p50 ms"));
        assertTrue(find(cells, "branches", 0, "follow").median("references followed") > 0);
        // What Tessera did while each workload ran, from its run-time counters: a cold walk loads every partition.
        assertTrue(walk.median("loads") > 0, "the walk loaded partitions");
        assertTrue(walk.median("objects per load") > 0);
        assertTrue(walk.median("evictions") > 0, "a budget of 4 partitions evicts during a walk of all of them");
        assertTrue(find(cells, "branches", 0, "follow").median("loads") >= 0);
        for (long budget : List.of(0L, 4L)) {
            WorkloadBench.Cell update = find(cells, "branches", budget, "update");
            assertTrue(update.median("bytes written p50") > 0, "each update is saved, budget " + budget);
            assertTrue(update.median("save p50 ms") > 0);
        }
        assertTrue(Files.isDirectory(tmp.resolve("work").resolve("branches").resolve("partitions")));
        assertTrue(Files.isDirectory(tmp.resolve("work").resolve("shelves").resolve("partitions")));
        assertEquals(1 + 12 * (1 + 3 * 5), Files.readAllLines(tmp.resolve("work").resolve("shelves.objects")).size());
        assertNull(model.eResource(), "the model itself is not partitioned: each candidate takes a copy");
    }

    @Test
    void aByteBudgetHotSetAndClassFilterShapeTheReadsAndTheCsvKeepsEveryRepeat() throws IOException {
        Path ecore = metamodel();
        Path csv = tmp.resolve("bench.csv");
        WorkloadBench.Settings settings = new WorkloadBench.Settings(Map.of("branches", Set.of(mm.branches)),
                List.of(8L * 1024), true, List.of("follow"), 3, 20, 0, 1, 2, Set.of("Book"), false, "256m", 5, false, csv);

        List<WorkloadBench.Cell> cells = WorkloadBench.run(library(), ecore, tmp.resolve("work"), settings,
                line -> { });

        assertEquals("8 KiB", cells.get(0).budgetLabel());
        List<String> rows = Files.readAllLines(csv);
        assertEquals("candidate,budget,budget_unit,workload,repeat,metric,value", rows.get(0));
        assertTrue(rows.stream().anyMatch(r -> r.startsWith("branches,8192,bytes,follow,3,p95 ms,")), rows.toString());

        Path store = tmp.resolve("work").resolve("branches");
        List<List<String>> hot = WorkloadBench.readable(store, Set.of("Book"), 2, 5);
        assertEquals(2, hot.size(), "two hot partitions");
        for (List<String> group : hot) {
            assertEquals(12, group.size(), "a branch's twelve books, and nothing else");
        }
        assertEquals(hot, WorkloadBench.readable(store, Set.of("Book"), 2, 5), "the same seed, the same hot set");
        assertEquals(1, WorkloadBench.readable(store, Set.of(), 0, 5).size(), "no hot set: one group of everything");
        assertEquals(1 + 12 * (1 + 3 * 5), WorkloadBench.readable(store, Set.of(), 0, 5).get(0).size());
    }

    @Test
    void aCopyKeepsTheModelsXmiIds() {
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("xmi", new org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl());
        org.eclipse.emf.ecore.xmi.XMLResource source = (org.eclipse.emf.ecore.xmi.XMLResource) set
                .createResource(URI.createFileURI(tmp.resolve("source.xmi").toString()));
        EObject model = library();
        source.getContents().add(model);
        List<EObject> originals = new ArrayList<>(List.of(model));
        model.eAllContents().forEachRemaining(originals::add);
        for (int i = 0; i < originals.size(); i++) {
            source.setID(originals.get(i), "id-" + i);
        }
        org.eclipse.emf.ecore.xmi.XMLResource target = (org.eclipse.emf.ecore.xmi.XMLResource) set
                .createResource(URI.createFileURI(tmp.resolve("target.xmi").toString()));

        EObject copy = WorkloadBench.copyWithIds(model, target);

        assertEquals(List.of(copy), target.getContents(), "the copy is in the target, once");
        List<EObject> copies = new ArrayList<>(List.of(copy));
        copy.eAllContents().forEachRemaining(copies::add);
        assertEquals(originals.size(), copies.size());
        for (int i = 0; i < copies.size(); i++) {
            assertEquals("id-" + i, target.getID(copies.get(i)), "each object keeps its ID");
        }
    }

    @Test
    void aNavigatingReadWalksTheSamePathToTheSameObject() {
        EObject model = library();
        Map<EObject, String> paths = WorkloadBench.paths(model);

        assertEquals("", paths.get(model));
        List<EObject> all = new ArrayList<>(List.of(model));
        model.eAllContents().forEachRemaining(all::add);
        assertEquals(all, new ArrayList<>(paths.keySet()), "every object, in preorder");
        for (EObject object : all) {
            assertTrue(WorkloadBench.navigate(model, paths.get(object)) == object, paths.get(object));
        }
        EObject book = (EObject) ((List<?>) ((EObject) ((List<?>) ((EObject) ((List<?>) model.eGet(mm.branches))
                .get(2)).eGet(mm.shelves)).get(1)).eGet(mm.books)).get(3);
        assertEquals("@branches.2/@shelves.1/@books.3", paths.get(book));
    }

    @Test
    void readsByNavigationReportAsReadsByUriDo() throws IOException {
        WorkloadBench.Settings settings = new WorkloadBench.Settings(Map.of("branches", Set.of(mm.branches)),
                List.of(4L), false, List.of("follow"), 2, 20, 0, 1, 3, Set.of("Book"), true, "256m", 5, false, null);

        List<WorkloadBench.Cell> cells = WorkloadBench.run(library(), metamodel(), tmp.resolve("work"), settings,
                line -> { });

        assertTrue(cells.get(0).median("p95 ms") > 0);
        assertTrue(cells.get(0).median("references followed") > 0);
    }

    @Test
    void aForkReportsTheSameMetrics() throws IOException {
        Path ecore = metamodel();

        List<WorkloadBench.Cell> cells = WorkloadBench.run(library(), ecore, tmp.resolve("work"),
                settings(List.of(0L), List.of("update"), true), line -> { });

        WorkloadBench.Cell update = find(cells, "shelves", 0, "update");
        assertEquals(Set.of("bytes written p50", "heap MiB", "open ms", "save p50 ms", "save p95 ms", "loads",
                "objects per load", "load ms mean", "evictions", "sidecar shard reads"), update.metrics().keySet());
        assertTrue(update.median("bytes written p50") > 0);
    }

    @Test
    void theWorkDirectoryMustBeEmptyAndTheSettingsSound() throws IOException {
        Path ecore = metamodel();
        Path work = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(work.resolve("left-over"), "x");

        assertThrows(IOException.class, () -> WorkloadBench.run(library(), ecore, work,
                settings(List.of(0L), List.of("open"), false), line -> { }));
        assertThrows(IllegalArgumentException.class, () -> settings(List.of(0L), List.of("dance"), false));
        assertEquals("none", WorkloadBench.budgetLabel(0));
        assertEquals("16", WorkloadBench.budgetLabel(16));
    }

    @Test
    void theReportListsEachWorkloadWithMediansAndRanges() throws IOException {
        List<WorkloadBench.Cell> cells = WorkloadBench.run(library(), metamodel(), tmp.resolve("work"),
                settings(List.of(0L), List.of("open", "read"), false), line -> { });

        String text = WorkbenchReport.benchText(cells, 2);

        assertTrue(text.startsWith("Each value is the median of 2 runs, with the lowest and highest in brackets."),
                text);
        assertTrue(text.contains("Workload open"), text);
        assertTrue(text.contains("Workload read"), text);
        assertTrue(text.contains("p95 ms"), text);
        assertTrue(text.matches("(?s).*shelves +none .*\\[.*, .*\\].*"), text);
    }

    private static WorkloadBench.Cell find(List<WorkloadBench.Cell> cells, String candidate, long budget,
            String workload) {
        return cells.stream().filter(c -> c.candidate().equals(candidate) && c.budget() == budget
                && c.workload().equals(workload)).findFirst().orElseThrow();
    }
}
