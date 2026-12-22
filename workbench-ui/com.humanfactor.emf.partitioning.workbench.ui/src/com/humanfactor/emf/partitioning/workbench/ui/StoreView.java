// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.jface.action.Action;
import org.eclipse.jface.action.IToolBarManager;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.TableViewerColumn;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.List;
import org.eclipse.ui.part.ViewPart;

import com.humanfactor.emf.partitioning.core.StoreInspection;
import com.humanfactor.emf.partitioning.workbench.WorkbenchReport;

/**
 * The Tessera Store view: what a store directory holds, read with Tessera's inspection API, which loads no partition
 * and changes nothing. A summary line, the partitions largest first, and where the files and sidecars disagree. Its
 * toolbar opens a store, reads it again, and saves the same HTML report as {@code workbench inspect --html}.
 */
public final class StoreView extends ViewPart {

    /** The view's ID, as {@code plugin.xml} declares it. */
    public static final String ID = "com.humanfactor.emf.partitioning.workbench.ui.storeView";

    private Label summary;
    private TableViewer table;
    private List findings;
    private StoreInspection.Report report;

    @Override
    public void createPartControl(Composite parent) {
        parent.setLayout(new GridLayout(1, false));
        summary = new Label(parent, SWT.WRAP);
        summary.setText("Open a store directory from the toolbar.");
        summary.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        table = new TableViewer(parent, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        table.getTable().setHeaderVisible(true);
        table.getTable().setLinesVisible(true);
        table.getTable().setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        table.setContentProvider(ArrayContentProvider.getInstance());
        int[] widths = {220, 220, 90, 90, 220};
        for (int c = 0; c < StoreTable.COLUMNS.size(); c++) {
            int column = c;
            TableViewerColumn viewerColumn = new TableViewerColumn(table, c == 2 || c == 3 ? SWT.RIGHT : SWT.LEFT);
            viewerColumn.getColumn().setText(StoreTable.COLUMNS.get(c));
            viewerColumn.getColumn().setWidth(widths[c]);
            viewerColumn.setLabelProvider(new ColumnLabelProvider() {
                @Override
                public String getText(Object element) {
                    return StoreTable.cells((StoreInspection.PartitionInfo) element).get(column);
                }
            });
        }

        Label findingsLabel = new Label(parent, SWT.NONE);
        findingsLabel.setText("Findings");
        findings = new List(parent, SWT.BORDER | SWT.V_SCROLL | SWT.H_SCROLL);
        GridData findingsData = new GridData(SWT.FILL, SWT.FILL, true, false);
        findingsData.heightHint = 80;
        findings.setLayoutData(findingsData);

        IToolBarManager toolbar = getViewSite().getActionBars().getToolBarManager();
        toolbar.add(new Action("Open Store...") {
            @Override
            public void run() {
                DirectoryDialog dialog = new DirectoryDialog(getSite().getShell());
                dialog.setText("Open a Tessera store");
                String chosen = dialog.open();
                if (chosen != null) {
                    show(Path.of(chosen));
                }
            }
        });
        toolbar.add(new Action("Refresh") {
            @Override
            public void run() {
                if (report != null) {
                    show(report.directory());
                }
            }
        });
        toolbar.add(new Action("Save HTML Report...") {
            @Override
            public void run() {
                if (report == null) {
                    return;
                }
                FileDialog dialog = new FileDialog(getSite().getShell(), SWT.SAVE);
                dialog.setFilterExtensions(new String[] {"*.html"});
                dialog.setFileName("store-report.html");
                dialog.setOverwrite(true);
                String chosen = dialog.open();
                if (chosen != null) {
                    try {
                        saveReport(Path.of(chosen));
                    } catch (IOException e) {
                        MessageDialog.openError(getSite().getShell(), "Tessera Store", e.getMessage());
                    }
                }
            }
        });
    }

    /**
     * Reads {@code directory} as a store and shows it. A directory that cannot be read is reported in the view, not
     * thrown.
     */
    public void show(Path directory) {
        try {
            report = StoreInspection.inspect(directory);
        } catch (IOException | RuntimeException e) {
            report = null;
            summary.setText("Could not read " + directory + ": " + e.getMessage());
            table.setInput(new Object[0]);
            findings.removeAll();
            return;
        }
        setContentDescription(directory.toString());
        summary.setText(StoreTable.summary(report));
        table.setInput(StoreTable.rows(report).toArray());
        findings.removeAll();
        if (report.findings().isEmpty()) {
            findings.add("None: the files and the sidecars agree.");
        } else {
            report.findings().forEach(findings::add);
        }
        summary.getParent().layout(true, true);
    }

    /** Writes the shown store's report as a self-contained HTML page, as {@code workbench inspect --html}. */
    public void saveReport(Path file) throws IOException {
        if (report == null) {
            throw new IOException("no store is open");
        }
        Files.writeString(file, WorkbenchReport.html(report), StandardCharsets.UTF_8);
    }

    /** The shown store's inspection; {@code null} before one is open, or if it could not be read. */
    public StoreInspection.Report report() {
        return report;
    }

    /** The summary line shown. */
    public String summaryText() {
        return summary.getText();
    }

    /** How many partitions the table lists. */
    public int rowCount() {
        return table.getTable().getItemCount();
    }

    /** The findings shown, one an item. */
    public String[] findingsShown() {
        return findings.getItems();
    }

    @Override
    public void setFocus() {
        table.getControl().setFocus();
    }
}
