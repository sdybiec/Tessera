// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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

/** {@link Simulator}: its cache, its calibration, and its agreement with the bench. */
class SimulatorTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();

    @Test
    void withNoBudgetEachPartitionLoadsOnce() {
        int[] sizes = {1, 10, 20, 30};
        Simulator.Result r = Simulator.simulate("c", sizes, WorkloadMix.of("read=1", 0, 1, 1_000), 0, 1, null);
        assertEquals(1_000, r.accesses());
        assertEquals(3, r.loads(), "each partition but the root, which is loaded, once");
        assertEquals(60, r.objectsLoaded());
        assertTrue(Double.isNaN(r.loadMs()), "no calibration, no time");
    }

    @Test
    void aSmallerBudgetLoadsMoreAndSavesAndDeletesLookNothingUp() {
        int[] sizes = new int[50];
        Arrays.fill(sizes, 5);
        WorkloadMix mix = WorkloadMix.of("read=1", 0.5, 1, 2_000);
        long tight = Simulator.simulate("c", sizes, mix, 4, 1, null).loads();
        long loose = Simulator.simulate("c", sizes, mix, 40, 1, null).loads();
        assertTrue(tight > loose, tight + " against " + loose);
        Simulator.Result saves = Simulator.simulate("c", sizes, WorkloadMix.of("save=1", 0, 1, 100), 4, 1, null);
        assertEquals(0, saves.accesses());
    }

    @Test
    void aCalibrationFitsALineAndTurnsLoadsIntoTime() {
        Simulator.Calibration c = Simulator.Calibration.fit(List.of(new double[] {10, 1.5}, new double[] {100, 6},
                new double[] {1000, 51}));
        assertEquals(1.0, c.fixedMs(), 1e-9);
        assertEquals(0.05, c.perObjectMs(), 1e-9);
        assertEquals(3, c.points());
        Simulator.Result r = Simulator.simulate("c", new int[] {1, 100}, WorkloadMix.of("read=1", 0, 1, 10), 0, 1,
                c);
        assertEquals(6.0, r.loadMs(), 1e-9, "one load of 100 objects");
        assertThrows(IllegalArgumentException.class, () -> Simulator.Calibration.fit(List.of(new double[] {1, 1})));
        assertThrows(IllegalArgumentException.class, () -> Simulator.Calibration.fit(List.of(new double[] {5, 1},
                new double[] {5, 2})), "no spread in sizes");
    }

    private EObject library() {
        EObject library = mm.create(mm.library);
        for (int b = 0; b < 30; b++) {
            EObject branch = mm.create(mm.branch);
            mm.add(library, mm.branches, branch);
            for (int s = 0; s < 4; s++) {
                EObject shelf = mm.create(mm.shelf);
                mm.add(branch, mm.shelves, shelf);
                for (int k = 0; k < 6; k++) {
                    EObject book = mm.create(mm.book);
                    mm.setName(book, "b" + b + "." + s + "." + k);
                    mm.add(shelf, mm.books, book);
                }
            }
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
     * The simulator's loads against the bench's, the same mix on the same candidates and budgets: within 20% for
     * each cell (the median of three seeds), and in the same order.
     */
    @Test
    void theSimulatorsLoadsAgreeWithTheBenchs() throws IOException {
        EObject library = library();
        Map<String, Set<EReference>> candidates = new LinkedHashMap<>();
        candidates.put("branches", Set.of(mm.branches));
        candidates.put("shelves", Set.of(mm.branches, mm.shelves));
        WorkloadMix mix = WorkloadMix.of("browse", 1.0, 1, 400);
        Path csv = tmp.resolve("bench.csv");

        List<WorkloadBench.Cell> cells = WorkloadBench.run(library, metamodel(), tmp.resolve("work"),
                new WorkloadBench.Settings(candidates, List.of(4L, 16L), false, List.of(WorkloadBench.MIX), 1, 1, 0, 1,
                        0, Set.of(), false, "256m", 7, false, csv, null, mix), line -> { });

        List<double[]> pairs = new ArrayList<>();
        for (WorkloadBench.Cell cell : cells) {
            int[] sizes = StructureProfiler.partitionSizes(List.of(library), candidates.get(cell.candidate()));
            long[] sims = new long[3];
            for (int seed = 0; seed < 3; seed++) {
                sims[seed] = Simulator.simulate(cell.candidate(), sizes, mix, cell.budget(), 7 + seed, null).loads();
            }
            Arrays.sort(sims);
            double bench = cell.median("loads");
            assertEquals(bench, sims[1], 0.2 * bench, cell.candidate() + ", budget " + cell.budget());
            pairs.add(new double[] {bench, sims[1]});
        }
        for (int i = 0; i < pairs.size(); i++) {
            for (int j = 0; j < pairs.size(); j++) {
                if (pairs.get(i)[0] > 1.25 * pairs.get(j)[0]) {
                    assertTrue(pairs.get(i)[1] > pairs.get(j)[1], "the same order as the bench");
                }
            }
        }
        Simulator.Calibration calibration = Simulator.Calibration.fromCsv(csv);
        assertEquals(cells.size(), calibration.points(), "one point a repeat of every cell");
        assertTrue(Files.size(csv) > 0);
    }

    @Test
    void theCommandLineSimulatesEachCandidateAndBudget() throws IOException {
        Path ecore = metamodel();
        Path file = tmp.resolve("model.xmi");
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("xmi", new org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl());
        Resource model = set.createResource(URI.createFileURI(file.toString()));
        model.getContents().add(library());
        model.save(Map.of());
        Path csv = tmp.resolve("bench.csv");
        Files.writeString(csv, "candidate,budget,budget_unit,workload,repeat,metric,value\n"
                + "a,4,partitions,mix,1,loads,10\na,4,partitions,mix,1,objects per load,25\n"
                + "a,4,partitions,mix,1,load ms mean,2.25\nb,4,partitions,mix,1,loads,10\n"
                + "b,4,partitions,mix,1,objects per load,6\nb,4,partitions,mix,1,load ms mean,1.3\n");

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        int status = Workbench.run(new String[] {"simulate", file.toString(), ecore.toString(), "--candidate",
            "branches=Library.branches", "--candidate", "shelves=Library.branches,Branch.shelves", "--budget", "4",
            "--budget", "16", "--mix", "browse", "--zipf", "1", "--operations", "500", "--calibration",
            csv.toString()}, new java.io.PrintStream(out), new java.io.PrintStream(err));

        assertEquals(0, status, err.toString());
        String report = out.toString();
        assertTrue(report.contains("a load costs 1.000 ms + 0.05000 ms an object (2 bench cells)"), report);
        assertEquals(4, report.lines().filter(l -> l.startsWith("branches") || l.startsWith("shelves")).count(),
                report);
        assertTrue(report.contains("load ms"), report);

        assertEquals(2, Workbench.run(new String[] {"simulate", file.toString(), ecore.toString(), "--fragment",
            "Library.branches", "--mix", "browse"}, new java.io.PrintStream(out), new java.io.PrintStream(err)));
        assertTrue(err.toString().contains("at least one --budget"), err.toString());
    }
}
