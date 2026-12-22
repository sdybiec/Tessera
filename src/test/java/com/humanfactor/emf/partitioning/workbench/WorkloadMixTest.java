// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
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

/** {@link WorkloadMix}: its spec, presets and skew, and the bench's {@code mix} workload. */
class WorkloadMixTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();

    @Test
    void aSpecOrAPresetGivesTheWeightsAndReadsBack() {
        WorkloadMix mix = WorkloadMix.of("update=15, read=60,save=5,follow=20", 0, 1, 10);
        assertEquals(Map.of("read", 60, "follow", 20, "update", 15, "save", 5), mix.weights());
        assertEquals("read=60,follow=20,update=15,save=5", mix.spec(), "in the operations' order");
        assertEquals(mix, WorkloadMix.of(mix.spec(), 0, 1, 10));
        assertEquals(mix, WorkloadMix.fromArgument(mix.argument()));
        for (Map.Entry<String, String> preset : WorkloadMix.PRESETS.entrySet()) {
            assertEquals(WorkloadMix.of(preset.getValue(), 0, 1, 1), WorkloadMix.of(preset.getKey(), 0, 1, 1));
        }
    }

    @Test
    void mistakesAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("nonsense", 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("jump=5", 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("read=x", 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("read=0", 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("read=1", -1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("read=1", 0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> WorkloadMix.of("read=1", 0, 1, 0));
    }

    @Test
    void operationsAreDrawnByWeight() {
        WorkloadMix mix = WorkloadMix.of("read=75,save=25", 0, 1, 1);
        Random random = new Random(7);
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 20_000; i++) {
            counts.merge(mix.draw(random), 1, Integer::sum);
        }
        assertEquals(Set.of("read", "save"), counts.keySet());
        assertEquals(0.75, counts.get("read") / 20_000.0, 0.02);
    }

    @Test
    void theSkewFavoursTheFirstRankedPartitions() {
        double[] uniform = WorkloadMix.of("read=1", 0, 1, 1).cumulative(4);
        assertEquals(0.25, uniform[0], 1e-9);
        assertEquals(1.0, uniform[3], 1e-9);
        double[] skewed = WorkloadMix.of("read=1", 1.0, 1, 1).cumulative(4);
        assertEquals(1 / (1 + 0.5 + 1 / 3.0 + 0.25), skewed[0], 1e-9, "1 / H(4)");
        for (int i = 1; i < 4; i++) {
            assertTrue(skewed[i] > skewed[i - 1]);
        }
        assertEquals(1.0, skewed[3], 1e-9);
    }

    private EObject library() {
        EObject library = mm.create(mm.library);
        List<EObject> books = new ArrayList<>();
        for (int b = 0; b < 8; b++) {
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

    private List<WorkloadBench.Cell> run(WorkloadMix mix, List<Long> budgets, boolean forked, String work)
            throws IOException {
        Map<String, Set<EReference>> candidates = new LinkedHashMap<>();
        candidates.put("branches", Set.of(mm.branches));
        candidates.put("shelves", Set.of(mm.branches, mm.shelves));
        return WorkloadBench.run(library(), metamodel(), tmp.resolve(work), new WorkloadBench.Settings(candidates,
                budgets, false, List.of(WorkloadBench.MIX), 1, 1, 0, 1, 0, Set.of(), false, "256m", 5, forked, null,
                null, mix), line -> { });
    }

    @Test
    void theBenchRunsAMixOnEachCandidateAndBudget() throws IOException {
        WorkloadMix churn = WorkloadMix.of("churn", 1.0, 5, 200);

        List<WorkloadBench.Cell> cells = run(churn, List.of(0L, 4L), false, "work");

        assertEquals(2 * 2, cells.size());
        for (WorkloadBench.Cell cell : cells) {
            double counted = cell.median("skipped");
            for (String op : WorkloadMix.OPERATIONS) {
                double n = cell.median(op + " count");
                counted += Double.isNaN(n) ? 0 : n;
            }
            assertEquals(churn.operations(), counted, "every operation done or skipped: " + cell);
            assertTrue(cell.median("add count") > 0, "objects were added: " + cell);
            assertTrue(cell.median("delete count") > 0, "and some deleted: " + cell);
            assertTrue(cell.median("save count") > 0);
            assertTrue(cell.median("read p95 ms") >= cell.median("read p50 ms"));
            assertTrue(cell.median("mix ms") > 0);
        }
        WorkloadBench.Cell bounded = cells.stream().filter(c -> c.candidate().equals("shelves") && c.budget() == 4)
                .findFirst().orElseThrow();
        assertTrue(bounded.median("loads") > 0, "a budget of four partitions reloads: " + bounded);
    }

    @Test
    void aForkRunsTheSameMix() throws IOException {
        List<WorkloadBench.Cell> cells = run(WorkloadMix.of("edit", 0.5, 3, 40), List.of(0L), true, "forked");

        for (WorkloadBench.Cell cell : cells) {
            assertTrue(cell.median("read count") > 0, cell.toString());
            assertTrue(cell.median("update count") > 0, cell.toString());
        }
    }

    @Test
    void theMixAndItsWorkloadGoTogether() {
        Map<String, Set<EReference>> candidates = Map.of("branches", Set.of(mm.branches));
        assertThrows(IllegalArgumentException.class, () -> new WorkloadBench.Settings(candidates, List.of(0L), false,
                List.of(WorkloadBench.MIX), 1, 1, 0, 1, 0, Set.of(), false, "256m", 1, false, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new WorkloadBench.Settings(candidates, List.of(0L), false,
                List.of("read"), 1, 1, 0, 1, 0, Set.of(), false, "256m", 1, false, null, null,
                WorkloadMix.of("browse", 0, 1, 1)));
    }
}
