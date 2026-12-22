// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.humanfactor.emf.partitioning.workbench.ui.ProfileView;

/** The Tessera Profile view, opened in a running workbench and given a model. */
public class ProfileViewTest {

    private IWorkbenchPage page;
    private ProfileView view;

    @Before
    public void openTheView() throws Exception {
        page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
        view = (ProfileView) page.showView(ProfileView.ID);
    }

    @After
    public void closeTheView() {
        page.hideView(view);
    }

    @Test
    public void itProfilesEachCandidateAndSavesTheReport() throws Exception {
        Path dir = Files.createTempDirectory("profile-view");
        Path file = Stores.modelFiles(dir, 5, 3);
        view.setInput(file, dir.resolve("library.ecore"), "branches=Library.branches\nLibrary.branches,Branch.books");

        view.run();

        assertEquals(view.statusText(), 2, view.rowCount());
        assertTrue(view.statusText(), view.statusText().contains("21 objects"));
        Path html = dir.resolve("profile.html");
        view.saveReport(html);
        assertTrue(Files.readString(html).contains("branches"));
    }

    @Test
    public void aMistakeIsReportedInTheView() throws Exception {
        Path dir = Files.createTempDirectory("profile-view");
        Path file = Stores.modelFiles(dir, 2, 2);
        view.setInput(file, dir.resolve("library.ecore"), "Library.nothing");

        view.run();

        assertEquals(0, view.rowCount());
        assertTrue(view.statusText(), view.statusText().startsWith("Could not profile"));
    }
}
