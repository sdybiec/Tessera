// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.InternalEList;
import org.eclipse.emf.ecore.xmi.XMLResource;

import com.humanfactor.emf.partitioning.internal.FeatureMaps;
import com.humanfactor.emf.partitioning.uri.PartitionUriResolver;

/**
 * Cross-partition reference maintenance (spec §9.4): the self-contained skill of inspecting and
 * rewriting a resource's inter-partition proxy references <b>without resolving them</b>. Grouped out
 * of {@link DefaultPartitionManager} because it is a distinct concern built entirely on one delicate
 * idiom — a non-resolving {@code EcoreUtil.getAllContents(resource, false)} walk plus
 * {@code eGet(ref, false)} — and depends only on the registry, the resolver, the reverse index, and
 * the resource set, never mutating the registry itself.
 *
 * <p><b>Runs under the manager's structural lock.</b> Its methods are invoked from locked operations
 * (reconcile, promote/inline, save) and {@link #updateReferrers} may trigger a lazy load via
 * register-on-load, so — like the {@code ResourceSet} it walks — it must not be used concurrently
 * (spec §10.1).
 */
final class CrossReferenceScanner {

    private final ResourceSet resourceSet;
    private final Bookkeeping bookkeeping;
    private final PartitionUriResolver resolver;
    private final ReverseReferenceIndex index;

    CrossReferenceScanner(ResourceSet resourceSet, Bookkeeping bookkeeping,
                          PartitionUriResolver resolver, ReverseReferenceIndex index) {
        this.resourceSet = resourceSet;
        this.bookkeeping = bookkeeping;
        this.resolver = resolver;
        this.index = index;
    }

    /**
     * After a re-home, mark for saving every partition that references an object in {@code moved}'s subtree —
     * including <em>unloaded</em> partitions, located via the persisted reverse-reference index (spec §9.4), which
     * are loaded. The save writes their {@code href}s where the objects are now; their proxies in memory are left as
     * they are, and resolve there too (design review, section 9, lever 2). Only actual referrers are loaded, so lazy
     * loading is preserved for everything else.
     */
    void updateReferrers(EObject moved) {
        updateReferrers(List.of(moved));
    }

    /**
     * {@link #updateReferrers(EObject)} for several moved subtrees at once: the referrers the index names,
     * and one pass over the loaded partitions for all of them.
     *
     * <p>The index is persisted, so it names only references that were on disk at the last save. A
     * reference made since then lives in a loaded partition, and if its target's partition was evicted
     * meanwhile, it is a proxy to the target's old location: a loaded partition holding one is marked too.
     * Without this, a merge after such an eviction saved an href to the deleted partition, and on reload
     * EMF's opposite handling could add the target to a list a second time.
     */
    void updateReferrers(Collection<EObject> moved) {
        Map<String, URI> newUris = new HashMap<>();
        for (EObject root : moved) {
            newLocation(root, newUris);
            for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
                newLocation(it.next(), newUris);
            }
        }
        newUris.forEach(this::rewriteReferrersTo);
        rewriteLoadedProxies(newUris);
    }

    /**
     * Load, before a plan moves anything, what {@link #updateReferrers} will read for {@code moving}: the partitions
     * the moving subtrees hold (walking them loads nested ones), and the stored partitions that refer to an object
     * in them, as the reverse index names them. {@code hold} keeps each resident until the plan ends, so re-homing
     * then reads nothing, and a read that fails stops the plan before it has changed anything.
     */
    void loadReferrersOf(Collection<EObject> moving, java.util.function.Consumer<DefaultPartition> hold) {
        Set<String> ids = new java.util.LinkedHashSet<>();
        for (EObject root : moving) {
            holdPartitionOf(root, hold);
            addId(root, ids);
            for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
                EObject object = it.next();
                holdPartitionOf(object, hold);
                addId(object, ids);
            }
        }
        for (String id : ids) {
            for (String referrerId : index.referrers(id)) {
                Resource resource = referrerResource(referrerId);
                DefaultPartition referrer = resource == null ? null : bookkeeping.byResource(resource);
                if (referrer != null) {
                    hold.accept(referrer);
                }
            }
        }
    }

    private void holdPartitionOf(EObject object, java.util.function.Consumer<DefaultPartition> hold) {
        DefaultPartition partition = bookkeeping.byResource(object.eResource());
        if (partition != null) {
            hold.accept(partition);
        }
    }

    private static void addId(EObject object, Set<String> ids) {
        String id = idOf(object);
        if (id != null) {
            ids.add(id);
        }
    }

    private Map<String, URI> newLocations(Collection<EObject> moved) {
        Map<String, URI> newUris = new HashMap<>();
        for (EObject root : moved) {
            newLocation(root, newUris);
            for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
                newLocation(it.next(), newUris);
            }
        }
        return newUris;
    }

    /** Record where {@code target} now lives, if it has an ID and a managed partition. */
    private void newLocation(EObject target, Map<String, URI> newUris) {
        String targetId = idOf(target);
        if (targetId == null) {
            return;
        }
        DefaultPartition targetPartition = bookkeeping.byResource(target.eResource());
        if (targetPartition != null) {
            newUris.put(targetId, resolver.proxyUri(targetPartition.id(), targetId));
        }
    }

    /** Mark for saving every loaded partition holding a proxy whose ID is in {@code newUris}, at another location. */
    private void rewriteLoadedProxies(Map<String, URI> newUris) {
        if (newUris.isEmpty()) {
            return;
        }
        for (Resource resource : new ArrayList<>(resourceSet.getResources())) {
            if (resource.isLoaded()) {
                rewriteProxiesIn(resource, newUris);
            }
        }
    }

    private void rewriteProxiesIn(Resource resource, Map<String, URI> newUris) {
        if (newUris.isEmpty()) {
            return;
        }
        boolean[] stale = {false};
        forEachCrossReferenceValue(resource, value -> {
            if (value instanceof InternalEObject e && e.eIsProxy() && e.eProxyURI() != null) {
                URI newUri = newUris.get(e.eProxyURI().fragment());
                stale[0] |= newUri != null && !newUri.equals(e.eProxyURI());
            }
        });
        if (stale[0]) {
            resource.setModified(true); // re-saved with the href where the object is now
        }
    }

    /**
     * Mark {@code resource} for saving if a proxy it holds, a cross-reference's or a root's container, names its
     * target anywhere but where {@code now} says it is. For a partition just reloaded
     * ({@link DefaultPartitionManager#refresh}): its stored copy names its targets where they were at the last
     * save. The proxies are left as they are, and resolve where the targets are (design review, section 9, lever 2);
     * the save writes their {@code href}s there.
     */
    boolean repoint(Resource resource, UnaryOperator<URI> now) {
        boolean[] rewritten = {false};
        Consumer<Object> repoint = value -> {
            if (value instanceof InternalEObject e && e.eIsProxy() && e.eProxyURI() != null) {
                URI to = now.apply(e.eProxyURI());
                rewritten[0] |= to != null && !to.equals(e.eProxyURI());
            }
        };
        forEachCrossReferenceValue(resource, repoint);
        for (EObject root : resource.getContents()) {
            repoint.accept(((InternalEObject) root).eInternalContainer()); // named by href where it is a reference
        }
        if (rewritten[0]) {
            resource.setModified(true); // re-saved with the corrected href
        }
        return rewritten[0];
    }

    /**
     * Mark every <em>loaded</em> resource that cross-references anything in {@code moved}'s subtree as
     * modified, so its href is re-serialized on save. Used for a reparent through a non-fragmenting
     * reference, whose id EMF reassigns — best-effort over loaded referrers only (spec §9.4).
     */
    void markInboundReferencesDirty(EObject moved) {
        markInboundReferencesDirty(List.of(moved));
    }

    /**
     * {@link #markInboundReferencesDirty(EObject)} for several reparented subtrees at once: one pass over the loaded
     * resources for all of them, marking exactly the resources that a pass per subtree would. A save reparents every
     * object added since the last one, so a pass per object scanned every loaded object once for each: 200 new
     * objects were 200 full scans, 86% of the save (design review, section 14).
     */
    void markInboundReferencesDirty(Collection<EObject> moved) {
        if (moved.isEmpty()) {
            return;
        }
        Set<EObject> subtrees = Collections.newSetFromMap(new IdentityHashMap<>());
        for (EObject root : moved) {
            if (subtrees.add(root)) { // not already inside another moved subtree
                for (var it = FeatureMaps.allContents(root); it.hasNext(); ) {
                    subtrees.add(it.next());
                }
            }
        }
        for (Resource resource : new ArrayList<>(resourceSet.getResources())) {
            if (resource.isLoaded() && referencesAny(resource, subtrees)) {
                resource.setModified(true);
            }
        }
    }

    /** The stable ids of objects {@code resource} references across a partition boundary (§9.4). */
    Set<String> interPartitionTargets(Resource resource) {
        Set<String> targets = new HashSet<>();
        forEachCrossReferenceValue(resource, value -> addTarget(value, resource, targets));
        return targets;
    }

    private void rewriteReferrersTo(String targetId, URI newUri) {
        for (String referrerId : index.referrers(targetId)) {
            // The target's own partition is a referrer too when the object moved into the partition
            // that referenced it: its proxy to the old location must be rewritten like any other.
            Resource resource = referrerResource(referrerId);
            if (resource == null) {
                continue;
            }
            resource.setModified(true); // re-saved with the href where the object is now, which the save derives
        }
    }

    /**
     * A referrer's resource, loaded. In a session that opened the model cold ({@code attachModel}), a
     * partition is registered only once it has loaded, so an unloaded referrer the index names is not in
     * the registry yet: load it by its partition URI, which registers it (register-on-load, §10.5).
     * {@code null} for an index entry whose partition no longer exists.
     */
    private Resource referrerResource(String referrerId) {
        DefaultPartition referrer = bookkeeping.byId(referrerId);
        if (referrer != null) {
            Resource resource = referrer.resource();
            ensureLoaded(resource);
            return resource;
        }
        URI uri = resolver.partitionResourceUri(referrerId);
        if (!resourceSet.getURIConverter().exists(uri, null)) {
            return null;
        }
        return resourceSet.getResource(uri, true);
    }

    private static boolean referencesAny(Resource resource, Set<EObject> targets) {
        // Traverse WITHOUT resolving proxies: a resolving getAllContents() would load this loaded
        // resource's cross-document containment children (and, under an eviction budget, thrash
        // endlessly loading and re-evicting the whole model). We only inspect this resource's own
        // loaded objects — unloaded referrers are handled via the reverse-reference index (§9.4).
        // As in forEachCrossReferenceValue: snapshot the objects, and read many-valued references
        // through basicIterator(). eGet(ref, false) does not stop a many-valued list from resolving
        // its elements as it is iterated, and resolving loads partitions; under an eviction budget a
        // load evicts another partition, mutating the contents being walked
        // (ConcurrentModificationException).
        for (EObject source : ownContents(resource)) {
            for (EReference ref : source.eClass().getEAllReferences()) {
                if (ref.isContainment() || ref.isContainer()) {
                    continue;
                }
                Object value = source.eGet(ref, false); // do not resolve proxies
                if (ref.isMany()) {
                    for (var vit = ((InternalEList<?>) value).basicIterator(); vit.hasNext(); ) {
                        Object element = vit.next();
                        if (element instanceof EObject e && !e.eIsProxy() && targets.contains(e)) {
                            return true;
                        }
                    }
                } else if (value instanceof EObject e && !e.eIsProxy() && targets.contains(e)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Walk every changeable, non-containment reference value of {@code resource}'s own objects
     * <b>without resolving proxies</b> (spec §9.4), passing each value — or each element of a
     * many-valued reference — to {@code action}. A resolving {@code getAllContents()} would load the
     * resource's cross-document containment children (defeating lazy loading) and could mutate the
     * containment list mid-iteration, so the object list is snapshotted and many-valued references are
     * read via {@code basicIterator()}. Shared by {@link #rewriteProxies} (proxy rewrite on re-home)
     * and {@link #interPartitionTargets} (inter-partition target discovery on save).
     */
    private static void forEachCrossReferenceValue(Resource resource, Consumer<Object> action) {
        for (EObject source : ownContents(resource)) {
            for (EReference ref : source.eClass().getEAllReferences()) {
                if (ref.isContainment() || ref.isContainer() || !ref.isChangeable()) {
                    continue;
                }
                Object value = source.eGet(ref, false); // do not resolve proxies
                if (ref.isMany()) {
                    for (var vit = ((InternalEList<?>) value).basicIterator(); vit.hasNext(); ) {
                        action.accept(vit.next());
                    }
                } else {
                    action.accept(value);
                }
            }
        }
    }

    /**
     * The objects {@code resource} holds itself, without resolving anything: the walk stops at a contained object
     * in another resource, a child partition. A non-resolving walk still descends into a child partition that is
     * loaded, and its references were taken for this partition's: what the reverse-reference index recorded for a
     * partition, and so which partitions a move rewrote, depended on which of its children happened to be loaded.
     * Snapshotted, so that resolving while the caller visits them cannot change the walk.
     */
    private static List<EObject> ownContents(Resource resource) {
        List<EObject> contents = new ArrayList<>();
        for (var it = EcoreUtil.<EObject>getAllContents(resource, false); it.hasNext(); ) {
            EObject object = it.next();
            if (object.eResource() != resource) {
                it.prune(); // a child partition, loaded: its own resource's walk covers it
                continue;
            }
            contents.add(object);
        }
        return contents;
    }

    private static void addTarget(Object value, Resource owner, Set<String> targets) {
        if (!(value instanceof EObject e)) {
            return;
        }
        if (e.eIsProxy()) {
            URI proxyUri = ((InternalEObject) e).eProxyURI();
            if (proxyUri != null && proxyUri.fragment() != null) {
                targets.add(proxyUri.fragment());
            }
        } else if (e.eResource() != owner) {
            String id = idOf(e);
            if (id != null) {
                targets.add(id);
            }
        }
    }

    /** Load a referrer resource on demand (register-on-load re-registers it, §10.5). */
    private void ensureLoaded(Resource resource) {
        if (!resource.isLoaded()) {
            try {
                resource.load(Collections.emptyMap());
            } catch (IOException e) {
                throw new UncheckedIOException("failed to load referrer partition", e);
            }
        }
    }

    private static String idOf(EObject object) {
        return object.eResource() instanceof XMLResource xml ? xml.getID(object) : null;
    }
}
