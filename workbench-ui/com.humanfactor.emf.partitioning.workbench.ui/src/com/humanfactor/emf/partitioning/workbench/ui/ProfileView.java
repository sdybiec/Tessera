// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.TableViewerColumn;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.BusyIndicator;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.part.ViewPart;

import com.humanfactor.emf.partitioning.workbench.StructureProfiler;
import com.humanfactor.emf.partitioning.workbench.WorkbenchReport;

/**
 * The Tessera Profile view: how a model would split under each candidate set of fragmenting references, as
 * {@code workbench profile} reports it. Choose the model and its metamodel, type the candidates one a line, and
 * profile; the table gives each candidate's partitions, sizes, crossing references and flags.
 */
public final class ProfileView extends ViewPart {

    /** The view's ID, as {@code plugin.xml} declares it. */
    public static final String ID = "com.humanfactor.emf.partitioning.workbench.ui.profileView";

    private Text model;
    private Text metamodel;
    private Text candidates;
    private Label status;
    private TableViewer table;
    private List<StructureProfiler.Profile> profiles = List.of();

    @Override
    public void createPartControl(Composite parent) {
        parent.setLayout(new GridLayout(3, false));
        model = fileRow(parent, "Model:", new String[] {"*.xmi", "*.*"});
        metamodel = fileRow(parent, "Metamodel:", new String[] {"*.ecore"});
        Label candidatesLabel = new Label(parent, SWT.NONE);
        candidatesLabel.setText("Candidates:");
        candidatesLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        candidates = new Text(parent, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL);
        candidates.setMessage("one a line: name=Class.ref,Class.ref");
        GridData candidatesData = new GridData(SWT.FILL, SWT.TOP, true, false, 2, 1);
        candidatesData.heightHint = 60;
        candidates.setLayoutData(candidatesData);

        Button run = new Button(parent, SWT.PUSH);
        run.setText("Profile");
        run.addListener(SWT.Selection, e -> BusyIndicator.showWhile(parent.getDisplay(), this::run));
        Button save = new Button(parent, SWT.PUSH);
        save.setText("Save HTML Report...");
        save.addListener(SWT.Selection, e -> {
            FileDialog dialog = new FileDialog(getSite().getShell(), SWT.SAVE);
            dialog.setFilterExtensions(new String[] {"*.html"});
            dialog.setFileName("profile.html");
            dialog.setOverwrite(true);
            String chosen = dialog.open();
            if (chosen != null) {
                try {
                    saveReport(Path.of(chosen));
                } catch (IOException ex) {
                    MessageDialog.openError(getSite().getShell(), "Tessera Profile", ex.getMessage());
                }
            }
        });
        status = new Label(parent, SWT.WRAP);
        status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        table = new TableViewer(parent, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        table.getTable().setHeaderVisible(true);
        table.getTable().setLinesVisible(true);
        table.getTable().setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true, 3, 1));
        table.setContentProvider(ArrayContentProvider.getInstance());
        int[] widths = {140, 90, 70, 70, 70, 70, 80, 500};
        for (int c = 0; c < ProfileTable.COLUMNS.size(); c++) {
            int column = c;
            TableViewerColumn viewerColumn = new TableViewerColumn(table,
                    c == 0 || c == ProfileTable.COLUMNS.size() - 1 ? SWT.LEFT : SWT.RIGHT);
            viewerColumn.getColumn().setText(ProfileTable.COLUMNS.get(c));
            viewerColumn.getColumn().setWidth(widths[c]);
            viewerColumn.setLabelProvider(new ColumnLabelProvider() {
                @Override
                public String getText(Object element) {
                    return ProfileTable.cells((StructureProfiler.Profile) element).get(column);
                }
            });
        }
    }

    private Text fileRow(Composite parent, String label, String[] extensions) {
        new Label(parent, SWT.NONE).setText(label);
        Text text = new Text(parent, SWT.BORDER);
        text.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Button browse = new Button(parent, SWT.PUSH);
        browse.setText("Browse...");
        browse.addListener(SWT.Selection, e -> {
            FileDialog dialog = new FileDialog(getSite().getShell(), SWT.OPEN);
            dialog.setFilterExtensions(extensions);
            String chosen = dialog.open();
            if (chosen != null) {
                text.setText(chosen);
            }
        });
        return text;
    }

    /** Sets what to profile, as a person would type it. */
    public void setInput(Path modelFile, Path metamodelFile, String candidateLines) {
        model.setText(modelFile.toString());
        metamodel.setText(metamodelFile.toString());
        candidates.setText(candidateLines);
    }

    /** Profiles what is set; a mistake is reported in the view, not thrown. */
    public void run() {
        try {
            profiles = ProfileTable.profile(Path.of(model.getText().strip()), Path.of(metamodel.getText().strip()),
                    ProfileTable.candidates(candidates.getText()));
            long objects = profiles.isEmpty() ? 0 : profiles.get(0).objects();
            status.setText(String.format("%,d objects, %d candidates", objects, profiles.size()));
        } catch (RuntimeException e) {
            profiles = List.of();
            status.setText("Could not profile: " + e.getMessage());
        }
        table.setInput(profiles.toArray());
        status.getParent().layout(true, true);
    }

    /** Writes the profiles as a self-contained HTML page, as {@code workbench profile --html}. */
    public void saveReport(Path file) throws IOException {
        if (profiles.isEmpty()) {
            throw new IOException("nothing is profiled");
        }
        Files.writeString(file, WorkbenchReport.html(profiles), StandardCharsets.UTF_8);
    }

    /** The profiles shown. */
    public List<StructureProfiler.Profile> profiles() {
        return profiles;
    }

    /** The status line shown. */
    public String statusText() {
        return status.getText();
    }

    /** How many candidates the table lists. */
    public int rowCount() {
        return table.getTable().getItemCount();
    }

    @Override
    public void setFocus() {
        model.setFocus();
    }
}
