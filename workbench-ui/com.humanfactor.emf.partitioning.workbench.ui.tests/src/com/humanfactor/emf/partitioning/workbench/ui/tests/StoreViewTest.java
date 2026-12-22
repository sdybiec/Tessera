// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.humanfactor.emf.partitioning.workbench.ui.StoreView;

/** The Tessera Store view, opened in a running workbench and shown a store. */
public class StoreViewTest {

    private IWorkbenchPage page;
    private StoreView view;

    @Before
    public void openTheView() throws Exception {
        page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
        view = (StoreView) page.showView(StoreView.ID);
    }

    @After
    public void closeTheView() {
        page.hideView(view);
    }

    @Test
    public void itShowsAStoresPartitionsSummaryAndFindings() throws Exception {
        Path dir = Files.createTempDirectory("store-view");
        Stores.library(dir, 4, 2);

        view.show(dir);

        assertNotNull(view.report());
        assertEquals("the root and four branches", 5, view.rowCount());
        assertTrue(view.summaryText(), view.summaryText().contains("5 partitions"));
        assertEquals(1, view.findingsShown().length);
        assertTrue(view.findingsShown()[0], view.findingsShown()[0].startsWith("None"));
    }

    @Test
    public void itSavesTheHtmlReport() throws Exception {
        Path dir = Files.createTempDirectory("store-view");
        Stores.library(dir, 2, 2);
        view.show(dir);
        Path html = dir.resolveSibling(dir.getFileName() + "-report.html");

        view.saveReport(html);

        String page = Files.readString(html);
        assertTrue(page.startsWith("<!DOCTYPE html>") || page.startsWith("<!doctype html>"));
        assertTrue(page.contains("partition"));
    }

    @Test
    public void aDirectoryThatIsNotAStoreIsReportedInTheView() throws Exception {
        Path missing = Files.createTempDirectory("store-view").resolve("nothing-here");

        view.show(missing);

        assertNull(view.report());
        assertEquals(0, view.rowCount());
        assertTrue(view.summaryText(), view.summaryText().startsWith("Could not read"));
    }
}
