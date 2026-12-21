<!-- SPDX-License-Identifier: EPL-2.0 -->
# The tracker's generated editor, on Tessera

The [project-tracker sample](../project-tracker/README.md)'s metamodel with EMF's generated model, edit and editor
plug-ins, the editor made with [Tessera's editor templates](../../templates/emf-editor/README.md). Opened on a
`.tessera` store descriptor, the editor edits a model Tessera stores and evicts. Step 4 of the
[generated-editor proposal](../../docs/research/proposal-generated-editor.md).

| Directory | What it is |
|---|---|
| `tracker/` | The model plug-in, and the metamodel (`model/`): `Portfolio.projects` is fragmenting, so each project is a partition. |
| `tracker.edit/` | The generated item providers. |
| `tracker.editor/` | The generated editor, made with Tessera's templates. It opens `.tracker` files as EMF's editor does, and `.tessera` descriptors through Tessera. |
| `tracker.editor.tests/` | A UI test: it opens a store under an eviction budget of 3 partitions in a workbench, edits, saves, browses every project, undoes, saves, and checks the stored model. |
| `generator/`, `regenerate.sh` | Regenerates the three plug-ins' code with ModelForge and the templates. |

The generated code is checked in. After changing the metamodel, the genmodel or the templates, run `./regenerate.sh`;
CI checks that what is checked in is what it makes.

## Building

Tycho builds the plug-ins against the Eclipse 2026-09 release, which needs Java 21. Tessera's bundle comes from
Maven: the version `tessera.version` names in `pom.xml`, 2.6.0, which Maven resolves from Maven Central, so the
sample builds as is:

```bash
cd samples/project-tracker-editor
xvfb-run -a mvn -B verify                      # or plain `mvn -B verify` on a desktop
```

The pinned version moves with every release bump, so between the bump and the release it names a version Central
does not have yet. To build against the framework in this checkout, as CI does, install it into your local
repository first: `(cd ../.. && mvn -B install -DskipTests)`.

In Eclipse, import the plug-ins with m2e and set [`tracker-editor.target`](tracker-editor.target) as the active
target platform: it holds the same Eclipse release and Tessera version as `pom.xml`, so keep the two in step.
CONTRIBUTING's [Working in Eclipse](../../CONTRIBUTING.md#working-in-eclipse) has the steps.

## What it found

Under an eviction budget smaller than the number of projects the tree shows, the first editor livelocked: each
partition reloaded resolves its objects, EMF.Edit's content provider refreshes the tree for every resolve, and the
refresh loads the other projects, evicting the ones just loaded. The templates' content providers now ignore resolve
notifications for a store, and Tessera's `EvictionRefresher` no longer schedules a refresh for evictions its own
refresh causes. The UI test fails with a timeout, rather than hanging, if that comes back.
