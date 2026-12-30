// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.internal;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import org.eclipse.emf.common.util.AbstractTreeIterator;
import org.eclipse.emf.common.util.TreeIterator;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.util.ExtendedMetaData;
import org.eclipse.emf.ecore.util.FeatureMapUtil;

/**
 * What Tessera has to know of feature maps, which hold the values of several features in one order. Not public API.
 *
 * <p>An object that a feature map contains cannot be a partition: EMF does not give an object its container again when
 * it loads it from another resource through a feature map, as it does through a containment list that resolves.
 */
public final class FeatureMaps {

    private FeatureMaps() {
    }

    /** Whether {@code feature}'s values are entries of a feature map: a group's, or a mixed content's. */
    public static boolean holds(EReference feature) {
        ExtendedMetaData metaData = ExtendedMetaData.INSTANCE;
        return metaData.getGroup(feature) != null
                || feature.isDerived() && metaData.getMixedFeature(feature.getEContainingClass()) != null;
    }

    /** Refuses {@code containment} as a place to split a model, if a feature map holds its values. */
    public static void refuseSplitOn(EReference containment) {
        if (containment != null && holds(containment)) {
            throw new IllegalArgumentException("Cannot fragment on containment feature '"
                    + containment.getEContainingClass().getName() + "." + containment.getName() + "': a feature map "
                    + "holds its values, and EMF does not give an object its container again when it loads it from "
                    + "another resource through a feature map. Fragment on a containment above it instead.");
        }
    }

    /**
     * What {@code root} contains, as {@code root.eAllContents()} has it, child partitions included, but for one thing:
     * EMF finds the contained objects of a feature map by passing all its entries, and resolves each, so it also loads
     * the partitions that the map only links to. An object with a feature map is read by its containments instead, in
     * the order of the features.
     */
    public static TreeIterator<EObject> allContents(EObject root) {
        return new AbstractTreeIterator<>(root, false) {
            private static final long serialVersionUID = 1L;

            @Override
            protected Iterator<? extends EObject> getChildren(Object object) {
                EObject owner = (EObject) object;
                return hasFeatureMap(owner.eClass()) ? new Contents(owner) : owner.eContents().iterator();
            }
        };
    }

    private static boolean hasFeatureMap(EClass type) {
        for (EAttribute attribute : type.getEAllAttributes()) {
            if (FeatureMapUtil.isFeatureMap(attribute)) {
                return true;
            }
        }
        return false;
    }

    /** One object's contents, containment by containment, each element resolved when it is reached. */
    private static final class Contents implements Iterator<EObject> {
        private final EObject owner;
        private final Iterator<EReference> features;
        private Iterator<?> values = Collections.emptyIterator();

        Contents(EObject owner) {
            this.owner = owner;
            this.features = owner.eClass().getEAllContainments().iterator();
        }

        @Override
        public boolean hasNext() {
            while (!values.hasNext() && features.hasNext()) {
                EReference feature = features.next();
                Object value = owner.eGet(feature);
                values = feature.isMany() ? ((List<?>) value).iterator()
                        : value == null ? Collections.emptyIterator() : List.of(value).iterator();
            }
            return values.hasNext();
        }

        @Override
        public EObject next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            return (EObject) values.next();
        }
    }
}
