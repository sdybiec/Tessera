// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.eclipse.emf.common.util.Diagnostic;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceImpl;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.Diagnostician;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.InternalEList;
import org.eclipse.emf.ecore.xmi.XMLResource;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;

import com.humanfactor.emf.partitioning.access.ModelAccessStrategy;
import com.humanfactor.emf.partitioning.access.PartitionHolds;
import com.humanfactor.emf.partitioning.access.PlainModelAccessStrategy;
import com.humanfactor.emf.partitioning.concurrency.ConcurrencyController;
import com.humanfactor.emf.partitioning.concurrency.ConflictException;
import com.humanfactor.emf.partitioning.concurrency.DefaultConcurrencyController;
import com.humanfactor.emf.partitioning.coordination.LeaseLockService;
import com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager;
import com.humanfactor.emf.partitioning.eviction.EvictionManager;
import com.humanfactor.emf.partitioning.internal.FeatureMaps;
import com.humanfactor.emf.partitioning.validation.ResolvingDiagnostician;
import com.humanfactor.emf.partitioning.maintenance.DefaultMaintenanceCore;
import com.humanfactor.emf.partitioning.observability.JmxMetrics;
import com.humanfactor.emf.partitioning.observability.PartitionStat;
import com.humanfactor.emf.partitioning.observability.PartitioningMetrics;
import com.humanfactor.emf.partitioning.observability.PartitioningStatistics;
import com.humanfactor.emf.partitioning.store.PartitionStore;
import com.humanfactor.emf.partitioning.store.PartitionStoreUriHandler;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;
import com.humanfactor.emf.partitioning.uri.DefaultPartitionUriProvider;
import com.humanfactor.emf.partitioning.uri.DefaultPartitionUriResolver;
import com.humanfactor.emf.partitioning.uri.PartitionUriProvider;
import com.humanfactor.emf.partitioning.uri.PartitionUriResolver;

/**
 * Default {@link PartitionManager} (spec §3, §5). Owns a {@link ResourceSet}
 * whose XMI resources use UUIDs so cross-partition references and containment
 * proxies serialize as resolvable hrefs (§9.3), and performs the initial
 * partitioning walk (§5).
 *
 * <p>Partition boundaries are realized as EMF cross-document containment: a
 * fragmenting child is moved into its own resource while remaining referenced by
 * its parent (the containment reference is proxy-resolving, so the parent keeps
 * the child and serializes an href — spec §7.2).
 */
public final class DefaultPartitionManager implements PartitionManager {

    final ResourceSet resourceSet;
    final PartitionUriResolver resolver;

    /**
     * Write-side naming of partition resources (spec §9.1, second bullet). Every partition file
     * this manager creates gets its URI from here, and {@link #createPartitionResource} checks the
     * answer against {@link #resolver} — the two are a pair and must agree (ADR 0005), because the
     * read paths ({@link #attachModel}, {@link #resolve}, {@link PartitionPersistence#deleteUnregisteredPartition}) have
     * only an id and so can only go through the resolver.
     */
    private final PartitionUriProvider uriProvider;

    /**
     * The id this manager has just decided for a fragment root that is not yet in its partition
     * resource. {@link #idOf} reads the id back off the XMI resource, and a root being created has
     * not joined one yet, so the default provider's id function reads it from here instead. Written
     * and cleared inside {@link Repartitioner#materializePartition}, which runs under {@link #structuralLock}.
     */
    final Map<EObject, String> decidedIds = new IdentityHashMap<>();

    PartitioningStrategy strategy;

    /** The registry (L6), the containing-partition hints (L9) and the queued deletes (L10): see {@link Bookkeeping}. */
    final Bookkeeping bookkeeping = Bookkeeping.create();

    final DefaultMaintenanceCore maintenanceCore;
    final ModelAccessStrategy access;
    final DefaultConcurrencyController concurrency = new DefaultConcurrencyController();
    private boolean maintenanceStarted;
    /**
     * True while {@link #save()} reconciles and saves: reconcile loads referrers to rewrite their proxies,
     * and an eviction pass on each load could unload one before its rewrite is saved. The budget is
     * enforced once the save is done.
     */
    private boolean evictionDeferred;

    /** Optional (spec §7.3): when installed, the manager drives eviction on every load/access. */
    EvictionManager eviction;
    /** Told when partitions are evicted and reloaded (ADR 0019). */
    private final List<PartitionLifecycleListener> lifecycleListeners = new CopyOnWriteArrayList<>();
    /** Told of each lookup across a partition boundary (PartitionAccessListener). */
    private final List<PartitionAccessListener> accessListeners = new CopyOnWriteArrayList<>();
    /** Per thread: inside {@link #resolve}, whose lookup is the application's whatever the stack shows. */
    private final ThreadLocal<boolean[]> resolving = ThreadLocal.withInitial(() -> new boolean[1]);
    /** How the installed eviction manager tells this manager what a pass evicted: removed when it is replaced. */
    private final Consumer<List<Partition>> evictionForwarder = this::tellEvicted;
    /** Per thread: how deep partition loads are nested, and the reloads to tell when the outermost is done. */
    private final ThreadLocal<int[]> loadDepth = ThreadLocal.withInitial(() -> new int[1]);
    private final ThreadLocal<List<Partition>> reloadsToTell = ThreadLocal.withInitial(ArrayList::new);

    /** Optional (spec §13): when installed, partitions persist through the store with ETag CAS. */
    PartitionStore store;

    /** Optional (spec §13.5-2): cross-host pessimistic lease locks for high-contention sections. */
    private LeaseLockService lockService;

    final ReverseReferenceIndex referenceIndex;
    final PartitionCatalog catalog;
    /** Where each object is stored, as the last save wrote it (design review, section 9, lever 2). */
    final LocationIndex locationIndex;
    final CrossReferenceScanner crossReferences;
    private final Repartitioner repartitioner = new Repartitioner(this);
    final PartitionPersistence persistence = new PartitionPersistence(this);

    /**
     * Serializes structural operations (partitioning, split/merge, save, proxy
     * resolution that may load) and snapshot reads. Both the bookkeeping maps and
     * EMF's {@link ResourceSet} are not thread-safe, so a server hosting many
     * models on many threads must not mutate this manager's structure concurrently
     * (spec §10.1). Per-partition <em>content</em> parallelism is unaffected — it is
     * governed by {@link #concurrency} on already-resident partitions. The lock is
     * reentrant so nested helper calls compose.
     */
    private final ReentrantLock structuralLock = new ReentrantLock();

    /** What a write to a dead copy does (item 5 of docs/research/design-review.md). */
    /** Makes each save crash-consistent (docs/research/proposal-save-journal.md). */
    final SaveJournal journal;
    private volatile StaleWritePolicy staleWritePolicy = StaleWritePolicy.REJECT;

    // Cheap, load-safe statistics counters (spec §12).
    private final LongAdder statResolves = new LongAdder();
    private final LongAdder statResolveMisses = new LongAdder();
    final LongAdder statSaves = new LongAdder();
    private final LongAdder statCreated = new LongAdder();
    final LongAdder statDeleted = new LongAdder();
    final Map<String, LongAdder> statAccess = new ConcurrentHashMap<>();
    private final LongAdder statLoads = new LongAdder();
    private final LongAdder statLoadReadNanos = new LongAdder();
    private final LongAdder statLoadRegisterNanos = new LongAdder();
    private final LongAdder statObjectsLoaded = new LongAdder();
    private final LongAdder statEvictions = new LongAdder();
    /** The store the three sidecars share, which counts their shard reads. */
    private final SidecarStore sidecars;

    /** Uses the plain-EMF access strategy (spec §11) and the default partition layout (§9.1). */
    public DefaultPartitionManager(URI baseUri) {
        this(baseUri, resourceSet -> new PlainModelAccessStrategy());
    }

    /**
     * Uses the default partition layout — {@code {base}/partitions/{rootId}.xmi} (spec §9.1, first
     * bullet).
     *
     * @param accessStrategyFactory builds the transaction-support strategy over the
     *        manager's resource set (§11) — e.g. {@code rs -> new PlainModelAccessStrategy()}
     *        or {@code EmfTransactionModelAccessStrategy::over}
     */
    public DefaultPartitionManager(URI baseUri, Function<ResourceSet, ModelAccessStrategy> accessStrategyFactory) {
        this(baseUri, accessStrategyFactory,
                new DefaultPartitionUriResolver(Objects.requireNonNull(baseUri, "baseUri")),
                DefaultPartitionUriProvider::new);
    }

    /**
     * Installs a custom partition layout (spec §9.1, second bullet): a caller that wants its
     * partition files foldered, extensioned or addressed differently — a prefix-folded
     * {@code partitions/ab/cd/{id}.xmi} to keep directories small, or a remote store's
     * scheme/authority (§13) — supplies the pair that implements it.
     *
     * <p><b>The pair must agree.</b> A partition's file is <em>derived, not stored</em> (ADR 0005):
     * the catalog records {@code partitionId -> modelId} and nothing about where the bytes live, and
     * the read paths ({@link #attachModel}, {@link #resolve}, {@link #deleteModel}) hold only an id,
     * so they can only ask {@code resolver}. A provider that puts a partition anywhere other than
     * {@code resolver.partitionResourceUri(id)} writes a file nothing can load again. That is checked
     * on every partition this manager creates, and an inconsistent pair fails there rather than
     * silently producing an unreadable model — which is why this constructor takes both and not just
     * one.
     *
     * <p>Within that constraint the layout is free in exactly one dimension: the id-to-URI mapping,
     * which both halves must spell the same way. It cannot put two fragment roots in one resource —
     * the proxy URI form of §9.2 names the file after the <em>target</em> fragment root's id, so
     * co-location is not expressible and a provider attempting it is rejected by the same check.
     *
     * @param resolver builds and parses partition and proxy URIs (§9.2); must be a bijection between
     *        fragment-root ids and partition resource URIs
     * @param providerFactory given that resolver and this manager's stable-id function, returns the
     *        write-side naming — {@code DefaultPartitionUriProvider::new} for the resolver's own
     *        layout. The id function is the manager's, not the caller's: it answers with the id the
     *        manager has decided for a root, including one not yet in a resource.
     */
    public DefaultPartitionManager(URI baseUri,
                                   Function<ResourceSet, ModelAccessStrategy> accessStrategyFactory,
                                   PartitionUriResolver resolver,
                                   BiFunction<PartitionUriResolver, Function<EObject, String>,
                                           PartitionUriProvider> providerFactory) {
        this.resourceSet = new ResourceSetImpl() {
            /**
             * A proxy names an object where it was when the proxy was made; nothing rewrites it when the object moves
             * (design review, section 9, lever 2). Resolve it where the object is now.
             */
            @Override
            public EObject getEObject(URI uri, boolean loadOnDemand) {
                PartitionReadException unreported = readFailure.get();
                if (unreported != null && uri != null && unresolvable.contains(uri) && calledByProxyResolution()) {
                    // This proxy could not be resolved earlier in the operation, and EMF may have recorded it for
                    // undo (a change recorder copies a list resolved, to record its old value). Leave it unresolved
                    // until the failure is reported: resolved later in the same transaction, a rollback would
                    // replace the object with the recorded proxy and clear the object's opposite end.
                    throw unreported;
                }
                try {
                    URI current = uri == null || locationIndex == null ? uri : currentLocation(uri);
                    if (!accessListeners.isEmpty() && current != null && current.hasFragment()
                            && (resolving.get()[0] || calledByProxyResolution())) {
                        accessListeners.forEach(listener -> listener.accessed(current));
                    }
                    return super.getEObject(current, loadOnDemand);
                } catch (RuntimeException failed) {
                    // EMF's proxy resolution swallows this and gives back the proxy: a partition or a sidecar shard
                    // could not be read. Report it when the operation closes. Any other caller sees it now.
                    if (uri != null && calledByProxyResolution()) {
                        readFailed(uri.trimFragment(), failed);
                        unresolvable.add(uri);
                    }
                    throw failed;
                }
            }
        };
        // Managed resources call back after load so a partition loaded on demand — by
        // plain EMF proxy resolution, a reload, or re-access after release — is
        // re-registered under management (§10.5), not left unmanaged.
        installUuidXmiFactory(this.resourceSet);
        this.journal = new SaveJournal(this.resourceSet.getURIConverter(), Objects.requireNonNull(baseUri, "baseUri"),
                () -> this.store);
        // An ID reference in a partition is resolved once the partition's file is read. Without this, EMF searches
        // the partition for every reference it meets before its target, a cost that grows with the partition: at
        // 1,000 objects a partition it doubled a read. Only a default: an application can set the option itself.
        this.resourceSet.getLoadOptions().putIfAbsent(XMLResource.OPTION_DEFER_IDREF_RESOLUTION, Boolean.TRUE);
        Objects.requireNonNull(baseUri, "baseUri");
        Objects.requireNonNull(resolver, "resolver");
        // The default layout names files case-safely; keep finding partitions a model written by Tessera 1.1.1 or
        // earlier stores under their raw ids. Asked through the resource set's converter, so it sees any store.
        this.resolver = resolver instanceof DefaultPartitionUriResolver layout
                ? layout.withLegacyFileNames(uri -> this.resourceSet.getURIConverter().exists(uri, null))
                : resolver;
        this.uriProvider = Objects.requireNonNull(
                Objects.requireNonNull(providerFactory, "providerFactory")
                        .apply(this.resolver, this::stableIdOf),
                "providerFactory returned no PartitionUriProvider");
        // Sidecars persist through the ResourceSet's URIConverter, so they live on whatever
        // store backs the model (filesystem or an installed object store, §13.3); lazy loading
        // tolerates the store handler being registered after construction.
        // One store for the three, so one marker of their format (ADR 0017, step 2).
        this.sidecars = SidecarStore.fromSwitch(resourceSet.getURIConverter(), baseUri);
        // Before a journal can be committed, the marker that 2.0 to 2.3 refuse (ADR 0018).
        this.journal.beforeCommit(sidecars::requireJournal);
        this.referenceIndex = new ReverseReferenceIndex(sidecars);
        this.catalog = new PartitionCatalog(sidecars);
        this.locationIndex = new LocationIndex(sidecars);
        this.crossReferences = new CrossReferenceScanner(resourceSet, bookkeeping, resolver, referenceIndex);
        this.maintenanceCore = new DefaultMaintenanceCore(() -> strategy);
        this.access = accessStrategyFactory.apply(this.resourceSet);
        this.access.attach(new StrategyHolds());
        this.access.onCommitBoundary(repartitioner::reconcile);
    }

    /**
     * What a write to a dead copy does: an object of a partition unloaded (evicted, refreshed or released) while the
     * application kept a reference to it. By default ({@link StaleWritePolicy#REJECT}) it throws {@link
     * StaleObjectException}, where EMF would let it change the dead copy and be lost. Applies to partitions unloaded
     * from now on.
     */
    public void setStaleWritePolicy(StaleWritePolicy policy) {
        this.staleWritePolicy = Objects.requireNonNull(policy, "policy");
    }

    /** What a write to a dead copy does, for {@link PartitionResource}. */
    StaleWritePolicy staleWritePolicy() {
        return staleWritePolicy;
    }

    /**
     * Run {@code action}, a partition's load or unload or a walk's resolving of one, out of what an application's
     * transaction records ({@link ModelAccessStrategy#unrecorded}). Before the strategy is made, just run it.
     */
    void unrecorded(Runnable action) {
        if (access == null) {
            action.run();
        } else {
            access.unrecorded(action);
        }
    }

    /** {@link #setSidecarMemoryBudget}: 16 MiB unless the internal switch {@code tessera.sidecarMemoryBudget} says. */
    private volatile long sidecarMemoryBudget = SidecarBudget.fromSwitch();

    /**
     * How much heap, by estimate, the sidecars may keep between operations (ADR 0017, step 3): the partition catalog,
     * the reverse-reference index and the location index, and the maps the two indexes derive from all of their
     * entries. A session that re-homes reads both indexes whole, and at 10⁶ objects that is about 15 MB, and the map
     * from every object to its partition, built when a reference is not where it was, about 93 MB more.
     *
     * <p>As the outermost operation closes, and after a partition is loaded outside any operation, if they hold more
     * than this, the derived maps are dropped, then the least recently used shards that hold none of this session's unsaved changes, until they hold less. What is dropped
     * is read again when it is next needed, from the store, with any other session's writes since: at 10⁶ objects,
     * a re-home after a trim reads each index again, in 75 to 110 ms. The default, 16 MiB, keeps both indexes of a
     * model of about 10⁶ objects whole. {@code 0} keeps only the shards with changes of this session's; {@link
     * Long#MAX_VALUE} keeps everything, as Tessera did before the budget.
     *
     * @param bytes 0 or more
     */
    public void setSidecarMemoryBudget(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("a sidecar memory budget is 0 bytes or more, not " + bytes);
        }
        this.sidecarMemoryBudget = bytes;
    }

    /** {@link #setSidecarMemoryBudget}'s budget, in bytes. */
    public long sidecarMemoryBudget() {
        return sidecarMemoryBudget;
    }

    /** An estimate of the heap the sidecars hold now ({@link #setSidecarMemoryBudget}). */
    public long sidecarMemoryHeld() {
        return locked(() -> SidecarBudget.held(catalog, referenceIndex, locationIndex));
    }

    /**
     * As the outermost operation closes, and after a load outside any operation: the sidecars within their budget,
     * unless a plan is being applied.
     */
    private void trimSidecars() {
        if (!repartitioner.applying()) {
            SidecarBudget.trim(sidecarMemoryBudget, catalog, referenceIndex, locationIndex);
        }
    }

    /**
     * The access strategy's change source, for {@link PartitionResource}'s loads to suspend; {@code null} while the
     * constructor has not made the strategy yet.
     */
    com.humanfactor.emf.partitioning.maintenance.DeltaSource changeSourceOrNull() {
        return access != null ? access.changeSource() : null;
    }

    /** Remember that partition {@code childId}'s root is held by partition {@code parentId} (for its reload's pass). */
    void recordContainingPartition(String childId, String parentId) {
        bookkeeping.recordContainingPartition(childId, parentId);
    }

    /** The transaction-support strategy in use (spec §11); plain-EMF by default. */
    public ModelAccessStrategy accessStrategy() {
        return access;
    }

    /** The concurrency controller (spec §10) — per-partition locks + version stamps. */
    public ConcurrencyController concurrencyController() {
        return concurrency;
    }

    /**
     * Install an {@link EvictionManager} so the manager <b>bounds resident memory
     * automatically</b> (spec §7.3): every partition that is materialized, loaded, or
     * accessed is touched into the eviction manager and, at each admission, eviction
     * runs to bring resident load back within budget. Configure the eviction manager's
     * budget, {@code sizeEstimator} (byte-budget), dirty policy, and any low-water mark
     * or per-model quotas before or after installing. Pass {@code null} to disable.
     *
     * <p>Once installed the manager drives eviction under its structural lock; callers may
     * still {@link EvictionManager#pin}/{@link EvictionManager#unpin} partitions safely.
     * The budget governs the steady-state resident set; the one-time migration of a
     * monolith in {@link #partition} is not itself bounded (the monolith is already in
     * memory), and eviction is reactive, so peak resident load is the budget plus at most
     * the partitions admitted since the last eviction pass.
     */
    public void installEviction(EvictionManager evictionManager) {
        locked(() -> {
            if (this.eviction instanceof DefaultEvictionManager previous) {
                previous.removeEvictionListener(evictionForwarder);
            }
            this.eviction = evictionManager;
            if (evictionManager instanceof DefaultEvictionManager dem) {
                // SAVE_THEN_EVICT saves changed partitions by saving the model, between operations, so eviction
                // writes nothing save() would not: maintenance runs first, and the store's ETag CAS applies
                // (§13.5). A conflict keeps them resident rather than clobbering a concurrent write.
                dem.setSaver(this::saveForEviction);
                // An unload inside an open write transaction of a recording access strategy would be recorded with
                // the application's command, and undone with it: put the pass off until the transaction closes.
                dem.setEvictionGate(() -> !access.hasUndeliveredChanges());
                dem.addEvictionListener(evictionForwarder); // for the lifecycle listeners (ADR 0019)
                if (bookkeeping.evictionMarks() != null) {
                    dem.setMarks(bookkeeping.evictionMarks()); // its pins, holds and scopes in the bookkeeping
                }
            }
            if (evictionManager != null) {
                for (DefaultPartition partition : bookkeeping.all()) {
                    if (partition.isLoaded()) {
                        evictionManager.touch(partition); // account for what is already resident
                    }
                }
                evictionManager.onMemoryPressure();
            }
        });
    }

    /**
     * Delete {@code partition}: its registry, index and catalog entries now, and its stored copy at the next save,
     * after the writes (see {@link PartitionPersistence}).
     */
    void deletePartition(DefaultPartition partition, String mergedInto) {
        persistence.deletePartition(partition, mergedInto);
    }

    /** Judges what is in the model against the removals and moves pending until the next save. */
    ModelMembership membership() {
        return new ModelMembership(bookkeeping, maintenanceCore.pendingRemovals(),
                maintenanceCore.pendingMovesIncludingEvicted());
    }

    /**
     * Back this manager's persistence with a {@link PartitionStore}
     * — e.g. an S3 object store (spec §13.3, §13.7). Registers a store-backed {@code URIHandler}
     * for the base URI's scheme on the {@code ResourceSet}'s {@code URIConverter}, so the
     * unchanged XMI save/load pipeline provisions partition bytes from the store. Call before
     * {@link #partition}. With no store installed, partitions persist to the base URI's scheme
     * directly (the local filesystem for {@code file:} URIs).
     *
     * <p>Partition objects are stored under the base URI, and the reverse-reference index and
     * partition catalog sidecars next to them: they are read and written through the same
     * {@code URIConverter}, so through the store.
     */
    public void installStore(PartitionStore store) {
        Objects.requireNonNull(store, "store");
        locked(() -> {
            this.store = store;
            String scheme = resolver.partitionResourceUri("probe").scheme();
            resourceSet.getURIConverter().getURIHandlers()
                    .add(0, new PartitionStoreUriHandler(scheme, store));
        });
    }

    /**
     * Install a cross-host {@link LeaseLockService}
     * for <b>pessimistic</b> locking (spec §13.5-2), for high-contention partitions where
     * optimistic ETag retries (§13.5) waste work. Bracket an edit with {@link #lockPartition}.
     */
    public void installLockService(LeaseLockService lockService) {
        locked(() -> this.lockService = lockService);
    }

    /**
     * Acquire a cross-host lease lock on a partition before editing it (spec §13.5-2), so no other
     * host may write it while the lease is held. Requires a lock service (see
     * {@link #installLockService}); close the returned lease to release.
     *
     * <pre>
     *   try (var lease = manager.lockPartition(id, Duration.ofSeconds(30), Duration.ofSeconds(5))) {
     *       // edit and save the partition — exclusively across the fleet
     *   }
     * </pre>
     */
    public LeaseLockService.Lease lockPartition(
            String partitionId, Duration ttl, Duration wait) {
        LeaseLockService service = this.lockService;
        if (service == null) {
            throw new IllegalStateException("no lock service installed (call installLockService)");
        }
        return service.acquire(partitionId, ttl, wait);
    }

    /** Track {@code partition} as resident/most-recently-used, if eviction is installed. */
    private void trackResident(DefaultPartition partition) {
        if (eviction != null && partition != null) {
            eviction.touch(partition);
        }
    }

    /**
     * The partition whose list holds {@code partition}'s root as a proxy, if it is resident: the partition a load of
     * {@code partition} was reached from. EMF links a partition loaded through a containment proxy to its container
     * only once the load returns, so the eviction pass of the load cannot see the parent; the hints (L9) remember it.
     * {@code null} if unknown or not resident.
     */
    private DefaultPartition containingPartitionOf(DefaultPartition partition) {
        String parentId = bookkeeping.containingPartitionId(partition.id());
        DefaultPartition parent = parentId == null ? null : bookkeeping.byId(parentId);
        return parent != null && parent != partition && parent.isLoaded() ? parent : null;
    }

    /**
     * Record {@code partition} as the containing partition of every partition whose root its newly loaded contents
     * hold as a proxy. Reads the contents without resolving anything.
     */
    private void recordNestedPartitions(Resource resource, DefaultPartition partition) {
        for (var it = EcoreUtil.getAllProperContents(resource, false); it.hasNext(); ) {
            InternalEObject object = (InternalEObject) it.next();
            if (object.eIsProxy()) {
                it.prune();
                String childId = object.eProxyURI() == null ? null : partitionIdFromUri(object.eProxyURI());
                if (childId != null) {
                    bookkeeping.recordContainingPartition(childId, partition.id());
                }
            }
        }
    }

    /** Bound resident memory after {@code loaded} was loaded, without evicting it inside its own load. */
    private void admit(DefaultPartition loaded) {
        admit(loaded, null);
    }

    /** As {@link #admit(DefaultPartition)}, knowing the partition {@code loaded} was reached from, if any. */
    private void admit(DefaultPartition loaded, DefaultPartition parent) {
        if (eviction instanceof DefaultEvictionManager dem && loaded != null) {
            if (!evictionDeferred) {
                dem.onAdmission(loaded, parent);
            }
        } else {
            enforceMemoryBudget();
        }
    }

    /** Run eviction to bring resident load back within budget, if eviction is installed. */
    private void enforceMemoryBudget() {
        if (eviction != null && !evictionDeferred) {
            eviction.onMemoryPressure();
        }
    }

    /** Whether edits since the last save await reconciliation (spec §6). */
    public boolean hasPendingMaintenance() {
        return locked(() -> maintenanceCore.hasPendingReconciliation());
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code strategy} fragments on a containment whose values a feature map holds
     */
    @Override
    public void setStrategy(PartitioningStrategy strategy) {
        strategy.fragmentingFeatures().forEach(FeatureMaps::refuseSplitOn);
        this.strategy = strategy;
    }

    @Override
    public ResourceSet resourceSet() {
        return resourceSet;
    }

    /** Run {@code body} while holding the structural lock (spec §10.1). */
    private void locked(Runnable body) {
        structuralLock.lock();
        try {
            body.run();
        } finally {
            structuralLock.unlock();
        }
    }

    /** Evaluate {@code body} while holding the structural lock (spec §10.1). */
    private <T> T locked(Supplier<T> body) {
        structuralLock.lock();
        try {
            return body.get();
        } finally {
            structuralLock.unlock();
        }
    }

    @Override
    public Partition partition(Resource monolithic) {
        Objects.requireNonNull(strategy, "strategy not set (call setStrategy first)");
        return locked(() -> {
            DefaultPartition[] holder = new DefaultPartition[1];
            access.write(() -> {
                if (monolithic.getContents().isEmpty()) {
                    throw new IllegalArgumentException("monolithic resource has no root object");
                }
                EObject root = monolithic.getContents().get(0);
                holder[0] = repartitioner.materializePartition(root, repartitioner.captureIds(root), null); // new model
                persistence.saveAll();
                resourceSet.getResources().remove(monolithic); // drop the now-empty monolith
                enforceMemoryBudget(); // the model is built and saved — bound it (§7.3)
            });
            startMaintenance();
            return holder[0];
        });
    }

    /** The model a currently-managed {@code object} belongs to, or {@code null} if unmanaged. */
    String modelIdOf(EObject object) {
        Resource resource = object.eResource();
        DefaultPartition partition = bookkeeping.byResource(resource);
        return partition == null ? null : partition.modelId();
    }

    /**
     * Begin observing edits so partitioning is maintained incrementally (spec §6).
     * Attached after the initial migration so the migration's own moves are not
     * mistaken for user edits.
     */
    private void startMaintenance() {
        if (!maintenanceStarted) {
            access.startObserving(resourceSet);
            access.changeSource().subscribe(maintenanceCore); // observe edits, not the migration
            maintenanceStarted = true;
        }
    }

    @Override
    public Partition partitionOf(EObject object) {
        return locked(() -> bookkeeping.byResource(object.eResource()));
    }

    /**
     * Keep the partitions holding {@code objects} resident until the returned scope is closed, so that the
     * references to them stay live objects: not stale proxies, still {@code ==} to what navigation returns,
     * with their adapters (§7.3; see {@link DefaultEvictionManager#hold}):
     * <pre>{@code
     * try (DefaultEvictionManager.Hold held = manager.hold(book)) {
     *     ... // book stays loaded, whatever else is loaded meanwhile
     * }
     * }</pre>
     * With no eviction manager installed nothing is evicted, and the scope does nothing. With an eviction
     * manager other than a {@link DefaultEvictionManager}, it pins the partitions and unpins them on close.
     *
     * @throws IllegalArgumentException if an object is a proxy (re-navigate to it first), or is not in a
     *         partition of this manager
     */
    public DefaultEvictionManager.Hold hold(EObject... objects) {
        List<Partition> partitions = new ArrayList<>();
        for (EObject object : objects) {
            if (object.eIsProxy()) {
                throw new IllegalArgumentException("a proxy holds nothing; re-navigate to the object first: "
                        + ((InternalEObject) object).eProxyURI());
            }
            Partition partition = partitionOf(object);
            if (partition == null) {
                throw new IllegalArgumentException("not in a partition of this manager: " + object);
            }
            partitions.add(partition);
        }
        EvictionManager installed = locked(() -> eviction);
        if (installed instanceof DefaultEvictionManager dem) {
            return dem.hold(partitions.toArray(Partition[]::new));
        }
        if (installed == null) {
            return new DefaultEvictionManager.Hold(() -> { });
        }
        partitions.forEach(installed::pin);
        return new DefaultEvictionManager.Hold(() -> partitions.forEach(installed::unpin));
    }

    /**
     * A walk over everything under {@code root}, as {@code root.eAllContents()} walks it, that keeps loaded only the
     * partitions it is inside and lets each go as soon as it leaves it (docs/adr/0014-a-walk-that-evicts-behind-itself.md).
     * Under a resident budget B it keeps at most B partitions, and more only by the partitions it is inside. Close it,
     * best with try-with-resources, if it may not run to its end:
     * <pre>{@code
     * try (PartitionWalk walk = manager.walk(root)) {
     *     while (walk.hasNext()) {
     *         EObject object = walk.next();
     *         ...
     *     }
     * }
     * }</pre>
     *
     * @throws IllegalArgumentException if {@code root} is a proxy, or is not in a partition of this manager
     */
    public PartitionWalk walk(EObject root) {
        return new PartitionWalk(this, root);
    }

    /** {@link PartitionWalk}: the load it is about to make is its own ({@link DefaultEvictionManager#walkLoad}). */
    DefaultEvictionManager.Hold walkLoad() {
        return locked(() -> eviction) instanceof DefaultEvictionManager dem
                ? dem.walkLoad() : new DefaultEvictionManager.Hold(() -> { });
    }

    /** {@link PartitionWalk}: after the walk lets a partition go, a pass, which may evict it at once. */
    void evictBehind() {
        EvictionManager installed = locked(() -> eviction);
        if (installed != null) {
            installed.onMemoryPressure();
        }
    }

    /**
     * Run an operation of the application's (§7.3; docs/research/design-review.md, item 3): until the returned scope
     * is closed, eviction keeps the partitions it changes loaded and evicts only unchanged ones, and closing it runs
     * a pass, which may then save and evict them. An operation's changes are never saved half way, and a walk inside
     * one stays bounded:
     * <pre>{@code
     * try (DefaultEvictionManager.Operation op = manager.operation()) {
     *     ... // edits: their partitions stay loaded until here
     * }
     * }</pre>
     * {@code PlainModelAccessStrategy.write} runs its action as one, and this manager runs its own (save, split,
     * merge) as ones. Under EMF Transaction, no eviction runs at all while a write transaction is open.
     *
     * <p><b>An operation is a thread's exclusive use of the manager</b> (docs/adr/0013-one-thread-at-a-time.md):
     * unless the access strategy serializes access itself (EMF Transaction's editing domain does), opening one waits
     * for another thread's operation to close, and the manager's own calls on other threads wait for it too. Open and
     * close it on the same thread. Operations nest on one thread. Objects obtained inside an operation are valid
     * inside it; after it closes, another thread's operation may evict their partition: re-navigate, or hold them.
     *
     * <p><b>A partition that could not be read</b> is reported as the outermost operation closes, by a
     * {@link PartitionReadException}: EMF's proxy resolution hides the failure where it happens. One met outside any
     * operation is reported as the next one opens.
     *
     * @throws PartitionReadException on opening, if a read failed outside any operation; closing the outermost
     *     scope throws it if a read failed inside it
     */
    public DefaultEvictionManager.Operation operation() {
        int[] depth = operationDepth.get();
        if (depth[0] == 0) {
            PartitionReadException earlier = takeReadFailure(); // EMF hid it outside any operation: report it first
            if (earlier != null) {
                throw earlier;
            }
        }
        boolean exclusive = !access.serializesAccess();
        if (exclusive) {
            structuralLock.lock(); // held until the scope closes: one thread's operation at a time
        }
        DefaultEvictionManager.Operation inner;
        try {
            inner = locked(() -> eviction) instanceof DefaultEvictionManager dem ? dem.operation() : null;
        } catch (RuntimeException | Error e) {
            if (exclusive) {
                structuralLock.unlock();
            }
            throw e;
        }
        depth[0]++;
        return new DefaultEvictionManager.Operation(() -> {
            // The outermost reports a read EMF hid inside it, if any; an inner one closing part way through a call
            // of the manager's waits. Taken before the pass that ends the operation: until it is, an EMF Transaction
            // write (the save that the pass may make) is rolled back, as the read could have left a change unmade.
            PartitionReadException failed = null;
            try {
                if (depth[0] == 1) {
                    unloadFailedReads();
                    failed = takeReadFailure();
                }
                if (inner != null) {
                    locked(inner::close); // its pass under the structural lock
                }
                if (depth[0] == 1) {
                    locked(this::trimSidecars); // between operations, after the pass's save
                }
            } catch (RuntimeException | Error e) {
                if (failed != null) {
                    e.addSuppressed(failed);
                }
                throw e;
            } finally {
                try {
                    if (depth[0] == 1) {
                        // A read that failed in the pass's save, inside its write transaction, was left loaded until
                        // the transaction was over: it is now (findings 59 and 60).
                        unloadFailedReads();
                    }
                } finally {
                    depth[0]--;
                    if (exclusive) {
                        structuralLock.unlock();
                    }
                }
            }
            if (failed != null) {
                throw failed;
            }
        });
    }

    /** How deep in operations this thread is: a hidden read failure is reported by the outermost only. */
    private final ThreadLocal<int[]> operationDepth = ThreadLocal.withInitial(() -> new int[1]);

    /** Resources whose read failed inside an open write transaction: unloaded once it is over. */
    private final Set<Resource> failedReads = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * {@link PartitionResource}: reading {@code resource} failed, and EMF left it loaded. Unload it, as an evicted
     * partition is, so the next access reads it again. Inside an open write transaction (EMF Transaction), a rollback
     * would undo an unload made now, as it would an eviction's: leave it until the transaction is over.
     */
    void unloadAfterFailedRead(Resource resource) {
        if (access != null && access.hasUndeliveredChanges()) {
            failedReads.add(resource);
        } else {
            resource.unload();
        }
    }

    /** Unload what {@link #unloadAfterFailedRead} left, once no write transaction is open. */
    private void unloadFailedReads() {
        if (failedReads.isEmpty() || access.hasUndeliveredChanges()) {
            return;
        }
        for (java.util.Iterator<Resource> it = failedReads.iterator(); it.hasNext(); ) {
            Resource resource = it.next();
            it.remove();
            if (resource.isLoaded()) {
                resource.unload();
            }
        }
    }

    /**
     * The first partition read that failed and has not been reported ({@link PartitionReadException}): EMF hides a
     * failed lazy load behind an unresolved proxy, so the operation in which it happened reports it as it closes.
     */
    private final java.util.concurrent.atomic.AtomicReference<PartitionReadException> readFailure =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** The proxies whose resolution failed since the last report; they stay unresolved until it is made. */
    private final Set<URI> unresolvable = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Whether the caller of the resource set's {@code getEObject} is EMF's proxy resolution, which swallows failures. */
    private static boolean calledByProxyResolution() {
        return StackWalker.getInstance().walk(frames -> frames.limit(8).anyMatch(
                frame -> frame.getClassName().equals("org.eclipse.emf.ecore.util.EcoreUtil")
                        && frame.getMethodName().equals("resolve")));
    }

    /** Reading the partition at {@code uri}, or a sidecar shard on the way to it, failed, for {@code cause}. */
    private void readFailed(URI uri, Exception cause) {
        IOException io = cause instanceof IOException e ? e
                : cause.getCause() instanceof IOException e ? e : new IOException(cause);
        readFailure.compareAndSet(null, new PartitionReadException(uri, io));
    }

    /** The read failure not yet reported, which the caller now reports; {@code null} if none. */
    PartitionReadException takeReadFailure() {
        unresolvable.clear();
        return readFailure.getAndSet(null);
    }

    /**
     * Reload one partition fresh from the store, discarding any unsaved local edits and refreshing
     * its compare-and-set token to the store's current version (spec §13.5). This is the clean way
     * to recover from a {@link ConflictException}: the
     * losing writer refreshes the single contended partition, re-applies its change on the fresh
     * state, and saves again — without re-attaching the whole model.
     *
     * <pre>
     *   try {
     *       manager.save();
     *   } catch (ConflictException conflict) {
     *       manager.refresh(manager.partitionOf(edited));  // re-read fresh from the store
     *       // re-navigate to the reloaded objects, re-apply the edit, then:
     *       manager.save();
     *   }
     * </pre>
     *
     * <p>After reload the objects the caller held are stale proxies; re-navigate from a live root to
     * reach the fresh instances. With no store installed this is a plain reload from disk.
     *
     * <p>A merge into this partition since the last save is one of the edits discarded: the partition it
     * merged comes back, loaded from its stored copy, which the save would otherwise have deleted. So is a
     * split out of it: the partition it made leaves the model, and its objects are this partition's again.
     *
     * <p>A split or a merge elsewhere in the model since the last save is not undone, and the reloaded copy's
     * references to the objects it moved are pointed at where they are now. The partition is then changed, and
     * the next save writes it.
     *
     * @return the partition's fresh root object, or {@code null} if it has no contents
     */
    public EObject refresh(Partition partition) {
        if (!partition.isStored()) {
            throw new IllegalStateException("partition " + partition.id()
                    + " has never been saved: there is no stored copy to refresh it from");
        }
        return locked(() -> {
            DefaultPartition refreshed = (DefaultPartition) partition;
            repartitioner.apply(repartitioner.refreshPlan(refreshed)); // its merges and splits since the save undone
            Resource resource = refreshed.resource();
            return resource.getContents().isEmpty() ? null : resource.getContents().get(0);
        });
    }

    /**
     * Promote a contained object to its own partition — an instance-level dynamic root (spec §14.1). Reuses the
     * migration mechanics: the object is moved into a new resource via cross-document containment, so its parent
     * keeps the link and re-serializes it as an href.
     *
     * <p><b>A split is a save</b> (docs/adr/0012): the call saves what is unsaved, as {@link #save()} does, changes
     * the cut, and saves again, so it returns with the model saved and the new partition stored. It throws what
     * {@code save()} throws. If the first save fails, the cut is unchanged; if the second does, the cut is changed in
     * memory and not wholly stored, and the next {@code save()} completes it. An object that already roots a
     * partition is returned as it is, and nothing is saved.
     *
     * @throws IllegalStateException inside an open write transaction (EMF Transaction), whose changes this session
     *         has not seen yet; and for an object that cannot be resolved
     */
    public Partition promoteToPartition(EObject object) {
        return promoteToPartitions(List.of(object)).get(0);
    }

    /**
     * {@link #promoteToPartition} for several objects, in one change of the cut and one save after it: a loop of
     * single calls under one parent rewrites that parent once a call.
     *
     * @return the partitions, in the order of {@code objects}
     */
    public List<Partition> promoteToPartitions(Collection<? extends EObject> objects) {
        refuseInWriteTransaction("promoteToPartition");
        try (DefaultEvictionManager.Operation op = operation()) {
            return locked(() -> {
                List<EObject> targets = resolveOperands(objects);
                if (targets.stream().allMatch(target -> bookkeeping.byRoot(target) != null)) {
                    return targets.stream().map(target -> (Partition) bookkeeping.byRoot(target)).toList(); // no change
                }
                targets.forEach(target -> FeatureMaps.refuseSplitOn(target.eContainmentFeature()));
                saveCut(); // what is unsaved, first: the cut changes on a saved model
                // The save may have left an operand's partition unloaded (it reloads nothing) or made one a partition
                // (a fragment root added since the last save): look each up again.
                targets = resolveOperands(targets);
                Map<EObject, Partition> made = promote(targets);
                saveCut();
                List<Partition> result = new ArrayList<>();
                for (EObject target : targets) {
                    result.add(made.containsKey(target) ? made.get(target) : bookkeeping.byRoot(target));
                }
                return result;
            });
        }
    }

    /**
     * A split that saves nothing: the state {@link #promoteToPartition} leaves when its second save fails, a cut
     * changed in memory and not stored. For tests of what is done with that state (a save, a refresh, a release).
     */
    Partition promoteUnsaved(EObject object) {
        try (DefaultEvictionManager.Operation op = operation()) {
            return locked(() -> {
                EObject target = resolveOperands(List.of(object)).get(0);
                DefaultPartition existing = bookkeeping.byRoot(target);
                return existing != null ? existing : promote(List.of(target)).get(target);
            });
        }
    }

    /** A merge that saves nothing: the state {@link #inlinePartition} leaves when its second save fails. For tests. */
    void inlineUnsaved(Partition partition) {
        try (DefaultEvictionManager.Operation op = operation()) {
            locked(() -> inline(linkOperands(List.of(partition))));
        }
    }

    private List<EObject> resolveOperands(Collection<? extends EObject> objects) {
        List<EObject> targets = new ArrayList<>();
        for (EObject object : objects) {
            // Resolve a proxy operand (e.g. its partition was evicted between the caller reading it and this call)
            // so we never move a proxy shell into a new partition (§14.5).
            targets.add(object.eIsProxy() ? resolveOperand(object) : object);
        }
        return targets;
    }

    /** Make each of {@code targets} that is not one already a partition, in one plan. */
    private Map<EObject, Partition> promote(List<EObject> targets) {
        Repartitioner.Repartition plan = new Repartitioner.Repartition();
        for (EObject target : targets) {
            if (bookkeeping.byRoot(target) != null || plan.newRoots.contains(target)) {
                continue; // already its own partition
            }
            EObject container = target.eContainer();
            Resource parentResource = container != null ? container.eResource() : target.eResource();
            // Hold the aggregate being re-cut resident: creating the new partition (and loading any referrers)
            // drives eviction, which must not unload our own operands mid-move (§14.5).
            holdOperand(bookkeeping.byResource(parentResource));
            plan.newRoots.add(target);
        }
        plan.holdOperands = true;
        // This move IS partitioning, not a user edit — don't feed it back into maintenance (§6.1).
        access.changeSource().suspend();
        try {
            access.write(() -> repartitioner.apply(plan));
        } finally {
            access.changeSource().resume();
            releaseHeldOperands();
            access.onRepartitioned(); // what holds partitions for objects may need to follow them
        }
        Map<EObject, Partition> made = new IdentityHashMap<>();
        for (int i = 0; i < plan.newRoots.size(); i++) {
            made.put(plan.newRoots.get(i), plan.created.get(i));
        }
        return made;
    }

    /**
     * Inside a write transaction that has not committed (EMF Transaction), this session has not seen its changes:
     * a split or a merge, which saves, would write partitions whose changes maintenance has not had.
     */
    private void refuseInWriteTransaction(String call) {
        if (access.hasUndeliveredChanges()) {
            throw new IllegalStateException(call + " saves, and cannot run inside an open write transaction: call it"
                    + " after the transaction commits");
        }
    }

    /**
     * A save without its eviction pass: {@link #saveAsOperation}'s, and a split's or a merge's, whose operation ends
     * with that pass after the cut has changed; one in between could unload the operands.
     */
    private void saveCut() {
        locked(() -> {
            evictionDeferred = true; // until the partitions reconcile loads and rewrites are saved
            try {
                try {
                    if (maintenanceStarted) {
                        access.fireCommitBoundary(); // enforcement phase (§6.3)
                    }
                    access.write(persistence::saveAll);
                } finally {
                    // Before any eviction pass, and whether or not the writes succeeded: reconcile may have made or
                    // deleted partitions, and what holds partitions for objects (the undo history) must follow
                    // them. A save that failed after making a partition left it unheld: once written it was
                    // evicted, and the undo of the command that added its root changed a dead copy.
                    access.onRepartitioned();
                }
            } finally {
                evictionDeferred = false;
            }
        });
    }

    /** Resolve a proxy operand to its live object, failing fast if it cannot be resolved (§14.5). */
    /**
     * Resolves a partition root's in-place proxy where its parent holds it, so the reloaded root takes the proxy's
     * place in the parent's containment list and has that parent as its container. ({@link EcoreUtil#resolve}
     * loads the object but leaves the list holding the proxy.) Falls back to {@link #resolveOperand} for a proxy
     * with no container, the root of a model.
     */
    private EObject resolveInContainer(EObject proxy) {
        InternalEObject container = ((InternalEObject) proxy).eInternalContainer();
        if (container == null) {
            return resolveOperand(proxy);
        }
        EReference containment = proxy.eContainmentFeature(); // reads the container's class; never resolves
        EObject parent = container.eIsProxy() ? resolveInContainer(container) : container;
        if (containment.isMany()) {
            @SuppressWarnings("unchecked")
            InternalEList<EObject> children = (InternalEList<EObject>) parent.eGet(containment, false);
            int index = children.basicIndexOf(proxy);
            if (index >= 0) {
                return children.get(index); // the resolving get: loads, and replaces the proxy in the list
            }
        } else if (parent.eGet(containment, false) == proxy) {
            return (EObject) parent.eGet(containment, true);
        }
        return resolveOperand(proxy);
    }

    private EObject resolveOperand(EObject object) {
        EObject resolved = EcoreUtil.resolve(object, resourceSet);
        if (resolved.eIsProxy()) {
            throw new IllegalStateException("cannot repartition an unresolvable proxy: "
                    + ((InternalEObject) object).eProxyURI());
        }
        return resolved;
    }

    /** Hold a partition resident for the current structural move, if an eviction manager is installed. */
    void holdOperand(DefaultPartition partition) {
        if (partition != null
                && eviction instanceof DefaultEvictionManager dem) {
            dem.holdResident(partition);
        }
    }

    /** Release the operands held for the just-completed structural move. */
    private void releaseHeldOperands() {
        if (eviction instanceof DefaultEvictionManager dem) {
            dem.releaseHeld();
        }
    }

    /**
     * Inline a partition back into its parent (spec §14.3 merge): the root reverts to its container's resource and
     * the partition's stored copy is deleted.
     *
     * <p><b>A merge is a save</b> (docs/adr/0012): the call saves what is unsaved, as {@link #save()} does, merges, and
     * saves again, writing the parent with the merged content and then deleting the merged partition's stored copy.
     * It throws what {@code save()} throws. If the first save fails, nothing is merged; if the second does, the merge
     * is made in memory and not wholly stored, and the next {@code save()} completes it.
     *
     * @throws IllegalStateException for the top-level root partition, and inside an open write transaction (EMF
     *         Transaction), whose changes this session has not seen yet
     */
    public void inlinePartition(Partition partition) {
        inlinePartitions(List.of(partition));
    }

    /**
     * {@link #inlinePartition} for several partitions, in one change of the cut and one save after it.
     */
    public void inlinePartitions(Collection<? extends Partition> partitions) {
        refuseInWriteTransaction("inlinePartition");
        try (DefaultEvictionManager.Operation op = operation()) {
            locked(() -> {
                linkOperands(partitions); // fails for the top-level root before anything is saved
                saveCut();
                inline(linkOperands(partitions));
                saveCut();
            });
        }
    }

    /**
     * Each partition's live root, linked to its container. An evicted partition is loaded first, through its
     * parent: its root is moved out of its contents, which an unloaded resource does not have, and only resolving it
     * in its container's list reconnects the reloaded root to that container.
     */
    private List<EObject> linkOperands(Collection<? extends Partition> partitions) {
        List<EObject> roots = new ArrayList<>();
        for (Partition partition : partitions) {
            EObject current = partition.root();
            EObject root = current.eIsProxy() ? resolveInContainer(current) : current;
            if (root.eContainer() == null) {
                throw new IllegalStateException("cannot inline the top-level root partition");
            }
            roots.add(root);
        }
        return roots;
    }

    private void inline(List<EObject> roots) {
        Repartitioner.Repartition plan = new Repartitioner.Repartition();
        for (EObject root : roots) {
            DefaultPartition merged = bookkeeping.byRoot(root);
            if (merged == null) {
                continue; // inlined already, by an earlier entry or a save in between
            }
            // Hold the parent (the inline target) and the partition being merged resident so a mid-operation
            // eviction cannot unload our operands (§14.5).
            holdOperand(bookkeeping.byResource(root.eContainer().eResource()));
            holdOperand(merged);
            plan.merges.add(merged);
        }
        // This move IS partitioning, not a user edit — don't feed it back into maintenance (§6.1).
        access.changeSource().suspend();
        try {
            access.write(() -> repartitioner.apply(plan));
        } finally {
            access.changeSource().resume();
            releaseHeldOperands();
            access.onRepartitioned(); // what holds partitions for objects may need to follow them
        }
    }

    static String idOf(EObject object) {
        return object.eResource() instanceof XMLResource xml ? xml.getID(object) : null;
    }

    void ensureLoaded(Resource resource) {
        if (!resource.isLoaded()) {
            try {
                resource.load(Collections.emptyMap());
            } catch (IOException e) {
                throw new UncheckedIOException("failed to load referrer partition", e);
            }
        }
    }

    @Override
    public EObject resolve(URI proxyUri) {
        String targetId = resolver.fragmentRootIdOf(proxyUri);
        // Load into the shared ResourceSet under the structural lock — a lazy load
        // mutates EMF state, so concurrent resolves would otherwise race (§10.1).
        return locked(() -> {
            DefaultPartition target = bookkeeping.byId(targetId);
            statResolves.increment();
            if (target == null || !target.resource().isLoaded()) {
                statResolveMisses.increment(); // will trigger a load
            }
            statAccess.computeIfAbsent(targetId, k -> new LongAdder()).increment();
            boolean[] inResolve = resolving.get();
            boolean outer = !inResolve[0];
            inResolve[0] = true;
            EObject resolved;
            try {
                resolved = resourceSet.getEObject(proxyUri, true);
            } finally {
                if (outer) {
                    inResolve[0] = false;
                }
            }
            trackResident(bookkeeping.byId(targetId)); // update LRU for an already-resident hit
            enforceMemoryBudget();
            return resolved;
        });
    }

    /**
     * Validate the model under {@code root} with EMF's checks, as {@code Diagnostician.INSTANCE.validate(root)} would on
     * the same model held in one resource: a {@link ResolvingDiagnostician}, which walks the containment tree resolving
     * as it goes, run as one operation with eviction suspended for the pass.
     *
     * <p>Why not {@code Diagnostician.INSTANCE.validate(root)}: on a model whose containment crosses resources, in plain
     * EMF as here, its default mode reports containment proxies as unresolved and can throw inside EMF (see
     * {@link ResolvingDiagnostician}); and under a resident budget, resolving one cross-reference can evict the target
     * of the one before it is checked. Here the pass loads what it validates, and the budget applies again once it
     * returns. Under EMF Transaction it runs in a read transaction.
     *
     * @return the diagnostic, as {@code Diagnostician.validate} returns it
     */
    public Diagnostic validate(EObject root) {
        return validate(root, ResolvingDiagnostician.INSTANCE);
    }

    /**
     * {@link #validate(EObject)} with {@code diagnostician}: one over another validator registry, say, or a subclass
     * with checks of its own. Give a {@link ResolvingDiagnostician}, or one that resolves as it walks: EMF's default
     * mode does not, and fails on a partitioned model as {@link #validate(EObject)} describes.
     */
    public Diagnostic validate(EObject root, Diagnostician diagnostician) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(diagnostician, "diagnostician");
        try (DefaultEvictionManager.Operation op = operation()) { // one thread's use of the manager (ADR 0013)
            EvictionManager installed = locked(() -> eviction);
            DefaultEvictionManager.Suspension whole =
                    installed instanceof DefaultEvictionManager manager ? manager.suspend() : null;
            try {
                return access.read(() -> diagnostician.validate(root));
            } finally {
                if (whole != null) {
                    whole.close(); // evicts back within the budget
                }
            }
        }
    }

    /** A cheap, load-safe snapshot of operational statistics for tuning (spec §12). */
    public PartitioningStatistics statistics() {
        return locked(this::snapshot);
    }

    /**
     * The run-time counters (loads and their time, objects loaded, boundary crossings, evictions, saves, sidecar
     * shard reads and hits, sidecar memory): cheap enough to poll, and what {@link JmxMetrics} exports. Unlike
     * {@link #statistics()} it lists no partitions and reads no file sizes.
     *
     * @since 2.7.0
     */
    public PartitioningMetrics metrics() {
        return locked(() -> {
            int count = 0;
            int resident = 0;
            for (DefaultPartition partition : bookkeeping.all()) {
                count++;
                if (partition.isLoaded()) {
                    resident++;
                }
            }
            return new PartitioningMetrics(count, resident, statLoads.sum(), statLoadReadNanos.sum(),
                    statLoadRegisterNanos.sum(), statObjectsLoaded.sum(), statResolves.sum(),
                    statResolveMisses.sum(), statEvictions.sum(), statSaves.sum(), sidecars.shardReads(),
                    sidecars.shardHits(), SidecarBudget.held(catalog, referenceIndex, locationIndex));
        });
    }

    /** A partition load that succeeded: {@code readNanos} reading it, {@code registerNanos} registering it. */
    void recordLoad(long readNanos, long registerNanos) {
        statLoads.increment();
        statLoadReadNanos.add(readNanos);
        statLoadRegisterNanos.add(registerNanos);
    }

    private PartitioningStatistics snapshot() {
        List<PartitionStat> rows = new ArrayList<>();
        int resident = 0;
        long totalBytes = 0;
        for (DefaultPartition partition : bookkeeping.all()) {
            long bytes = fileBytesOf(partition);
            boolean loaded = partition.isLoaded();
            if (loaded) {
                resident++;
            }
            if (bytes > 0) {
                totalBytes += bytes;
            }
            LongAdder access = statAccess.get(partition.id());
            rows.add(new PartitionStat(partition.id(), bytes, loaded, partition.isDirty(),
                    partition.version(), access == null ? 0 : access.sum()));
        }
        return new PartitioningStatistics(rows.size(), resident, totalBytes,
                statResolves.sum(), statResolveMisses.sum(), statSaves.sum(),
                statCreated.sum(), statDeleted.sum(), rows);
    }

    private static long fileBytesOf(DefaultPartition partition) {
        String fileString = partition.resource().getURI().toFileString();
        if (fileString == null) {
            return -1;
        }
        File file = new File(fileString);
        return file.exists() ? file.length() : -1;
    }

    @Override
    public void save() {
        try (DefaultEvictionManager.Operation op = operation()) {
            saveAsOperation();
        }
    }

    private void saveAsOperation() {
        locked(() -> {
            saveCut();
            tellSaved(); // before the eviction below: a listener may hold the partitions the save created
            enforceMemoryBudget(); // reconcile may have materialized or loaded partitions (§7.3)
        });
    }

    /**
     * The eviction manager's saver (DefaultEvictionManager.setSaver): {@link #save()}, at the end of an operation,
     * when the partitions it changed must go to bring residency within budget. False on a store conflict, which
     * keeps them resident; the application's next save reports it.
     */
    private boolean saveForEviction() {
        try {
            save();
            return true;
        } catch (ConflictException conflict) {
            return false;
        }
    }

    /** The partition with the given fragment-root id, if known to this manager. */
    public Partition partitionById(String id) {
        return locked(() -> bookkeeping.byId(id));
    }

    /**
     * As {@link PartitionManager#current}, for a dead copy found where the object is now: a merge or split since
     * its partition was evicted may have moved it. {@code null}, not a failed read, when the partition that holds it
     * now is deleted in this session or no longer stored (both found by the equivalence harness's editor operations:
     * a book kept selected in a branch that was then removed, or merged into another partition).
     */
    @Override
    public EObject current(EObject object) {
        if (object == null || !object.eIsProxy()) {
            return object;
        }
        URI proxy = ((InternalEObject) object).eProxyURI();
        // Where the object is now: a merge or split since it was evicted may have moved it, and deleted the stored
        // partition its proxy names (design review, section 9, lever 2).
        URI now = proxy == null || locationIndex == null ? proxy : currentLocation(proxy);
        URI file = now == null ? null : now.trimFragment();
        String id = file == null ? null : partitionIdFromUri(file);
        if (id != null) {
            Partition partition = partitionById(id);
            if (partition instanceof DefaultPartition known && known.state() == PartitionState.DELETED) {
                return null; // deleted in this session: its stored copy, if any, is about to go
            }
            if (partition == null && !resourceSet.getURIConverter().exists(file, null)) {
                return null; // stored no longer
            }
        }
        EObject live = PartitionManager.super.current(object);
        return live == null ? null : inContainer(live);
    }

    /**
     * {@code live}, put in its container if it is a partition's root that loading the partition on its own left out
     * of it: EMF links such a root to its container only when the container's reference is next read, and until then
     * {@code eContainer()} is {@code null}, while EMF.Edit finds an object's parent, and the commands to add
     * siblings, through its container (found by Bindery's generated editor: a section selected, unloaded and resolved
     * again). The proxy in the containing partition's list is resolved, as navigation would. Done only when the
     * containing partition is resident: nothing else is loaded.
     */
    private EObject inContainer(EObject live) {
        if (live.eContainer() != null || live.eResource() == null) {
            return live;
        }
        DefaultPartition partition = locked(() -> bookkeeping.byResource(live.eResource()));
        if (partition == null || partition.root() != live) {
            return live;
        }
        DefaultPartition parent = locked(() -> containingPartitionOf(partition));
        if (parent == null) {
            return live;
        }
        URI uri = EcoreUtil.getURI(live);
        for (var it = EcoreUtil.getAllProperContents(parent.resource(), false); it.hasNext(); ) {
            EObject candidate = (EObject) it.next();
            for (EReference reference : candidate.eClass().getEAllContainments()) {
                if (!reference.isResolveProxies()) {
                    continue;
                }
                if (reference.isMany()) {
                    @SuppressWarnings("unchecked")
                    InternalEList<EObject> list = (InternalEList<EObject>) candidate.eGet(reference, false);
                    for (int index = 0; index < list.size(); index++) {
                        EObject held = list.basicGet(index);
                        if (held == live || held.eIsProxy() && uri.equals(((InternalEObject) held).eProxyURI())) {
                            list.get(index); // resolves the proxy and links the root to its container
                            return live;
                        }
                    }
                } else {
                    Object held = candidate.eGet(reference, false);
                    if (held instanceof InternalEObject proxy && proxy.eIsProxy() && uri.equals(proxy.eProxyURI())) {
                        candidate.eGet(reference, true);
                        return live;
                    }
                }
            }
        }
        return live;
    }

    /**
     * The partitions stored in this manager's partition directory, loaded or not, as the URIs of their
     * resources, sorted: listed through the installed {@link PartitionStore}, or, with none and a
     * {@code file:} base URI, from the file system. Unlike {@link #partitions()}, which knows only what
     * this manager has loaded or attached, it finds every partition of every model stored under the base
     * URI, without loading any. The directory is where the URI resolver puts a partition, so a resolver
     * that spreads partitions over several directories lists only one of them.
     *
     * @throws UnsupportedOperationException if the installed store cannot list, or there is none and
     *         the base URI is not a {@code file:} URI
     * @since 2.1.0
     */
    public List<URI> storedPartitions() {
        URI probe = resolver.partitionResourceUri("probe");
        URI directory = probe.trimSegments(1);
        String extension = probe.fileExtension();
        PartitionStore lister = locked(() -> this.store);
        if (lister == null) {
            if (!directory.isFile()) {
                throw new UnsupportedOperationException("no PartitionStore is installed to list the partitions in "
                        + directory + ", which is not on the file system");
            }
            lister = new com.humanfactor.emf.partitioning.store.LocalFileSystemStore();
        }
        List<URI> partitions = new ArrayList<>();
        for (URI resource : lister.list(directory)) {
            if (extension == null || extension.equals(resource.fileExtension())) {
                partitions.add(resource);
            }
        }
        partitions.sort(java.util.Comparator.comparing(URI::toString));
        return partitions;
    }

    /** All partitions currently known to this manager (a snapshot). */
    public Collection<Partition> partitions() {
        return locked(() -> List.copyOf(bookkeeping.all()));
    }

    /**
     * All partitions belonging to the same model as {@code member} (spec §10.5) — a
     * snapshot. Any partition of the model may be passed; grouping is by model id
     * and needs no loading.
     */
    public Collection<Partition> modelPartitions(Partition member) {
        String modelId = ((DefaultPartition) member).modelId();
        return locked(() -> bookkeeping.all().stream()
                .filter(p -> p.modelId().equals(modelId))
                .map(Partition.class::cast)
                .toList());
    }

    /**
     * Release a whole model from memory while leaving it persisted (spec §10.5):
     * unload every partition of {@code member}'s model and drop all of its in-memory
     * bookkeeping (registry maps, per-partition access counters, resource-set
     * entries), so a server can shed an idle model without leaking. On-disk files and
     * the reverse-reference index are kept, so the model still exists on the store.
     * Unsaved changes are dropped, merges among them: a merged partition keeps its stored
     * copy and its catalog and index entries.
     */
    public void releaseModel(Partition member) {
        String modelId = ((DefaultPartition) member).modelId();
        // Its unsaved merges are dropped too: their stored copies and sidecar entries stay.
        locked(() -> repartitioner.apply(repartitioner.releasePlan(modelId)));
    }

    /**
     * Re-attach a persisted model into this live manager (spec §10.5), the inverse of
     * {@link #releaseModel}: load its root partition (which registers it via the
     * load-callback) and start observing edits, returning the root partition. The
     * model's other partitions re-attach lazily as they are navigated. Works both to
     * revive a released model and to adopt a model persisted by another manager.
     */
    public Partition attachModel(String rootId) {
        return locked(() -> {
            journal.recoverOnce(); // a save that stopped after its commit is finished before anything is read
            Resource rootResource = resourceSet.getResource(resolver.partitionResourceUri(rootId), true);
            startMaintenance(); // observe edits to the re-attached model
            return bookkeeping.byResource(rootResource);
        });
    }

    /**
     * Permanently delete a whole model (spec §10.5): {@link #releaseModel} plus
     * deletion of every partition file and its reverse-reference-index entries.
     * After this the model leaves no trace in memory or on the store — the primitive
     * a long-lived server needs to churn models without unbounded growth. Covers
     * partitions that are only known from the catalog (never loaded this session).
     */
    public void deleteModel(Partition member) {
        String modelId = ((DefaultPartition) member).modelId();
        locked(() -> repartitioner.apply(repartitioner.deletePlan(modelId)));
    }

    /**
     * Diagnostic (spec §10.5): the number of per-partition access counters retained
     * in memory. Grows as partitions are resolved and returns to zero once every
     * model is released or deleted — a direct leak check for a long-lived server.
     */
    public int retainedAccessCounters() {
        return locked(statAccess::size);
    }

    List<DefaultPartition> membersOf(String modelId) {
        return bookkeeping.all().stream()
                .filter(p -> p.modelId().equals(modelId))
                .toList();
    }

    void unregister(DefaultPartition partition) {
        bookkeeping.remove(partition);
        statAccess.remove(partition.id());
        concurrency.forget(partition); // release starts a fresh optimistic epoch on re-attach (§10.5)
        if (eviction != null) {
            eviction.forget(partition); // no longer resident
        }
    }

    // --- helpers ------------------------------------------------------------

    /**
     * The resource that will hold {@code fragmentRoot}'s partition, named by the installed
     * {@link PartitionUriProvider} (spec §9.1).
     *
     * <p>The naming pair is checked here, on every partition created, because here is where both
     * halves are in hand. A provider that answers anything other than the resolver's URI for the
     * same id has written a file that no read path can find again — {@link #attachModel},
     * {@link #resolve} and {@link #deleteModel} all hold an id and nothing else, and ADR 0005 is
     * explicit that a partition's location is derived from that id rather than recorded anywhere.
     * One URI construction per partition created is a cheap price for turning that prose contract
     * into something that fails at the write rather than at a load months later.
     */
    Resource createPartitionResource(EObject fragmentRoot, String fragmentRootId) {
        URI expected = resolver.partitionResourceUri(fragmentRootId);
        URI named = uriProvider.resourceUriFor(fragmentRoot);
        if (!expected.equals(named)) {
            throw new IllegalStateException(
                    "partition naming pair disagrees for fragment root '" + fragmentRootId
                            + "': the PartitionUriProvider names <" + named
                            + "> but the PartitionUriResolver reads the id back from <" + expected
                            + ">. A partition's location is derived from its fragment-root id, not"
                            + " stored (ADR 0005), so the read paths can only look where the resolver"
                            + " says: install a resolver whose partitionResourceUri agrees with the"
                            + " provider, or drop the custom provider.");
        }
        Resource resource = resourceSet.createResource(named);
        resource.setTrackingModification(true); // so isModified reflects edits (§6.3, §10.2)
        return resource;
    }

    /**
     * The stable id of {@code object} as this manager knows it (spec §9.3). This is the id function
     * the installed {@link PartitionUriProvider} is built over, so a custom provider names partitions
     * from the manager's ids and never invents its own.
     *
     * <p>A decided id wins over the one the object's resource currently reports, and the order
     * matters. {@link #idOf} reads the id back off an XMI resource, and for a fragment root
     * mid-creation that is either nothing — the root has not joined its partition yet, or came from a
     * monolith that is not an XMI resource at all — or, worse, a UUID EMF assigned when the object
     * attached, which {@link #setId} is about to overwrite with the id chosen here. Reading the
     * resource first would name the partition file after that transient UUID while every later lookup
     * used the decided id.
     */
    private String stableIdOf(EObject object) {
        String decided = decidedIds.get(object);
        return decided != null ? decided : idOf(object);
    }

    DefaultPartition register(String id, String modelId, Resource resource, EObject root) {
        DefaultPartition partition = new DefaultPartition(id, modelId, resource, root, PartitionState.NEW);
        bookkeeping.add(partition);
        linkResource(partition);
        statCreated.increment();
        trackResident(partition); // account against the eviction budget (§7.3)
        return partition;
    }

    /**
     * Register a partition discovered by loading it from the store (re-attach), as
     * opposed to {@link #register} which materializes a brand-new one. Not counted as
     * a creation; tracks modification so later edits are detected (§6.3).
     */
    private DefaultPartition registerLoaded(String id, String modelId, Resource resource, EObject root) {
        resource.setTrackingModification(true);
        DefaultPartition partition = new DefaultPartition(id, modelId, resource, root, PartitionState.LOADED);
        partition.setVersion(concurrency.currentVersion(partition)); // align with any retained stamp
        if (store != null) {
            partition.setStoreToken(store.versionToken(resource.getURI())); // ETag we are editing against (§13.5)
        }
        bookkeeping.add(partition);
        linkResource(partition);
        trackResident(partition); // account against the eviction budget (§7.3)
        return partition;
    }

    /**
     * The access strategy's way to keep partitions resident ({@link PartitionHolds}): through the eviction manager
     * installed when a hold is taken, as {@link #hold} does.
     */
    private final class StrategyHolds implements PartitionHolds {

        @Override
        public AutoCloseable operation() {
            return DefaultPartitionManager.this.operation();
        }

        @Override
        public boolean readFailedUnreported() {
            return readFailure.get() != null;
        }

        @Override
        public Set<String> partitionIdsOf(Collection<?> notifiers) {
            return locked(() -> {
                Set<String> ids = new LinkedHashSet<>();
                for (Object notifier : notifiers) {
                    Resource resource = notifier instanceof Resource r ? r
                            : notifier instanceof EObject object && !object.eIsProxy() ? object.eResource() : null;
                    DefaultPartition partition = bookkeeping.byResource(resource);
                    if (partition != null) {
                        ids.add(partition.id());
                    }
                }
                return ids;
            });
        }

        @Override
        public Runnable hold(Set<String> partitionIds) {
            List<Partition> partitions = locked(() -> partitionIds.stream().map(bookkeeping::byId)
                    .filter(Objects::nonNull).map(Partition.class::cast).toList());
            EvictionManager installed = locked(() -> eviction);
            if (partitions.isEmpty() || installed == null) {
                return () -> { };
            }
            if (installed instanceof DefaultEvictionManager dem) {
                return dem.hold(partitions.toArray(Partition[]::new))::close;
            }
            partitions.forEach(installed::pin);
            boolean[] released = {false};
            return () -> {
                if (!released[0]) {
                    released[0] = true;
                    partitions.forEach(installed::unpin);
                }
            };
        }
    }

    /** Lets the partition's resource tell it, on unload, which proxy now stands for its root. */
    private static void linkResource(DefaultPartition partition) {
        if (partition.resource() instanceof PartitionResource managed) {
            managed.partition = partition;
        }
    }

    static void setId(Resource resource, EObject object, String id) {
        ((XMLResource) resource).setID(object, id);
    }

    @SuppressWarnings("unchecked")
    static List<EObject> childrenOf(EObject object, EReference containment) {
        Object value = object.eGet(containment);
        if (containment.isMany()) {
            return new ArrayList<>((Collection<EObject>) value);
        }
        return value == null ? List.of() : List.of((EObject) value);
    }

    static String newId() {
        return "p-" + UUID.randomUUID();
    }

    private void installUuidXmiFactory(ResourceSet resourceSet) {
        Resource.Factory uuidFactory = new XMIResourceFactoryImpl() {
            @Override
            public Resource createResource(URI uri) {
                return new PartitionResource(uri, DefaultPartitionManager.this);
            }
        };
        Map<String, Object> extensionToFactory =
                resourceSet.getResourceFactoryRegistry().getExtensionToFactoryMap();
        extensionToFactory.put("xmi", uuidFactory);
        extensionToFactory.put(Resource.Factory.Registry.DEFAULT_EXTENSION, uuidFactory);
    }

    /**
     * Where the object {@code proxyUri} names is now, as a proxy URI (design review, section 9, lever 2): the URI
     * itself if the partition it names holds the object, loaded or as stored; else the loaded partition that holds an
     * object with its ID; else, for a partition this session merged, the one that took in its content; else the
     * partition the location index says stores it. A URI that names no partition is returned as it is.
     *
     * <p>The first answer is the common one, and cheap: the named partition's ID map if it is loaded, or its one
     * entry in the location index if it is not. Only an out-of-date URI reaches the others.
     */
    URI currentLocation(URI proxyUri) {
        String objectId = proxyUri.fragment();
        String named = objectId == null ? null : resolver.fragmentRootIdIfPartition(proxyUri.trimFragment());
        if (named == null) {
            return proxyUri;
        }
        return locked(() -> {
            DefaultPartition partition = bookkeeping.byId(named);
            if (partition != null && partition.isLoaded()) {
                if (partition.resource() instanceof XMLResource xml) {
                    EObject target = xml.getIDToEObjectMap().get(objectId);
                    if (target != null && target.eResource() == xml) {
                        return proxyUri;
                    }
                }
            } else if (locationIndex.objectsOf(named).contains(objectId)) {
                // Stored there and not loaded: nothing can have moved it out since it was stored, since a move
                // changes the partition it leaves, which stays loaded until a save writes it (ADR 0011).
                return proxyUri;
            }
            URI now = repartitioner.whereNow(proxyUri); // loaded partitions, then what this session merged
            if (!now.equals(proxyUri)) {
                return now;
            }
            String stored = locationIndex.partitionOf(objectId);
            return stored != null && !stored.equals(named) ? resolver.proxyUri(stored, objectId) : proxyUri;
        });
    }

    /**
     * The object with ID {@code id}, which a proxy named in {@code from} and {@code from} does not hold: in a loaded
     * partition other than {@code from}; else in the partition the location index says stores it, loaded for it
     * (design review, section 9, lever 2). {@code null} if neither has it.
     *
     * <p>{@code null} while {@code from} is itself loading. A stored copy's references among its own objects are
     * IDs, and the one an object's ID names is in that copy, perhaps further down it: EMF resolves it at the end of
     * the document. Looked up elsewhere first, it could be another copy of the same object, in a partition split out
     * of this one in memory and not stored, which a refresh of this one then drops (finding 57).
     */
    EObject relocated(Resource from, String id) {
        if (id == null || id.isEmpty() || from instanceof ResourceImpl loading && loading.isLoading()) {
            return null;
        }
        for (Resource resource : List.copyOf(resourceSet.getResources())) {
            if (resource != from && resource.isLoaded() && resource instanceof XMLResource xml) {
                EObject object = xml.getIDToEObjectMap().get(id);
                if (object != null && object.eResource() == xml) { // an ID map can still name an object detached since
                    return object;
                }
            }
        }
        String stored = locked(() -> locationIndex.partitionOf(id));
        if (stored == null) {
            return null;
        }
        URI uri = resolver.partitionResourceUri(stored);
        if (from != null && resourceSet.getURIConverter().normalize(uri).equals(
                resourceSet.getURIConverter().normalize(from.getURI()))) {
            return null; // the index is out of date about this one: nothing more to try
        }
        try {
            Resource holder = resourceSet.getResource(uri, true); // registers it, if it is not yet
            EObject object = holder instanceof XMLResource xml && holder.isLoaded() ? xml.getIDToEObjectMap().get(id) : null;
            return object != null && object.eResource() == holder ? object : null;
        } catch (RuntimeException notStored) { // deleted since, or the store cannot read it now
            if (resourceSet.getURIConverter().exists(uri, null)) {
                readFailed(uri, notStored); // stored, but it could not be read: whoever resolved this sees a proxy
            }
            return null;
        }
    }

    /**
     * Called after any resource finishes loading (spec §10.5). If it is a partition
     * file that this manager is not already managing — a lazily-resolved proxy target,
     * a cold reload, or a re-access after {@link #releaseModel} — register it so the
     * partition is managed rather than floating unmanaged in the resource set. The
     * model it belongs to is recovered from the persisted {@link PartitionCatalog}.
     */
    void onPartitionLoaded(Resource resource) {
        String id = partitionIdFromUri(resource.getURI());
        if (id == null || resource.getContents().isEmpty()) {
            return; // not a partition file, or nothing loaded
        }
        DefaultPartition reloaded = null;
        structuralLock.lock();
        try {
            // Read what registering needs before changing anything: a sidecar read that fails then leaves the
            // partition as it was, and its resource is unloaded again (PartitionReadException). The sidecars keep
            // the shards they read, so the writes below read nothing.
            String storedModelId = catalog.modelIdOf(id);
            locationIndex.readEntry(id);
            DefaultPartition partition = bookkeeping.byResource(resource);
            if (partition != null) {
                if (partition.state() == PartitionState.EVICTED) {
                    reloaded = partition; // told to the lifecycle listeners once the load is done
                }
                partition.moveTo(PartitionState.LOADED);
                bookkeeping.rekeyRoot(partition); // the reload brought back a new root object
                trackResident(partition); // reloaded after eviction — resident again
                if (store != null) {
                    // We just read the store's current version, so that ETag is now our CAS
                    // baseline (§13.5). Refreshing it on every reload lets a losing writer recover
                    // from a ConflictException by reloading the one contended partition (see
                    // refresh(Partition)), and prevents a spurious conflict when a partition is
                    // evicted and reloaded after another host wrote it.
                    partition.setStoreToken(store.versionToken(resource.getURI()));
                }
            } else {
                registerLoaded(id, storedModelId != null ? storedModelId : id, resource, resource.getContents().get(0));
            }
            DefaultPartition loaded = bookkeeping.byResource(resource);
            if (loaded != null) {
                // What the stored copy just read holds is where those objects are stored: the index learns it here as
                // well as at the save, so this session's copy matches what it has read and written (lever 2).
                Set<String> objects = LocationIndex.objectIdsOf(resource);
                statObjectsLoaded.add(objects.size());
                locationIndex.setPartitionObjects(loaded.id(), objects);
                recordNestedPartitions(resource, loaded);
                admit(loaded, containingPartitionOf(loaded)); // bound resident memory on every load (§7.3)
            }
            if (operationDepth.get()[0] == 0) {
                // A load outside any operation, such as a walk's or EMF's own proxy resolution, is between operations,
                // and no operation's close will trim after it: trim here, or what the sidecars read grows with every
                // partition loaded, unbounded by their budget.
                trimSidecars();
            }
        } finally {
            structuralLock.unlock();
        }
        if (reloaded != null) {
            reloadsToTell.get().add(reloaded); // told once the outermost load on this thread is done
        }
    }

    /** A partition resource begins a load; loads nest when one resolves into another. */
    void beginPartitionLoad() {
        loadDepth.get()[0]++;
    }

    /**
     * A partition resource's load is done. The outermost one on the thread tells the lifecycle listeners of the
     * partitions it reloaded, so that none is told in the middle of a load.
     */
    void endPartitionLoad() {
        if (--loadDepth.get()[0] > 0) {
            return;
        }
        List<Partition> reloads = reloadsToTell.get();
        if (reloads.isEmpty()) {
            return;
        }
        List<Partition> told = List.copyOf(reloads);
        reloads.clear();
        told.forEach(this::tellReloaded);
    }

    /**
     * Tell {@code listener} when partitions are evicted and reloaded, and when the model is saved (ADR 0019;
     * {@link PartitionLifecycleListener}).
     *
     * @since 2.5.0
     */
    public void addLifecycleListener(PartitionLifecycleListener listener) {
        lifecycleListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Stop telling {@code listener}.
     *
     * @since 2.5.0
     */
    public void removeLifecycleListener(PartitionLifecycleListener listener) {
        lifecycleListeners.remove(listener);
    }

    /**
     * Tell {@code listener} of each lookup across a partition boundary, as the application navigates or calls
     * {@link #resolve}.
     *
     * @since 2.7.0
     */
    public void addAccessListener(PartitionAccessListener listener) {
        accessListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Stop telling {@code listener}.
     *
     * @since 2.7.0
     */
    public void removeAccessListener(PartitionAccessListener listener) {
        accessListeners.remove(listener);
    }

    /** What an eviction pass evicted, as the installed eviction manager tells it, with eviction suspended. */
    private void tellEvicted(List<Partition> partitions) {
        statEvictions.add(partitions.size());
        for (PartitionLifecycleListener listener : lifecycleListeners) {
            listener.evicted(partitions);
        }
    }

    /** A save: told with eviction suspended, as {@link #tellEvicted} is, before the save's own eviction. */
    private void tellSaved() {
        if (lifecycleListeners.isEmpty()) {
            return;
        }
        if (eviction instanceof DefaultEvictionManager dem) {
            dem.runWithoutPasses(() -> lifecycleListeners.forEach(PartitionLifecycleListener::saved));
        } else {
            lifecycleListeners.forEach(PartitionLifecycleListener::saved);
        }
    }

    /** A partition loaded again after an eviction: told with eviction suspended, as {@link #tellEvicted} is. */
    private void tellReloaded(Partition partition) {
        if (lifecycleListeners.isEmpty()) {
            return;
        }
        if (eviction instanceof DefaultEvictionManager dem) {
            dem.runWithoutPasses(() -> lifecycleListeners.forEach(listener -> listener.reloaded(partition)));
        } else {
            lifecycleListeners.forEach(listener -> listener.reloaded(partition));
        }
    }

    /**
     * Evaluate {@code inspection} over this manager's bookkeeping, under the structural lock, for
     * {@link PartitionInvariants}. It must only read: it resolves, loads and changes nothing.
     */
    <T> T inspect(Function<PartitionInvariants.State, T> inspection) {
        return locked(() -> inspection.apply(new PartitionInvariants.State(resourceSet, resolver, bookkeeping, catalog,
                referenceIndex, locationIndex, this::currentLocation, maintenanceCore, eviction,
                bookkeeping.containingPartitions(),
                decidedIds.isEmpty() && !evictionDeferred)));
    }

    /** The fragment-root id if {@code uri} addresses a partition file, else {@code null}. */
    private String partitionIdFromUri(URI uri) {
        return resolver.fragmentRootIdIfPartition(uri);
    }
}
