// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.examples.tutorial;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import org.eclipse.emf.common.util.Diagnostic;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.Diagnostician;
import org.eclipse.emf.ecore.util.EcoreUtil;

import com.humanfactor.emf.partitioning.coordination.LeaseLockService;
import com.humanfactor.emf.partitioning.coordination.LockUnavailableException;
import com.humanfactor.emf.partitioning.coordination.ObjectStoreLeaseLockService;
import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.Partition;
import com.humanfactor.emf.partitioning.core.PartitionWalk;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.eviction.DirtyPolicy;
import com.humanfactor.emf.partitioning.eviction.EvictionEstimators;
import com.humanfactor.emf.partitioning.eviction.FairEvictionManager;
import com.humanfactor.emf.partitioning.eviction.WeightedEvictionManager;
import com.humanfactor.emf.partitioning.examples.extlib.Book;
import com.humanfactor.emf.partitioning.examples.extlib.ExtlibPackage;
import com.humanfactor.emf.partitioning.examples.extlib.Library;
import com.humanfactor.emf.partitioning.granularity.DefaultGranularityController;
import com.humanfactor.emf.partitioning.granularity.PartitionMetrics;
import com.humanfactor.emf.partitioning.granularity.RepartitionAction;
import com.humanfactor.emf.partitioning.observability.JmxMetrics;
import com.humanfactor.emf.partitioning.observability.PartitioningMetrics;
import com.humanfactor.emf.partitioning.store.HttpS3Api;
import com.humanfactor.emf.partitioning.store.ManifestCommit;
import com.humanfactor.emf.partitioning.store.PartitionStore;
import com.humanfactor.emf.partitioning.store.S3Api;
import com.humanfactor.emf.partitioning.store.S3ManifestCommit;
import com.humanfactor.emf.partitioning.store.S3PartitionStore;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;

/**
 * The configuration guide's examples ({@code docs/configuration-guide.md}), each a tested method
 * (see {@code ConfigurationGuideExamplesTest}) driven against the generated extended-library model.
 * The guide's code blocks are generated from the regions marked {@code // snippet:} below
 * (tools/mkdocs/snippets.py), so the guide shows code that compiles and runs. The configuration
 * values (budgets, thresholds) are the guide's own.
 */
public final class ConfigurationGuideExamples {

    private ConfigurationGuideExamples() {
    }

    // --- §1.1 Turn on automatic eviction -------------------------------------------------------

    /**
     * @param partitions        partitions in the model
     * @param residentAfterVisit partitions resident after visiting every branch
     * @param rootEstimateBytes the byte estimator's figure for the root partition
     */
    public record BoundedMemory(int partitions, long residentAfterVisit, long rootEstimateBytes) {
    }

    /** A byte-budgeted eviction manager, installed so the manager bounds memory on every load. */
    public static BoundedMemory boundedMemory(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        // snippet:start eviction
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);   // … register packages, setStrategy …

        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setSizeEstimator(EvictionEstimators.heapBytes(6.0)); // bytes, calibrated (see 1.3)
        eviction.setResidentBudget(700 * 1024 * 1024);                // 700 MiB high-water
        eviction.setLowWaterMark(500 * 1024 * 1024);                  // free down to 500 MiB
        eviction.setDirtyPolicy(DirtyPolicy.SAVE_THEN_EVICT);         // always able to reclaim
        manager.installEviction(eviction);
        // snippet:end eviction

        Partition root = manager.partition(monolith(manager, base, "library.xmi", 6, 4));
        visitAllBranches(root);
        long rootBytes = EvictionEstimators.heapBytes(6.0).applyAsLong(root);
        return new BoundedMemory(manager.partitions().size(), resident(manager), rootBytes);
    }

    // --- §1.7 Run whole-model passes in a suspension scope ----------------------------------------

    /**
     * @param partitions      partitions in the model
     * @param residentDuring  partitions resident inside the scope, after the pass
     * @param residentAfter   partitions resident once the scope is closed
     * @param problems        the validation's diagnostics under the budget, in the scope
     * @param problemsUnbounded the same validation's diagnostics with no budget at all
     */
    public record WholeModelPass(int partitions, long residentDuring, long residentAfter, int problems,
                                 int problemsUnbounded) {
    }

    /** Validate a model whose budget is smaller than the model, with eviction suspended for the pass. */
    public static WholeModelPass wholeModelPass(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager builder = new DefaultPartitionManager(base);
        register(builder);
        String modelId = builder.partition(monolith(builder, base, "library.xmi", 6, 4)).id();
        builder.save();

        DefaultPartitionManager unbounded = new DefaultPartitionManager(base);
        register(unbounded);
        EObject everything = unbounded.attachModel(modelId).root();
        EcoreUtil.resolveAll(everything);
        int problemsUnbounded = Diagnostician.INSTANCE.validate(everything).getChildren().size();

        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(2); // the root and one branch, of 7 partitions
        manager.installEviction(eviction);
        EObject root = manager.attachModel(modelId).root();
        long residentDuring;
        // snippet:start whole-model-pass
        Diagnostic diagnostic;
        try (DefaultEvictionManager.Suspension whole = eviction.suspend()) { // no eviction until closed
            EcoreUtil.resolveAll(root);  // the default Diagnostician walks without resolving
            diagnostic = Diagnostician.INSTANCE.validate(root);
            residentDuring = resident(manager); // snippet:hide
        }                                // closing it evicts back within the budget
        // snippet:end whole-model-pass
        return new WholeModelPass(manager.partitions().size(), residentDuring, resident(manager),
                diagnostic.getChildren().size(), problemsUnbounded);
    }

    // --- §1.8 Walk the model with the manager's walk ----------------------------------------------

    /**
     * @param partitions     partitions in the model
     * @param objects        objects the walk visited
     * @param expected       objects {@code eAllContents()} visits with no budget at all
     * @param proxies        objects visited that were proxies of an evicted partition
     * @param peakResident   the most partitions resident at once during the walk
     * @param residentAfter  partitions resident once the walk is done
     */
    public record BoundedWalk(int partitions, int objects, int expected, int proxies, long peakResident,
                              long residentAfter) {
    }

    /** Walk a model whose budget is smaller than the model, letting each partition go behind the walk. */
    public static BoundedWalk boundedWalk(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager builder = new DefaultPartitionManager(base);
        register(builder);
        String modelId = builder.partition(monolith(builder, base, "library.xmi", 6, 4)).id();
        builder.save();

        DefaultPartitionManager unbounded = new DefaultPartitionManager(base);
        register(unbounded);
        int expected = 0;
        for (var all = unbounded.attachModel(modelId).root().eAllContents(); all.hasNext(); all.next()) {
            expected++;
        }

        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(2); // the root and one branch, of 7 partitions
        manager.installEviction(eviction);
        EObject root = manager.attachModel(modelId).root();
        int proxies = 0;
        long peak = 0;
        // snippet:start bounded-walk
        int objects = 0;
        try (PartitionWalk walk = manager.walk(root)) {
            while (walk.hasNext()) {
                EObject object = walk.next(); // loaded when the walk reaches it, let go when it leaves
                objects++;
                proxies += object.eIsProxy() ? 1 : 0; // snippet:hide
                peak = Math.max(peak, resident(manager)); // snippet:hide
            }
        }
        // snippet:end bounded-walk
        return new BoundedWalk(manager.partitions().size(), objects, expected, proxies, peak, resident(manager));
    }

    // --- §6 Run-time metrics and JMX -------------------------------------------------------------

    /**
     * @param loads          partitions the walk loaded
     * @param objectsPerLoad objects each of those loads brought in, on average
     * @param evictions      partitions evicted while it walked
     * @param beanLoads      the loads the JMX bean reported, read through the platform MBean server
     * @param unregistered   closing the registration removed the bean
     */
    public record RuntimeMetrics(long loads, double objectsPerLoad, long evictions, long beanLoads,
                                 boolean unregistered) {
    }

    /** Measure what a walk under a budget made Tessera do, and export the counters as a JMX bean. */
    public static RuntimeMetrics runtimeMetrics(Path dir) throws Exception {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager builder = new DefaultPartitionManager(base);
        register(builder);
        String modelId = builder.partition(monolith(builder, base, "library.xmi", 6, 4)).id();
        builder.save();
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(2);
        manager.installEviction(eviction);
        EObject root = manager.attachModel(modelId).root();
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        ObjectName name;
        long beanLoads;
        PartitioningMetrics walked;
        // snippet:start metrics
        try (JmxMetrics.Registration jmx = JmxMetrics.register(manager::metrics, "library")) {
            // monitoring now reads com.humanfactor.emf.partitioning:type=PartitionManager,name="library"
            name = jmx.name(); // snippet:hide
            PartitioningMetrics before = manager.metrics(); // counters only: cheap enough to poll
            try (PartitionWalk walk = manager.walk(root)) {
                walk.forEachRemaining(object -> { });
            }
            PartitioningMetrics during = manager.metrics().minus(before); // what the walk made Tessera do
            walked = during; // snippet:hide
            beanLoads = (Long) server.getAttribute(name, "Loads"); // snippet:hide
        }
        // snippet:end metrics
        return new RuntimeMetrics(walked.loads(), walked.meanObjectsPerLoad(), walked.evictions(), beanLoads,
                !server.isRegistered(name));
    }

    // --- §1.5 Holds: references kept across evictions ---------------------------------------------

    /**
     * @param liveWhileHeld  the held book was still a loaded object after every branch was read and an
     *                       eviction pass ran
     * @param sameObject     navigation returned the held object itself
     * @param staleAfter     once the hold was closed, the same reads and pass turned the reference into a proxy
     */
    public record HeldReference(boolean liveWhileHeld, boolean sameObject, boolean staleAfter) {
    }

    /** Keep a reference live across evictions under a budget of the root and one branch. */
    public static HeldReference heldReference(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager builder = new DefaultPartitionManager(base);
        register(builder);
        String modelId = builder.partition(monolith(builder, base, "library.xmi", 6, 4)).id();
        builder.save();

        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        DefaultEvictionManager eviction = new DefaultEvictionManager();
        eviction.setResidentBudget(2);
        manager.installEviction(eviction);
        Library root = (Library) manager.attachModel(modelId).root();
        boolean live;
        boolean same;
        // snippet:start hold
        Book book = root.getBranches().get(0).getBooks().get(0);
        try (DefaultEvictionManager.Hold held = manager.hold(book)) { // its partition stays resident
            readEveryBranch(root);   // … loads that evict other partitions …
            eviction.onMemoryPressure(); // snippet:hide
            live = !book.eIsProxy(); // snippet:hide
            same = book == root.getBranches().get(0).getBooks().get(0); // snippet:hide
            book.setTitle("Second edition"); // book is still the live object, not a stale proxy
        }
        // snippet:end hold
        manager.save(); // the edit, made outside an operation, keeps its partition loaded until a save (2.0)
        readEveryBranch(root);
        eviction.onMemoryPressure();
        return new HeldReference(live, same, book.eIsProxy());
    }

    // --- §2 Choosing partition granularity -----------------------------------------------------

    /** @param partitions partitions created; {@code expected} = root + one per branch + one per book */
    public record Boundaries(int partitions, int expected) {
    }

    /** Two fragmenting containments: every branch, and every book within it, gets a partition. */
    public static Boundaries twoLevelBoundaries(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        ExtlibPackage pkg = ExtlibPackage.eINSTANCE;
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.resourceSet().getPackageRegistry().put(pkg.getNsURI(), pkg);
        // snippet:start boundaries
        manager.setStrategy(PartitioningStrategy.newBuilder()
                .fragmentOn(pkg.getLibrary_Branches())
                .fragmentOn(pkg.getLibrary_Books())
                .build());
        // snippet:end boundaries
        int branches = 3;
        int booksPerBranch = 2;
        manager.partition(monolith(manager, base, "library.xmi", branches, booksPerBranch));
        return new Boundaries(manager.partitions().size(), 1 + branches + branches * booksPerBranch);
    }

    // --- §2.1 Runtime repartitioning, driven by the granularity controller -----------------------

    /** @param action what the controller decided; partitions before and after it was applied */
    public record Controlled(RepartitionAction action, int partitionsBefore, int partitionsAfter) {
    }

    /**
     * The controller turns live metrics into split/merge decisions. Here one tick reports a branch
     * partition of 3 MiB with low cohesion: above the split threshold and separable, so it splits.
     */
    public static Controlled granularityController(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        Partition root = manager.partition(monolith(manager, base, "library.xmi", 3, 4));
        Partition p = manager.partitionOf(((Library) root.root()).getBranches().get(0));
        // One tick's measurements of p: objects, bytes, contention, hotness, cohesion.
        PartitionMetrics metrics = new PartitionMetrics(500, 3L * 1024 * 1024, 0.0, 1.0, 0.2);
        int before = manager.partitions().size();

        // snippet:start controller
        DefaultGranularityController g = new DefaultGranularityController(manager);
        g.setSplitThreshold(2 * 1024 * 1024);   // bytes; split above this…
        g.setMergeThreshold(64 * 1024);         // …merge below this (dead band prevents thrash)
        g.setCohesionCeiling(0.6);              // only split a *separable* partition (§14.4)
        g.setCooldownTicks(3);                  // per-partition anti-thrash cooldown
        g.setEnabled(true);
        // then, per metrics tick:
        g.observe(p, metrics);
        RepartitionAction action = g.evaluate(p);   // SPLIT, MERGE or NONE
        g.apply(p, action);
        // snippet:end controller

        return new Controlled(action, before, manager.partitions().size());
    }

    // --- §3 Eviction policies ------------------------------------------------------------------

    /** Resident partitions of the cold and the hot model after both were used, and the floor. */
    public record Fairness(long coldResident, long hotResident, long floor) {
    }

    /**
     * Two models share one manager and a small budget. The cold model is used first, then the hot
     * one; plain LRU would evict the cold model down to its root, the floor keeps it two partitions.
     */
    public static Fairness fairEviction(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        Partition cold = manager.partition(monolith(manager, base, "cold.xmi", 4, 2));
        Partition hot = manager.partition(monolith(manager, base, "hot.xmi", 4, 2));

        // snippet:start fair
        FairEvictionManager e = new FairEvictionManager(Partition::modelId);
        e.setMinResidentPerGroup(2);
        // snippet:end fair
        e.setResidentBudget(5);
        manager.installEviction(e);

        visitAllBranches(cold);   // the cold model is used first…
        visitAllBranches(hot);    // …then the hot one takes over the budget
        return new Fairness(residentOf(manager, cold.modelId()), residentOf(manager, hot.modelId()), 2);
    }

    /** @param partitions partitions of both models; resident after visiting both */
    public record Weighted(int partitions, long resident) {
    }

    /** Per-model weights sharing one byte budget: model A keeps three times model B's share. */
    public static Weighted weightedEviction(Path dir) {
        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        register(manager);
        Partition modelA = manager.partition(monolith(manager, base, "a.xmi", 3, 2));
        Partition modelB = manager.partition(monolith(manager, base, "b.xmi", 3, 2));
        String rootIdA = modelA.id();
        String rootIdB = modelB.id();

        // snippet:start weighted
        Map<String, Double> weight = Map.of(rootIdA, 3.0, rootIdB, 1.0);
        WeightedEvictionManager e = new WeightedEvictionManager(
                Partition::modelId, g -> weight.getOrDefault(g, 1.0));
        e.setSizeEstimator(EvictionEstimators.heapBytes(6.0));
        e.setResidentBudget(700 * 1024 * 1024);
        // snippet:end weighted
        manager.installEviction(e);

        visitAllBranches(modelA);
        visitAllBranches(modelB);
        return new Weighted(manager.partitions().size(), resident(manager));
    }

    // --- §7.1 Object store (S3) ----------------------------------------------------------------

    /**
     * @param committed            partition names the manifest published, as a new reader sees them
     * @param partitions           partitions the manager wrote to the bucket
     * @param authorReadBackFromS3 a cross-partition author, resolved by a fresh manager from S3
     */
    public record ObjectStore(Set<String> committed, int partitions, String authorReadBackFromS3) {
    }

    /**
     * The dependency-free S3 client over HTTP, an atomic multi-partition commit through the
     * manifest, and a manager that saves its partitions to the bucket and reads them back.
     *
     * @param endpoint the S3 endpoint, e.g. {@code https://s3.us-east-1.amazonaws.com}
     */
    public static ObjectStore objectStore(String endpoint) {
        URI partitionA = URI.createURI("s3://my-bucket/models/library/a.xmi");
        URI partitionB = URI.createURI("s3://my-bucket/models/library/b.xmi");
        byte[] contentA = "<a/>".getBytes(StandardCharsets.UTF_8);
        byte[] contentB = "<b/>".getBytes(StandardCharsets.UTF_8);

        // snippet:start s3-client
        S3Api s3 = new HttpS3Api(
                endpoint,                                // e.g. https://s3.us-east-1.amazonaws.com
                "my-bucket", "us-east-1",
                System.getenv("AWS_ACCESS_KEY_ID"),      // null ⇒ anonymous endpoint
                System.getenv("AWS_SECRET_ACCESS_KEY"));
        PartitionStore store = new S3PartitionStore(s3);
        ManifestCommit commit = new S3ManifestCommit(s3, "models/library");
        commit.stage(partitionA, contentA);              // staged: not yet visible to readers
        commit.stage(partitionB, contentB);
        commit.commit();                                 // one If-Match PUT of the manifest publishes both
        // snippet:end s3-client
        Set<String> committed = new S3ManifestCommit(s3, "models/library").enumeratePartitions();

        // snippet:start s3-manager
        URI base = URI.createURI("s3://my-bucket/models/library");
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.installStore(store);                     // route s3:// I/O to the store
        register(manager);                               // … register packages, setStrategy …
        Resource monolith = monolith(manager, base, "library.xmi", 4, 3);   // snippet:hide
        Partition root = manager.partition(monolith);    // partitions save to and load from S3
        // snippet:end s3-manager

        // A fresh manager over the same bucket re-attaches the model from S3 alone.
        DefaultPartitionManager reader = new DefaultPartitionManager(base);
        reader.installStore(new S3PartitionStore(s3));
        register(reader);
        Library system = (Library) reader.attachModel(root.id()).root();
        Book book = system.getBranches().get(1).getBooks().get(system.getBranches().get(1).getBooks().size() - 1);
        return new ObjectStore(committed, manager.partitions().size(), book.getAuthor().getName());
    }

    /**
     * @param lockedOutWhileHeld  another host could not take the lease while this one held it
     * @param acquiredAfterRelease another host could take it once released
     * @param savedName           the edit made under the lease, read back after it
     */
    public record Leased(boolean lockedOutWhileHeld, boolean acquiredAfterRelease, String savedName) {
    }

    /** A fleet-exclusive lease on one partition, held on the object store itself. */
    public static Leased pessimisticLease(S3Api s3) {
        URI base = URI.createURI("s3://library/leased");
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.installStore(new S3PartitionStore(s3));
        register(manager);
        Partition root = manager.partition(monolith(manager, base, "library.xmi", 3, 2));
        Library branch = ((Library) root.root()).getBranches().get(0);
        String partitionId = manager.partitionOf(branch).id();
        String hostId = "host-a";
        LeaseLockService otherHost = new ObjectStoreLeaseLockService(s3, "locks", "host-b");
        boolean lockedOutWhileHeld;

        // snippet:start lease
        manager.installLockService(new ObjectStoreLeaseLockService(s3, "locks", hostId));
        try (var lease = manager.lockPartition(partitionId, Duration.ofSeconds(30), Duration.ofSeconds(5))) {
            // load, edit, save — no other host holds this partition; renew for long edits
            branch.setName("Edited under lease");
            manager.save();
            lockedOutWhileHeld = !canAcquire(otherHost, partitionId);   // snippet:hide
        }
        // snippet:end lease

        boolean acquiredAfterRelease = canAcquire(otherHost, partitionId);
        return new Leased(lockedOutWhileHeld, acquiredAfterRelease, branch.getName());
    }

    // --- helpers ---------------------------------------------------------------------------------

    private static void register(DefaultPartitionManager manager) {
        manager.resourceSet().getPackageRegistry().put(ExtlibPackage.eNS_URI, ExtlibPackage.eINSTANCE);
        manager.setStrategy(PartitioningStrategy.newBuilder()
                .fragmentOn(ExtlibPackage.eINSTANCE.getLibrary_Branches())
                .build());
    }

    private static Resource monolith(DefaultPartitionManager manager, URI base, String name,
                                     int branches, int booksPerBranch) {
        Resource monolith = manager.resourceSet().createResource(base.appendSegment(name));
        monolith.getContents().add(SampleLibrary.build(branches, booksPerBranch));
        return monolith;
    }

    private static void readEveryBranch(Library root) {
        for (Library branch : root.getBranches()) {
            branch.getBooks().size(); // resolve → load
        }
    }

    private static void visitAllBranches(Partition modelRoot) {
        for (Library branch : ((Library) modelRoot.root()).getBranches()) {
            branch.getName(); // resolve → load
        }
    }

    private static long resident(DefaultPartitionManager manager) {
        return manager.partitions().stream().filter(Partition::isLoaded).count();
    }

    private static long residentOf(DefaultPartitionManager manager, String modelId) {
        return manager.partitions().stream()
                .filter(p -> p.isLoaded() && p.modelId().equals(modelId)).count();
    }

    private static boolean canAcquire(LeaseLockService host, String partitionId) {
        try (var lease = host.acquire(partitionId, Duration.ofSeconds(30), Duration.ZERO)) {
            return true;
        } catch (LockUnavailableException taken) {
            return false;
        }
    }
}
