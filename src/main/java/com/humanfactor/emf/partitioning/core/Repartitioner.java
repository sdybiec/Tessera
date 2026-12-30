// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMLResource;

import com.humanfactor.emf.partitioning.internal.FeatureMaps;

/**
 * How {@link DefaultPartitionManager} cuts the model into partitions and changes the cut (spec §5, §6.3, §14): the
 * save's reconcile, the {@link Repartition} plans a split, a merge, the reconcile, a refresh and a release build, and
 * {@link #apply}, which makes a plan's change to every record of where objects are, in one order. Split out of the
 * manager (docs/research/design-review.md, items 2 and 6); refresh and release joined it later (section 9, lever 1).
 * It works on the manager's registry, persistence, maintenance and references.
 */
final class Repartitioner {

    private final DefaultPartitionManager m;

    /** How many plans are being applied: while one is, the sidecars keep what it read ({@link SidecarBudget}). */
    private int applying;

    Repartitioner(DefaultPartitionManager manager) {
        this.m = manager;
    }

    /** Whether a plan is being applied, on this thread or another, under the manager's lock. */
    boolean applying() {
        return applying > 0;
    }

    /**
     * Enforcement phase (spec §6.3): materialize partitions for objects that
     * became fragment roots since the last save, and delete partitions whose root
     * was removed from containment.
     */
    void reconcile() {
        Repartition plan = new Repartition();
        List<EObject> newRoots = m.maintenanceCore.drainNewFragmentRoots();
        for (EObject newRoot : newRoots) {
            if (newRoot.eIsProxy()) {
                continue; // a proxy resolved under observation (e.g. re-attach navigation), not a new root
            }
            if (newRoot.eResource() == null) {
                // Added and removed again since the last save (an undo, say): not in the model. Making it a
                // partition would give it a new id, which a redo putting it back would then keep.
                continue;
            }
            if (m.bookkeeping.containsRoot(newRoot)) {
                continue; // already its own partition
            }
            DefaultPartition owner = m.bookkeeping.byResource(newRoot.eResource());
            if (owner != null && owner.root() == newRoot) {
                continue; // already the root of a managed partition
            }
            plan.newRoots.add(newRoot);
        }
        ModelMembership membership = m.membership(); // before the removals are drained
        List<EObject> removals = m.maintenanceCore.drainRemovals();
        List<EObject> referenceUpdates = m.maintenanceCore.drainReferenceUpdates();
        try {
            plan(plan, membership, removals, referenceUpdates);
        } catch (RuntimeException | Error failed) {
            // Planning reads too: the partitions nested in a removed subtree are loaded to be deleted. One that fails
            // to load stops the save before it changed anything, and maintenance keeps what it drained (finding 62).
            m.maintenanceCore.requeue(newRoots, removals, referenceUpdates);
            throw failed;
        }
        // A plan stopped before it changed anything (a read failed) acts on none of this: maintenance keeps it.
        apply(plan, () -> m.maintenanceCore.requeue(newRoots, removals, referenceUpdates));
    }

    /** The removals' and reparents' part of {@link #reconcile}'s plan. */
    private void plan(Repartition plan, ModelMembership membership, List<EObject> removals,
            List<EObject> referenceUpdates) {
        for (EObject removed : removals) {
            // EMF signals a move as a removal and an add. A moved object is still in the model: it may
            // root a partition now (promoted after the move), which must not be taken for an orphan.
            if (membership.of(removed).inModel()) {
                continue;
            }
            DefaultPartition orphan = partitionRootedAt(removed);
            if (orphan != null && stillContained(orphan, removed)) {
                continue; // a partition root moved, then evicted: the eviction detached the object recorded here
            }
            if (orphan != null) {
                plan.deletions.putIfAbsent(orphan.id(), orphan);
            }
            for (DefaultPartition nested : nestedPartitions(removed)) { // its subtree left the model with it
                plan.deletions.putIfAbsent(nested.id(), nested);
            }
        }
        // A reparent may have changed an object's partition (§9.4). Referrers hold it either resolved
        // (re-serialized with the new location once marked dirty) or as a proxy to its old location,
        // loaded or not. Those proxies are rewritten, found through the reverse-reference index, or a
        // stale href would be persisted and fail to resolve after a reopen. Only a moved object (removed
        // from one container and added to another, as EMF signals a move) can have such proxies: a new
        // one has no referrers on disk, and consulting the index for it would build the index's whole
        // reverse map on a save that only added objects.
        Set<EObject> removedSet = Collections.newSetFromMap(new IdentityHashMap<>());
        removedSet.addAll(removals);
        for (EObject reparented : referenceUpdates) {
            if (removedSet.contains(reparented)) {
                plan.rehome.add(reparented);
            }
            plan.reparented.add(reparented);
        }
    }

    /**
     * A change to how the model is cut into partitions (spec §5, §6.3, §14), or to which of its partitions are in
     * memory and as what, which {@link #apply} makes to every record of where objects are, in one order
     * (docs/research/design-review.md, item 2, and section 9, lever 1). A split, a merge, the save's reconcile, a
     * refresh, a release and a delete each build one.
     */
    static final class Repartition {
        /** Partitions whose queued deletes are undone (an unsaved merge or removal): their sidecar entries return. */
        final Set<String> undoDeletes = new LinkedHashSet<>();
        /** Partitions let go of (a release): unloaded, out of the resource set and the registry. */
        final List<DefaultPartition> releases = new ArrayList<>();
        /** Partitions whose stored copies replace what is in memory (a refresh): unloaded and loaded again. */
        final List<DefaultPartition> reloads = new ArrayList<>();
        /** Partitions merged since the save whose merge is undone: loaded again from their stored copies. */
        final Set<String> restores = new LinkedHashSet<>();
        /** Objects to become partitions of their own, in their parent's model. */
        final List<EObject> newRoots = new ArrayList<>();
        /** Partitions whose roots go back into the partition that holds them; then they are deleted. */
        final List<DefaultPartition> merges = new ArrayList<>();
        /** Objects that moved: their referrers' proxies must follow them. New roots and merged roots join them. */
        final Set<EObject> rehome = Collections.newSetFromMap(new IdentityHashMap<>());
        /** Objects added to a container since the last save: what references them is marked for saving. */
        final List<EObject> reparented = new ArrayList<>();
        /** Partitions to delete: removed from the model, or merged. */
        final Map<String, DefaultPartition> deletions = new LinkedHashMap<>();
        /**
         * The model whose stored copies a merge or a reconcile left for the save are deleted now (a delete of the
         * model), or {@code null}.
         */
        String purgePendingOf;
        /** Partitions deleted now, with their stored copies (a delete of the model): no save follows to do it. */
        final List<DefaultPartition> purges = new ArrayList<>();
        /** Partitions not registered, known from the catalog, whose stored copies are deleted now (a delete). */
        final Set<String> purgeStored = new LinkedHashSet<>();
        /** For each merged partition's ID, the ID of the partition that took in its content. */
        final Map<String, String> mergedInto = new LinkedHashMap<>();
        /** Whether to hold the partitions made resident until the caller releases its operands. */
        boolean holdOperands;
        /** The partitions made, in the order of {@link #newRoots}. */
        final List<DefaultPartition> created = new ArrayList<>();
        /**
         * The partitions whose objects in memory were replaced or let go of: reloaded, restored, released, or split
         * out since the save and undone. What still refers to their old objects (an undo history) is told.
         */
        final Set<String> reloaded = new LinkedHashSet<>();
    }

    /**
     * A refresh of {@code partition} (spec §13.5): its stored copy replaces what is in memory, and with it go its
     * unsaved changes, the merges into it among them, which bring the merged partitions back. What the stored copy
     * holds that a split took out since is found when it is loaded ({@link #apply}, step 4).
     */
    Repartition refreshPlan(DefaultPartition partition) {
        Repartition plan = new Repartition();
        plan.undoDeletes.addAll(m.persistence.undoableMergesInto(partition.id()));
        plan.restores.addAll(plan.undoDeletes);
        plan.reloads.add(partition);
        return plan;
    }

    /**
     * A release of the model {@code modelId} (spec §10.5): every partition of it leaves memory, its files kept, and
     * its unsaved deletes (merges, removals) are undone, as the stored model still has those partitions.
     */
    Repartition releasePlan(String modelId) {
        Repartition plan = new Repartition();
        plan.undoDeletes.addAll(m.persistence.undoableOf(modelId));
        plan.releases.addAll(m.membersOf(modelId));
        return plan;
    }

    /**
     * A delete of the model {@code modelId} (spec §10.5): every partition of it goes, from memory and from the store,
     * those known only from the catalog among them, and the stored copies its merges left for the save; then the
     * sidecars are written, as no save follows.
     */
    Repartition deletePlan(String modelId) {
        Repartition plan = new Repartition();
        plan.purgePendingOf = modelId;
        plan.purges.addAll(m.membersOf(modelId));
        plan.purgeStored.addAll(m.catalog.partitionsOf(modelId));
        plan.purges.forEach(each -> plan.purgeStored.remove(each.id()));
        return plan;
    }

    /**
     * Make {@code plan}'s change, in this order, whatever asked for it:
     * <ol>
     *   <li>undo queued deletes: their stored copies stay, their catalog and index entries return;</li>
     *   <li>release: unload, out of the resource set and the registry;</li>
     *   <li>reload: unload, and load from the stored copy, which registers it again;</li>
     *   <li>restore the partitions whose merge is undone: load them, and point what refers to their objects, and
     *       their nested partitions' container references, back at them;</li>
     *   <li>undo the splits a reloaded copy shows were made since it was stored: the split's partition leaves the
     *       model, and what refers to its objects follows them back;</li>
     *   <li>make the new partitions: resources, ids, registry;</li>
     *   <li>merge: roots back into their parents' resources, ids reapplied, index entries merged;</li>
     *   <li>mark the referrers of reparented objects for saving;</li>
     *   <li>re-home: mark for saving every partition, loaded or found through the index, that refers to a moved
     *       object, and, when partitions are deleted, to every object moved since the last save, so the save writes
     *       their hrefs where the objects are now; proxies in memory keep their URIs and resolve there anyway;</li>
     *   <li>re-point the reloaded copies: mark for saving each one with a proxy whose target has moved;</li>
     *   <li>delete: files, registry, index and catalog entries;</li>
     *   <li>delete a model now: the stored copies its merges left, its partitions and their stored copies, those
     *       known only from the catalog, then write the sidecars;</li>
     *   <li>tell the access strategy which partitions' objects were replaced or let go of (finding 47).</li>
     * </ol>
     * Re-homing comes before deleting, so no href is ever left naming a deleted file (finding 18).
     */
    void apply(Repartition plan) {
        apply(plan, () -> { });
    }

    /** {@link #apply(Repartition)}; {@code unapplied} runs if a read fails before the plan has changed anything. */
    void apply(Repartition plan, Runnable unapplied) {
        List<AutoCloseable> held = new ArrayList<>();
        applying++;
        try {
            Map<DefaultPartition, byte[]> stored;
            try {
                readSidecars(plan);
                stored = loadFirst(plan, held);
            } catch (RuntimeException failed) {
                unapplied.run();
                throw failed;
            }
            applyRead(plan, stored);
        } finally {
            applying--;
            for (AutoCloseable hold : held) {
                try {
                    hold.close();
                } catch (Exception e) {
                    throw new IllegalStateException("releasing a plan's hold failed", e);
                }
            }
        }
    }

    /**
     * Read, before {@link #apply} changes anything, the partitions it will read (ADR 0015, step 5): the stored copies
     * it reloads, as bytes, and the partitions re-homing reads, loaded and held resident until the plan ends. A read
     * that fails then stops the plan with nothing changed. While the plan runs, what it holds can take the resident
     * partitions past the budget, as its operands can.
     */
    private Map<DefaultPartition, byte[]> loadFirst(Repartition plan, List<AutoCloseable> held) {
        Map<DefaultPartition, byte[]> stored = new IdentityHashMap<>();
        for (DefaultPartition reload : plan.reloads) {
            URI uri = reload.resource().getURI();
            try (java.io.InputStream in = m.resourceSet.getURIConverter().createInputStream(uri)) {
                stored.put(reload, in.readAllBytes());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException("failed to read partition " + reload.id() + " to reload it", e);
            }
        }
        List<EObject> moving = new ArrayList<>(plan.rehome);
        moving.addAll(plan.newRoots);
        plan.merges.forEach(merged -> moving.add(merged.root()));
        if (!plan.deletions.isEmpty()) {
            moving.addAll(m.maintenanceCore.pendingMoves());
        }
        if (!moving.isEmpty() && m.eviction instanceof com.humanfactor.emf.partitioning.eviction.DefaultEvictionManager dem) {
            Set<DefaultPartition> holding = Collections.newSetFromMap(new IdentityHashMap<>());
            m.crossReferences.loadReferrersOf(moving, partition -> {
                if (holding.add(partition)) {
                    held.add(dem.hold(partition));
                }
            });
        } else if (!moving.isEmpty()) {
            m.crossReferences.loadReferrersOf(moving, partition -> { }); // nothing evicts them before re-homing
        }
        return stored;
    }

    /** {@link #apply}, once what it reads is read. */
    private void applyRead(Repartition plan, Map<DefaultPartition, byte[]> stored) {
        m.persistence.undoDeletes(plan.undoDeletes);
        for (DefaultPartition released : plan.releases) {
            plan.reloaded.add(released.id());
            released.moveTo(PartitionState.RELEASED); // first: the unload below is not an eviction
            Resource resource = released.resource();
            if (resource.isLoaded()) {
                resource.unload();
            }
            m.resourceSet.getResources().remove(resource); // keep the file, drop the handle
            m.unregister(released);
        }
        List<DefaultPartition> reloaded = new ArrayList<>();
        for (DefaultPartition refreshed : plan.reloads) {
            Resource resource = refreshed.resource();
            if (resource.isLoaded()) {
                resource.unload(); // drop stale content and unsaved edits
            }
            byte[] bytes = stored.get(refreshed);
            if (bytes != null && resource instanceof PartitionResource partitionResource) {
                try {
                    partitionResource.loadFrom(bytes); // as read before the plan began; onPartitionLoaded: CAS token
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException("failed to reload partition " + refreshed.id(), e);
                }
            } else {
                m.ensureLoaded(resource); // reload; onPartitionLoaded refreshes the CAS token (§13.5)
            }
            reloaded.add(refreshed);
        }
        if (!plan.restores.isEmpty()) {
            restoreUnmerged(plan.restores);
            for (String id : plan.restores) {
                DefaultPartition restored = m.bookkeeping.byId(id);
                if (restored != null && restored.isLoaded()) {
                    reloaded.add(restored); // loaded from its stored copy, which holds what was split out of it since
                }
            }
        }
        reloaded.forEach(each -> plan.reloaded.add(each.id()));
        boolean unsplit = !reloaded.isEmpty() && undoSplitsOutOf(reloaded, plan.reloaded);
        for (EObject root : plan.newRoots) {
            DefaultPartition created = materializePartition(root, captureIds(root), m.modelIdOf(root)); // same model
            plan.created.add(created);
            if (plan.holdOperands) {
                m.holdOperand(created);
            }
            EObject container = root.eContainer();
            if (container != null && container.eResource() != null) {
                container.eResource().setModified(true); // the parent now references it by href
            }
            plan.rehome.add(root);
        }
        for (DefaultPartition merged : plan.merges) {
            EObject root = merged.root();
            for (DefaultPartition child : childPartitions(merged)) {
                // A partition nested in the merged one names its parent by href, in its stored copy and, once loaded
                // from it, in its root's container proxy: an href to the merged partition's file, which is about to
                // go. Resolve it while that file is this partition's, and mark the child for saving, so the save
                // writes where its parent is now (finding 40).
                child.root().eContainer();
                child.resource().setModified(true);
            }
            Resource parentResource = root.eContainer().eResource();
            DefaultPartition parent = m.bookkeeping.byResource(parentResource);
            Map<EObject, String> capturedIds = captureIds(root); // preserve ids across the move (§9.3)
            merged.resource().getContents().remove(root); // reverts to the parent's resource
            reapplyIds(root, capturedIds);
            parentResource.setModified(true);
            // The parent now holds the merged objects' references. Its index entry is recorded at its next save;
            // until then, keep them indexed, or a target of theirs that moves before that save is not found for
            // re-homing and its referrer keeps a stale proxy.
            m.referenceIndex.mergeInto(merged.id(), parent.id());
            plan.mergedInto.put(merged.id(), parent.id());
            plan.rehome.add(root);
            plan.deletions.putIfAbsent(merged.id(), merged);
        }
        m.crossReferences.markInboundReferencesDirty(plan.reparented); // one pass over the loaded resources for all
        List<EObject> rehome = new ArrayList<>(plan.rehome);
        if (!plan.deletions.isEmpty()) {
            // An object moved out of a partition being deleted is re-homed at the save, and until then its
            // referrers' hrefs name that partition's file. Re-home the pending moves now.
            for (EObject moved : m.maintenanceCore.pendingMoves()) {
                if (plan.rehome.add(moved)) {
                    rehome.add(moved);
                }
            }
        }
        if (!rehome.isEmpty()) {
            m.crossReferences.updateReferrers(rehome); // one pass over the loaded partitions for all of them
        }
        if (!plan.reloads.isEmpty()) {
            // A stored copy names each target where it was at the last save. A split or a merge since then moved
            // some, and pointed every reference at them when it was made: these must follow again, or the save
            // stores them naming a partition that no longer holds the target, or a file it deletes. A split undone
            // above moved its objects back, for every loaded partition that refers to them.
            Map<URI, URI> now = new HashMap<>();
            List<Resource> repoint = new ArrayList<>();
            if (unsplit) {
                repoint.addAll(loadedPartitionResources());
            } else {
                plan.reloads.forEach(each -> repoint.add(each.resource()));
            }
            for (Resource each : repoint) {
                m.crossReferences.repoint(each, uri -> now.computeIfAbsent(uri, this::whereNow));
            }
        }
        // Their stored copies stay until the save has written what took in their content (PartitionPersistence).
        for (DefaultPartition deleted : plan.deletions.values()) {
            m.deletePartition(deleted, plan.mergedInto.get(deleted.id()));
        }
        if (plan.purgePendingOf != null || !plan.purges.isEmpty() || !plan.purgeStored.isEmpty()) {
            purge(plan);
        }
        if (!plan.reloaded.isEmpty()) {
            m.access.onReloaded(plan.reloaded); // what still refers to their old objects (an undo history) lets go
        }
    }

    /**
     * Read, before {@link #apply} changes anything, the sidecar entries it may read: a read that fails then stops the
     * plan with nothing changed (PartitionReadException), where one part way would leave it half made. A sidecar
     * keeps the shards it reads, so the plan reads nothing of them again. Re-homing looks up referrers in the whole
     * reverse index, and where objects are now in the whole location index: a plan that re-homes or re-points reads
     * both whole, once a session, as the first re-home would.
     */
    private void readSidecars(Repartition plan) {
        Set<String> ids = new LinkedHashSet<>(plan.undoDeletes);
        plan.releases.forEach(each -> ids.add(each.id()));
        plan.reloads.forEach(each -> ids.add(each.id()));
        ids.addAll(plan.restores);
        for (EObject root : plan.newRoots) {
            String id = DefaultPartitionManager.idOf(root);
            if (id != null) {
                ids.add(id);
            }
        }
        for (DefaultPartition merged : plan.merges) {
            ids.add(merged.id());
            EObject container = merged.root().eContainer();
            DefaultPartition parent = container == null ? null : m.bookkeeping.byResource(container.eResource());
            if (parent != null) {
                ids.add(parent.id());
            }
        }
        ids.addAll(plan.deletions.keySet());
        plan.purges.forEach(each -> ids.add(each.id()));
        ids.addAll(plan.purgeStored);
        for (String id : ids) {
            m.catalog.modelIdOf(id);
            m.referenceIndex.targetsOf(id);
            m.locationIndex.objectsOf(id);
        }
        if (!plan.rehome.isEmpty() || !plan.reparented.isEmpty() || !plan.newRoots.isEmpty() || !plan.merges.isEmpty()
                || !plan.deletions.isEmpty() || !plan.reloads.isEmpty() || !plan.restores.isEmpty()) {
            m.referenceIndex.readAll();
            m.locationIndex.readAll();
        }
    }

    /**
     * {@link #apply}'s delete of a model, which no save follows: the stored copies its merges left for the save, its
     * partitions with theirs, and those known only from the catalog; then the sidecars. A delete that fails stops it,
     * as before the plan: a partition's that failed is left for the next save, and the rest stay as they were.
     */
    private void purge(Repartition plan) {
        if (plan.purgePendingOf != null) {
            m.persistence.deletePendingOf(plan.purgePendingOf);
        }
        for (DefaultPartition partition : plan.purges) {
            m.persistence.deletePartitionNow(partition); // its file, registry, counters, index, catalog, locations
        }
        for (String id : plan.purgeStored) {
            m.persistence.deleteUnregisteredPartition(id); // not loaded this session: known from the catalog
        }
        m.referenceIndex.save();
        m.catalog.save();
        m.locationIndex.save();
    }

    /**
     * After a reload of the partitions in {@code reloaded} from their stored copies (the refreshed one, and those whose
     * merge into it the refresh undid): a partition whose root one of those copies holds itself was split out of it
     * since that copy was written, an unsaved change like any other, and is dropped with them. Left registered, it
     * would be saved beside the copy that holds its content. Adds the IDs of those dropped to {@code undoneIds}, and
     * returns whether there were any.
     */
    private boolean undoSplitsOutOf(List<DefaultPartition> reloaded, Set<String> undoneIds) {
        List<EObject> back = new ArrayList<>();
        for (DefaultPartition holder : reloaded) {
            if (!(holder.resource() instanceof XMLResource xml)) {
                continue;
            }
            for (DefaultPartition each : m.bookkeeping.snapshot()) {
                EObject inline = reloaded.contains(each) ? null : xml.getIDToEObjectMap().get(each.id());
                if (inline != null && !inline.eIsProxy() && inline.eResource() == xml) {
                    m.persistence.undoSplit(each, holder.id());
                    undoneIds.add(each.id());
                    back.add(inline);
                }
            }
        }
        if (!back.isEmpty()) {
            // Their objects are back where the reloaded copies hold them. A referrer the index names may have stored a
            // reference to the split's partition (a save that failed after writing it) and been evicted since: it is
            // loaded and rewritten, as for a merge. Loaded referrers are rewritten by the re-pointing step.
            m.crossReferences.updateReferrers(back);
        }
        return !back.isEmpty();
    }

    private List<Resource> loadedPartitionResources() {
        List<Resource> loaded = new ArrayList<>();
        for (DefaultPartition each : m.bookkeeping.snapshot()) {
            if (each.isLoaded()) {
                loaded.add(each.resource());
            }
        }
        return loaded;
    }

    /**
     * Where the object a proxy names is now, as a proxy URI: in the loaded partition that holds an object with its
     * ID, if that is not the partition the URI names; else, if the URI names a partition this session merged, in
     * the partition that took in its content; else where the URI says.
     */
    URI whereNow(URI proxyUri) {
        String objectId = proxyUri.fragment();
        String named = m.resolver.fragmentRootIdIfPartition(proxyUri.trimFragment());
        if (objectId == null || named == null) {
            return proxyUri;
        }
        for (DefaultPartition partition : m.bookkeeping.all()) {
            if (partition.isLoaded() && partition.resource() instanceof XMLResource xml) {
                EObject target = xml.getIDToEObjectMap().get(objectId);
                if (target != null && target.eResource() == xml) {
                    return partition.id().equals(named) ? proxyUri : m.resolver.proxyUri(partition.id(), objectId);
                }
            }
        }
        String taker = m.persistence.takerOf(named);
        return taker != null ? m.resolver.proxyUri(taker, objectId) : proxyUri;
    }

    /**
     * After the merges {@code ids} were undone: load the partitions they bring back, which registers them, and point
     * what refers to their objects back at their files. The merges had rewritten those references, and the nested
     * partitions' container references, to the partition the refresh reloaded.
     */
    private void restoreUnmerged(Set<String> ids) {
        List<EObject> roots = new ArrayList<>();
        for (String id : ids) {
            Resource restored = m.resourceSet.getResource(m.resolver.partitionResourceUri(id), true);
            if (restored != null && !restored.getContents().isEmpty()) {
                roots.add(restored.getContents().get(0));
            }
        }
        m.crossReferences.updateReferrers(roots);
        // A partition nested in one brought back names its parent by a container proxy, which the merge resolved and
        // the refresh's unload turned into a proxy to the reloaded partition. Name where the object is now.
        Map<String, URI> moved = new HashMap<>();
        for (EObject root : roots) {
            DefaultPartition restored = m.bookkeeping.byResource(root.eResource());
            for (var it = EcoreUtil.getAllContents(Collections.singleton(root), false); it.hasNext(); ) {
                EObject object = (EObject) it.next();
                String id = DefaultPartitionManager.idOf(object);
                if (restored != null && id != null && object.eResource() == restored.resource()) {
                    moved.put(id, m.resolver.proxyUri(restored.id(), id));
                }
            }
        }
        for (DefaultPartition each : m.bookkeeping.snapshot()) {
            InternalEObject container = each.isLoaded() ? ((InternalEObject) each.root()).eInternalContainer() : null;
            URI now = container != null && container.eIsProxy() ? moved.get(container.eProxyURI().fragment()) : null;
            if (now != null && !now.equals(container.eProxyURI())) {
                // Left as it is: it resolves where its parent is now (lever 2), and the save writes that href.
                each.resource().setModified(true);
            }
        }
    }

    /**
     * Create a partition rooted at {@code root} and recurse into its containment
     * children (spec §5). Object ids are preserved from {@code capturedIds} where
     * present (so re-homing keeps ids stable, §9.3) and generated otherwise.
     */
    DefaultPartition materializePartition(EObject root, Map<EObject, String> capturedIds, String modelId) {
        String id = idFor(root, capturedIds);
        if (m.bookkeeping.containsId(id)) {
            // Two fragment roots sharing an id would map to the same partition file
            // (§9.2) and silently overwrite each other — fatal for many models in one
            // store. Fail fast instead (§9.3 requires globally unique ids).
            throw new IllegalStateException("duplicate fragment-root id '" + id
                    + "': partition files would collide — fragment-root ids must be globally unique");
        }
        // A null modelId means this root starts its own model (§10.5): it becomes the
        // model id its whole partition subtree shares.
        String effectiveModel = modelId != null ? modelId : id;
        // The root is not in a resource yet, so idOf cannot read its id back; park the decided id
        // where the default provider's id function will find it (§9.1).
        m.decidedIds.put(root, id);
        Resource resource;
        try {
            resource = m.createPartitionResource(root, id);
        } finally {
            m.decidedIds.remove(root);
        }
        resource.getContents().add(root); // cross-document containment (§7.2)
        DefaultPartitionManager.setId(resource, root, id);
        DefaultPartition partition = m.register(id, effectiveModel, resource, root);
        fragmentChildren(root, resource, capturedIds, effectiveModel);
        return partition;
    }

    /** Snapshot the stable ids of {@code root}'s subtree before it is moved (§9.3). */
    Map<EObject, String> captureIds(EObject root) {
        Map<EObject, String> ids = new IdentityHashMap<>();
        captureId(ids, root);
        for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
            captureId(ids, it.next());
        }
        return ids;
    }

    private static void captureId(Map<EObject, String> ids, EObject object) {
        String id = DefaultPartitionManager.idOf(object);
        if (id != null) {
            ids.put(object, id);
        }
    }

    private static String idFor(EObject object, Map<EObject, String> capturedIds) {
        String id = capturedIds.get(object);
        return id != null ? id : DefaultPartitionManager.newId();
    }

    /**
     * Recursively walk containment children, moving fragmenting children into new
     * partitions and keeping the rest in the current partition (spec §5).
     */
    private void fragmentChildren(EObject object, Resource currentResource, Map<EObject, String> capturedIds,
                                  String modelId) {
        for (EReference containment : object.eClass().getEAllContainments()) {
            for (EObject child : DefaultPartitionManager.childrenOf(object, containment)) {
                if (m.strategy.isFragmenting(containment)) {
                    materializePartition(child, capturedIds, modelId); // same model, new partition
                    verifyCrossDocumentLink(object, containment, child);
                } else if (m.bookkeeping.containsRoot(child)) {
                    // Already a partition of its own, promoted before this one was made (§14.1): its objects
                    // and their ids stay in its resource, so this partition's ID map must not name them.
                    continue;
                } else {
                    DefaultPartitionManager.setId(currentResource, child, idFor(child, capturedIds));
                    fragmentChildren(child, currentResource, capturedIds, modelId);
                }
            }
        }
    }

    /**
     * Fragmenting a child moves it into its own resource while keeping its parent link via EMF
     * <b>cross-document containment</b> (the parent re-serializes it as an {@code href}, §9.2). That
     * only works if the containment feature's list resolves proxies; a <em>non-resolving</em>
     * generated list ({@code EObjectContainmentEList} rather than its {@code .Resolving} variant)
     * detaches the child instead, silently dropping the parent → child link. Detect that here and
     * fail fast with an actionable message rather than producing an unnavigable model.
     *
     * <p>Dynamic models always support cross-document containment; generated models need
     * {@code containmentProxies="true"} in the genmodel (see {@code docs/tutorial.md}).
     */
    private void verifyCrossDocumentLink(EObject parent, EReference containment, EObject child) {
        if (child.eContainer() == parent) {
            return; // link preserved as cross-document containment — good
        }
        throw new IllegalStateException(
                "fragmenting containment '" + parent.eClass().getName() + "." + containment.getName()
                + "' dropped its parent link: the feature's list does not support cross-document "
                + "containment, so the partition would be unreachable from its parent. If this is a "
                + "generated EMF model, regenerate with containmentProxies=\"true\" in the genmodel "
                + "so the feature uses a resolving list; dynamic models support this already.");
    }

    /** Re-set preserved ids on {@code root}'s subtree in whatever resource it now lives (§9.3). */
    private void reapplyIds(EObject root, Map<EObject, String> capturedIds) {
        reapplyId(root, capturedIds);
        for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
            reapplyId(it.next(), capturedIds);
        }
    }

    private static void reapplyId(EObject object, Map<EObject, String> capturedIds) {
        String id = capturedIds.get(object);
        if (id != null && object.eResource() instanceof XMLResource xml) {
            xml.setID(object, id);
        }
    }

    /**
     * The partition whose root {@code object} is, or null. An unloaded partition's root is a proxy the root index
     * does not hold (§7.3), so a proxy is looked up by its URI, and accepted only if it is that partition's root.
     */
    private DefaultPartition partitionRootedAt(EObject object) {
        DefaultPartition partition = m.bookkeeping.byRoot(object);
        if (partition == null && object.eIsProxy()) {
            String id = m.resolver.fragmentRootIdIfPartition(((InternalEObject) object).eProxyURI().trimFragment());
            DefaultPartition candidate = id != null ? m.bookkeeping.byId(id) : null;
            if (candidate != null && candidate.root() == object) {
                partition = candidate;
            }
        }
        return partition;
    }

    /**
     * Whether {@code partition}, whose root was {@code recorded} when a removal was recorded, is still in the
     * model under another object. Evicting a partition swaps a fresh proxy into its parent's list in place of
     * its old root ({@link PartitionResource#doUnload}), which detaches the old root: a partition root moved and
     * then evicted before the save leaves a removal whose object has no container, while the partition's current
     * root, the proxy, has one.
     */
    private static boolean stillContained(DefaultPartition partition, EObject recorded) {
        EObject current = partition.root();
        return current != null && current != recorded && ((InternalEObject) current).eInternalContainer() != null;
    }

    /**
     * The partitions nested directly in {@code merged}: rooted in its content, not in another nested partition's.
     * Walks containment without resolving; a child not loaded is a proxy in the walk, and is loaded in its place,
     * so its root's container is the live object.
     */
    private List<DefaultPartition> childPartitions(DefaultPartition merged) {
        List<DefaultPartition> children = new ArrayList<>();
        List<EObject> proxies = new ArrayList<>(); // loaded once the walk is done: loading one changes its list
        for (var it = EcoreUtil.getAllContents(Collections.singleton(merged.root()), false); it.hasNext(); ) {
            EObject object = (EObject) it.next();
            if (object.eIsProxy()) {
                if (m.resolver.fragmentRootIdIfPartition(((InternalEObject) object).eProxyURI().trimFragment()) != null) {
                    proxies.add(object);
                }
            } else if (object.eResource() != merged.resource()) {
                DefaultPartition child = m.bookkeeping.byResource(object.eResource());
                if (child != null && child.root() == object) {
                    children.add(child);
                }
                it.prune(); // its content is its own partition's
            }
        }
        for (EObject proxy : proxies) {
            DefaultPartition child = partitionRootedAt(proxy);
            EObject live = linkInPlace(proxy);
            if (child == null && live != null && !live.eIsProxy()) {
                child = m.bookkeeping.byResource(live.eResource());
            }
            if (child != null && child.isLoaded()) {
                m.holdOperand(child); // it must stay loaded until the save writes it
                children.add(child);
            }
        }
        return children;
    }

    /**
     * Every partition rooted inside {@code removed}'s subtree, which left the model with it, for the save to
     * delete. Walks containment without resolving. A nested partition not loaded, never in this session or
     * evicted since, is a proxy in the walk: it is loaded in its place, which registers one never loaded
     * (register-on-load, §10.5) so that it can be deleted with its catalog and index entries, and its own subtree
     * walked. Runs inside {@code save()}, where eviction is
     * deferred, so nothing the walk has reached is unloaded under it.
     */
    private Collection<DefaultPartition> nestedPartitions(EObject removed) {
        Deque<EObject> subtrees = new ArrayDeque<>();
        subtrees.push(removed);
        Map<String, DefaultPartition> nested = new LinkedHashMap<>();
        while (!subtrees.isEmpty()) {
            EObject top = subtrees.pop();
            List<EObject> proxies = new ArrayList<>(); // linked once the walk of this subtree is done
            for (var it = EcoreUtil.getAllContents(Collections.singleton(top), false); it.hasNext(); ) {
                EObject object = (EObject) it.next();
                if (object == top) {
                    continue;
                }
                DefaultPartition partition = partitionRootedAt(object);
                if (partition != null && object.eIsProxy()) {
                    // Evicted: its root is this proxy, swapped in by the unload. Loaded in place like the others
                    // below, or an undo would bring the subtree back holding a proxy to the file the save deletes.
                    nested.putIfAbsent(partition.id(), partition);
                    proxies.add(object);
                    continue;
                }
                if (partition == null && object.eIsProxy()) {
                    URI uri = ((InternalEObject) object).eProxyURI().trimFragment();
                    String id = m.resolver.fragmentRootIdIfPartition(uri);
                    if (id == null || nested.containsKey(id)) {
                        continue;
                    }
                    // A partition this session knows may hold another root object than this proxy: its parent was
                    // evicted and reloaded while it stayed loaded, unsaved perhaps, with no file to load yet.
                    if (m.bookkeeping.byId(id) == null && !m.resourceSet.getURIConverter().exists(uri, null)) {
                        continue;
                    }
                    proxies.add(object);
                    continue;
                }
                if (partition != null && !partition.id().equals(partition.modelId())) {
                    nested.putIfAbsent(partition.id(), partition);
                }
            }
            for (EObject proxy : proxies) {
                // Load it, in its place in the removed subtree: the save deletes its file, and the subtree may come
                // back whole, by an undo or the application adding it again. A proxy to a deleted file could not.
                EObject live = linkInPlace(proxy);
                String id = m.resolver.fragmentRootIdIfPartition(((InternalEObject) proxy).eProxyURI().trimFragment());
                DefaultPartition partition = id == null ? null : m.bookkeeping.byId(id);
                if (partition != null && partition.isLoaded()) {
                    nested.putIfAbsent(partition.id(), partition);
                    subtrees.push(live != null && !live.eIsProxy() ? live : partition.root()); // walk inside it too
                }
            }
        }
        return nested.values();
    }

    /**
     * Load the partition {@code proxy}, a containment proxy in a removed subtree, stands for, and put its live root
     * in the proxy's place, so the subtree holds it whole. Quietly: nothing records it as an edit.
     * Returns the live root, or {@code null} if it cannot be loaded.
     */
    private EObject linkInPlace(EObject proxy) {
        InternalEObject container = ((InternalEObject) proxy).eInternalContainer();
        EReference feature = proxy.eContainmentFeature(); // reads the container's class; never resolves
        EObject live = m.resourceSet.getEObject(((InternalEObject) proxy).eProxyURI(), true);
        if (live != null && !live.eIsProxy()) {
            // With delivery off, as eviction swaps a proxy in: neither maintenance nor a transaction's recorder,
            // which would take it for an edit at the commit, nor modification tracking sees the swap back.
            PartitionResource.replaceInContainer(container, feature, proxy, live);
        }
        return live;
    }
}
