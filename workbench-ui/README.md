# Tessera Workbench views

Eclipse views for the [Tessera Workbench](../docs/workbench.md): phase 4 of the
[workbench proposal](../docs/research/proposal-workbench.md). The first is **Tessera Store**, which shows what a store
directory holds, read with Tessera's inspection API: a summary line, the partitions largest first, and where the
files and sidecars disagree. It loads no partition and changes nothing. Its toolbar opens a store, reads it again,
and saves the same HTML report as `workbench inspect --html`.

The second is **Tessera Profile**, which shows what `workbench profile` reports. Choose a model file and its
metamodel, type the candidates one a line (`name=Class.ref,Class.ref`, or the references alone), and profile: the
table gives each candidate's partitions, their sizes (median, p90, largest, mean), the share of cross-references that
cross a partition boundary, and its flags. It saves the same HTML report as `workbench profile --html`. It loads the
whole model, on the user interface thread; for a model larger than the heap, profile its store from the command
line.

The plug-ins target Eclipse 2026-09, the release the editor sample uses, and run on Java 17; Tycho builds them on
Java 21, as that release needs.

## Build and test

```bash
mvn -B install -DskipTests                                  # the framework, from the repository's root
xvfb-run -a mvn -B -f workbench-ui/pom.xml verify           # the views, and their UI test in a workbench
```

`xvfb-run` gives the UI test a display; on a desktop, leave it out. The framework is installed first because the
views use Workbench classes that may not be on Maven Central yet.

## In Eclipse

The views need a Tessera bundle that exports the `workbench` package, which releases from 2.7.0 will; 2.6.0, on
Maven Central now, does not. Until then, build them with Maven as above. Once 2.7.0 is out, import the two plug-in
projects (File, Import, Existing Projects into Workspace) with a target platform of Eclipse 2026-09 and Tessera 2.7.0,
as the editor sample's `tracker-editor.target` holds 2026-09 and 2.6.0, launch an Eclipse application, and open the
views from Window, Show View, Other, Tessera.

| Project | What it is |
|---|---|
| `com.humanfactor.emf.partitioning.workbench.ui` | the views; `StoreTable` and `ProfileTable` do their work without UI code |
| `com.humanfactor.emf.partitioning.workbench.ui.tests` | tests of those classes, and UI tests of the views in a workbench |
