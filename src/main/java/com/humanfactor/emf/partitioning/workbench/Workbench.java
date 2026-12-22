// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.StoreInspection;

/**
 * The Tessera Workbench's command line. Phase 1 has two commands, both read-only:
 *
 * <pre>
 * inspect &lt;store-directory&gt; [--html &lt;file&gt;]
 * profile &lt;model.xmi&gt; &lt;metamodel.ecore&gt; [--fragment Class.reference]... [--candidate name=Class.ref,Class.ref]...
 *         [--fine n] [--coarse n] [--html &lt;file&gt;]
 * twin &lt;model.xmi&gt; &lt;metamodel.ecore&gt; --out &lt;twin.xmi&gt; [--scale x] [--seed n]
 *      [--fragment Class.reference]... [--candidate name=Class.ref,Class.ref]...
 * </pre>
 *
 * <p>{@code twin} measures a model's {@link ModelStatistics statistics}, writes a synthetic
 * {@link TwinGenerator twin} with the same statistics at the given scale, and compares the two, statistic by
 * statistic and, for any candidates given, partition by partition. It reads the model and writes only the twin.
 *
 * <p>{@code bench} partitions the model into a store of its own for each candidate, under {@code --work}, then runs
 * each {@link WorkloadBench workload} under each eviction budget ({@code --budget}, partitions kept loaded, or
 * {@code --budget-bytes}, bytes of partition files; 0 for none) in a fresh JVM, repeated, and reports the medians;
 * {@code --csv} also appends every repeat's metrics to a file.
 *
 * <p>{@code inspect} reports what a Tessera store holds: its partitions, models, sidecars, and where the files and the
 * sidecars disagree. It never writes to the store. {@code profile} loads a monolithic model and reports how it would
 * partition under each candidate set of fragmenting containment references. The {@code --fragment} options together
 * form one candidate; each {@code --candidate} names another.
 *
 * <p>Both print text to standard output; {@code --html} also writes a self-contained HTML page. The exit status is 0
 * on success, 1 when {@code inspect} has findings, and 2 on a usage or input error.
 *
 * @since 2.3.0
 */
public final class Workbench {

    static final String USAGE = """
            usage: workbench inspect <store-directory> [--html <file>]
                   workbench profile <model.xmi | store-directory> <metamodel.ecore> [--fragment Class.reference]...
                                     [--candidate name=Class.ref,Class.ref]... [--fine n] [--coarse n]
                                     [--html <file>] [--model id] [--budget n]
                   workbench twin <model.xmi> <metamodel.ecore> --out <twin.xmi> [--scale x] [--seed n]
                                  [--fragment Class.reference]... [--candidate name=Class.ref,Class.ref]...
                   workbench bench <model.xmi> <metamodel.ecore> --work <dir> [--fragment Class.reference]...
                                   [--candidate name=Class.ref,Class.ref]... [--budget n | --budget-bytes size]...
                                   [--workload name]... [--repeats n] [--reads n] [--warmup n] [--updates n]
                                   [--hot n] [--read-class Class]... [--read-by uri|navigation] [--heap size]
                                   [--seed n] [--csv file] [--trace file]
                                   [--mix preset|op=weight,... [--zipf s] [--session n] [--operations n]]
                   workbench export <store-directory> <metamodel.ecore> --out <model.xmi> [--model id]
                   workbench fit <trace> <store-directory> <metamodel.ecore> [--model id] [--budget n]
                   workbench simulate <model.xmi> <metamodel.ecore> [--fragment Class.reference]...
                                      [--candidate name=Class.ref,Class.ref]... --budget n [--budget n]...
                                      --mix preset|op=weight,... [--zipf s] [--operations n] [--seed n]
                                      [--calibration bench.csv]
            """;

    private Workbench() {
    }

    /**
     * Runs the command line and exits with its status.
     *
     * @param args the arguments
     */
    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /**
     * Runs one command.
     *
     * @param args the arguments
     * @param out  where results go
     * @param err  where errors and usage go
     * @return the exit status: 0 on success, 1 when an inspection has findings, 2 on a usage or input error
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
            (args.length == 0 ? err : out).print(USAGE);
            return args.length == 0 ? 2 : 0;
        }
        try {
            return switch (args[0]) {
                case "inspect" -> inspect(rest(args), out);
                case "profile" -> profile(rest(args), out);
                case "twin" -> twin(rest(args), out);
                case "bench" -> bench(rest(args), out);
                case "export" -> export(rest(args), out);
                case "fit" -> fit(rest(args), out);
                case "simulate" -> simulate(rest(args), out);
                default -> throw new UsageException("unknown command: " + args[0]);
            };
        } catch (UsageException e) {
            err.println("workbench: " + e.getMessage());
            err.print(USAGE);
            return 2;
        } catch (IOException | RuntimeException e) {
            err.println("workbench: " + e);
            return 2;
        }
    }

    private static int inspect(List<String> args, PrintStream out) throws IOException {
        Path html = null;
        Path store = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--html")) {
                html = Path.of(value(args, ++i, arg));
            } else if (arg.startsWith("--")) {
                throw new UsageException("unknown option for inspect: " + arg);
            } else if (store == null) {
                store = Path.of(arg);
            } else {
                throw new UsageException("inspect takes one store directory");
            }
        }
        if (store == null) {
            throw new UsageException("inspect needs a store directory");
        }
        if (!Files.isDirectory(store)) {
            throw new UsageException("not a directory: " + store);
        }
        StoreInspection.Report report = StoreInspection.inspect(store);
        out.print(WorkbenchReport.text(report));
        if (html != null) {
            Files.writeString(html, WorkbenchReport.html(report), StandardCharsets.UTF_8);
            out.println("\nwrote " + html);
        }
        return report.findings().isEmpty() ? 0 : 1;
    }

    private static int profile(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        List<String> fragments = new ArrayList<>();
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        Path html = null;
        int fine = StructureProfiler.DEFAULT_FINE;
        int coarse = StructureProfiler.DEFAULT_COARSE;
        String modelId = null;
        int budget = 64;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--model" -> modelId = value(args, ++i, arg);
                case "--budget" -> budget = number(value(args, ++i, arg), arg);
                case "--fragment" -> fragments.add(value(args, ++i, arg));
                case "--candidate" -> candidate(value(args, ++i, arg), candidates);
                case "--fine" -> fine = number(value(args, ++i, arg), arg);
                case "--coarse" -> coarse = number(value(args, ++i, arg), arg);
                case "--html" -> html = Path.of(value(args, ++i, arg));
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for profile: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("profile needs a model and its metamodel");
        }
        candidates = withFragments(fragments, candidates);
        if (candidates.isEmpty()) {
            throw new UsageException("profile needs --fragment or --candidate");
        }
        StructureProfiler profiler = new StructureProfiler(fine, coarse);
        List<StructureProfiler.Profile> profiles = new ArrayList<>();
        Path input = Path.of(positional.get(0));
        if (Files.isDirectory(input)) { // a store: walked, so the model need not fit in the heap
            if (budget < 1) {
                throw new UsageException("--budget must be at least 1");
            }
            Path store = input.toAbsolutePath();
            String id = modelOf(store, modelId);
            DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
            manager.resourceSet().getResourceFactoryRegistry().getExtensionToFactoryMap()
                    .put("ecore", new EcoreResourceFactoryImpl());
            List<EPackage> packages = registerMetamodel(manager.resourceSet(), positional.get(1));
            com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager eviction =
                    new com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager();
            eviction.setResidentBudget(budget);
            manager.installEviction(eviction);
            Map<String, Set<EReference>> resolved = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
                Set<EReference> references = new LinkedHashSet<>();
                for (String label : candidate.getValue()) {
                    references.add(reference(packages, label.trim()));
                }
                resolved.put(candidate.getKey(), references);
            }
            profiles.addAll(profiler.profile(manager, manager.attachModel(id).root(), resolved));
        } else {
            if (modelId != null) {
                throw new UsageException("--model chooses a model in a store; this is a file");
            }
            ResourceSet resources = resourceSet();
            List<EPackage> packages = registerMetamodel(resources, positional.get(1));
            Resource model = resources.getResource(fileUri(positional.get(0)), true);
            for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
                Set<EReference> references = new LinkedHashSet<>();
                for (String label : candidate.getValue()) {
                    references.add(reference(packages, label.trim()));
                }
                List<EObject> roots = List.copyOf(model.getContents());
                profiles.add(profiler.profile(candidate.getKey(), roots, references));
            }
        }
        out.print(WorkbenchReport.text(profiles));
        if (html != null) {
            Files.writeString(html, WorkbenchReport.html(profiles), StandardCharsets.UTF_8);
            out.println("wrote " + html);
        }
        return 0;
    }

    private static int twin(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        List<String> fragments = new ArrayList<>();
        Path target = null;
        double scale = 1;
        long seed = 1;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--out" -> target = Path.of(value(args, ++i, arg));
                case "--scale" -> scale = decimal(value(args, ++i, arg), arg);
                case "--seed" -> seed = number(value(args, ++i, arg), arg);
                case "--fragment" -> fragments.add(value(args, ++i, arg));
                case "--candidate" -> candidate(value(args, ++i, arg), candidates);
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for twin: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("twin needs a model and its metamodel");
        }
        if (target == null) {
            throw new UsageException("twin needs --out <file.xmi>");
        }
        if (!(scale > 0)) {
            throw new UsageException("--scale must be above 0");
        }
        candidates = withFragments(fragments, candidates);
        ResourceSet resources = resourceSet();
        List<EPackage> packages = registerMetamodel(resources, positional.get(1));
        Resource model = resources.getResource(fileUri(positional.get(0)), true);
        ModelStatistics original = ModelStatistics.of(model.getContents());
        List<EObject> roots = new TwinGenerator(original, scale, seed).generate();
        Resource twin = resources.createResource(URI.createFileURI(target.toAbsolutePath().toString()));
        twin.getContents().addAll(roots);
        twin.save(Map.of());
        ModelStatistics synthetic = ModelStatistics.of(roots);
        StructureProfiler profiler = new StructureProfiler();
        List<StructureProfiler.Profile[]> pairs = new ArrayList<>();
        for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
            Set<EReference> references = new LinkedHashSet<>();
            for (String label : candidate.getValue()) {
                references.add(reference(packages, label.trim()));
            }
            pairs.add(new StructureProfiler.Profile[] {
                profiler.profile(candidate.getKey(), List.copyOf(model.getContents()), references),
                profiler.profile(candidate.getKey(), roots, references)});
        }
        out.print(WorkbenchReport.twinText(original, synthetic, scale, seed, pairs));
        out.println("wrote " + target);
        return 0;
    }

    /**
     * Writes a stored model out as one XMI file, every object keeping the ID it has in the store, so that the model
     * can be profiled and benched, and a trace recorded on the store replayed on it.
     */
    private static int export(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        Path target = null;
        String modelId = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--out" -> target = Path.of(value(args, ++i, arg));
                case "--model" -> modelId = value(args, ++i, arg);
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for export: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("export needs a store directory and its metamodel");
        }
        if (target == null) {
            throw new UsageException("export needs --out <model.xmi>");
        }
        Path store = Path.of(positional.get(0)).toAbsolutePath();
        if (!Files.isDirectory(store)) {
            throw new UsageException("not a directory: " + store);
        }
        modelId = modelOf(store, modelId);
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        manager.resourceSet().getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("ecore", new EcoreResourceFactoryImpl());
        registerMetamodel(manager.resourceSet(), positional.get(1));
        EObject root = manager.attachModel(modelId).root();
        ResourceSet plain = resourceSet();
        Resource whole = plain.createResource(URI.createFileURI(target.toAbsolutePath().toString()));
        WorkloadBench.copyWithIds(root, whole); // loads every partition: the whole model is held to write it
        whole.save(Map.of());
        long objects = 0;
        for (var all = whole.getAllContents(); all.hasNext(); all.next()) {
            objects++;
        }
        out.println("wrote " + target + ": model " + modelId + ", " + objects + " objects");
        return 0;
    }

    /** Fits a workload mix to a trace recorded on a store, and prints the bench options that run it. */
    private static int fit(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        String modelId = null;
        int budget = 64;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--model" -> modelId = value(args, ++i, arg);
                case "--budget" -> budget = number(value(args, ++i, arg), arg);
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for fit: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 3) {
            throw new UsageException("fit needs a trace, the store it was recorded on, and the metamodel");
        }
        if (budget < 1) {
            throw new UsageException("--budget must be at least 1");
        }
        Trace trace;
        try {
            trace = Trace.read(Path.of(positional.get(0)));
        } catch (IOException e) {
            throw new UsageException(e.getMessage());
        }
        Path store = Path.of(positional.get(1)).toAbsolutePath();
        if (!Files.isDirectory(store)) {
            throw new UsageException("not a directory: " + store);
        }
        String id = modelOf(store, modelId);
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        manager.resourceSet().getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("ecore", new EcoreResourceFactoryImpl());
        registerMetamodel(manager.resourceSet(), positional.get(2));
        com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager eviction =
                new com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager();
        eviction.setResidentBudget(budget);
        manager.installEviction(eviction);
        Map<String, String> partitionOf = TraceFit.partitionsOf(manager, manager.attachModel(id).root());
        int partitions = (int) partitionOf.values().stream().distinct().count();
        try {
            out.print(TraceFit.fit(trace, partitionOf, partitions).text());
        } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
        }
        return 0;
    }

    /** Simulates a mix on each candidate under each budget, and prints the estimates. */
    private static int simulate(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        List<String> fragments = new ArrayList<>();
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        List<Long> budgets = new ArrayList<>();
        String mixSpec = null;
        double zipf = 0;
        int operations = 10_000;
        long seed = 1;
        Path calibrationCsv = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--fragment" -> fragments.add(value(args, ++i, arg));
                case "--candidate" -> candidate(value(args, ++i, arg), candidates);
                case "--budget" -> budgets.add((long) number(value(args, ++i, arg), arg));
                case "--mix" -> mixSpec = value(args, ++i, arg);
                case "--zipf" -> zipf = decimal(value(args, ++i, arg), arg);
                case "--operations" -> operations = number(value(args, ++i, arg), arg);
                case "--seed" -> seed = number(value(args, ++i, arg), arg);
                case "--calibration" -> calibrationCsv = Path.of(value(args, ++i, arg));
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for simulate: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("simulate needs a model and its metamodel");
        }
        candidates = withFragments(fragments, candidates);
        if (candidates.isEmpty()) {
            throw new UsageException("simulate needs --fragment or --candidate");
        }
        if (budgets.isEmpty()) {
            throw new UsageException("simulate needs at least one --budget, in partitions");
        }
        if (mixSpec == null) {
            throw new UsageException("simulate needs --mix");
        }
        WorkloadMix mix;
        try {
            mix = WorkloadMix.of(mixSpec, zipf, 1, operations);
        } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
        }
        Simulator.Calibration calibration = null;
        if (calibrationCsv != null) {
            try {
                calibration = Simulator.Calibration.fromCsv(calibrationCsv);
            } catch (IllegalArgumentException e) {
                throw new UsageException(calibrationCsv + ": " + e.getMessage());
            }
        }
        ResourceSet resources = resourceSet();
        List<EPackage> packages = registerMetamodel(resources, positional.get(1));
        Resource model = resources.getResource(fileUri(positional.get(0)), true);
        StringBuilder text = new StringBuilder();
        text.append(String.format(java.util.Locale.ROOT, "Mix %s, zipf %.2f, %,d operations, seed %d%n", mix.spec(),
                zipf, operations, seed));
        if (calibration != null) {
            text.append(String.format(java.util.Locale.ROOT,
                    "Calibration: a load costs %.3f ms + %.5f ms an object (%d bench cells)%n",
                    calibration.fixedMs(), calibration.perObjectMs(), calibration.points()));
        }
        text.append(String.format(java.util.Locale.ROOT, "%-16s %8s %10s %10s %14s%s%n", "candidate", "budget",
                "loads", "hit ratio", "objects/load", calibration == null ? "" : "      load ms"));
        for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
            Set<EReference> references = new LinkedHashSet<>();
            for (String label : candidate.getValue()) {
                references.add(reference(packages, label.trim()));
            }
            int[] sizes = StructureProfiler.partitionSizes(List.copyOf(model.getContents()), references);
            for (long budget : budgets) {
                Simulator.Result r = Simulator.simulate(candidate.getKey(), sizes, mix, budget, seed, calibration);
                text.append(String.format(java.util.Locale.ROOT, "%-16s %8d %,10d %9.1f%% %14.1f%s%n",
                        candidate.getKey(), budget, r.loads(), 100 * r.hitRatio(), r.objectsPerLoad(),
                        calibration == null ? "" : String.format(java.util.Locale.ROOT, " %,12.1f", r.loadMs())));
            }
        }
        text.append("Estimates from a cache simulation, to rank candidates by; measure the best few with bench.\n");
        out.print(text);
        return 0;
    }

    /** The model {@code asked} for in the store, or its only model if none was. */
    private static String modelOf(Path store, String asked) throws IOException {
        List<StoreInspection.ModelInfo> models = StoreInspection.inspect(store).models();
        if (asked == null) {
            if (models.size() != 1) {
                throw new UsageException("the store holds " + models.size() + " models; choose one with --model: "
                        + models.stream().map(StoreInspection.ModelInfo::id).toList());
            }
            return models.get(0).id();
        }
        if (models.stream().noneMatch(m -> m.id().equals(asked))) {
            throw new UsageException("the store has no model " + asked);
        }
        return asked;
    }

    private static int bench(List<String> args, PrintStream out) throws IOException {
        List<String> positional = new ArrayList<>();
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        List<String> fragments = new ArrayList<>();
        List<Long> budgets = new ArrayList<>();
        List<Long> byteBudgets = new ArrayList<>();
        List<String> workloads = new ArrayList<>();
        List<String> readClasses = new ArrayList<>();
        int hot = 0;
        boolean navigate = false;
        Path csv = null;
        Path trace = null;
        String mixSpec = null;
        double zipf = 0;
        int session = 1;
        int operations = 500;
        Path work = null;
        int repeats = 3;
        int reads = 200;
        int warmup = 50;
        int updates = 20;
        String heap = "1g";
        long seed = 1;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--work" -> work = Path.of(value(args, ++i, arg));
                case "--fragment" -> fragments.add(value(args, ++i, arg));
                case "--candidate" -> candidate(value(args, ++i, arg), candidates);
                case "--budget" -> budgets.add((long) number(value(args, ++i, arg), arg));
                case "--budget-bytes" -> byteBudgets.add(size(value(args, ++i, arg), arg));
                case "--hot" -> hot = number(value(args, ++i, arg), arg);
                case "--read-class" -> readClasses.add(value(args, ++i, arg));
                case "--read-by" -> {
                    String by = value(args, ++i, arg);
                    if (!by.equals("uri") && !by.equals("navigation")) {
                        throw new UsageException("--read-by takes uri or navigation, got " + by);
                    }
                    navigate = by.equals("navigation");
                }
                case "--csv" -> csv = Path.of(value(args, ++i, arg));
                case "--trace" -> trace = Path.of(value(args, ++i, arg));
                case "--mix" -> mixSpec = value(args, ++i, arg);
                case "--zipf" -> zipf = decimal(value(args, ++i, arg), arg);
                case "--session" -> session = number(value(args, ++i, arg), arg);
                case "--operations" -> operations = number(value(args, ++i, arg), arg);
                case "--workload" -> workloads.add(value(args, ++i, arg));
                case "--repeats" -> repeats = number(value(args, ++i, arg), arg);
                case "--reads" -> reads = number(value(args, ++i, arg), arg);
                case "--warmup" -> warmup = number(value(args, ++i, arg), arg);
                case "--updates" -> updates = number(value(args, ++i, arg), arg);
                case "--heap" -> heap = value(args, ++i, arg);
                case "--seed" -> seed = number(value(args, ++i, arg), arg);
                default -> {
                    if (arg.startsWith("--")) {
                        throw new UsageException("unknown option for bench: " + arg);
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("bench needs a model and its metamodel");
        }
        if (work == null) {
            throw new UsageException("bench needs --work <dir> for the candidates' stores");
        }
        candidates = withFragments(fragments, candidates);
        if (candidates.isEmpty()) {
            throw new UsageException("bench needs --fragment or --candidate");
        }
        if (!budgets.isEmpty() && !byteBudgets.isEmpty()) {
            throw new UsageException("give budgets in partitions (--budget) or in bytes (--budget-bytes), not both");
        }
        if (!heap.matches("[0-9]+[kKmMgG]?")) {
            throw new UsageException("--heap takes a size such as 512m or 2g, got " + heap);
        }
        if (trace != null) {
            try {
                Trace recorded = Trace.read(trace);
                System.err.println("  trace: " + recorded.accesses() + " lookups of " + recorded.distinctObjects()
                        + " objects, " + recorded.saves() + " saves");
            } catch (IOException e) {
                throw new UsageException(e.getMessage());
            }
        }
        ResourceSet resources = resourceSet();
        List<EPackage> packages = registerMetamodel(resources, positional.get(1));
        Resource model = resources.getResource(fileUri(positional.get(0)), true);
        if (model.getContents().size() != 1) {
            throw new UsageException("bench needs a model with one root; this one has " + model.getContents().size());
        }
        Map<String, Set<EReference>> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
            Set<EReference> references = new LinkedHashSet<>();
            for (String label : candidate.getValue()) {
                references.add(reference(packages, label.trim()));
            }
            resolved.put(candidate.getKey(), references);
        }
        WorkloadMix mix = null;
        if (mixSpec != null) {
            try {
                mix = WorkloadMix.of(mixSpec, zipf, session, operations);
            } catch (IllegalArgumentException e) {
                throw new UsageException(e.getMessage());
            }
        }
        List<String> chosenWorkloads = new ArrayList<>(workloads);
        if (chosenWorkloads.isEmpty()) {
            if (trace != null) {
                chosenWorkloads.add(WorkloadBench.REPLAY);
            }
            if (mix != null) {
                chosenWorkloads.add(WorkloadBench.MIX);
            }
            if (chosenWorkloads.isEmpty()) {
                chosenWorkloads.addAll(WorkloadBench.WORKLOADS);
            }
        }
        WorkloadBench.Settings settings;
        try {
            boolean inBytes = !byteBudgets.isEmpty();
            List<Long> chosen = inBytes ? byteBudgets : budgets.isEmpty() ? List.of(0L) : budgets;
            settings = new WorkloadBench.Settings(resolved, chosen, inBytes,
                    chosenWorkloads, repeats, reads, warmup, updates, hot, new LinkedHashSet<>(readClasses), navigate,
                    heap, seed, true, csv == null ? null : csv.toAbsolutePath(),
                    trace == null ? null : trace.toAbsolutePath(), mix);
        } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
        }
        List<WorkloadBench.Cell> cells = WorkloadBench.run(model.getContents().get(0),
                Path.of(positional.get(1)).toAbsolutePath(), work.toAbsolutePath(), settings,
                line -> System.err.println("  done: " + line));
        out.print(WorkbenchReport.benchText(cells, repeats));
        return 0;
    }

    /** Loads a metamodel and registers its packages, nested ones included, in the resource set. */
    static List<EPackage> registerMetamodel(ResourceSet resources, String path) {
        Resource ecore = resources.getResource(fileUri(path), true);
        List<EPackage> packages = new ArrayList<>();
        ecore.getAllContents().forEachRemaining(o -> {
            if (o instanceof EPackage p) {
                packages.add(p);
                resources.getPackageRegistry().put(p.getNsURI(), p);
            }
        });
        if (packages.isEmpty()) {
            throw new UsageException("no packages in " + path);
        }
        return packages;
    }

    /** Finds {@code Class.reference} in the given packages; the reference must be a containment. */
    static EReference reference(List<EPackage> packages, String label) {
        int dot = label.lastIndexOf('.');
        if (dot <= 0 || dot == label.length() - 1) {
            throw new UsageException("expected Class.reference, got " + label);
        }
        String className = label.substring(0, dot);
        String featureName = label.substring(dot + 1);
        for (EPackage p : packages) {
            EClassifier classifier = p.getEClassifier(className);
            if (classifier instanceof EClass eClass) {
                EStructuralFeature feature = eClass.getEStructuralFeature(featureName);
                if (feature instanceof EReference reference) {
                    if (!reference.isContainment()) {
                        throw new UsageException(label + " is not a containment reference");
                    }
                    return reference;
                }
                throw new UsageException(className + " has no reference " + featureName);
            }
        }
        throw new UsageException("no class " + className + " in the metamodel");
    }

    private static ResourceSet resourceSet() {
        ResourceSet resources = new ResourceSetImpl();
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put(Resource.Factory.Registry.DEFAULT_EXTENSION, new XMIResourceFactoryImpl());
        deferIdReferences(resources);
        return resources;
    }

    /**
     * Resolves references by XMI ID once the whole file is read. Otherwise each reference to an object not yet read
     * makes EMF search the whole resource for its ID, which makes loading a model of a million objects take hours.
     *
     * @param resources the resource set whose loads to set up
     */
    static void deferIdReferences(ResourceSet resources) {
        resources.getLoadOptions().put(org.eclipse.emf.ecore.xmi.XMLResource.OPTION_DEFER_IDREF_RESOLUTION,
                Boolean.TRUE);
    }

    private static void candidate(String spec, Map<String, List<String>> candidates) {
        int eq = spec.indexOf('=');
        if (eq <= 0 || eq == spec.length() - 1) {
            throw new UsageException("--candidate takes name=Class.ref,Class.ref, got " + spec);
        }
        candidates.put(spec.substring(0, eq), List.of(spec.substring(eq + 1).split(",")));
    }

    /** The {@code --fragment} options as a first candidate named {@code given}, then the named candidates. */
    private static Map<String, List<String>> withFragments(List<String> fragments,
            Map<String, List<String>> candidates) {
        if (fragments.isEmpty()) {
            return candidates;
        }
        Map<String, List<String>> all = new LinkedHashMap<>();
        all.put("given", fragments);
        all.putAll(candidates);
        return all;
    }

    /** A size in bytes, with an optional k, m or g (powers of 1,024). */
    private static long size(String value, String option) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9]+)([kKmMgG]?)").matcher(value);
        if (!m.matches()) {
            throw new UsageException(option + " takes a size such as 512k or 2m, got " + value);
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2).toLowerCase(java.util.Locale.ROOT)) {
            case "k" -> n * 1024;
            case "m" -> n * 1024 * 1024;
            case "g" -> n * 1024 * 1024 * 1024;
            default -> n;
        };
    }

    private static double decimal(String value, String option) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new UsageException(option + " takes a number, got " + value);
        }
    }

    private static URI fileUri(String path) {
        Path file = Path.of(path).toAbsolutePath();
        if (!Files.isRegularFile(file)) {
            throw new UsageException("not a file: " + path);
        }
        return URI.createFileURI(file.toString());
    }

    private static List<String> rest(String[] args) {
        return List.of(args).subList(1, args.length);
    }

    private static String value(List<String> args, int i, String option) {
        if (i >= args.size()) {
            throw new UsageException(option + " needs a value");
        }
        return args.get(i);
    }

    private static int number(String value, String option) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UsageException(option + " takes a whole number, got " + value);
        }
    }

    /** A mistake in the command line, reported with the usage. */
    static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }
}
