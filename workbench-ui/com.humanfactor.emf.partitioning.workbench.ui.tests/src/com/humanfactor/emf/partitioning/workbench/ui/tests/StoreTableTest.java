// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

import com.humanfactor.emf.partitioning.core.StoreInspection;
import com.humanfactor.emf.partitioning.workbench.ui.StoreTable;

/** {@link StoreTable}: what the view shows of a store, without the view. */
public class StoreTableTest {

    @Test
    public void theSummaryCountsTheStoreAndTheRowsListTheLargestFirst() throws Exception {
        Path dir = Files.createTempDirectory("store-table");
        Stores.library(dir, 5, 3);
        StoreInspection.Report report = StoreInspection.inspect(dir);

        String summary = StoreTable.summary(report);
        assertTrue(summary, summary.contains("6 partitions"));
        assertTrue(summary, summary.contains("1 models"));
        assertTrue(summary, summary.contains("no findings"));

        List<StoreInspection.PartitionInfo> rows = StoreTable.rows(report);
        assertEquals(6, rows.size());
        for (int i = 1; i < rows.size(); i++) {
            assertTrue("largest first", rows.get(i - 1).bytes() >= rows.get(i).bytes());
        }
        List<String> cells = StoreTable.cells(rows.get(0));
        assertEquals(StoreTable.COLUMNS.size(), cells.size());
        assertEquals(rows.get(0).id(), cells.get(0));
    }

    @Test
    public void sizesAreForPeople() {
        assertEquals("512 B", StoreTable.size(512));
        assertEquals("1.5 KiB", StoreTable.size(1536));
        assertEquals("3.0 MiB", StoreTable.size(3L * 1024 * 1024));
    }
}
