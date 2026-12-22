// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.testutil.LibraryManagers;
import com.humanfactor.emf.partitioning.testutil.LibraryMetamodel;

/** {@link Workbench}'s command line: both commands, their HTML output, exit statuses and usage errors. */
class WorkbenchTest {

    @TempDir
    Path tmp;

    private final LibraryMetamodel mm = new LibraryMetamodel();
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(String... args) {
        return Workbench.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private EObject library(int branches) {
        EObject library = mm.create(mm.library);
        for (int i = 0; i < branches; i++) {
            EObject branch = mm.create(mm.branch);
            mm.add(library, mm.branches, branch);
            EObject shelf = mm.create(mm.shelf);
            mm.add(branch, mm.shelves, shelf);
            EObject book = mm.create(mm.book);
            mm.add(shelf, mm.books, book);
        }
        return library;
    }

    @Test
    void inspectReportsAStoreAndWritesAPage() throws IOException {
        Path store = Files.createDirectory(tmp.resolve("store"));
        DefaultPartitionManager manager = LibraryManagers.branchFragmenting(URI.createFileURI(store.toString()), mm);
        Resource mono = manager.resourceSet().createResource(URI.createFileURI(tmp.resolve("m.xmi").toString()));
        mono.getContents().add(library(2));
        manager.partition(mono);
        manager.save();
        Path page = tmp.resolve("store.html");

        int status = run("inspect", store.toString(), "--html", page.toString());

        assertEquals(0, status, err());
        assertTrue(out().contains("partitions      3"), out());
        assertTrue(out().contains("none: the files and the sidecars agree"), out());
        String html = Files.readString(page);
        assertTrue(html.startsWith("<!doctype html>"));
        assertTrue(html.contains("<svg role=\"img\""));
        assertFalse(html.contains("<script"), "the page is static");
    }

    @Test
    void inspectExitsWithOneWhenThereAreFindings() throws IOException {
        Path store = Files.createDirectory(tmp.resolve("store"));
        DefaultPartitionManager manager = LibraryManagers.branchFragmenting(URI.createFileURI(store.toString()), mm);
        Resource mono = manager.resourceSet().createResource(URI.createFileURI(tmp.resolve("m.xmi").toString()));
        mono.getContents().add(library(2));
        String rootId = manager.partition(mono).id();
        manager.save();
        try (var files = Files.list(store.resolve("partitions"))) {
            Path branchFile = files.filter(f -> !f.getFileName().toString().startsWith(rootId)).findFirst()
                    .orElseThrow();
            Files.delete(branchFile);
        }

        assertEquals(1, run("inspect", store.toString()));
        assertTrue(out().contains("has no file"), out());
    }

    @Test
    void profileComparesCandidatesFromFiles() throws IOException {
        ResourceSet set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        Path ecore = tmp.resolve("library.ecore");
        Resource metamodel = set.createResource(URI.createFileURI(ecore.toString()));
        metamodel.getContents().add(mm.pkg);
        metamodel.save(Map.of());
        Path model = tmp.resolve("library.xmi");
        Resource instance = set.createResource(URI.createFileURI(model.toString()));
        instance.getContents().add(library(4));
        instance.save(Map.of());
        Path page = tmp.resolve("profile.html");

        int status = run("profile", model.toString(), ecore.toString(), "--fragment", "Library.branches",
                "--candidate", "books=Library.branches,Shelf.books", "--html", page.toString());

        assertEquals(0, status, err());
        assertTrue(out().contains("Candidate given: Library.branches"), out());
        assertTrue(out().contains("5 partitions, 13 objects"), out());
        assertTrue(out().contains("Candidate books: Library.branches, Shelf.books"), out());
        assertTrue(out().contains("9 partitions, 13 objects"), out());
        assertTrue(Files.readString(page).contains("Partitioning profile"));
    }

    @Test
    void twinWritesASyntheticModelAndComparesIt() throws IOException {
        ResourceSet set = new ResourceSetImpl();
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        set.getResourceFactoryRegistry().getExtensionToFactoryMap().put("xmi", new XMIResourceFactoryImpl());
        Path ecore = tmp.resolve("library.ecore");
        Resource metamodel = set.createResource(URI.createFileURI(ecore.toString()));
        metamodel.getContents().add(mm.pkg);
        metamodel.save(Map.of());
        Path model = tmp.resolve("library.xmi");
        Resource instance = set.createResource(URI.createFileURI(model.toString()));
        instance.getContents().add(library(4));
        instance.save(Map.of());
        Path twin = tmp.resolve("twin.xmi");

        int status = run("twin", model.toString(), ecore.toString(), "--out", twin.toString(), "--scale", "3",
                "--seed", "9", "--fragment", "Library.branches");

        assertEquals(0, status, err());
        assertTrue(out().contains("Twin at scale 3, seed 9: 37 objects from an original of 13"), out());
        assertTrue(out().contains("Every statistic is within tolerance"), out());
        assertTrue(out().contains("Candidate given: Library.branches"), out());
        assertTrue(Files.size(twin) > 0);
        assertEquals(0, run("profile", twin.toString(), ecore.toString(), "--fragment", "Library.branches"),
                err());
        assertTrue(out().contains("13 partitions, 37 objects"), out());

        assertEquals(2, run("twin", model.toString(), ecore.toString()));
        assertTrue(err().contains("twin needs --out"), err());
    }

    @Test
    void mistakesPrintTheUsageAndExitWithTwo() throws IOException {
        assertEquals(2, run());
        assertTrue(err().contains("usage: workbench inspect"));

        assertEquals(2, run("frobnicate"));
        assertTrue(err().contains("unknown command: frobnicate"));

        assertEquals(2, run("inspect", tmp.resolve("missing").toString()));
        assertTrue(err().contains("not a directory"));

        Path ecore = tmp.resolve("library.ecore");
        Files.writeString(ecore, "");
        assertEquals(2, run("profile", "a.xmi", ecore.toString()));
        assertTrue(err().contains("profile needs --fragment or --candidate"), err());

        assertEquals(2, run("bench", "a.xmi", ecore.toString(), "--fragment", "Library.branches"));
        assertTrue(err().contains("bench needs --work"), err());

        Path notATrace = tmp.resolve("not.trace");
        Files.writeString(notATrace, "hello\n");
        assertEquals(2, run("bench", "a.xmi", ecore.toString(), "--fragment", "Library.branches", "--work",
                tmp.resolve("w").toString(), "--trace", notATrace.toString()));
        assertTrue(err().contains("not a Tessera trace"), err());

        assertEquals(0, run("--help"));
    }
}
