// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.humanfactor.emf.partitioning.workbench.StructureProfiler;
import com.humanfactor.emf.partitioning.workbench.ui.ProfileTable;

/** {@link ProfileTable}: the candidates as typed, and the profile of a model file. */
public class ProfileTableTest {

    @Test
    public void candidatesAreReadOneALine() {
        Map<String, List<String>> candidates = ProfileTable.candidates(
                "# by branch\nbranches = Library.branches\n\nLibrary.branches, Branch.books\n");
        assertEquals(List.of("branches", "Library.branches, Branch.books"), List.copyOf(candidates.keySet()));
        assertEquals(List.of("Library.branches", "Branch.books"),
                candidates.get("Library.branches, Branch.books"));
        assertThrows(IllegalArgumentException.class, () -> ProfileTable.candidates("  \n# nothing\n"));
        assertThrows(IllegalArgumentException.class, () -> ProfileTable.candidates("a=X.y\na=X.z"));
        assertThrows(IllegalArgumentException.class, () -> ProfileTable.candidates("a="));
    }

    @Test
    public void aModelFileIsProfiledForEachCandidate() throws Exception {
        Path file = Stores.modelFiles(Files.createTempDirectory("profile-table"), 6, 4);

        List<StructureProfiler.Profile> profiles = ProfileTable.profile(file,
                file.resolveSibling("library.ecore"),
                ProfileTable.candidates("branches=Library.branches\nbooks=Library.branches,Branch.books"));

        assertEquals(2, profiles.size());
        assertEquals("the library and six branches", 7, profiles.get(0).partitions());
        assertEquals(1 + 6 + 24, profiles.get(1).partitions());
        List<String> cells = ProfileTable.cells(profiles.get(0));
        assertEquals(ProfileTable.COLUMNS.size(), cells.size());
        assertEquals("100.0%", cells.get(6)); // every related book is in the next branch
        assertThrows(IllegalArgumentException.class, () -> ProfileTable.profile(file,
                file.resolveSibling("library.ecore"), ProfileTable.candidates("Book.related")));
    }
}
