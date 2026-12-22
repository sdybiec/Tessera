// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.io.BufferedReader;
import java.io.FilterOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.stream.Stream;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.URIConverter;
import org.eclipse.emf.ecore.resource.URIHandler;
import org.eclipse.emf.ecore.resource.impl.URIHandlerImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.PartitionWalk;
import com.humanfactor.emf.partitioning.core.Partition;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.eviction.EvictionEstimators;
import com.humanfactor.emf.partitioning.observability.PartitioningMetrics;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;

/**
 * Measures what Tessera's settings do to a workload on a given model: for each candidate set of fragmenting
 * references, the model is partitioned into a store of its own; then, for each eviction budget, each workload is run
 * in a fresh JVM, repeated, after a warm-up, and its latency, heap, save time and bytes written are recorded.
 *
 * <p>The workloads are generic, so they run on any model:
 *
 * <ul>
 *   <li>{@code open}: open the store and load the root, from a cold start;</li>
 *   <li>{@code read}: read random objects, each by its URI, as an application resolving references would;</li>
 *   <li>{@code follow}: read random objects and resolve every cross-reference they hold;</li>
 *   <li>{@code update}: change a string attribute of a random object, then save; repeated;</li>
 *   <li>{@code walk}: visit the whole model with Tessera's evicting walk;</li>
 *   <li>{@code persist}: partition the whole model into a new store, as a first save does.</li>
 * </ul>
 *
 * <p>{@code read} and {@code follow} can be confined to a <em>hot set</em> of partitions, picked once from the seed,
 * and to objects of given classes: each read then picks a hot partition, then one of its objects. Each read runs in
 * an {@code operation()} scope, as an application's unit of work would. The eviction budget counts either
 * partitions or bytes: the on-disk bytes of the loaded partitions other than the root, which stays loaded anyway.
 *
 * <p>The forks load the metamodel from its {@code .ecore} file, so they measure dynamic EMF objects; Tessera's study
 * found generated code within a few percent of them. Heap is measured after two garbage collections, so it is
 * approximate. Results are the median of the repeats with their range; they hold for the machine they ran on.
 *
 * @since 2.3.0
 */
public final class WorkloadBench {

    /** The workloads, in the order they are reported. */
    public static final List<String> WORKLOADS = List.of("open", "read", "follow", "update", "walk", "persist");

    /**
     * The workload that replays a recorded {@link Trace}: not among {@link #WORKLOADS}, the default set, since it
     * needs a trace.
     *
     * @since 2.7.0
     */
    public static final String REPLAY = "replay";

    /**
     * The workload that runs a {@link WorkloadMix}: not among {@link #WORKLOADS}, the default set, since it needs a
     * mix.
     *
     * @since 2.7.0
     */
    public static final String MIX = "mix";

    private static final String PREFIX = "BENCH ";

    /** What to run. */
    public record Settings(Map<String, Set<EReference>> candidates, List<Long> budgets, boolean budgetInBytes,
            List<String> workloads, int repeats, int reads, int warmup, int updates, int hot, Set<String> readClasses,
            boolean navigate, String heap, long seed, boolean forked, Path csv, Path trace, WorkloadMix mix) {

        /** Checks the settings. */
        public Settings {
            if (candidates.isEmpty()) {
                throw new IllegalArgumentException("at least one candidate is needed");
            }
            for (String w : workloads) {
                if (!WORKLOADS.contains(w) && !w.equals(REPLAY) && !w.equals(MIX)) {
                    throw new IllegalArgumentException("unknown workload " + w + "; known: " + WORKLOADS + ", "
                            + REPLAY + " and " + MIX);
                }
            }
            if (workloads.contains(REPLAY) != (trace != null)) {
                throw new IllegalArgumentException(trace == null ? "the replay workload needs a trace"
                        : "a trace is replayed by the replay workload; add it");
            }
            if (workloads.contains(MIX) != (mix != null)) {
                throw new IllegalArgumentException(mix == null ? "the mix workload needs a mix"
                        : "a mix is run by the mix workload; add it");
            }
            if (repeats < 1 || reads < 1 || warmup < 0 || updates < 1 || hot < 0) {
                throw new IllegalArgumentException(
                        "repeats, reads and updates must be at least 1, warm-up and the hot set 0");
            }
            readClasses = Set.copyOf(readClasses);
        }

        /** As the full constructor, with no mix. */
        public Settings(Map<String, Set<EReference>> candidates, List<Long> budgets, boolean budgetInBytes,
                List<String> workloads, int repeats, int reads, int warmup, int updates, int hot,
                Set<String> readClasses, boolean navigate, String heap, long seed, boolean forked, Path csv,
                Path trace) {
            this(candidates, budgets, budgetInBytes, workloads, repeats, reads, warmup, updates, hot, readClasses,
                    navigate, heap, seed, forked, csv, trace, null);
        }

        /** As the full constructor, with no trace to replay and no mix. */
        public Settings(Map<String, Set<EReference>> candidates, List<Long> budgets, boolean budgetInBytes,
                List<String> workloads, int repeats, int reads, int warmup, int updates, int hot,
                Set<String> readClasses, boolean navigate, String heap, long seed, boolean forked, Path csv) {
            this(candidates, budgets, budgetInBytes, workloads, repeats, reads, warmup, updates, hot, readClasses,
                    navigate, heap, seed, forked, csv, null, null);
        }

        /**
         * Settings with the defaults for what a simple run leaves out: a budget in partitions, every object
         * readable, no CSV.
         */
        public Settings(Map<String, Set<EReference>> candidates, List<Long> budgets, List<String> workloads,
                int repeats, int reads, int warmup, int updates, String heap, long seed, boolean forked) {
            this(candidates, budgets, false, workloads, repeats, reads, warmup, updates, 0, Set.of(), false, heap,
                    seed, forked, null, null, null);
        }

        /** A budget as reported: partitions kept loaded, KiB of partition files, or "none". */
        public String budgetLabel(long budget) {
            if (budget <= 0) {
                return "none";
            }
            return budgetInBytes ? budget / 1024 + " KiB" : Long.toString(budget);
        }
    }

    /** One measured cell: a candidate, a budget and a workload, with each metric's values across repeats. */
    public record Cell(String candidate, long budget, String budgetLabel, String workload,
            Map<String, double[]> metrics) {

        /** The median of a metric across the repeats, or NaN. */
        public double median(String metric) {
            double[] values = metrics.get(metric);
            if (values == null || values.length == 0) {
                return Double.NaN;
            }
            double[] sorted = values.clone();
            Arrays.sort(sorted);
            int n = sorted.length;
            return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
        }
    }

    private WorkloadBench() {
    }

    /**
     * Partitions the model for each candidate and runs every workload under every budget.
     *
     * @param model     the model's root, which stays unchanged: each candidate partitions a copy
     * @param metamodel the {@code .ecore} file the forks load the metamodel from
     * @param work      a directory for the candidates' stores; it must be empty or absent
     * @param settings  what to run
     * @param progress  told of each fork as it finishes
     * @return the cells, candidate by candidate, budget by budget, workload by workload
     * @throws IOException if a store cannot be written or a fork fails
     */
    public static List<Cell> run(EObject model, Path metamodel, Path work, Settings settings,
            Consumer<String> progress) throws IOException {
        if (Files.isDirectory(work)) {
            try (Stream<Path> entries = Files.list(work)) {
                if (entries.findAny().isPresent()) {
                    throw new IOException("the work directory is not empty: " + work);
                }
            }
        }
        Files.createDirectories(work);
        if (settings.csv() != null && !Files.exists(settings.csv())) {
            Files.writeString(settings.csv(), "candidate,budget,budget_unit,workload,repeat,metric,value\n",
                    StandardCharsets.UTF_8);
        }
        List<Cell> cells = new ArrayList<>();
        for (Map.Entry<String, Set<EReference>> candidate : settings.candidates().entrySet()) {
            Path store = work.resolve(safe(candidate.getKey()));
            String rootId = prepare(model, candidate.getValue(), store,
                    settings.workloads().contains("persist"));
            for (long budget : settings.budgets()) {
                for (String workload : settings.workloads()) {
                    Map<String, List<Double>> values = new TreeMap<>();
                    for (int r = 0; r < settings.repeats(); r++) {
                        String[] args = {store.toString(), metamodel.toString(), rootId, Long.toString(budget),
                            settings.budgetInBytes() ? "bytes" : "partitions", workload,
                            Integer.toString(settings.reads()), Integer.toString(settings.warmup()),
                            Integer.toString(settings.updates()), Long.toString(settings.seed() + r),
                            Integer.toString(settings.hot()), Long.toString(settings.seed()),
                            settings.readClasses().isEmpty() ? "-" : String.join(",", settings.readClasses()),
                            Integer.toString(r), settings.navigate() ? "navigation" : "uri",
                            settings.trace() == null ? "-" : settings.trace().toString(),
                            settings.mix() == null ? "-" : settings.mix().argument()};
                        Map<String, Double> result = settings.forked() ? fork(args, settings.heap())
                                : measure(args);
                        result.forEach((k, v) -> values.computeIfAbsent(k, x -> new ArrayList<>()).add(v));
                        if (settings.csv() != null) {
                            StringBuilder rows = new StringBuilder();
                            for (Map.Entry<String, Double> e : result.entrySet()) {
                                rows.append(candidate.getKey()).append(',').append(budget).append(',')
                                        .append(settings.budgetInBytes() ? "bytes" : "partitions").append(',')
                                        .append(workload).append(',').append(r + 1).append(',')
                                        .append(e.getKey()).append(',').append(e.getValue()).append('\n');
                            }
                            Files.writeString(settings.csv(), rows, StandardCharsets.UTF_8,
                                    java.nio.file.StandardOpenOption.APPEND);
                        }
                        progress.accept(candidate.getKey() + ", budget " + settings.budgetLabel(budget) + ", "
                                + workload + ", repeat " + (r + 1) + " of " + settings.repeats());
                    }
                    Map<String, double[]> metrics = new LinkedHashMap<>();
                    values.forEach((k, v) -> metrics.put(k, v.stream().mapToDouble(Double::doubleValue).toArray()));
                    cells.add(new Cell(candidate.getKey(), budget, settings.budgetLabel(budget), workload,
                            metrics));
                }
            }
        }
        return cells;
    }

    /** A budget as reported: the number of partitions kept loaded, or "none". */
    public static String budgetLabel(long budget) {
        return budget <= 0 ? "none" : Long.toString(budget);
    }

    private static String safe(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * Partitions a copy of the model into the store and lists, beside it, every object's URI and the objects with a
     * string attribute that {@code update} can change.
     */
    static String prepare(EObject model, Set<EReference> fragmenting, Path store, boolean monolith)
            throws IOException {
        Files.createDirectories(store);
        if (monolith) { // for persist: the model as one file, which a fork partitions into a store of its own
            ResourceSet plain = new org.eclipse.emf.ecore.resource.impl.ResourceSetImpl();
            plain.getResourceFactoryRegistry().getExtensionToFactoryMap()
                    .put("xmi", new org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl());
            Resource whole = plain.createResource(URI.createFileURI(
                    store.resolveSibling(store.getFileName() + ".model.xmi").toString()));
            copyWithIds(model, whole);
            whole.save(Map.of());
        }
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        PartitioningStrategy.Builder strategy = PartitioningStrategy.newBuilder();
        fragmenting.forEach(strategy::fragmentOn);
        manager.setStrategy(strategy.build());
        ResourceSet resources = manager.resourceSet();
        register(resources, model.eClass().getEPackage());
        Resource mono = resources.createResource(URI.createFileURI(store.resolve("model.xmi").toString()));
        copyWithIds(model, mono);
        String rootId = manager.partition(mono).id();
        manager.save();
        List<String> objects = new ArrayList<>();
        List<String> writable = new ArrayList<>();
        EObject root = manager.partitionById(rootId).root();
        Map<EObject, String> paths = paths(root);
        for (Map.Entry<EObject, String> entry : paths.entrySet()) {
            EObject object = entry.getKey();
            String uri = EcoreUtil.getURI(object).toString();
            objects.add(uri + "\t" + manager.partitionOf(object).id() + "\t" + object.eClass().getName() + "\t"
                    + entry.getValue());
            for (EAttribute attribute : object.eClass().getEAllAttributes()) {
                if (attribute.getEAttributeType().getInstanceClass() == String.class && !attribute.isMany()
                        && attribute.isChangeable() && !attribute.isDerived() && !attribute.isTransient()
                        && !attribute.isID()) {
                    writable.add(uri + "\t" + attribute.getName());
                    break;
                }
            }
        }
        Files.write(store.resolveSibling(store.getFileName() + ".objects"), objects, StandardCharsets.UTF_8);
        Files.write(store.resolveSibling(store.getFileName() + ".writable"), writable, StandardCharsets.UTF_8);
        Files.write(store.resolveSibling(store.getFileName() + ".fragmenting"),
                fragmenting.stream().map(StructureProfiler::label).sorted().toList(), StandardCharsets.UTF_8);
        return rootId;
    }

    /**
     * Copies the model into the target resource, its objects keeping the XMI IDs they have in the model's resource,
     * if it has any: a copy without them would make Tessera give every object a new ID while it partitions, a cost
     * the original does not have.
     */
    static EObject copyWithIds(EObject model, Resource target) {
        EcoreUtil.Copier copier = new EcoreUtil.Copier();
        EObject copy = copier.copy(model);
        copier.copyReferences();
        target.getContents().add(copy); // an object's ID is set once it is in the resource, and stays with it there
        if (target instanceof org.eclipse.emf.ecore.xmi.XMLResource copied) {
            for (Map.Entry<EObject, EObject> entry : copier.entrySet()) {
                // Each object's own resource: a model loaded from a partitioned store spans several.
                if (entry.getKey().eResource() instanceof org.eclipse.emf.ecore.xmi.XMLResource source) {
                    String id = source.getID(entry.getKey());
                    if (id != null) {
                        copied.setID(entry.getValue(), id);
                    }
                }
            }
        }
        return copy;
    }

    /**
     * Each object's path from the root through containment, as {@code @feature.index/@feature}, in preorder: the
     * route a navigating read takes, loading each partition on the way as an application walking the model would.
     */
    static Map<EObject, String> paths(EObject root) {
        // Each object is recorded when it is visited, so the map's order is preorder, as eAllContents() walks.
        Map<EObject, String> paths = new LinkedHashMap<>();
        java.util.ArrayDeque<Map.Entry<EObject, String>> stack = new java.util.ArrayDeque<>();
        stack.push(Map.entry(root, ""));
        while (!stack.isEmpty()) {
            Map.Entry<EObject, String> next = stack.pop();
            EObject owner = next.getKey();
            String prefix = next.getValue();
            paths.put(owner, prefix);
            List<Map.Entry<EObject, String>> children = new ArrayList<>();
            for (EReference feature : owner.eClass().getEAllContainments()) {
                if (feature.isDerived() || feature.isTransient()) {
                    continue;
                }
                List<EObject> values = ModelStatistics.values(owner, feature);
                for (int i = 0; i < values.size(); i++) {
                    String segment = "@" + feature.getName() + (feature.isMany() ? "." + i : "");
                    children.add(Map.entry(values.get(i), prefix.isEmpty() ? segment : prefix + "/" + segment));
                }
            }
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(children.get(i));
            }
        }
        return paths;
    }

    private static void register(ResourceSet resources, EPackage pkg) {
        EPackage top = pkg;
        while (top.getESuperPackage() != null) {
            top = top.getESuperPackage();
        }
        top.eAllContents().forEachRemaining(o -> {
            if (o instanceof EPackage p) {
                resources.getPackageRegistry().put(p.getNsURI(), p);
            }
        });
        resources.getPackageRegistry().put(top.getNsURI(), top);
    }

    // ---------------------------------------------------------------- the fork

    /**
     * The entry point of a fork: measures one workload once and prints its metrics, one per line.
     *
     * @param args store, metamodel, root id, budget, budget unit, workload, reads, warm-up, updates, seed, hot set,
     *     hot-set seed, read classes, repeat
     * @throws IOException if the store cannot be read
     */
    public static void main(String[] args) throws IOException {
        measure(args).forEach((k, v) -> System.out.println(PREFIX + k + " " + v));
    }

    static Map<String, Double> measure(String[] args) throws IOException {
        Path store = Path.of(args[0]);
        Path metamodel = Path.of(args[1]);
        String rootId = args[2];
        long budget = Long.parseLong(args[3]);
        boolean bytes = args[4].equals("bytes");
        String workload = args[5];
        int reads = Integer.parseInt(args[6]);
        int warmup = Integer.parseInt(args[7]);
        int updates = Integer.parseInt(args[8]);
        Random random = new Random(Long.parseLong(args[9]));
        int hot = Integer.parseInt(args[10]);
        long hotSeed = Long.parseLong(args[11]);
        Set<String> readClasses = args[12].equals("-") ? Set.of() : Set.of(args[12].split(","));
        int repeat = Integer.parseInt(args[13]);
        boolean navigate = args.length > 14 && args[14].equals("navigation");
        Path trace = args.length > 15 && !args[15].equals("-") ? Path.of(args[15]) : null;
        WorkloadMix mix = args.length > 16 && !args[16].equals("-") ? WorkloadMix.fromArgument(args[16]) : null;
        Map<String, Double> out = new TreeMap<>();
        if (workload.equals("persist")) {
            return persist(store, metamodel, repeat);
        }
        List<String> writable = Files.readAllLines(store.resolveSibling(store.getFileName() + ".writable"));
        List<List<String>> readable = readable(store, readClasses, hot, hotSeed);

        long t0 = System.nanoTime();
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(store.toString()));
        ResourceSet resources = manager.resourceSet();
        CountingHandler counter = CountingHandler.install(resources.getURIConverter());
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("ecore", new org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl());
        Workbench.registerMetamodel(resources, metamodel.toString());
        // Partitions are loaded as the model was: an ID reference is resolved once its file is read, not by a search
        // of the partition for every reference the parser meets before its target, which grows with the partition.
        Workbench.deferIdReferences(resources);
        if (budget > 0) {
            DefaultEvictionManager eviction = new DefaultEvictionManager();
            eviction.setResidentBudget(budget);
            if (bytes) { // the root stays loaded anyway; count the others' files
                ToLongFunction<Partition> onDisk = EvictionEstimators.fileBytes();
                eviction.setSizeEstimator(p -> p.id().equals(rootId) ? 0 : onDisk.applyAsLong(p));
            }
            manager.installEviction(eviction);
        }
        EObject root = manager.attachModel(rootId).root();
        out.put("open ms", ms(System.nanoTime() - t0));
        if (workload.equals("open")) {
            out.put("heap MiB", heapMiB());
            return out;
        }
        if (workload.equals("read") || workload.equals("follow")) {
            boolean follow = workload.equals("follow");
            for (int i = 0; i < warmup; i++) {
                read(manager, resources, root, pick(readable, random), follow, navigate);
            }
            PartitioningMetrics before = manager.metrics();
            double[] latencies = new double[reads];
            long followed = 0;
            for (int i = 0; i < reads; i++) {
                String target = pick(readable, random);
                long start = System.nanoTime();
                followed += read(manager, resources, root, target, follow, navigate);
                latencies[i] = ms(System.nanoTime() - start);
            }
            Arrays.sort(latencies);
            out.put("p50 ms", latencies[(int) Math.ceil(0.50 * reads) - 1]);
            out.put("p95 ms", latencies[(int) Math.ceil(0.95 * reads) - 1]);
            out.put("total ms", Arrays.stream(latencies).sum());
            if (follow) {
                out.put("references followed", (double) followed);
            }
            explain(out, manager.metrics().minus(before));
            out.put("heap MiB", heapMiB());
        } else if (workload.equals("update")) {
            if (writable.isEmpty()) {
                throw new IllegalStateException("the model has no string attribute to update");
            }
            for (int i = 0; i < warmup && i < 5; i++) {
                update(manager, resources, writable.get(random.nextInt(writable.size())), random);
            }
            PartitioningMetrics before = manager.metrics();
            double[] saves = new double[updates];
            double[] written = new double[updates];
            for (int i = 0; i < updates; i++) {
                long writtenBefore = counter.bytes;
                long start = System.nanoTime();
                update(manager, resources, writable.get(random.nextInt(writable.size())), random);
                saves[i] = ms(System.nanoTime() - start);
                written[i] = counter.bytes - writtenBefore;
            }
            Arrays.sort(saves);
            Arrays.sort(written);
            out.put("save p50 ms", saves[(updates - 1) / 2]);
            out.put("save p95 ms", saves[(int) Math.ceil(0.95 * updates) - 1]);
            out.put("bytes written p50", written[(updates - 1) / 2]);
            explain(out, manager.metrics().minus(before));
            out.put("heap MiB", heapMiB());
        } else if (workload.equals(MIX)) {
            mix(manager, resources, store, mix, random, hotSeed, out);
        } else if (workload.equals(REPLAY)) {
            replay(manager, resources, store, Trace.read(trace), out);
        } else if (workload.equals("walk")) {
            PartitioningMetrics before = manager.metrics();
            long start = System.nanoTime();
            long visited = 1;
            try (PartitionWalk walk = manager.walk(root)) {
                while (walk.hasNext()) {
                    walk.next();
                    visited++;
                }
            }
            out.put("walk ms", ms(System.nanoTime() - start));
            out.put("objects visited", (double) visited);
            explain(out, manager.metrics().minus(before));
            out.put("heap MiB", heapMiB());
        }
        return out;
    }

    /**
     * The objects reads may pick, grouped by partition: those of the given classes (all if none), in the hot set of
     * partitions if one is asked for. The hot set is drawn once from its own seed, so every repeat reads the same
     * partitions.
     */
    static List<List<String>> readable(Path store, Set<String> classes, int hot, long hotSeed) throws IOException {
        Map<String, List<String>> byPartition = new LinkedHashMap<>();
        for (String line : Files.readAllLines(store.resolveSibling(store.getFileName() + ".objects"))) {
            String[] fields = line.split("\t");
            if (classes.isEmpty() || classes.contains(fields[2])) {
                byPartition.computeIfAbsent(fields[1], k -> new ArrayList<>())
                        .add(fields[0] + "\t" + (fields.length > 3 ? fields[3] : ""));
            }
        }
        if (byPartition.isEmpty()) {
            throw new IllegalStateException("no object of the classes " + classes + " to read");
        }
        List<List<String>> groups = new ArrayList<>(byPartition.values());
        if (hot == 0) { // every readable object equally likely
            List<String> all = new ArrayList<>();
            groups.forEach(all::addAll);
            return List.of(all);
        }
        java.util.Collections.shuffle(groups, new Random(hotSeed ^ 0x5DEECE66DL));
        return groups.subList(0, Math.min(hot, groups.size()));
    }

    /** A hot partition, then one of its objects, each uniformly. */
    private static String pick(List<List<String>> readable, Random random) {
        List<String> group = readable.get(random.nextInt(readable.size()));
        return group.get(random.nextInt(group.size()));
    }

    /** Partitions the whole model, loaded untimed, into a new store, and times it as a first save. */
    private static Map<String, Double> persist(Path store, Path metamodel, int repeat) throws IOException {
        Path target = store.resolveSibling(store.getFileName() + ".persist-" + repeat);
        DefaultPartitionManager manager = new DefaultPartitionManager(URI.createFileURI(target.toString()));
        ResourceSet resources = manager.resourceSet();
        CountingHandler counter = CountingHandler.install(resources.getURIConverter());
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put("ecore", new org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl());
        Workbench.registerMetamodel(resources, metamodel.toString());
        Workbench.deferIdReferences(resources);
        PartitioningStrategy.Builder strategy = PartitioningStrategy.newBuilder();
        for (String label : Files.readAllLines(store.resolveSibling(store.getFileName() + ".fragmenting"))) {
            strategy.fragmentOn(reference(resources, label));
        }
        manager.setStrategy(strategy.build());
        Resource whole = resources.getResource(URI.createFileURI(
                store.resolveSibling(store.getFileName() + ".model.xmi").toString()), true);
        long readBytes = counter.bytes;
        heapMiB(); // start from a collected heap
        long start = System.nanoTime();
        manager.partition(whole);
        manager.save();
        Map<String, Double> out = new TreeMap<>();
        out.put("persist ms", ms(System.nanoTime() - start));
        out.put("bytes written", (double) (counter.bytes - readBytes));
        delete(target);
        return out;
    }

    private static EReference reference(ResourceSet resources, String label) {
        int dot = label.lastIndexOf('.');
        for (Object value : List.copyOf(resources.getPackageRegistry().values())) {
            if (value instanceof EPackage p
                    && p.getEClassifier(label.substring(0, dot)) instanceof org.eclipse.emf.ecore.EClass c
                    && c.getEStructuralFeature(label.substring(dot + 1)) instanceof EReference r) {
                return r;
            }
        }
        throw new IllegalStateException("no reference " + label + " in the metamodel");
    }

    private static void delete(Path directory) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path p : (Iterable<Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.delete(p);
            }
        }
    }

    /** Reads one object, and with {@code follow} resolves its cross-references; returns how many it resolved. */
    private static long read(DefaultPartitionManager manager, ResourceSet resources, EObject root, String target,
            boolean follow, boolean navigate) {
        int tab = target.indexOf('\t');
        try (DefaultEvictionManager.Operation operation = manager.operation()) {
            EObject object = navigate ? navigate(root, target.substring(tab + 1))
                    : resources.getEObject(URI.createURI(target.substring(0, tab)), true);
            if (object == null) {
                throw new IllegalStateException("not found: " + target);
            }
            return read(object, follow);
        }
    }

    /** Walks from the root along a path from {@link #paths}, resolving each containment proxy on the way. */
    static EObject navigate(EObject root, String path) {
        EObject at = root;
        if (path.isEmpty()) {
            return at;
        }
        for (String segment : path.split("/")) {
            int dot = segment.indexOf('.');
            String name = segment.substring(1, dot < 0 ? segment.length() : dot);
            EReference feature = (EReference) at.eClass().getEStructuralFeature(name);
            Object value = at.eGet(feature);
            at = dot < 0 ? (EObject) value : ((List<?>) value).isEmpty() ? null
                    : (EObject) ((List<?>) value).get(Integer.parseInt(segment.substring(dot + 1)));
        }
        return at;
    }

    private static long read(EObject object, boolean follow) {
        object.eClass();
        if (!follow) {
            return 0;
        }
        long resolved = 0;
        for (EReference reference : object.eClass().getEAllReferences()) {
            if (reference.isContainment() || reference.isContainer() || reference.isDerived()) {
                continue;
            }
            for (EObject target : ModelStatistics.values(object, reference)) {
                if (EcoreUtil.resolve(target, object) != null) {
                    resolved++;
                }
            }
        }
        return resolved;
    }

    private static void update(DefaultPartitionManager manager, ResourceSet resources, String line, Random random) {
        int tab = line.indexOf('\t');
        EObject object = resources.getEObject(URI.createURI(line.substring(0, tab)), true);
        EAttribute attribute = (EAttribute) object.eClass().getEStructuralFeature(line.substring(tab + 1));
        // Unique every time: a repeat picks the same objects, and setting a value a store already holds changes
        // nothing, so there would be nothing to save. The length stays the same, so the bytes written compare.
        object.eSet(attribute, String.format(Locale.ROOT, "u%016x", random.nextLong() ^ System.nanoTime()));
        manager.save();
    }

    /**
     * Counts the bytes Tessera writes, partitions and sidecars alike: every write goes through the resource set's
     * URI converter, so a handler placed first in its list sees all of them. File times would miss writes, because
     * a file system's clock ticks every few milliseconds.
     */
    static final class CountingHandler extends URIHandlerImpl {
        private final URIHandler next;
        volatile long bytes;

        private CountingHandler(URIHandler next) {
            this.next = next;
        }

        static CountingHandler install(URIConverter converter) {
            URI probe = URI.createFileURI(System.getProperty("java.io.tmpdir"));
            URIHandler file = converter.getURIHandlers().stream().filter(h -> h.canHandle(probe)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("no handler for file URIs"));
            CountingHandler counter = new CountingHandler(file);
            converter.getURIHandlers().add(0, counter);
            return counter;
        }

        @Override
        public boolean canHandle(URI uri) {
            return next.canHandle(uri);
        }

        @Override
        public OutputStream createOutputStream(URI uri, Map<?, ?> options) throws IOException {
            return new FilterOutputStream(next.createOutputStream(uri, options)) {
                @Override
                public void write(int b) throws IOException {
                    out.write(b);
                    bytes++;
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    bytes += len;
                }
            };
        }

        @Override
        public InputStream createInputStream(URI uri, Map<?, ?> options) throws IOException {
            return next.createInputStream(uri, options);
        }

        @Override
        public void delete(URI uri, Map<?, ?> options) throws IOException {
            next.delete(uri, options);
        }

        @Override
        public boolean exists(URI uri, Map<?, ?> options) {
            return next.exists(uri, options);
        }

        @Override
        public Map<String, ?> getAttributes(URI uri, Map<?, ?> options) {
            return next.getAttributes(uri, options);
        }

        @Override
        public void setAttributes(URI uri, Map<String, ?> attributes, Map<?, ?> options) throws IOException {
            next.setAttributes(uri, attributes, options);
        }

        @Override
        public Map<String, ?> contentDescription(URI uri, Map<?, ?> options) throws IOException {
            return next.contentDescription(uri, options);
        }
    }

    private static double ms(long nanos) {
        return nanos / 1e6;
    }

    /**
     * Runs {@code mix}: each operation on an object the skew picks, the operations grouped into scopes of the mix's
     * session length, each timed on its own. An operation that cannot apply to the object picked (an update of an
     * object with no string attribute, an add to one with no containment list, a delete with nothing added) is
     * counted as skipped.
     */
    private static void mix(DefaultPartitionManager manager, ResourceSet resources, Path store, WorkloadMix mix,
            Random random, long rankSeed, Map<String, Double> out) throws IOException {
        Map<String, List<String>> byPartition = new LinkedHashMap<>();
        for (String line : Files.readAllLines(store.resolveSibling(store.getFileName() + ".objects"))) {
            String[] fields = line.split("\t");
            byPartition.computeIfAbsent(fields[1], k -> new ArrayList<>()).add(fields[0]);
        }
        List<List<String>> ranked = new ArrayList<>(byPartition.values());
        java.util.Collections.shuffle(ranked, new Random(rankSeed ^ 0x2545F4914F6CDD1DL));
        double[] cumulative = mix.cumulative(ranked.size());
        Map<String, List<Double>> times = new TreeMap<>();
        List<EObject> added = new ArrayList<>();
        long skipped = 0;
        PartitioningMetrics before = manager.metrics();
        long start = System.nanoTime();
        DefaultEvictionManager.Operation scope = manager.operation();
        try {
            for (int i = 0; i < mix.operations(); i++) {
                if (i > 0 && i % mix.session() == 0) {
                    scope.close();
                    scope = manager.operation();
                }
                String op = mix.draw(random);
                int rank = java.util.Arrays.binarySearch(cumulative, random.nextDouble());
                List<String> group = ranked.get(Math.min(rank < 0 ? -rank - 1 : rank, ranked.size() - 1));
                String uri = group.get(random.nextInt(group.size()));
                long t = System.nanoTime();
                boolean done = switch (op) {
                    case "read", "follow" -> {
                        read(resources.getEObject(URI.createURI(uri), true), op.equals("follow"));
                        yield true;
                    }
                    case "update" -> {
                        EObject object = resources.getEObject(URI.createURI(uri), true);
                        EAttribute attribute = stringAttribute(object);
                        if (attribute != null) {
                            object.eSet(attribute, String.format(Locale.ROOT, "u%016x", random.nextLong()));
                        }
                        yield attribute != null;
                    }
                    case "add" -> {
                        EObject created = add(resources.getEObject(URI.createURI(uri), true), random);
                        if (created != null) {
                            added.add(created);
                        }
                        yield created != null;
                    }
                    case "delete" -> {
                        if (added.isEmpty()) {
                            yield false;
                        }
                        EcoreUtil.remove(added.remove(random.nextInt(added.size())));
                        yield true;
                    }
                    case "save" -> {
                        scope.close();
                        manager.save();
                        scope = manager.operation();
                        yield true;
                    }
                    default -> throw new IllegalStateException(op);
                };
                if (done) {
                    times.computeIfAbsent(op, k -> new ArrayList<>()).add(ms(System.nanoTime() - t));
                } else {
                    skipped++;
                }
            }
        } finally {
            scope.close();
        }
        out.put("mix ms", ms(System.nanoTime() - start));
        times.forEach((op, list) -> {
            double[] sorted = list.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            out.put(op + " p50 ms", sorted[(int) Math.ceil(0.50 * sorted.length) - 1]);
            out.put(op + " p95 ms", sorted[(int) Math.ceil(0.95 * sorted.length) - 1]);
            out.put(op + " count", (double) sorted.length);
        });
        out.put("skipped", (double) skipped);
        explain(out, manager.metrics().minus(before));
        out.put("heap MiB", heapMiB());
    }

    /** The first changeable string attribute of {@code object}'s class that is not its ID; {@code null} if none. */
    private static EAttribute stringAttribute(EObject object) {
        for (EAttribute attribute : object.eClass().getEAllAttributes()) {
            if (attribute.getEAttributeType().getInstanceClass() == String.class && !attribute.isMany()
                    && attribute.isChangeable() && !attribute.isDerived() && !attribute.isTransient()
                    && !attribute.isID()) {
                return attribute;
            }
        }
        return null;
    }

    /** A new object in one of {@code owner}'s containment lists of a concrete class, drawn; {@code null} if none. */
    private static EObject add(EObject owner, Random random) {
        List<EReference> lists = new ArrayList<>();
        for (EReference reference : owner.eClass().getEAllContainments()) {
            if (reference.isMany() && reference.isChangeable() && !reference.getEReferenceType().isAbstract()
                    && !reference.getEReferenceType().isInterface()) {
                lists.add(reference);
            }
        }
        if (lists.isEmpty()) {
            return null;
        }
        EReference list = lists.get(random.nextInt(lists.size()));
        EObject created = EcoreUtil.create(list.getEReferenceType());
        EAttribute name = stringAttribute(created);
        if (name != null) {
            created.eSet(name, String.format(Locale.ROOT, "n%016x", random.nextLong()));
        }
        @SuppressWarnings("unchecked")
        List<EObject> values = (List<EObject>) owner.eGet(list);
        values.add(created);
        return created;
    }

    /**
     * Replays {@code trace}: each lookup it recorded, of the same object by its ID, timed one by one, each in an
     * operation of its own as the application's navigation was; and each save. A lookup of an object the store does
     * not have, by that ID, is counted and skipped.
     */
    private static void replay(DefaultPartitionManager manager, ResourceSet resources, Path store, Trace trace,
            Map<String, Double> out) throws IOException {
        Map<String, String> uris = new HashMap<>();
        for (String line : Files.readAllLines(store.resolveSibling(store.getFileName() + ".objects"))) {
            String uri = line.substring(0, line.indexOf('\t'));
            uris.put(URI.createURI(uri).fragment(), uri);
        }
        PartitioningMetrics before = manager.metrics();
        List<Double> lookups = new ArrayList<>();
        long unmatched = 0;
        long saves = 0;
        double saveMs = 0;
        long start = System.nanoTime();
        for (Trace.Event event : trace.events()) {
            if (event.kind() == Trace.ACCESS) {
                String uri = uris.get(event.value());
                if (uri == null) {
                    unmatched++;
                    continue;
                }
                long t = System.nanoTime();
                try (DefaultEvictionManager.Operation operation = manager.operation()) {
                    if (resources.getEObject(URI.createURI(uri), true) == null) {
                        throw new IllegalStateException("not found: " + uri);
                    }
                }
                lookups.add(ms(System.nanoTime() - t));
            } else if (event.kind() == Trace.SAVE) {
                long t = System.nanoTime();
                manager.save();
                saveMs += ms(System.nanoTime() - t);
                saves++;
            }
        }
        out.put("replay ms", ms(System.nanoTime() - start));
        double[] sorted = lookups.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        if (sorted.length > 0) {
            out.put("lookup p50 ms", sorted[(int) Math.ceil(0.50 * sorted.length) - 1]);
            out.put("lookup p95 ms", sorted[(int) Math.ceil(0.95 * sorted.length) - 1]);
        }
        out.put("lookups", (double) sorted.length);
        out.put("lookups unmatched", (double) unmatched);
        out.put("saves", (double) saves);
        out.put("save ms total", saveMs);
        explain(out, manager.metrics().minus(before));
        out.put("heap MiB", heapMiB());
    }

    /**
     * What Tessera did while a workload was measured, from its run-time counters: the loads, how many objects each
     * brought in and how long each took, the evictions, and the sidecar shard reads. They explain a latency.
     */
    private static void explain(Map<String, Double> out, PartitioningMetrics during) {
        out.put("loads", (double) during.loads());
        out.put("objects per load", during.meanObjectsPerLoad());
        out.put("load ms mean", during.meanLoadMillis());
        out.put("evictions", (double) during.evictions());
        out.put("sidecar shard reads", (double) during.sidecarShardReads());
    }

    private static double heapMiB() {
        System.gc();
        System.gc();
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / (1024.0 * 1024);
    }

    // ---------------------------------------------------------------- forking

    private static Map<String, Double> fork(String[] args, String heap) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Xms" + heap);
        command.add("-Xmx" + heap);
        command.add("-cp");
        command.add(classpath());
        command.add(WorkloadBench.class.getName());
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        Map<String, Double> out = new TreeMap<>();
        StringBuilder log = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.startsWith(PREFIX)) {
                    String rest = line.substring(PREFIX.length());
                    int space = rest.lastIndexOf(' ');
                    out.put(rest.substring(0, space), Double.parseDouble(rest.substring(space + 1)));
                } else {
                    log.append(line).append('\n');
                }
            }
        }
        try {
            int status = process.waitFor();
            if (status != 0) {
                throw new IOException("a fork exited with " + status + ":\n" + log);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for a fork", e);
        }
        return out;
    }

    /** This JVM's class path, with the URLs of an enclosing class loader (as under Maven's exec:java). */
    static String classpath() {
        List<String> entries = new ArrayList<>();
        for (ClassLoader loader = WorkloadBench.class.getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    try {
                        entries.add(Path.of(url.toURI()).toString());
                    } catch (Exception e) {
                        // not a file URL; skip it
                    }
                }
            }
        }
        entries.addAll(List.of(System.getProperty("java.class.path").split(java.io.File.pathSeparator)));
        return String.join(java.io.File.pathSeparator, entries.stream().distinct().toList());
    }

    /** A number as a report shows it. */
    static String format(double value) {
        if (Double.isNaN(value)) {
            return "-";
        }
        return Math.abs(value) >= 100 ? String.format(Locale.ROOT, "%.0f", value)
                : String.format(Locale.ROOT, "%.2f", value);
    }
}
