// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.emf.common.notify.Notification;
import org.eclipse.emf.common.notify.Notifier;
import org.eclipse.emf.common.notify.impl.AdapterImpl;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.FeatureMap;
import org.eclipse.emf.ecore.util.InternalEList;
import org.eclipse.emf.ecore.xmi.XMLHelper;
import org.eclipse.emf.ecore.xmi.XMLResource;
import org.eclipse.emf.ecore.xmi.impl.XMIHelperImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceImpl;

/**
 * A partition's resource: UUID XMI, registered on load (§10.5), and released on unload (§7.3).
 *
 * <p>Split out of {@link DefaultPartitionManager} (docs/research/design-review.md, item 6): what a partition's
 * resource does on load and unload, the dead-copy guard, and the helpers its unload uses.
 */
final class PartitionResource extends XMIResourceImpl {

    /** The partition this resource backs, once registered; read without the structural lock. */
    volatile DefaultPartition partition;

    private final DefaultPartitionManager manager;

    PartitionResource(URI uri, DefaultPartitionManager manager) {
        super(uri);
        this.manager = manager;
    }

    @Override
    protected boolean useUUIDs() {
        return true;
    }

    /**
     * Save with each {@code href} written where its target is now (design review, section 9, lever 2): a reference
     * to an object not loaded is a proxy, and the URI it carries in memory may name where the object was. The save
     * writes the location the manager derives instead ({@link DefaultPartitionManager#currentLocation}), relative
     * to this partition as EMF writes it.
     */
    @Override
    public void doSave(java.io.OutputStream outputStream, Map<?, ?> options) throws java.io.IOException {
        Map<Object, Object> derived = new java.util.HashMap<>(options == null ? Map.of() : options);
        derived.putIfAbsent(XMLResource.OPTION_URI_HANDLER, new org.eclipse.emf.ecore.xmi.impl.URIHandlerImpl() {
            @Override
            public URI deresolve(URI uri) {
                return super.deresolve(manager.currentLocation(uri));
            }
        });
        super.doSave(outputStream, derived);
    }

    /**
     * Reads a feature map's entries as they are. EMF's save reads every other reference without resolving it, but asks
     * a feature map for each entry with a call that resolves it, so writing one partition loaded every partition its
     * feature maps link to. A proxy is written by the URI it carries, as {@link #doSave} derives it.
     */
    @Override
    protected XMLHelper createXMLHelper() {
        return new XMIHelperImpl(this) {
            @Override
            public Object getValue(EObject object, EStructuralFeature feature) {
                Object value = super.getValue(object, feature);
                return value instanceof FeatureMap.Internal map ? map.basicList() : value;
            }
        };
    }

    /**
     * An object this partition no longer holds may have moved to another partition since the last
     * save (a reparent, §9.4). Referrers keep proxies to its old location until the save rewrites
     * them, and EMF matches a proxy to its object only by resolving it: an opposite update (clearing
     * a moved book's author, say) would miss it and leave a dangling entry. IDs are unique across
     * the model, so look the ID up in the other loaded partitions before giving up; but not while this
     * one is loading, whose own references name its own objects (finding 57).
     */
    @Override
    public EObject getEObject(String uriFragment) {
        EObject found = super.getEObject(uriFragment);
        return found != null ? found : manager.relocated(this, uriFragment);
    }

    /**
     * Loads with {@code options} over the resource set's load options, so every load of a partition (on demand, or a
     * referrer loaded by Tessera itself) gets the same defaults, among them deferred ID references.
     */
    @Override
    public void load(Map<?, ?> options) throws IOException {
        Map<Object, Object> effective = withDefaults(options);
        loadAndRegister(() -> super.load(effective));
    }

    /** {@code options} over the resource set's load options; {@code options} wins where both set one. */
    Map<Object, Object> withDefaults(Map<?, ?> options) {
        Map<Object, Object> effective = new java.util.HashMap<>();
        if (getResourceSet() != null) {
            effective.putAll(getResourceSet().getLoadOptions());
        }
        if (options != null) {
            effective.putAll(options);
        }
        return effective;
    }

    /**
     * Load this partition from {@code stored}, its stored copy's bytes as read beforehand: a plan that reloads it
     * reads them before it changes anything, so a read that fails stops the plan with nothing changed
     * ({@link Repartitioner#apply}).
     */
    void loadFrom(byte[] stored) throws IOException {
        loadAndRegister(() -> super.load(new java.io.ByteArrayInputStream(stored), withDefaults(Map.of())));
    }

    private interface Load {
        void run() throws IOException;
    }

    private void loadAndRegister(Load load) throws IOException {
        // Deserializing the graph (and any eviction the register-on-load triggers)
        // fires ADD/SET/REMOVE notifications that are framework churn, not user edits.
        // Keep them out of the maintenance delta stream (§6.1) — otherwise every lazy
        // load floods maintenance, and under eviction reconciliation never converges.
        var changeSource = manager.changeSourceOrNull();
        if (changeSource != null) {
            changeSource.suspend();
        }
        manager.beginPartitionLoad();
        try {
            try {
                IOException[] unread = new IOException[1];
                // Unrecorded: an application's transaction that collects notifications would otherwise keep the
                // loaded root in them until it closes, and so the whole partition, evicted or not.
                manager.unrecorded(() -> {
                    long start = System.nanoTime();
                    try {
                        load.run();
                    } catch (IOException e) {
                        unread[0] = e;
                        return;
                    }
                    long read = System.nanoTime();
                    manager.onPartitionLoaded(this); // register-on-load (§10.5), which reads the sidecars
                    manager.recordLoad(read - start, System.nanoTime() - read);
                });
                if (unread[0] != null) {
                    throw unread[0];
                }
            } catch (IOException | RuntimeException failed) {
                // EMF marks a resource it could not read loaded, and empty, and a lazy load's proxy resolution hides
                // the failure: navigation would see an unresolved proxy, and no later access would read it again.
                // A sidecar read that fails while registering it leaves it loaded and unmanaged, or registered with
                // part of its records. Put it back to unloaded, as an evicted partition is, so the next access reads
                // it again.
                if (isLoaded()) {
                    manager.unloadAfterFailedRead(this);
                }
                throw failed; // to the caller; one that swallows it reports it (DefaultPartitionManager.readFailed)
            }
        } finally {
            if (changeSource != null) {
                changeSource.resume();
            }
            manager.endPartitionLoad(); // the outermost load tells the lifecycle listeners of its reloads (ADR 0019)
        }
    }

    /**
     * EMF's unload turns this partition's objects into proxies <em>in place</em>, contents and all, so the
     * two things that still point at its root - the parent's containment list, and this partition's record -
     * would keep the whole unloaded tree in memory, however many partitions were evicted. Point both at a
     * fresh, empty proxy with the same URI instead (§7.3). The old tree keeps its contents, so code still walking
     * it down (a traversal that triggered the eviction) carries on, and it becomes garbage when that code lets go.
     * But each of its objects lets go of its container: one that something else keeps, a cross-reference from a
     * partition that stays loaded above all, then keeps only itself and what it contains, not the whole unloaded
     * tree through its container chain. Without that, a writer in the root holding books from every branch kept a
     * dead copy of every branch it had ever loaded. Runs on whichever thread unloads, so it takes no manager lock.
     *
     * <p>The parent is found before EMF's unload, which can clear a root's container, and found as the
     * <em>live</em> object whose list holds the root: where the containment has a container reference as its
     * opposite, a partition loaded from disk names its parent by {@code href}, so its root's container is a
     * proxy for the parent rather than the parent itself.
     */
    /**
     * Unloading this partition (an eviction, a refresh, or an application's own call) begins here, before
     * anything is unloaded. One made in this session and never saved cannot be unloaded: it has no stored copy,
     * so it would be lost, and its parent's reference to it saved dangling.
     */
    @Override
    protected Notification setLoaded(boolean loaded) {
        DefaultPartition owner = partition;
        if (!loaded && isLoaded() && owner != null) {
            switch (owner.state()) {
                case NEW -> throw new IllegalStateException("partition " + owner.id()
                        + " has never been saved: unloading it would lose it; save first");
                case LOADED -> owner.moveTo(PartitionState.EVICTED);
                default -> { } // deleted or released: the manager is already letting go of it
            }
        }
        return super.setLoaded(loaded);
    }

    @Override
    protected void doUnload() {
        List<EObject> dead = new ArrayList<>(); // this partition's own objects, top-down: dead copies once unloaded
        getAllProperContents(getContents()).forEachRemaining(dead::add);
        List<EObject> roots = new ArrayList<>(getContents());
        List<InternalEObject> parents = new ArrayList<>(roots.size());
        List<EReference> features = new ArrayList<>(roots.size());
        for (EObject root : roots) {
            parents.add(liveContainer(root));
            features.add(root.eContainmentFeature()); // reads the container's class; never resolves
        }
        manager.unrecorded(super::doUnload); // as the load: no transaction keeps the evicted tree in its notifications
        for (int i = 0; i < roots.size(); i++) {
            EObject root = roots.get(i);
            EObject stub = EcoreUtil.create(root.eClass());
            ((InternalEObject) stub).eSetProxyURI(((InternalEObject) root).eProxyURI());
            replaceInContainer(parents.get(i), features.get(i), root, stub);
            DefaultPartition owner = partition;
            if (owner != null) {
                owner.unloaded(stub);
                if (parents.get(i) != null && parents.get(i).eResource() instanceof PartitionResource holder
                        && holder.partition != null) {
                    manager.recordContainingPartition(owner.id(), holder.partition.id()); // for its reload's pass
                }
            }
        }
        // Each dead copy lets go of its container, top-down, so one still held keeps no more than its own subtree. The
        // roots' containers went with the swap above; a dead container is in no resource now, so this attaches and
        // detaches nothing, and with their adapters cleared by EMF's unload no notification is made.
        for (EObject object : dead) {
            InternalEObject copy = (InternalEObject) object;
            if (copy.eInternalContainer() != null) {
                copy.eBasicSetContainer(null, -1, null);
            }
        }
        if (manager.staleWritePolicy() == StaleWritePolicy.REJECT) {
            for (EObject object : dead) {
                object.eAdapters().add(StaleWriteGuard.INSTANCE); // EMF's unload cleared their adapters
            }
        }
    }

    /**
     * Rejects a write to a dead copy ({@link StaleWritePolicy#REJECT}): a change to an attribute, a containment or a
     * one-way reference of an object unloaded with its partition. Two changes EMF makes to a dead copy itself pass:
     * to a two-way reference, when a live object changes the other end; and removing a live child from its
     * containment, when {@code eContainer()} resolves the dead copy a child of another partition still names as its
     * container, and moves the child to the live one. A one-way reference has no other end, so EMF never writes to
     * it on its own: a write to one is the application's.
     */
    private static final class StaleWriteGuard extends AdapterImpl {

        /** Stateless: one for every dead copy of every manager. */
        static final StaleWriteGuard INSTANCE = new StaleWriteGuard();

        @Override
        public void notifyChanged(Notification notification) {
            if (notification.isTouch() || notification.getEventType() == Notification.RESOLVE
                    || notification.getEventType() == Notification.REMOVING_ADAPTER) {
                return;
            }
            Object feature = notification.getFeature();
            boolean ownState = feature instanceof EAttribute
                    || feature instanceof EReference reference && (reference.isContainment()
                            || !reference.isContainer() && reference.getEOpposite() == null);
            if (!ownState || !(notification.getNotifier() instanceof InternalEObject dead)) {
                return;
            }
            if (notification.getEventType() == Notification.REMOVE
                    && notification.getOldValue() instanceof InternalEObject child
                    && child.eInternalContainer() != null && child.eInternalContainer() != dead
                    && !child.eInternalContainer().eIsProxy()) {
                return; // EMF moving a live child to its live container, resolving the dead copy it named (eContainer)
            }
            throw new StaleObjectException(dead.eClass().getName() + "." + ((EStructuralFeature) feature).getName()
                    + " was changed on a dead copy of " + dead.eProxyURI() + ": its partition was unloaded while this"
                    + " reference was kept, so the change would be lost. Re-navigate to the live object, or hold its"
                    + " partition while you keep the object (DefaultPartitionManager.hold).", dead,
                    (EStructuralFeature) feature);
        }

        @Override
        public boolean isAdapterForType(Object type) {
            return type == StaleWriteGuard.class;
        }

        @Override
        public void setTarget(Notifier newTarget) {
            // one guard for every dead copy: no single target
        }
    }

    /**
     * The object whose containment list or reference holds {@code root}: its container, or, when that is a proxy
     * (a partition loaded from disk whose containment has a container reference as its opposite), the live object
     * the proxy stands for, if its partition is loaded. Never loads anything; {@code null} if there is no live
     * parent, which then holds no tree to release.
     */
    private static InternalEObject liveContainer(EObject root) {
        InternalEObject container = ((InternalEObject) root).eInternalContainer();
        if (container == null || !container.eIsProxy()) {
            return container;
        }
        Resource rootResource = root.eResource();
        ResourceSet set = rootResource == null ? null : rootResource.getResourceSet();
        URI uri = container.eProxyURI();
        if (set == null || uri == null) {
            return null;
        }
        Resource parentResource = set.getResource(uri.trimFragment(), false);
        if (parentResource == null || !parentResource.isLoaded()) {
            return null;
        }
        EObject live = parentResource.getEObject(uri.fragment());
        return live == null || live.eIsProxy() ? null : (InternalEObject) live;
    }

    /**
     * Puts {@code replacement} where {@code object} sits in {@code container}'s {@code containment}. A set, not a
     * remove and add, so an iterator over that list stays valid; and with the container's delivery off, so neither
     * maintenance (§6.1) nor modification tracking sees it: the container's serialized form, an {@code href} to the
     * same URI, does not change.
     */
    static void replaceInContainer(InternalEObject container, EReference containment, EObject object,
                                           EObject replacement) {
        if (container == null || containment == null) {
            return;
        }
        boolean deliver = container.eDeliver();
        boolean replacementDelivers = replacement.eDeliver();
        container.eSetDeliver(false);
        // Linking the replacement attaches it to the container's resource, modification-tracking adapter and
        // all, and its own notification of its new container would then mark that resource modified.
        replacement.eSetDeliver(false);
        try {
            if (containment.isMany()) {
                @SuppressWarnings("unchecked")
                InternalEList<EObject> children = (InternalEList<EObject>) container.eGet(containment, false);
                int index = children.basicIndexOf(object);
                if (index >= 0) {
                    children.setUnique(index, replacement);
                }
            } else if (container.eGet(containment, false) == object) {
                container.eSet(containment, replacement);
            }
        } finally {
            container.eSetDeliver(deliver);
            replacement.eSetDeliver(replacementDelivers);
        }
    }
}
