// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;

/** {@link TraceFit}: a mix fitted to a trace recovers the trace's shares and skew. */
class TraceFitTest {

    @TempDir
    Path tmp;

    private static final int PARTITIONS = 200;
    private static final int OBJECTS = 5;

    /** 200 partitions of five objects, the object {@code p<i>o<j>} in partition {@code p<i>}. */
    private static Map<String, String> partitions() {
        Map<String, String> partitionOf = new HashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            for (int o = 0; o < OBJECTS; o++) {
                partitionOf.put("p" + p + "o" + o, "p" + p);
            }
        }
        return partitionOf;
    }

    /** A trace of lookups that pick partition {@code r} in proportion to {@code 1 / (r+1)^zipf}, a save every 50. */
    private static Trace trace(double zipf, int lookups, long seed) {
        double[] cumulative = WorkloadMix.of("read=1", zipf, 1, 1).cumulative(PARTITIONS);
        Random random = new Random(seed);
        List<Trace.Event> events = new ArrayList<>();
        for (int i = 0; i < lookups; i++) {
            int rank = java.util.Arrays.binarySearch(cumulative, random.nextDouble());
            int p = Math.min(rank < 0 ? -rank - 1 : rank, PARTITIONS - 1);
            events.add(new Trace.Event(Trace.ACCESS, i, "p" + p + "o" + random.nextInt(OBJECTS)));
            if (i % 50 == 49) {
                events.add(new Trace.Event(Trace.SAVE, i, null));
            }
        }
        return new Trace(events);
    }

    @Test
    void aSkewedTraceFitsItsSkewAndShares() {
        TraceFit fit = TraceFit.fit(trace(1.0, 20_000, 1), partitions(), PARTITIONS);

        assertEquals(1.0, fit.mix().zipf(), 0.1, "the skew the trace was drawn with");
        assertEquals(20_000, fit.lookups());
        assertEquals(400, fit.saves());
        assertEquals(980, fit.mix().weights().get("read"), 1, "lookups and saves in proportion");
        assertEquals(20, fit.mix().weights().get("save"), 1);
        assertEquals(20_400, fit.mix().operations());
        assertEquals(1, fit.mix().session());
        assertEquals(fit.topTenthShare(), fit.fittedTenthShare(), 0.03, "the fit matches the trace's busiest tenth");
        assertTrue(fit.topTenthShare() > 0.4, "a skewed trace: " + fit.topTenthShare());
    }

    @Test
    void aUniformTraceFitsNoSkew() {
        TraceFit fit = TraceFit.fit(trace(0, 20_000, 2), partitions(), PARTITIONS);

        assertTrue(fit.mix().zipf() < 0.15, "uniform: " + fit.mix().zipf());
        assertEquals(PARTITIONS, fit.touched(), "every partition looked up");
        assertEquals(0.1, fit.topTenthShare(), 0.03);
    }

    @Test
    void lookupsOfObjectsNotInTheStoreAreCountedAndLeftOut() {
        List<Trace.Event> events = new ArrayList<>(trace(0.5, 1_000, 3).events());
        events.add(new Trace.Event(Trace.ACCESS, 2000, "elsewhere"));
        TraceFit fit = TraceFit.fit(new Trace(events), partitions(), PARTITIONS);
        assertEquals(1, fit.unmatched());
        assertEquals(1_000, fit.lookups());
        assertTrue(fit.text().contains("not in the store"), fit.text());

        Trace foreign = new Trace(List.of(new Trace.Event(Trace.ACCESS, 0, "elsewhere")));
        assertThrows(IllegalArgumentException.class, () -> TraceFit.fit(foreign, partitions(), PARTITIONS));
    }

    @Test
    void theFittedOptionsRunOnTheBench() {
        TraceFit fit = TraceFit.fit(trace(0.8, 2_000, 4), partitions(), PARTITIONS);
        String[] options = fit.benchOptions().split(" ");
        assertEquals("--mix", options[0]);
        WorkloadMix again = WorkloadMix.of(options[1], Double.parseDouble(options[3]), Integer.parseInt(options[5]),
                Integer.parseInt(options[7]));
        assertEquals(fit.mix().spec(), again.spec());
    }

    @Test
    void theCommandLineFitsATraceToTheStoreItWasRecordedOn() throws IOException {
        LibraryMetamodel mm = new LibraryMetamodel();
        Path store = tmp.resolve("store");
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        manager.resourceSet().getPackageRegistry().put(mm.pkg.getNsURI(), mm.pkg);
        manager.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(mm.branches).build());
        Resource mono = manager.resourceSet().createResource(URI.createFileURI(store.resolve("m.xmi").toString()));
        EObject library = mm.create(mm.library);
        mono.getContents().add(library);
        List<EObject> branches = new ArrayList<>();
        for (int b = 0; b < 8; b++) {
            EObject branch = mm.create(mm.branch);
            mm.add(library, mm.branches, branch);
            branches.add(branch);
        }
        manager.partition(mono);
        manager.save();
        StringBuilder trace = new StringBuilder(Trace.HEADER).append('\n');
        for (int i = 0; i < 40; i++) { // the first branch half the time
            EObject branch = branches.get(i % 2 == 0 ? 0 : 1 + i % 7);
            trace.append("a\t").append(i).append(".0\t").append(EcoreUtil.getURI(branch).fragment()).append('\n');
        }
        trace.append("s\t41.0\n");
        Path file = tmp.resolve("app.trace");
        Files.writeString(file, trace);
        Path ecore = tmp.resolve("library.ecore");
        ResourceSetImpl set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        Resource metamodel = set.createResource(URI.createFileURI(ecore.toString()));
        metamodel.getContents().add(mm.pkg);
        metamodel.save(Map.of());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int status = Workbench.run(new String[] {"fit", file.toString(), store.toString(), ecore.toString(),
            "--budget", "2"}, new PrintStream(out), new PrintStream(err));

        assertEquals(0, status, err.toString());
        String report = out.toString();
        assertTrue(report.contains("40 lookups, 1 saves"), report);
        assertTrue(report.contains("9 in the store, 8 of them looked up"), report);
        assertTrue(report.contains("Fitted mix: --mix read=976,save=24 --zipf"), report);
    }
}
