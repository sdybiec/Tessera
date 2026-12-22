// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui.tests;

import java.nio.file.Path;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.strategy.PartitioningStrategy;

/** A small partitioned store for the tests: a library of branches of books, partitioned by branch. */
final class Stores {

    private Stores() {
    }

    /** Writes a store of one library with {@code branches} branches of {@code books} books into {@code dir}. */
    static void library(Path dir, int branches, int books) {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("lib");
        pkg.setNsPrefix("lib");
        pkg.setNsURI("http://example.com/workbench-ui-tests/lib");
        EClass library = f.createEClass();
        library.setName("Library");
        EClass branch = f.createEClass();
        branch.setName("Branch");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        book.getEStructuralFeatures().add(title);
        EReference branchesRef = containment("branches", branch);
        library.getEStructuralFeatures().add(branchesRef);
        branch.getEStructuralFeatures().add(containment("books", book));
        pkg.getEClassifiers().add(library);
        pkg.getEClassifiers().add(branch);
        pkg.getEClassifiers().add(book);

        URI base = URI.createFileURI(dir.toString());
        DefaultPartitionManager manager = new DefaultPartitionManager(base);
        manager.resourceSet().getPackageRegistry().put(pkg.getNsURI(), pkg);
        manager.setStrategy(PartitioningStrategy.newBuilder().fragmentOn(branchesRef).build());
        Resource mono = manager.resourceSet().createResource(base.appendSegment("model.xmi"));
        EObject root = EcoreUtil.create(library);
        mono.getContents().add(root);
        for (int b = 0; b < branches; b++) {
            EObject newBranch = EcoreUtil.create(branch);
            for (int k = 0; k < books + b; k++) { // branches of different sizes
                EObject newBook = EcoreUtil.create(book);
                newBook.eSet(title, "book " + b + "." + k);
                list(newBranch, "books").add(newBook);
            }
            list(root, "branches").add(newBranch);
        }
        manager.partition(mono);
        manager.save();
    }

    private static EReference containment(String name, EClass type) {
        EReference reference = EcoreFactory.eINSTANCE.createEReference();
        reference.setName(name);
        reference.setEType(type);
        reference.setContainment(true);
        reference.setUpperBound(-1);
        return reference;
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<EObject> list(EObject owner, String name) {
        return (java.util.List<EObject>) owner.eGet(owner.eClass().getEStructuralFeature(name));
    }
}
