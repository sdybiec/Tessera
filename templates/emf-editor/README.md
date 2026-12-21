<!-- SPDX-License-Identifier: EPL-2.0 -->
# Templates for an EMF-generated editor that works with Tessera

Two of EMF's editor templates, from `org.eclipse.emf.codegen.ecore` 2.43.0, with the changes of the
[generated-editor proposal](../../docs/research/proposal-generated-editor.md) §2. A project regenerates its editor
with them to edit a model Tessera stores:

- `editor/Editor.javajet`: a `.tessera` input (a `StoreDescriptor`) opens through `TesseraEditorSupport`. The editor
  edits through the support's editing domain (commands act on live objects; undo works after an eviction, within a
  limit). The viewers show the model's root, compare elements by object ID (`ObjectIdComparer`), and report what the
  selection viewer shows to the eviction advisor. The views refresh after evictions. It saves through Tessera, its
  resource change listener ignores the files Tessera's own save writes, and it closes the support when disposed. Any
  other input opens as EMF's editor does.
- `editor/manifest.mfjet`: the editor plug-in also requires Tessera's bundle, `com.humanfactor.emf.partitioning`.

## Using them

In the genmodel, set `dynamicTemplates="true"` and point `templateDirectory` at this directory. In Eclipse, copy it
into a project of the workspace and name that path. With ModelForge, which compiles a genmodel's dynamic templates
itself, map a `platform:/resource/...` URI onto it:

```xml
<genmodel>${project.basedir}/model/tracker.genmodel</genmodel>  <!-- templateDirectory="platform:/resource/partitioning/templates/emf-editor" -->
<uriMappings>
  <property>
    <name>platform:/resource/partitioning/</name>
    <value>file:/path/to/Tessera/</value>
  </property>
</uriMappings>
```

The changes need the genmodel's compliance level at Java 8 or later (they use lambdas). Every other template is
EMF's own, so the overrides only need checking against a new EMF release where it changes these two files.

An editor that has hand edits, and so cannot be regenerated, can take the same changes by hand:
[Adapting a generated editor by hand](../../docs/generated-editor-recipe.md) lists them, with the code. A change to
these templates changes that page too.
