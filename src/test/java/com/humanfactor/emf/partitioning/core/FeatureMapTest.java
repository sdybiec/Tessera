// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.ExtendedMetaData;
import org.eclipse.emf.ecore.util.FeatureMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.granularity.DefaultGranularityController;
import com.humanfactor.emf.partitioning.granularity.RepartitionAction;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;

/**
 * Models with feature maps, which hold values of several features in one order: here a page's text, links to other
 * pages, and notes it contains.
 *
 * <p>The model: a book of three pages, a partition each. Page 0 holds, in this order, a text, a link to page 1, a
 * note, a link to page 2 and a text.
 */
class FeatureMapTest {

    @TempDir
    Path tmp;

    private final EPackage pkg = EcoreFactory.eINSTANCE.createEPackage();
    private final EClass book = eClass("Book");
    private final EClass page = eClass("Page");
    private final EReference pages = reference(book, "pages", true);
    private final EAttribute name = attribute(page, "name", EcorePackage.Literals.ESTRING, 1);
    private final EAttribute parts = attribute(page, "parts", EcorePackage.Literals.EFEATURE_MAP_ENTRY, -1);
    private final EAttribute text = attribute(page, "text", EcorePackage.Literals.ESTRING, -1);
    private final EReference link = reference(page, "link", false);
    private final EReference note = reference(page, "note", true);

    FeatureMapTest() {
        pkg.setName("pages");
        pkg.setNsPrefix("pages");
        pkg.setNsURI("http://test/pages");
        ExtendedMetaData metaData = ExtendedMetaData.INSTANCE;
        metaData.setFeatureKind(parts, ExtendedMetaData.GROUP_FEATURE);
        metaData.setName(parts, "parts:0");
        for (EStructuralFeature member : List.of(text, link, note)) {
            metaData.setFeatureKind(member, ExtendedMetaData.ELEMENT_FEATURE);
            metaData.setGroup(member, parts);
            member.setDerived(true);
            member.setTransient(true);
            member.setVolatile(true);
        }
    }

    /** EMF asks a feature map for an entry by a method that resolves it, so a save loaded every linked partition. */
    @Test
    void aSaveLoadsNoLinkedPartition() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject first = page(session, 0);
        first.eSet(name, "changed");

        session.save();

        assertEquals(2, loaded(session), "the book and the page that was saved, not the pages it links to");
        assertEquals(List.of("text one", "link", "note", "link", "text two"), order(first));
        DefaultPartitionManager again = reopen(rootOf(session), pages);
        assertEquals("changed", page(again, 0).eGet(name));
        assertLinks(page(again, 0));
        assertEquals(List.of(), PartitionInvariants.atRest(again, 5));
    }

    @Test
    void aSplitKeepsTheOrderAndTheLinks() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        assertEquals(4, session.storedPartitions().size(), "the book and three pages");
        assertLinks(page(session, 0));
    }

    /** The link is in a partition that isn't loaded: the reverse-reference index has to know of it (§9.4). */
    @Test
    void aLinkFollowsItsTargetIntoAnotherPartition() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject target = page(session, 1);
        String id = DefaultPartitionManager.idOf(target);
        session.inlinePartition(session.partitionOf(target));

        DefaultPartitionManager again = reopen(rootOf(session), pages);
        EObject first = page(again, 0);
        EObject linked = values(first, link).get(0);
        assertFalse(linked.eIsProxy(), "the link resolves where the page is now");
        assertEquals(id, DefaultPartitionManager.idOf(linked));
        assertLinks(first);
        assertEquals(List.of(), PartitionInvariants.atRest(again, 5));
    }

    @Test
    void aNewLinkToAnotherPartitionIsSaved() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject second = page(session, 1);
        ((FeatureMap) second.eGet(parts)).add(link, page(session, 2));
        session.save();

        DefaultPartitionManager again = reopen(rootOf(session), pages);
        assertEquals("page 2", values(page(again, 1), link).get(0).eGet(name));
        assertEquals(List.of(), PartitionInvariants.atRest(again, 5));
    }

    /**
     * EMF does not set an object's container when it loads the object from another resource through a feature map:
     * the note would come back with no container. Refused, as other containments EMF cannot split are.
     */
    @Test
    void anElementInAFeatureMapCannotBeAPartition() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> manager(pages, note));
        assertTrue(refused.getMessage().contains("Page.note"), "names the feature");
        assertTrue(refused.getMessage().contains("feature map"), "and the reason");

        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject contained = values(page(session, 0), note).get(0);
        assertThrows(IllegalArgumentException.class, () -> session.promoteToPartition(contained));

        DefaultGranularityController controller = new DefaultGranularityController(session);
        controller.apply(session.partitionOf(page(session, 0)), RepartitionAction.SPLIT);
        assertEquals(4, session.storedPartitions().size(), "granularity control passes over the note");
    }

    /** To split, merge or move, Tessera walks what an object contains: that must not load what its feature maps link to. */
    @Test
    void aMergeLoadsNoLinkedPartition() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject first = page(session, 0);
        session.inlinePartition(session.partitionOf(first));
        assertEquals(1, loaded(session), "the book, which now holds the page, and not the pages it links to");

        session.promoteToPartition(page(session, 0));
        assertEquals(2, loaded(session), "the book and the page, a partition again");
        assertLinks(page(reopen(rootOf(session), pages), 0));
    }

    /** The walk loads partitions as it reaches them by containment, and no page is contained in a page. */
    @Test
    void aWalkFollowsNoLink() {
        DefaultPartitionManager session = reopen(persist(pages), pages);
        EObject first = page(session, 0);
        try (PartitionWalk walk = session.walk(first)) {
            walk.forEachRemaining(object -> { });
        }
        assertEquals(2, loaded(session), "the book and the page");
    }

    private void assertLinks(EObject first) {
        assertEquals(List.of("text one", "link", "note", "link", "text two"), order(first));
        List<EObject> linked = values(first, link);
        assertEquals("page 1", linked.get(0).eGet(name));
        assertEquals("page 2", linked.get(1).eGet(name));
        assertEquals("a note", values(first, note).get(0).eGet(name));
    }

    /** What the feature map holds, in order: a text itself, and the feature's name for an element. */
    private List<String> order(EObject owner) {
        List<String> order = new ArrayList<>();
        for (FeatureMap.Entry entry : ((FeatureMap.Internal) owner.eGet(parts)).basicList()) {
            order.add(entry.getEStructuralFeature() == text ? (String) entry.getValue()
                    : entry.getEStructuralFeature().getName());
        }
        return order;
    }

    private String persist(EReference... fragmenting) {
        DefaultPartitionManager builder = manager(fragmenting);
        EObject root = EcoreUtil.create(book);
        List<EObject> created = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            created.add(named("page " + i));
        }
        values(root, pages).addAll(created);
        FeatureMap map = (FeatureMap) created.get(0).eGet(parts);
        map.add(text, "text one");
        map.add(link, created.get(1));
        map.add(note, named("a note"));
        map.add(link, created.get(2));
        map.add(text, "text two");
        Resource whole = builder.resourceSet().createResource(base().appendSegment("whole.xmi"));
        whole.getContents().add(root);
        String id = builder.partition(whole).id();
        builder.save();
        return id;
    }

    private EObject named(String value) {
        EObject created = EcoreUtil.create(page);
        created.eSet(name, value);
        return created;
    }

    private DefaultPartitionManager reopen(String rootId, EReference... fragmenting) {
        DefaultPartitionManager session = manager(fragmenting);
        session.attachModel(rootId).root();
        return session;
    }

    private DefaultPartitionManager manager(EReference... fragmenting) {
        DefaultPartitionManager manager = new DefaultPartitionManager(base());
        manager.resourceSet().getPackageRegistry().put(pkg.getNsURI(), pkg);
        PartitioningStrategy.Builder strategy = PartitioningStrategy.newBuilder();
        for (EReference reference : fragmenting) {
            strategy.fragmentOn(reference);
        }
        manager.setStrategy(strategy.build());
        return manager;
    }

    private URI base() {
        return URI.createFileURI(tmp.toString());
    }

    private static String rootOf(DefaultPartitionManager session) {
        return session.partitions().iterator().next().modelId();
    }

    private EObject page(DefaultPartitionManager session, int index) {
        return values(session.partitionById(rootOf(session)).root(), pages).get(index);
    }

    private static long loaded(DefaultPartitionManager session) {
        return session.partitions().stream().filter(Partition::isLoaded).count();
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> values(EObject owner, EReference feature) {
        return (EList<EObject>) owner.eGet(feature);
    }

    private EClass eClass(String className) {
        EClass created = EcoreFactory.eINSTANCE.createEClass();
        created.setName(className);
        pkg.getEClassifiers().add(created);
        return created;
    }

    private EReference reference(EClass owner, String featureName, boolean containment) {
        EReference created = EcoreFactory.eINSTANCE.createEReference();
        created.setContainment(containment);
        return feature(owner, created, featureName, page, -1);
    }

    private static EAttribute attribute(EClass owner, String featureName, EClassifier type, int upper) {
        return feature(owner, EcoreFactory.eINSTANCE.createEAttribute(), featureName, type, upper);
    }

    private static <F extends EStructuralFeature> F feature(EClass owner, F created, String featureName,
                                                            EClassifier type, int upper) {
        created.setName(featureName);
        created.setEType(type);
        created.setUpperBound(upper);
        created.setUnique(created instanceof EReference);
        owner.getEStructuralFeatures().add(created);
        return created;
    }
}
