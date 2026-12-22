// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import com.humanfactor.emf.partitioning.core.StoreInspection;

/**
 * What the {@link StoreView} shows of a store's inspection, without any user interface code: the summary line, the
 * partitions in the order the table lists them, and each row's cells.
 */
public final class StoreTable {

    /** The table's column headings, in order. */
    public static final List<String> COLUMNS = List.of("Partition", "File", "Size", "Objects", "Model");

    private StoreTable() {
    }

    /** One line about the whole store. */
    public static String summary(StoreInspection.Report report) {
        int findings = report.findings().size();
        return String.format(Locale.ROOT, "%s sidecars · %,d partitions, %s · %,d models · %,d objects · sidecars %s"
                + " · %s", report.format(), report.partitions().size(), size(report.partitionBytes()),
                report.models().size(), report.objects(), size(report.sidecarBytes()),
                findings == 0 ? "no findings" : findings == 1 ? "1 finding" : findings + " findings");
    }

    /** The partitions, largest file first, then by ID. */
    public static List<StoreInspection.PartitionInfo> rows(StoreInspection.Report report) {
        List<StoreInspection.PartitionInfo> rows = new ArrayList<>(report.partitions());
        rows.sort(Comparator.comparingLong(StoreInspection.PartitionInfo::bytes).reversed()
                .thenComparing(StoreInspection.PartitionInfo::id));
        return rows;
    }

    /** A row's cells, in {@link #COLUMNS} order. */
    public static List<String> cells(StoreInspection.PartitionInfo partition) {
        return List.of(partition.id(), partition.fileName(), size(partition.bytes()),
                partition.objects() < 0 ? "?" : String.format(Locale.ROOT, "%,d", partition.objects()),
                partition.modelId() == null ? "(none)" : partition.modelId());
    }

    /** A byte count for a person: B, KiB, MiB or GiB. */
    public static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }
}
