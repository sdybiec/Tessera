<picture>
  <source media="(prefers-color-scheme: dark)" srcset="brand/tessera-logo-dark.svg">
  <img alt="Tessera — Large EMF models, one tile at a time." src="brand/tessera-logo-light.svg" width="440">
</picture>

# Tessera — Overview and User Guide

**Scalable persistence for Eclipse Modeling Framework models**

For EMF application developers, solution architects and operators.

Guide revision 2.2; 1 January 2027

This guide describes Tessera 2.7.0, the current release. Where a feature arrived after 2.0, the guide names the
release that introduced it: the save journal, eviction events and the EMF.Edit helpers arrived in 2.5.0, 2.6.0 added
the `saved()` lifecycle callback and stricter stale-write checks, and 2.7.0 added run-time metrics and most of the
Workbench. (Release 2.4.0 was never published; its
changes shipped in 2.5.0.)

![Work with the pieces. Preserve the whole.: A tessellated portfolio remains an integrated mosaic. A subset of its tiles becomes the active working set.](user-guide/figures/01-tessera-mosaic.svg)

**Figure 1. Work with the pieces. Preserve the whole.** A tessellated portfolio remains an integrated mosaic. A subset
of its tiles becomes the active working set.

## Start here

- **Evaluating Tessera?** Read Part I for the problem, approach, capabilities, evidence and trade-offs.
- **Building an application?** Part II takes you from a working example to your own metamodel and an existing XMI
  model.
- **Operating large models?** Part III covers memory, concurrency, storage, evolution, diagnostics and recovery.

The [documentation site](index.md) includes a tested tutorial, detailed configuration guide, architectural decisions
and API reference. This guide connects those references into an adoption workflow.

## Part I — Project overview

### 1. What Tessera is

Tessera is an embeddable Java library that extends the persistence of the Eclipse Modeling Framework (EMF). It divides
an EMF model into independently loadable XMI resources using meaningful boundaries in the model's containment tree.
The application continues to work with familiar EObjects, generated interfaces, getters and setters. Tessera manages
the physical placement of objects, loading and unloading of fragments, and changes to the persisted layout.

Its main purpose is to let an application work with a relatively small active portion of a model whose total size may
be much larger than the available heap. It also reduces the amount of serialization required for localized edits. It
is not a new domain modeling language, an object database server, an application UI, or an offline version-control and
semantic merge system.

![Traditional EMF versus Tessera: A focused task loads and modifies a subset of the partitioned model; dirty partitions and affected metadata are written.](user-guide/figures/02-monolith-vs-partitioned.svg)

**Figure 2. Traditional EMF versus Tessera.** A focused task loads and modifies a subset of the partitioned model;
dirty partitions and affected metadata are written.

#### Why it exists

A traditional EMF application may persist an entire model in one XMI file. Loading a resource constructs its object
graph in memory, and saving a small edit to that resource ordinarily serializes the entire persisted resource. Model
growth can therefore increase startup latency, heap pressure and save cost even if the actual user task is small.

Plain EMF supports multiple resources and cross-resource proxy resolution. Developers can split models manually, but
then must decide how to maintain fragment membership, repair references when objects move, find unloaded referrers,
manage the resident set, and coordinate writes. Tessera automates much of that machinery.

| Concern | One XMI resource | Tessera-partitioned model |
|---|---|---|
| Open | Materialize the resource | Attach its root; load other partitions on demand |
| Memory | Whole resource stays loaded | Eviction can limit the active set |
| Small edit | Serialize modified resource | Save dirty partitions and necessary metadata |
| References | Usually within the same file | EMF proxies resolve across files |
| Maintenance | One physical layout | Automatic boundary maintenance on save |

### 2. A model remains one logical whole

Consider a project tracker with a portfolio containing projects and each project containing tasks. Task dependencies
can point to tasks in other projects. Declare the containment feature `Portfolio.projects` as fragmenting: each
project becomes the root of its own partition. The portfolio remains the root of the logical model, while tasks stay
with their enclosing project.

![One model, three representations: The portfolio is one logical model. Tessera stores its projects in separate resources and loads only the active partitions.](user-guide/figures/03-logical-storage-runtime.svg)

**Figure 3. One model, three representations.** The portfolio is one logical model. Tessera stores its projects in
separate resources and loads only the active partitions.

The figures use illustrative stable partition IDs R (Portfolio), P-A, P-B and P-C, and task IDs A1, B1, B2 and C1.
Actual partition filenames derive from stable fragment-root IDs, not human-readable labels. The root contains
resolvable links to the projects. Task B1’s dependency on A1 is a non-containment reference; it crosses the partition
boundary without determining where to cut.

After reopening the model, the root can be resident alone. Reading Project B loads its partition. Following B1's
dependency loads A's partition, but C need not load. With a suitable eviction budget, A or B can later leave memory
and be reloaded through the original logical navigation.

![Anatomy of a partition: Containment stays within each partition except at fragmenting boundaries. A non-containment dependency crosses from Task B1 to Task A1.](user-guide/figures/04-partition-anatomy.svg)

**Figure 4. Anatomy of a partition.** Containment stays within each partition except at fragmenting boundaries. A
non-containment dependency crosses from Task B1 to Task A1.

#### Essential concepts

| Term | Meaning in Tessera |
|---|---|
| Model | A logical EMF containment tree, identified by its root partition ID |
| Partition | One EMF resource containing a disjoint part of the model |
| Fragment root | Object that begins a partition; its stable ID identifies that partition |
| Fragmenting reference | Containment feature whose child objects become partition roots |
| Resident partition | Resource with its object graph currently loaded |
| Proxy | EMF stand-in carrying a URI for an object in another resource, resolved when navigated |
| Dead copy | An object of an evicted partition: it has become a proxy that keeps its last-loaded values, and a reload creates a new object in its place |
| Dirty partition | Partition with changes not yet persisted |
| Operation | A unit of work on the manager, `manager.operation()`, inside which changed partitions are not evicted |
| Access boundary | Where model code runs: an operation under plain access, or a transaction or command under EMF Transaction |
| Hold | A scope, `manager.hold(object)`, that keeps an object's partition loaded while it is open |
| Eviction budget | The resident partitions (by count or estimated bytes) an installed eviction manager tries to stay within |
| Store | Where partitions are persisted: a local directory, or an object store such as S3 |
| Sidecars | Persisted catalog and indexes for model membership, references and object location |
| Save journal | Since 2.5.0, the record a save writes under `journal/` before changing any file, so an interrupted save can be completed or discarded |

### 3. How the framework works

Applications integrate through `DefaultPartitionManager`, which owns a specialized EMF `ResourceSet`. When you call
`partition(resource)`, the manager traverses a monolithic model, allocates partition resources at the chosen
containment boundaries, moves subtrees using cross-document containment and persists the partition set. On a cold
reopen, proxy URIs identify target partitions so navigation can fetch objects without preloading the entire model.

Ordinary EMF notifications inform the maintenance layer about relevant containment changes. Saving reconciles those
changes, writes affected resources, updates indexes and manages obsolete stored partitions. A separate eviction
manager, when installed, controls how resident resources are reclaimed. Stable object IDs and the location and
reverse-reference indexes support reference repair when objects move between partitions, including references held in
cold partitions.

![Tessera component architecture: Applications use EMF domain objects and the PartitionManager. Optional policies, stores and access strategies extend the runtime.](user-guide/figures/05-component-architecture.svg)

**Figure 5. Tessera component architecture.** Applications use EMF domain objects and the PartitionManager. Optional
policies, stores and access strategies extend the runtime.

| Runtime component | Responsibility |
|---|---|
| Partition manager | Coordinates model lifecycle, operations, saves, resolution and layout changes |
| Partitioning strategy | Determines fragmenting containment features |
| Maintenance | Interprets EMF change notifications and reconciles partition membership |
| ResourceSet / URI resolution | Loads XMI resources, resolves proxies and locates relocated objects |
| Eviction | Applies LRU-style policies, budgets, holds and protection |
| Store / URI handler | Provides local or remote bytes and conditional writes when installed |
| Access strategy | Plain EMF by default; optional EMF Transaction integration |
| Observability | Reports resident set, saves, resolution misses and advisory tuning hints |

For deeper implementation details, see [Architecture](architecture.md) and [How Tessera manages
partitions](partitions.md).

### 4. When to choose Tessera

Tessera fits Java applications using EMF/XMI where the model is hierarchical, tasks usually touch bounded aggregates,
and localized edits should not require loading or rewriting unrelated content. A portfolio manager, music catalog,
asset inventory or regatta-management model might naturally partition by project, album or competition, respectively.
These are candidate boundaries, not prescribed designs: the actual access patterns should drive the cut.

| Approach | Consider it when… | Main trade-off |
|---|---|---|
| Plain monolithic EMF | Models fit comfortably in memory; simplicity dominates | Whole-resource load and write costs |
| Manually split EMF | Layout is stable and the application can manage it | Application owns fragmentation and lifecycle |
| Tessera | EMF navigation matters, model size and localized access justify partitioning | Framework/index overhead and lifecycle discipline |
| Database-backed model persistence | Database querying, server-managed transactions or other repository services dominate | Different persistence model and integration requirements |

**Think in aggregates, not individual EObjects.** Excessively fine partitions increase the number of resources,
metadata and cold boundary loads. A cross-partition link is inexpensive while its target is resident but may trigger
I/O when cold. A broad scan that touches almost everything gains less from locality than a focused interaction.

#### Evidence from the project

The repository's confirmatory experiments compare one XMI resource, EMF manually split into the same layout, and
Tessera. The following results are reported for version 2.0.1, on a dedicated workstation, using plain EMF access, a 1
GiB heap, and medians of forked JVM runs. Memory used a fixed working set of eight hot
branches and a budget of 64 resident partitions in the split modes.

| Metric at 1,000,051 objects | Monolith | Hand-split EMF | Tessera |
|---|---:|---:|---:|
| Retained heap, steady-state reads | 320.05 MiB | 8.53 MiB | 11.12 MiB |
| Cold open to first access | 3,711 ms | 293 ms | 374 ms |
| One-object edit and save | 1,605.28 ms | 1.30 ms | 9.17 ms |

The reported Tessera results are approximately 29× less retained heap, 10× faster cold access and 175× faster
small-edit saving versus the monolith for these specific experiments. Hand splitting also achieves substantial gains
and can be faster than Tessera; automation is Tessera's value above that baseline. The memory of the split variants
still increases with partition count. The retained-heap experiment used configured eviction; its savings are not
guaranteed for a whole-model pass with eviction disabled. These are reported benchmark results, not universal
speedups, absolute heap limits or independently reproduced results for release 2.7.0. Re-measure with your own access
patterns, partition sizes, storage and JVM.

![Published performance comparison: Reported retained heap, cold-open latency and one-object edit/save latency compare monolithic EMF, manually partitioned EMF and Tessera.](user-guide/figures/06-benchmark-comparison.svg)

**Figure 6. Published performance comparison.** Reported retained heap, cold-open latency and one-object edit/save
latency compare monolithic EMF, manually partitioned EMF and Tessera.

Sources: [README measured results](../README.md#measured-results), [Experiment plan](research/experiment-plan.md),
[Confirmatory runs](research/confirmatory-runs.md).

#### Capability boundaries

- **Lazy loading and eviction are separate.** Lazy loading is built in; eviction is deliberately opt-in throughout 2.x
  to preserve EMF object-lifecycle contracts. Without eviction the resident set grows as partitions are touched;
  bounded residency requires an explicitly configured eviction policy.
- **Initial migration needs memory.** Initial partitioning starts with a loaded source model; it is not a streaming
  converter for arbitrarily large monolithic XMI.
- **Identity has two meanings.** Persistent object IDs are stable across ordinary layout changes. Java object identity
  is not stable across unload/reload; hold or re-navigate objects.
- **Operations are not database transactions.** Plain access provides serialization and eviction boundaries, not
  rollback. ADR 0018 made saves crash-consistent in 2.5.0, without read isolation or power-loss durability (see §11).
  Handle store-level conflicts in the application.
- **Not arbitrary online repartitioning.** Individual split and merge are supported. An arbitrary cross-cutting global
  layout change is not turnkey.
- **No built-in collaboration service.** Tessera does not supply user authorization, offline operation history,
  semantic three-way merging, an application query language or a managed server. These belong to an application or
  additional framework.

## Part II — Developer user guide

### 5. Install and run your first example

#### Prerequisites

Use Java 17 or later, a compatible Maven installation, and ordinary EMF Ecore and XMI knowledge. The source POM
targets Java 17 and depends on EMF common 2.43.0, Ecore 2.40.0 and Ecore XMI 2.39.0. Confirm compatibility with any
EMF version already supplied by your application.

The project is licensed under EPL-2.0. Since 1.1.0, releases are published to Maven Central; since 2.0.0, the JAR is
also an OSGi bundle named `com.humanfactor.emf.partitioning`. The artifact on Maven Central contains only the
plain-EMF access strategy. The EMF Transaction strategy (§12) is compiled only under the `emf-transaction` Maven
profile, and EMF Transaction itself is not on Maven Central: to use it, build Tessera from source with `mvn
-Pemf-transaction install` and supply EMF Transaction 1.10 yourself, for example from an Eclipse target platform.

For a Maven application add:

```xml
<dependency>
  <groupId>com.humanfactor.emf</groupId>
  <artifactId>partitioning</artifactId>
  <version>2.7.0</version>
</dependency>
```

See [POM](../pom.xml) and [releases](https://github.com/sdybiec/Tessera/releases). For Eclipse RCP/Equinox, install
the OSGi bundle into a Java 17+ target that provides EMF common, Ecore and Ecore XMI (as in Eclipse 2025-09 or later).

#### Run the standalone sample (recommended)

The repository's Project Tracker is an independent Maven consumer. It includes its own Ecore metamodel, generated
classes, application and integration test. Start there rather than building a new metamodel from scratch.

```bash
git clone https://github.com/sdybiec/Tessera.git
cd Tessera
git checkout v2.7.0
cd samples/project-tracker
mvn -q package
mvn -q exec:java
```

If working from a newer checkout whose dependency has not been published yet, run `mvn -q install -DskipTests` in the
repository root before building the sample. For framework development use `mvn test` at the root; use `mvn
-Pemf-transaction test` to include the optional transaction integration.

Expected sample behavior (from TrackerApp and its integration test; this fixture is larger than the illustrative model
used in the figures):

- Four projects and a portfolio produce five partitions.
- A cold navigation from Project 2 follows a dependency to task `P0-T0` in Project 0; fewer than all five partitions
  are resident (the root and two accessed projects in the demonstrated path).
- Adding a fifth project and saving produces six partitions.

The sample prints the directory containing the XMI partitions, using a temporary directory by default. You can also
run `mvn -q exec:java "-Dexec.args=/path/to/new/store"` to select a fresh directory. Use a fresh path for each run.

The sample is deliberately small: it runs on one thread, installs no eviction manager, uses no operation scopes, and
unloads partition resources itself to show a cold load. A real application should follow §8 (an operation for each
unit of work) and never unload partition resources directly; eviction and `releaseModel` do that.

Reference: [Project Tracker sample and code](../samples/project-tracker).

### 6. Prepare your metamodel

Choose containment references that mark aggregate boundaries. A fragmenting feature must be an EReference with
containment enabled. Non-containment references must not be used as fragmenting edges.

For a generated EMF metamodel, enable `containmentProxies="true"` in its GenModel before generating classes. This
enables cross-document containment; a child can be a root in a separate resource while retaining the parent's
containment link. Tessera rejects a non-fragmentable generated containment rather than silently disconnecting it.
Dynamic Ecore instances already support cross-document containment.

Use the ordinary builder to name the strategy in application code (recommended for first adoption). Annotations are
another option: add an EAnnotation to the containment EReference with source `http://humanfactor.com/emf/partitioning`
and detail `fragments=true`; have the builder include the package via `includeAnnotated(pkg)`. Explicit
`fragmentOn(ref)` selections are combined with the annotations included by the builder, and `suppress(ref)` excludes a
feature.

The tracker and library examples use ModelForge for code generation:

```bash
mvn -q -Pcodegen generate-sources
```

This command is for the repository or sample's configured profiles, not a requirement for every Tessera consumer. You
may continue to use your own EMF code generator.

### 7. Configure a manager and partition a model

The following snippets use the Project Tracker types from the sample. They illustrate integration rather than a
complete application; the sample has the complete, tested version of this section. The Tessera classes the guide uses
are in these packages, all under `com.humanfactor.emf.partitioning`:

| Package | Classes used in this guide |
|---|---|
| `core` | `DefaultPartitionManager`, `Partition`, `PartitionWalk`, `PartitionLifecycleListener`, `StaleWritePolicy`, `StaleObjectException` |
| `strategy` | `PartitioningStrategy` |
| `eviction` | `DefaultEvictionManager`, `EvictionEstimators`, `DirtyPolicy`, `EvictionAdvisor`, `FairEvictionManager`, `WeightedEvictionManager` |
| `store` | `LocalFileSystemStore`, `S3PartitionStore`, `HttpS3Api` |
| `concurrency` | `ConflictException` |
| `coordination` | `ObjectStoreLeaseLockService` |
| `observability` | `PartitioningStatistics`, `StatisticsReport`, `PartitioningMetrics`, `JmxMetrics` |
| `granularity` | `DefaultGranularityController` |
| `edit` | `TesseraEditingDomain`, `HoldingCommandStack`, `ReportingCommandStack`, `ShownPartitions`, `EvictionRefresher`, `TesseraEditorSupport` |
| `jface` | `ObjectIdComparer` |
| `testkit` | `EvictionTestKit` |

![Choose the placement of partition boundaries: Coarse, aggregate-oriented and fine-grained cuts trade off resource overhead, load granularity and cross-partition navigation.](user-guide/figures/07-partitioning-strategies.svg)

**Figure 7. Choose the placement of partition boundaries.** Coarse, aggregate-oriented and fine-grained cuts trade off
resource overhead, load granularity and cross-partition navigation.

#### Create a manager and choose the cut

```java
URI base = URI.createFileURI(storeDir.toAbsolutePath().toString());
DefaultPartitionManager manager = new DefaultPartitionManager(base);

manager.resourceSet().getPackageRegistry().put(
    TrackerPackage.eNS_URI, TrackerPackage.eINSTANCE);
manager.setStrategy(PartitioningStrategy.newBuilder()
    .fragmentOn(TrackerPackage.eINSTANCE.getPortfolio_Projects())
    .build());
```

The manager creates and owns its own ResourceSet. Register the generated EPackage, required URI handlers and load
options there. A custom URI handler that passes requests on must pass them to the handlers after itself in
`getURIHandlers()`; passing them to the first handler other than itself sends a save's request back to Tessera's
journal, which fails it with an `IllegalStateException`. Do not replace the manager's XMI or default resource factory;
its ID and load-registration behavior is important.

#### Create and persist a new model

```java
Portfolio portfolio = TrackerFactory.eINSTANCE.createPortfolio();
portfolio.setName("Example Portfolio");

Project project = TrackerFactory.eINSTANCE.createProject();
project.setName("Project A");
portfolio.getProjects().add(project);

// A staging resource: partition() moves its contents into the store and never writes source.xmi.
Resource monolith = manager.resourceSet().createResource(
    base.appendSegment("source.xmi"));
monolith.getContents().add(portfolio);

Partition root = manager.partition(monolith);
String rootId = root.id();
```

This creates and persists the root and its project partition. Keep `rootId` in your application's model registry; it
is the model's persistent entry point, not a Java handle. The input resource is migrated in memory into managed
resources, not left as the application's live monolith.

#### Convert an existing model

| Starting point | Integration path | Identity consideration |
|---|---|---|
| Existing on-disk monolithic XMI | Load via manager.resourceSet().getResource(fileUri, true), then partition | Preserves valid existing stable XMI IDs |
| Model in another ResourceSet | Move its root into a new resource in the manager's set, then partition | Detaches the root from its old resource; IDs may be regenerated |
| An already partitioned store | Configure the manager identically, then attachModel(rootId) | Reuses the existing partition layout |

For either monolith path, verify the source fits in heap and is backed up, and partition into a separate output store,
keeping the original file for rollback. **Only the resource's first root is partitioned:** `partition()` takes
`getContents().get(0)` and then drops the resource, so any other roots are not persisted. Wrap them under one root
first, or move each into its own resource and partition it as a separate model. Transfer ResourceSet-level listeners
explicitly; they are not moved automatically. Plan for externally
referenced IDs, and verify reference resolution after a cold reopen before cutting over. Do not call partition() again
on an already managed root simply to open it.

Full examples: [Integration and configuration guide](configuration-guide.md#integrating-an-existing-model) and
[developer tutorial](tutorial.md).

### 8. Reopen, navigate and edit

Create a fresh, equivalently configured manager over the same base, register the package and strategy, and call
attachModel. A shared manager can likewise attach a previously released model. With plain access, use an operation
scope for each unit of work, including reads.

```java
try (var op = manager.operation()) {
    Partition attached = manager.attachModel(rootId);
    Portfolio loaded = (Portfolio) attached.root();

    Project first = loaded.getProjects().get(0);
    first.setName("Renamed Project");
    manager.save();
}
```

Close every operation with try-with-resources, so it closes on the thread that opened it even when an error occurs. In
this guide the **access boundary** means such an operation under plain access, or a transaction or command under EMF
Transaction (§12); model code, including listeners' follow-up work, runs inside one.

The getter may resolve a proxy and load the referenced partition. Do not traverse all projects just to open one. The
save reconciles any changed partition membership and persists modified resources and relevant index changes. Mutations
must happen through normal EMF APIs so notifications and modification tracking are maintained; do not suppress
notifications or directly rewrite managed XMI.

![Transparent proxy resolution: On a cold reference resolution, Tessera locates and loads P-A. Subsequent navigation may use the resident resource.](user-guide/figures/08-proxy-resolution.svg)

**Figure 8. Transparent proxy resolution.** On a cold reference resolution, Tessera locates and loads P-A. Subsequent
navigation may use the resident resource.

To add a new project, use `loaded.getProjects().add(newProject)` inside the operation and save. The strategy makes the
new project a partition at the save. Deleting or reparenting objects follows the same model-driven approach. Keep
business validation and authorization in your application.

#### The difference between an operation and a save

An operation defines the safe unit of access to the manager. Changed partitions are normally protected from eviction
until the operation ends. For ordinary edits with eviction disabled, closing an operation does not save them; use
explicit `save()` where durability matters. Explicit lifecycle actions such as initial partitioning, promotion and
inlining have their own documented persistence behavior. With eviction enabled and `SAVE_THEN_EVICT`, ending an
operation can cause an implicit save if reclaiming clean partitions is insufficient. If that save meets a store
conflict, the conflict is not thrown at close: the changed partitions stay resident and dirty, and your next explicit
`save()` throws the `ConflictException`. Closing the outermost operation can throw `PartitionReadException` if a
partition could not be read during it. Closing a plain operation provides no rollback, and does not by itself
guarantee a save.

![Incremental saving: Changing Task B1 makes P-B dirty. Saving persists that partition and affected sidecar updates; clean unrelated partitions are not rewritten.](user-guide/figures/09-incremental-saving.svg)

**Figure 9. Incremental saving.** Changing Task B1 makes P-B dirty. Saving persists that partition and affected
sidecar updates; clean unrelated partitions are not rewritten.

Do not keep EObjects in long-lived UI state without understanding eviction (§9).

### 9. Enable eviction and retain only what you need

#### Default behavior in 2.x: lazy loading without eviction

**Memory follows access.** With no eviction manager installed, Tessera lazily loads partitions but does not
automatically unload them. A focused task that touches only a few partitions can remain small; a full resolving
traversal, whole-model search or validation can load the entire model, which then stays resident. Every partition
costs heap whether resident or not: the study measured retained heap growing by about 1.5 KB per partition for Tessera
(about 0.8 KB for a hand-split model), of which Tessera's own bookkeeping record is about 90 bytes; the rest is the
resource, proxies and indexes. The sidecars have a separate estimated cache budget, 16 MiB by default, which applies
between operations, not a cap on the heap: a save that moves objects between partitions reads both indexes whole
(about 15 MB at 10⁶ objects), and the location index can build a map of every object (about 93 MB at 10⁶ objects)
while it runs. Leave headroom for these peaks. See the
[whitepaper discussion](research/whitepaper.md#5-discussion) and [sidecar
configuration](configuration-guide.md#19-bound-what-the-sidecars-keep).

**The application owns release and ordinary saves.** For idle models call `releaseModel(member)`, where `member` is
any partition of the model, after any necessary save, and drop application-held references. Otherwise a long-running
process that continues loading large models can exhaust the heap.

**Preserving EMF behavior is intentional.** While partitions stay resident, adapters remain attached, repeated
navigation returns the same Java object, and an application-held reference remains live across operations. Those are
rows 1, 6 and 9 of the [EMF compatibility matrix](research/compatibility-matrix.md). Explicit refresh, release,
deletion or structural changes can still affect object lifetimes; other cross-resource EMF proxy contracts still
apply.

#### Why eviction remains opt-in

The case for a default is strong: an application that forgets to install an eviction manager may load a sufficiently
large model and exhaust memory, losing the bounded-working-set benefit of Tessera. The compatibility cost, however, is
too high for a 2.x default change.

- **Object contracts change.** Eviction detaches the resident objects and clears their adapters. An old reference
  becomes a dead copy (a proxy with last-loaded values); the default REJECT policy throws StaleObjectException on a
  write to its attributes, containments or one-way references (one-way references since 2.6.0). Use holds, stable IDs
  or, from 2.5.0, current(EObject) to recover a live reference.
- **Failures may surface late.** A generous budget can conceal lifetime assumptions until memory pressure finally
  evicts an object. Exercise a deliberately small budget in development and test retained references, adapters and
  edits across operation boundaries.
- **Persistence behavior changes.** The default `SAVE_THEN_EVICT` policy can save dirty partitions to reclaim space
  when an operation ends, with the conflict handling described in §8. Choose and test the dirty policy and recovery
  boundary deliberately.
- **No universal budget or hard heap guarantee exists.** Useful budgets depend on the JVM heap, partition sizes, the
  estimator and protected working set. Application caches, adapters, object references or undo history may keep
  evicted objects alive; see T5 in the [whitepaper discussion](research/whitepaper.md#5-discussion). An eviction
  budget bounds what the library intends to retain, not all process memory.

**Direction:** eviction stays opt-in in 2.x. Turning it on by default would change object lifetimes and add implicit
saves, which are breaking changes, so it could only be considered for a major release; no such change is planned.

#### Enable eviction deliberately

Start with a small count budget in development to exercise reload behavior. Set up eviction before workloads begin:

```java
DefaultEvictionManager eviction = new DefaultEvictionManager();
eviction.setResidentBudget(8);
manager.installEviction(eviction);
```

Once an eviction manager is installed, least-recently-used eligible partitions can be unloaded according to the
configured policy and budget. In-use model roots are automatically protected by default. A newly loaded partition,
traversed ancestors, active holds, unsaved partitions and other protected resources may temporarily push the resident
set beyond the target.

![The working set changes with navigation: Attaching the model and navigating B → A → C changes which partitions are resident; an eligible least-recently used partition can be evicted.](user-guide/figures/10-working-set.svg)

**Figure 10. The working set changes with navigation.** Attaching the model and navigating B → A → C changes which
partitions are resident; an eligible least-recently used partition can be evicted.

A retained Java object reference becomes a dead copy after eviction: its old EObject becomes a proxy with its
last-loaded values, and a reload creates a new EObject. Re-navigate from a live root or resolve an ID/URI in an
appropriate operation. When identity
matters for an editor or iterator, acquire a scoped hold:

```java
try (var op = manager.operation()) {
    Portfolio loaded = (Portfolio) manager.attachModel(rootId).root();
    Project first = loaded.getProjects().get(0);
    try (var held = manager.hold(first)) {
        // The partition holding first is protected from eviction.
        first.setName("Reviewed");
        manager.save();
    }
}
```

Held partitions count against the resident budget but are never evicted, so many holds can push residency above it;
each hold is released when its scope closes. They do not prevent refresh, deletion or a merge.
Keep the hold narrow and avoid storing strong references to entire object graphs. The default
`StaleWritePolicy.REJECT` throws `StaleObjectException` on a write to an attribute, containment or one-way reference
of an evicted object, rather than silently losing the edit. A write to a two-way (opposite) reference on a dead copy
is not detected and is lost, so re-resolve before editing those.

![Avoid retaining stale EObjects: Do not retain raw EObjects indefinitely. Keep a stable ID or navigation path and reacquire live objects inside the access boundary.](user-guide/figures/11-stale-object-handles.svg)

**Figure 11. Avoid retaining stale EObjects.** Do not retain raw EObjects indefinitely. Keep a stable ID or navigation
path and reacquire live objects inside the access boundary.

#### Eviction events and client coordination (2.5.0)

[ADR 0019](adr/0019-events-when-partitions-leave-and-return.md) adds three opt-in mechanisms; it does not change the
default eviction policy, preserve Java object identity after unloading, or automatically repair application-held
references.

- **EvictionAdvisor:** install with eviction.setAdvisor(advisor). Its inUse(partition) callback makes reported
  partitions less preferred for eviction, but they can still go if the budget requires it. The callback runs inside
  the eviction pass under its lock: use a cheap precomputed set of IDs, never load or call into the manager. Use a
  scoped hold or pin for protection regardless of budget.
- **PartitionLifecycleListener:** register with manager.addLifecycleListener(listener). evicted(List<Partition>) is
  delivered once after a pass with evictions; reloaded(Partition) is delivered after a previously evicted partition
  has been loaded and the outermost load finishes; and, since 2.6.0, saved() is delivered after each save, before any
  eviction it causes, so a listener that holds partitions can hold ones the save just created. Unregister with
  removeLifecycleListener when disposing the client.
- **PartitionManager.current(EObject):** returns the live object itself or resolves a dead copy via its
  proxy/location, loading if necessary; returns null when the represented object is gone. Re-resolve before
  constructing commands and reading retained selections; replace the old reference, handle deletion, and stay inside
  the
  access boundary.

Listeners run inside the manager call on the initiating thread. They may read, not write; eviction is suspended while
they run. A read can reload a partition beyond the budget until the next pass. Dispatch SWT/JFace work to the UI
thread (for example Display.asyncExec), then access the model inside the access boundary (§8). Avoid
repeated full-tree refreshes.

An EMF resource adapter can alternatively observe Resource.RESOURCE__IS_LOADED on each existing and new partition
resource (under plain access and EMF Transaction read access). EObject adapters do not receive this event and
disappear on eviction. See [EMF.Edit adoption guide](emf-edit-guide.md) and §12 for practical client adaptations.

#### Visit every object or validate the model

For streaming-style processing, use a walk that holds only the partitions it is traversing and allows earlier ones to
be evicted. It visits descendants, not the root itself.

```java
try (var op = manager.operation()) {
    EObject loaded = manager.attachModel(rootId).root();
    try (PartitionWalk walk = manager.walk(loaded)) {
        while (walk.hasNext()) {
            EObject item = walk.next();
            // Process item now; don't accumulate live EObjects.
        }
    }
}
```

The walk starts from a live root obtained inside the current operation. You can use walk.prune() to skip the last
object's descendants. Close the walk even if it ends early. For imports and transformations that write as they go,
[Batch jobs](batch-jobs.md) has tested patterns and measured peaks.

Full validation, deep copy and export may require the whole graph to reside simultaneously. Prefer
`manager.validate(loaded)` for validation: Tessera's resolving diagnostician and eviction suspension handle
cross-resource containment correctly, but the full model must fit in heap. For other whole-model operations, suspend
eviction with `try (var scope = eviction.suspend()) { ... }`; restore the budget afterward by closing the scope. A
default resolving EContentAdapter can inadvertently load every partition; override resolve() to return false if that
is not intended.

Reference: [tested EMF compatibility matrix](research/compatibility-matrix.md).

## Part III — Configuration and operations

### 10. Size partitions and the working set

Choose a realistic use case first: open one project, list its tasks, follow dependencies and save one edit. Profile
candidate boundaries using objects per partition, serialized bytes and cross-partition links. Start with aggregates
that are normally used together; split oversized branches, avoid fragmenting every tiny object, and compare under
representative read/write workloads.

![Resident cost and eviction thresholds: Budget and low-water thresholds guide reclamation, while protected partitions can cause temporary overshoot.](user-guide/figures/12-memory-budget.svg)

**Figure 12. Resident cost and eviction thresholds.** Budget and low-water thresholds guide reclamation, while
protected partitions can cause temporary overshoot.

Choose a production memory budget based on estimated bytes rather than partition count. The documented starting
example below assumes JVM headroom has been considered and the estimator has been calibrated:

```java
DefaultEvictionManager eviction = new DefaultEvictionManager();
eviction.setSizeEstimator(EvictionEstimators.heapBytes(6.0));
eviction.setResidentBudget(700L * 1024 * 1024);
eviction.setLowWaterMark(500L * 1024 * 1024);
eviction.setDirtyPolicy(DirtyPolicy.SAVE_THEN_EVICT);
manager.installEviction(eviction);
```

Here 6.0 is an assumed heap-to-XMI ratio, not a validated value for your model. Measure representative partitions,
conservatively round up and retain JVM headroom for metadata, application objects, GC and temporarily protected
partitions. The configuration guide suggests starting around 50–60% of the JVM maximum heap. This is an estimated
resident-partition target, not an absolute process cap; serialized-size estimates and reactive loading can overshoot.
Keep the largest partition within available headroom, including nested paths and pending edits.

| Setting | Default | Operational effect |
|---|---|---|
| Automatic eviction | Off (2.x) | Explicitly install a manager to enable policy-guided unloading |
| Budget unit | Count | Use calibrated byte estimator for unequal sizes |
| Resident budget | Unbounded | Set explicitly after choosing a unit |
| Low-water mark | Equal to budget | Lower it to leave room for admissions |
| Dirty policy | SAVE_THEN_EVICT | Save changed partitions if needed at an operation boundary |
| Protect roots | On | In-use model roots remain protected |
| Sidecar memory | 16 MiB estimated | Separate budget for catalog/index caching |

Two alternative dirty policies: REFUSE_DIRTY keeps dirty resources until saved (memory can grow); FORCE discards
eligible unsaved edits at an operation boundary. Avoid FORCE for normal durable editing. New partitions without a
stored copy cannot be discarded this way. FairEvictionManager provides per-group resident floors;
WeightedEvictionManager allocates budget shares by model weight. Both are useful for multiple models, but measure
protected-set overhead.

Sidecar memory is controlled separately with `manager.setSidecarMemoryBudget(bytes)`; examine
`manager.sidecarMemoryHeld()`. Lowering it may increase shard re-read cost. A partition byte budget is not an overall
heap limit, particularly when application references keep evicted data alive (whitepaper T5).

![Partition residency and modification lifecycle: A persisted partition loads on demand, becomes dirty on change, becomes clean after save and can be evicted when eligible.](user-guide/figures/13-partition-lifecycle.svg)

**Figure 13. Partition residency and modification lifecycle.** A persisted partition loads on demand, becomes dirty on
change, becomes clean after save and can be evicted when eligible.

### 11. Select storage and concurrency rules

#### Local filesystem

A file URI base is the simplest starting point. In the default no-store configuration, resources save through EMF's
file URI handler. Explicitly install `new LocalFileSystemStore()` before partitioning or attaching if you require
store-backed conditional writes. Its content-hash token check and atomic per-file rename provide useful safeguards,
but the source checks the token before opening the temporary output, not again atomically with the rename. Serialize
concurrent local writers using an application or coordination lock; do not assume race-free cross-process CAS.

![Deployment topologies: Desktop and server applications embed their own managers; independent sessions may share a compatible store subject to coordination and conditional write guarantees.](user-guide/figures/14-deployment-topologies.svg)

**Figure 14. Deployment topologies.** Desktop and server applications embed their own managers; independent sessions
may share a compatible store subject to coordination and conditional write guarantees.

#### S3-compatible object storage

Tessera includes `S3PartitionStore` and an HTTP/SigV4 client. Configure a matching `s3://bucket/prefix` base and
install the store before loading partitions. The generated metamodel and strategy setup are otherwise the same.

```java
S3Api api = new HttpS3Api(endpoint, bucket, region,
    System.getenv("AWS_ACCESS_KEY_ID"),
    System.getenv("AWS_SECRET_ACCESS_KEY"));

URI base = URI.createURI("s3://" + bucket + "/models/tracker");
DefaultPartitionManager manager = new DefaultPartitionManager(base);
manager.installStore(new S3PartitionStore(api));
// Register EPackage and strategy before attaching or partitioning.
```

The endpoint and pre-created bucket must be configured; use an authorized TLS-protected endpoint and a suitably scoped
credential source. The backend must support read-after-write consistency and conditional PUT for optimistic conflict
detection. Network latency and request pricing increase the cost of small partitions and cold reads, so favor
locality. Test against the deployment provider, including failures and retries. The repository includes an
environment-gated S3EndpointIntegrationTest; it skips without endpoint configuration.

#### Save guarantees and simultaneous access

Under plain access, threads may share a manager only by doing each unit of work inside `manager.operation()`, which is
exclusive: it waits for another thread's operation. Even edits to supposedly independent partitions must not run
concurrently outside operations: all navigation shares the ResourceSet and may trigger eviction.
Under EMF Transaction, the editing domain governs access. Use separate managers for independent sessions, and only
coordinate shared-store writers with appropriate backend and application guarantees.

When a store-backed manager saves a stale partition, the optimistic version-token check can reject the write with
`ConflictException`. In S3 this is enforced on the conditional PUT. For hot partitions, an object-store lease
serializes writers cooperatively: install it with `manager.installLockService(new ObjectStoreLeaseLockService(s3Api,
prefix, owner))` and take it with `try (var lease = manager.lockPartition(partitionId, ttl, wait)) { ... }`. All
writers must honor the same lease protocol, acquire it before loading fresh state, and renew long-running leases (see
the [configuration guide, §7.1](configuration-guide.md#71-object-store-s3)). The compare-and-set remains important.
Neither mechanism
resolves conflicting domain intent.

Sources: [thread contract ADR 0013](adr/0013-one-thread-at-a-time.md).

![Optimistic concurrency with shared storage: Both sessions read version v1. Session A saves v2; B’s stale conditional write is rejected, and B must refresh and reconcile its intended edit.](user-guide/figures/15-optimistic-concurrency.svg)

**Figure 15. Optimistic concurrency with shared storage.** Both sessions read version v1. Session A saves v2; B’s
stale conditional write is rejected, and B must refresh and reconcile its intended edit.

#### Save journal (ADR 0018, since 2.5.0)

The journal covers modified partition resources, changed sidecar shards and queued deletes together. It keeps ordinary
partition URIs unchanged and works with the local filesystem, S3 storage and EMF’s default file handler. A
store-backed manager still uses version tokens; without a store installed, writes remain unconditional.

- **Record.** Stage each resource write as a .staged file under the store’s journal/ directory and record deletes in
  order. Check conditional write tokens while recording; no final model file is changed yet.
- **Commit.** Write one .journal file containing the ordered entries and a terminal END record with the entry count.
  Storing the complete journal is the commit point.
- **Apply.** Replay the entries to their normal target URIs. Replay skips a write whose target already contains the
  same bytes.
- **Clean up.** Delete the journal, then the staged files.

**Recovery.** The first attach or save of a manager, or a later save of the session whose save was interrupted,
completes any pending committed journal and discards uncommitted staging. An unreadable journal or staging file fails
the open or save rather than being treated as uncommitted.

![Save journal lifecycle: A save of Task B1 in P-B stages changed resources and sidecars, commits with a complete journal, applies entries in place, and cleans up. An interrupted save is discarded before commit or replayed after commit on the next attach or save, subject to the limits described below.](user-guide/figures/16-save-journal-lifecycle.svg)

**Figure 16. Save journal lifecycle.** A save of Task B1 in P-B stages changed resources and sidecars, commits with a
complete journal, applies entries in place, and cleans up. An interrupted save is discarded before commit or replayed
after commit on the next attach or save, subject to the limits described below.

**Failure handling.** A pre-commit staging or journal-write failure is reported; final files are unchanged and the
edits remain dirty. Ordinary I/O failure applying a committed save is not reported as a failed save: the session reads
its committed data from the pending journal and the next open or save completes replay. If a completed journal cannot
be deleted, the next save must finish that cleanup before writing anything newer.

**Concurrency limitation.** If another writer changes a partition between the token check and apply, the conditional
write loses. The rest of the journal may be applied, the journal is dropped, and the saving session receives
ConflictException and must reload. A reader already attached on another host can observe a mix of old and new
resources while apply proceeds; a new open recovers a pending journal. Coordinate writers and snapshot-sensitive
readers; the journal is not isolation.

**Durability, cost and evidence.** Staging files and journals are not forced to disk, so local power loss or disk
write reordering is outside the guarantee. The project reported torn state at 93 of 340 pre-journal crash points, and
none in the post-change file/S3 crash checks. An exploratory H2 run reported a one-change save at 10⁶ objects rising
from 6.40 to 6.85 ms (median); written bytes rose from 9,808 to 19,651. Journal staging writes bytes twice and incurs
extra file/object requests; normal partition reads are unchanged. See [crash
data](research/results/raw/2026-12-17-crash-inside-saves/README.md), [cost
measurements](research/results/raw/2026-12-17-9a813c4-save-journal-cost/README.md) and [save
guarantees](partitions.md#3-storage).

**Before 2.5.0** a save wrote partitions, sidecars and deletes one by one, and a crash part way could leave the store
inconsistent. [ADR 0018](adr/0018-a-save-commits-through-a-journal.md) introduced the journal with no change to the
save API. It guarantees recovery after a process crash; it is not an isolated, model-wide database transaction. (ADR
0007's manifest classes remain standalone utilities that manager saves never used.) Sources:
[PartitionPersistence](../src/main/java/com/humanfactor/emf/partitioning/core/PartitionPersistence.java),
[SaveJournal](../src/main/java/com/humanfactor/emf/partitioning/core/SaveJournal.java), [ADR
0007](adr/0007-manifest-single-cas-commit.md).

#### Recover from a stale save

1. Stop, and keep the user's intended change separately from stale EObjects. `ConflictException` carries only a
   message, which names the partition file or sidecar shard that conflicted.
2. Determine the version and failure phase. From 2.5.0, a pre-commit failure leaves stored data unchanged; an
   apply-time token conflict can leave other changes applied. Before 2.5.0, even I/O failures can leave torn state.
   Recover or inspect the store before retrying.
3. For a conflict on a partition you edited, call `manager.refresh(manager.partitionOf(editedObject))`, as the
   [tutorial](tutorial.md#6-stay-correct-under-concurrent-writers) does. It reloads the stored version and discards
   that partition's unsaved edits. For a conflict on a sidecar shard, or if you can't tell which partition it was,
   release and reattach the model instead.
4. Re-navigate from a live root and evaluate whether the intended edit is still valid against the newer state. Reapply
   only after any business conflict has been resolved; save again.
5. Refreshing a partition also undoes unsaved merges into it and splits out of it. A partition that was never stored
   (for example, one created by a split whose save failed) cannot be refreshed: release and reattach the model, then
   reconstruct the change.

The [concurrency tutorial](tutorial.md#6-stay-correct-under-concurrent-writers) demonstrates a refresh/reapply
example. In an end-user application, a retry policy and conflict dialog are application responsibilities, not supplied
merge behavior.

### 12. EMF.Edit, Eclipse RCP and optional EMF Transaction

#### Adopting Tessera in a plain EMF.Edit editor

Use manager.attachModel(rootId).root() and build the editing domain over manager.resourceSet(). With eviction
disabled, the project’s editor harness matched a single-resource model for tree and labels, property edits, child
CRUD, copy/paste, undo/redo, validation and persistence. Save through the manager rather than a generated editor’s
loop over resources; the journal and version checks apply to manager saves. On a successful save notify an ordinary
BasicCommandStack that the save completed.

```java
// In the generated editor's doSave, within the access boundary:
manager.save();
((BasicCommandStack) editingDomain.getCommandStack()).saveIsDone();
```

**Why the UI must adapt when eviction is enabled.** A retained selection may be a dead copy. Its getters can show old
values. A generated command may execute against that copy, throw StaleObjectException and appear to fail silently when
BasicCommandStack merely logs it. Even after re-resolution JFace can fail to select or reveal a different Java object
representing the same stable ID. Report command failures to the user; do not suppress the stale-write guard.

With the 2.5.0 APIs, advise the eviction manager which live partitions the UI uses, re-resolve a retained selection
before reads and commands, or listen for eviction and replace/repaint affected views. Combine these as necessary,
compare viewer elements by object ID, and leave browsing headroom. In the repository's SWT/JFace demo editor, allowing
two additional partitions
beyond those shown is recommended for a count budget; this is a sizing starting point, not a guarantee. Use a hold
when a view requires continuous residency.

#### Reusable EMF.Edit and JFace helpers (2.5.0)

Since 2.5.0, Tessera's jar includes application-facing helpers in com.humanfactor.emf.partitioning.edit and .jface.
EMF.Edit and JFace are optional dependencies, so headless users need not install them.

- **TesseraEditingDomain** extends AdapterFactoryEditingDomain and resolves stale command owners, values and
  collection elements during createCommand. A deleted owner yields an unexecutable command; unresolved values/elements
  are left for command validation. The domain does not refresh views or keep old history alive.
- **ReportingCommandStack** reports exceptions to an application-supplied consumer; rethrowing() is useful in tests.
  An ordinary BasicCommandStack may log a failure without alerting the user.
- **ShownPartitions** implements the advisor. Call show(elements) when selection, visible nodes or open forms change;
  it replaces the tracked ID set without loading partitions. A dead copy contributes the partition named by its
  proxy; update the set for moved or newly resolved objects. The advice remains soft.
- **EvictionRefresher** coalesces lifecycle notifications into one scheduled refresh; construct with
  display::asyncExec and a narrowly scoped view refresh. The optional third constructor argument also refreshes after
  reloads. Refreshes run outside the callback. Evictions and reloads caused by the refresh itself don't schedule
  another refresh; still keep the refresh to visible nodes, since anything it evicts stays shown as a dead copy until
  the next refresh.
- **ObjectIdComparer** (in .jface) lets viewers compare EObjects by persistent URI-fragment ID, independent of Java
  object identity. Newly created unattached objects compare by identity. Give each JFace viewer a comparer; still
  replace stale elements and re-read properties.
- **HoldingCommandStack** extends ReportingCommandStack, keeping command-affected partitions loaded for undo/redo and
  releasing holds when commands leave history or the stack is flushed. Holds start before a command runs, so its own
  loads can't evict its operands, and since 2.6.0 they are re-taken after each save, so partitions a command created
  stay loaded for undo. The distinct-partition history limit trims oldest commands and reports the number dropped; the
  newest command is always kept, so one unusually wide command can exceed the limit. Its holds count against the
  resident
  budget but are never evicted, so a long history can push residency above it. Override objectsOf for custom commands.
- **TesseraEditorSupport** wires all of the above into an editor: it opens a `.tessera` store descriptor, builds the
  editing domain on a HoldingCommandStack with the advisor installed, and saves through the manager. The editor
  templates in `templates/emf-editor` generate an EMF editor that uses it; [Adapting a generated editor by
  hand](generated-editor-recipe.md) lists the same changes for an editor with hand edits.

![Eviction-aware EMF.Edit client: While the user browses, P-B may be evicted and its retained B1 object becomes a dead copy. Lifecycle notification prompts a refresh; re-resolution and stable object ID comparison restore a live selection. Advisors and scoped/history holds reduce avoidable eviction, while command reporting exposes failures.](user-guide/figures/17-eviction-aware-editor.svg)

**Figure 17. Eviction-aware EMF.Edit client.** While the user browses, P-B may be evicted and its retained B1 object
becomes a dead copy. Lifecycle notification prompts a refresh; re-resolution and stable object ID comparison restore a
live selection. Advisors and scoped/history holds reduce avoidable eviction, while command reporting exposes failures.

These helpers address complementary issues, not just eviction notification alone. The following wiring sketch assumes
the UI has a configured manager, adapter factory, viewer, SWT display and application-defined callbacks. Construct and
use them inside the access boundary.

```java
var stack = new HoldingCommandStack(manager, 8,
        this::showError, n -> showNotice(n + " edits dropped"));
var domain = new TesseraEditingDomain(adapterFactory, stack, manager);
var shown = new ShownPartitions(manager);
var eviction = new DefaultEvictionManager();
eviction.setResidentBudget(12); // illustrative; size for your model
eviction.setAdvisor(shown);
manager.installEviction(eviction);
viewer.setComparer(new ObjectIdComparer());
var refresher = new EvictionRefresher(display::asyncExec,
        this::refreshVisibleViews);
manager.addLifecycleListener(refresher);
// On selection/visible-node change, without resolving hidden nodes:
shown.show(visibleObjects);
// On editor disposal: remove the refresher and release history holds.
// manager.removeLifecycleListener(refresher); stack.flush();
// The stack's own save listener stays registered with the manager, so give each
// editor its own manager (TesseraEditorSupport.close() closes it).
```

In refreshVisibleViews, enter the access boundary, re-resolve any retained selection with
manager.current(selection), handle null, update the viewer/selection and properties, and avoid touching hidden nodes.
Generated item providers can resolve all children of a containment merely to label them, leading to load/evict churn.
Use lazy tree contents or separately stored labels when necessary.

#### Test the actual editor under eviction

Run the application’s own deterministic action script with EvictionTestKit (com.humanfactor.emf.partitioning.testkit,
2.5.0). It compares a single-resource baseline, Tessera without eviction, and each configured partition-count budget,
recording named steps/observations and the stored model after save/reopen. Compare stable values rather than Java
identities or hash codes. The kit requires no test framework and no EMF.Edit unless the script uses it.

```java
// Application-supplied model, manager configuration and script:
EvictionTestKit.builder().model(modelFactory)
    .manager(managerFactory).budgets(2, 8).directory(testDirectory)
    .run(editorScript).assertNoDifferences();
```

Exercise browse-away and edit, live property refresh, selection/reveal, deletes and moves across partitions,
save/reopen, and undo/redo after eviction and history trimming. Test tiny and intended production budgets, plus custom
commands. The repository reports successful adaptations, including the demo SWT/JFace editor’s smoke test after adding
the ID comparer. Sources: [EMF.Edit guide](emf-edit-guide.md), [editor adaptation
test](../src/test/java/com/humanfactor/emf/partitioning/eviction/EditorAdaptationTest.java), [helper
tests](../src/test/java/com/humanfactor/emf/partitioning/edit/EditHelpersTest.java), [history
test](../src/test/java/com/humanfactor/emf/partitioning/edit/HoldingCommandStackTest.java) and [test
kit](../src/test/java/com/humanfactor/emf/partitioning/testkit/EvictionTestKitTest.java).

**Scope of evidence:** An editor generated from the templates is built as Eclipse plug-ins and tested in a workbench
through the editor's API (open, edit, save, undo after eviction), in `samples/project-tracker-editor`. A transactional
editor's commands and undo under eviction are covered by the EMF Transaction strategy's own tests. The workbench's
Properties and Outline views, a plain `.xmi` input in that editor and widget-level (SWTBot) tests are not yet covered.
These helpers do not replace the EMF Transaction strategy below; under it, use the strategy's own editing domain.

#### Optional EMF Transaction access strategy

Applications already using a TransactionalEditingDomain can use the alternate access strategy. The repository's
`emf-transaction` Maven profile includes the vendored EMF Transaction dependency and an additional source tree. Build
and exercise it explicitly:

```bash
mvn -Pemf-transaction test
mvn -Pemf-transaction package
```

Choose the strategy at manager creation using `new DefaultPartitionManager(base,
EmfTransactionModelAccessStrategy::over)`. Use the editing domain the strategy creates
(`((EmfTransactionModelAccessStrategy) manager.accessStrategy()).editingDomain()`), whose command stack is a
HistoryCommandStack, for commands, undo and redo; don't use TesseraEditingDomain or HoldingCommandStack there.
ShownPartitions, ObjectIdComparer, EvictionRefresher and EvictionTestKit work with it as with a plain domain. With any
command stack other than `HistoryCommandStack`, wrap each command in `manager.operation()`, or changed partitions stay
loaded until a save; and don't assume undo references the application keeps survive eviction. The history protects a
number of distinct partitions set with `setUndoHistoryPartitionLimit(int)` (default 16), and
since 2.6.0 only the partitions a command edited, not every partition it read; this consumes resident budget. Install
eviction before making commands, and size history under that budget. Refresh/release can trim history. Disable undo
when not needed via the transaction strategy's setUndoEnabled(false).

For RCP views, keep stable IDs or query parameters in long-lived selections, resolve live objects inside the access
boundary, and hold only active editor objects when necessary. Run background jobs inside the same access
boundary. Treat in-memory undo/redo and persisted store durability as different concepts.

### 13. Operate models and evolve layout

Keep a model registry that associates a domain identifier with the root partition ID, store base and metamodel
configuration. A manager can serve multiple models and register multiple EPackages. Use globally unique object IDs
across its store.

| API | Meaning |
|---|---|
| attachModel(rootId) | Load and register the persisted root; lazy attach the rest |
| partitions() | Snapshot of partitions currently known to the manager |
| storedPartitions() | List all stored partition URIs under the configured directory, without loading |
| modelPartitions(member) | Known partitions belonging to one model |
| releaseModel(member) | Drop its in-memory resources/bookkeeping; keep persisted files; discard unsaved edits |
| deleteModel(member) | Permanently remove the model and its stored partitions and metadata |

Save successfully before release if edits must be retained. Require explicit application authorization and a backup
policy before deletion. A model may own partitions not yet loaded in a session; use Tessera's lifecycle APIs instead
of deleting files by hand.

#### Resize a live layout

`promoteToPartition(object)` splits an eligible contained subtree into its own partition. `inlinePartition(partition)`
merges that partition into its parent. Both save outstanding changes before changing the cut and then save again,
except no-op calls. Batch related changes with `promoteToPartitions(collection)` and `inlinePartitions(collection)` to
avoid rewriting the same parents repeatedly. Run outside an open EMF Transaction write transaction.

Stable IDs and sidecar indexes help keep references valid. These operations may update several resource files and
sidecar shards. Since 2.5.0 the save journal recovers interrupted writes or deletes; in earlier versions inspect for
partial persistence after a failed save. A late token conflict still needs reload and reconciliation. Perform
repartitioning with a coordinated designated writer; let other sessions refresh or reopen.

![Dynamic partition split and merge: Task B1 is promoted from P-B to a partition rooted at its stable ID B1; logical containment is preserved through a proxy. Inline reverses the layout change.](user-guide/figures/18-split-merge.svg)

**Figure 18. Dynamic partition split and merge.** Task B1 is promoted from P-B to a partition rooted at its stable ID
B1; logical containment is preserved through a proxy. Inline reverses the layout change.

A `DefaultGranularityController` can evaluate size, cohesion and cooldown metrics and propose/apply split, merge or no
action. It does nothing until configured: call `setEnabled(true)`, set its split and merge thresholds (by default it
never splits or merges), and feed it measurements with `observe(partition, metrics)`. It has no automatic scheduler;
the application supplies the driving loop. REBALANCE is not implemented. Use hysteresis and measured access patterns,
not size alone.

To change the whole boundary scheme, simply calling setStrategy() does not re-cut existing data. For a refinement or
coarsening, use batch splits/merges one aggregate at a time under an eviction budget. For a general redesign that fits
in memory, load the whole model, consolidate with EcoreUtil.copy, and partition into a separate store using the new
strategy. Copying may regenerate IDs and needs external-reference migration. A generic out-of-core cross-cutting
conversion is not supplied. Keep the old store available for rollback and test the new store before switching. The
tested procedure is in the [configuration guide, §2.2](configuration-guide.md#22-re-cutting-the-whole-model-offline)
(`RepartitionWholeModel`).

### 14. Understand and protect persisted files

A typical local store looks like:

```text
<base>/
  partitions/
    <root-id>.xmi
    <fragment-id>.xmi
  partition-catalog-<hh>.sxmi
  xref-index-<hh>.sxmi
  location-index-<hh>.sxmi
  sidecar-format.properties
  journal/                  pending journal and staged files; normally empty
```

Each catalog or index is split into up to 256 XMI shards. The catalog maps partition IDs to model IDs, the
reverse-reference index supports repairing references to relocated targets, and the location index resolves an object
whose partition has changed. Filenames encode uppercase letters and tildes to avoid collisions on case-insensitive
filesystems.

Back up all partitions and sidecars together, with writes and structural changes quiesced. From 2.5.0, also preserve
pending journal/ files and staging, or take the snapshot after recovery finishes. The first save by 2.5.0 or later
changes the format marker to `xmi+journal`, after which 2.0 to 2.3 refuse to open the store, journal or not; keep a
pre-upgrade backup if you may need to roll back. Preserve the external registry and metamodel versions; test complete
restore/reopen. Investigate inconsistent stores offline or in isolation; do not hand-edit indexes or delete journals
to make an open succeed.

![The anatomy of the persisted store: The partition catalog associates partitions with models, the reverse-reference index locates referrers, and the location index locates relocated objects.](user-guide/figures/19-persistent-storage.svg)

**Figure 19. The anatomy of the persisted store.** The partition catalog associates partitions with models, the
reverse-reference index locates referrers, and the location index locates relocated objects.

#### Upgrading

- **To 2.6:** nothing changes in the store, which 2.5 and 2.6 share. A write to a one-way reference on a dead copy now
  throws `StaleObjectException` (in 2.5 it was lost with no error). Under EMF Transaction, `HistoryCommandStack` holds
  for undo only the partitions a command changed.
- **To 2.5:** the first save by 2.5 or later marks the store `xmi+journal`, after which 2.0 to 2.3 refuse to open it;
  opening and reading a store changes nothing. **Upgrade every application that shares a store before any of them
  saves to it with 2.5.** Back up the new `journal/` directory with the rest of the store, and leave its files alone.
  There is no 2.4.0.
- **To 2.0:** eviction no longer saves changed partitions in the middle of edits made outside an operation; under
  plain access, `manager.operation()` is exclusive and is how threads share a manager; a write to a dead copy's
  attribute or containment throws `StaleObjectException`. The 1.x properties sidecars are read and rewritten as XMI as
  they are saved, one way; back up and verify a cold reopen before retiring the 1.x runtime. See [ADR
  0017](adr/0017-sidecars-as-sharded-emf-resources.md) and the [sidecar guide](sidecars.md).

The README's [upgrade notes](../README.md) list every change in full.

### 15. Monitor and diagnose

The manager exposes load-safe statistics without forcing partitions to load. Query inside appropriate access
boundaries:

```java
PartitioningStatistics stats = manager.statistics();
System.out.println(StatisticsReport.text(stats));
double hitRatio = stats.cacheHitRatio();
var largest = stats.largestPartitions(5);
```

StatisticsReport can provide advisory recommendations. It does not autonomously tune or restructure the model. A cache
hit ratio of 1.0 with no resolves is not evidence of a healthy cache. Because partitionCount counts known partitions,
it is not necessarily the persisted total for a cold session. The source's persisted file-size statistics use local
files; for S3 collect backend size, request counts and latency separately.

Since 2.7.0, `manager.metrics()` returns counters cheap enough to poll: loads and their time, objects loaded,
evictions, saves, and sidecar reads and memory. `JmxMetrics.register(manager::metrics, "name")` exports them as a JMX
bean. See the [configuration guide](configuration-guide.md#run-time-metrics-and-jmx).

| Signal | Likely interpretation | First adjustment |
|---|---|---|
| Rising resolve misses / low hit ratio | Poor locality or small cache | Co-locate related objects; measure larger budget |
| High resident load | Protected or large partitions, dirty edits | Check holds, roots, per-partition size and operation boundaries |
| Large hot partitions | High admission and save cost | Evaluate a meaningful subtree split |
| Many tiny cold partitions | Index/I/O overhead | Evaluate merging at aggregate boundaries |
| Frequent conflicts | Contending writers / stale views | Shorter operations; fresh reload; cooperative lease |
| Growing sidecar usage or reloads | Metadata working set exceeds target | Tune sidecar budget with heap/headroom measurements |
| Unusually high retained counters after release | Model lifecycle or application retention | Check manager and application-held references |

#### Troubleshooting common symptoms

| Symptom | What to check and do |
|---|---|
| Partitioning fails on a containment | GenModel containmentProxies flag; regenerate and use a containment EReference |
| Memory keeps increasing | Is eviction installed? Are holds, dirty work, roots or undo history protecting partitions? Measure actual heap |
| StaleObjectException | Re-resolve with current (2.5.0+) or stable ID; refresh selection and surface command failure. Hold if needed. |
| Proxy does not resolve or PartitionReadException | Verify store access, file/index consistency and metamodel registration; retry from a live root; plain operation changes made before failure may remain |
| Validation flags unresolved proxies | Use manager.validate(root), or suspend eviction and resolveAll before plain EMF validation; verify heap capacity |
| ConflictException | Determine failure phase; reload and reconcile. Check other applied writes after a late conflict or legacy failed save. |
| New boundaries do not appear in old partitions | setStrategy alone does not re-cut; use supported split/merge or offline rebuild |
| Reopening after upgrade fails | Check version, sidecars, backup and root ID. A store saved by 2.5.0 or later opens only with 2.5.0 or later; never delete recovery files. |

### 16. Evaluate with Tessera Workbench

The Workbench command-line tool has been part of Tessera since
[2.3.0](https://github.com/sdybiec/Tessera/releases/tag/v2.3.0); 2.7.0 added `export`, `fit` and `simulate`, and the
bench's mixes and trace replay. `inspect` and `profile` can also write a self-contained HTML report (`--html <file>`).

| Command | Purpose |
|---|---|
| profile | Compare candidate containment cuts, partition-size distribution and reference crossing rates, on a model file or a stored model |
| inspect | Read a local stored model's partitions, catalog and indexes; report mismatches without repairing |
| twin | Generate synthetic test models with similar structural statistics, at a selected scale |
| bench | Compare candidate cuts and eviction budgets in fresh JVMs, using generic workloads, a mix you describe (`--mix`) or a recorded trace (`--trace`) |
| export | Write a stored model as one XMI file, keeping its object IDs |
| fit | Fit a mix to a recorded trace |
| simulate | Estimate the loads of a mix for many cuts and budgets, to choose which to bench |

For example, from a checkout of the corresponding release:

```bash
mvn -q compile exec:java \
  -Dexec.mainClass=com.humanfactor.emf.partitioning.workbench.Workbench \
  "-Dexec.args=inspect /path/to/store"
```

The bench uses its own work directory and local stores; it is not an S3 benchmark. `TraceRecorder` records an
application's lookups across partitions and its saves, which the bench replays; reads within a loaded partition and
the changes themselves are not recorded. The twin models structure statistically, not all domain validators,
reference hubs or original values. Use it to narrow options and benchmark under realistic conditions. See [Workbench
guide](workbench.md).

### 17. Production adoption checklist

Use a small proof of concept before moving a production model. A successful adoption should demonstrate that its
working set fits, critical reads and edits remain responsive, and recovery behavior meets the application's required
guarantees.

- [ ] Register a representative generated or dynamic metamodel, enable cross-document containment, and identify stable
      IDs.
- [ ] Select two or more plausible aggregate boundaries; compare against the original monolith and a hand-split
      baseline if useful.
- [ ] Partition a disposable copy; save and reopen cold using a recorded root ID. Check counts, cross-partition
      references and domain invariants.
- [ ] Test add, remove, move, split, merge, validation and whole-model scans under a tight budget. Verify stale
      references fail safely.
- [ ] Measure heap, resident partitions, sidecar footprint, first access, read latency, localized save latency and
      actual bytes/requests.
- [ ] Decide explicitly whether to install eviction. Select operation and transaction boundaries, dirty policy,
      protected-set limits and concurrency model; test stale selections, viewer identity, callback threading, command
      errors and undo/history trimming. Use EvictionTestKit with actual application scripts where available.
- [ ] Inject save failures before commit, after commit and during apply/recovery; reopen and verify partition/sidecar
      consistency. Test late conflicts, concurrent readers, backup/restore and the actual version’s durability limits.
- [ ] Verify complete backup/restore, model release, authorized deletion, schema/layout evolution and upgrade rollback
      procedures, remembering that a store saved by 2.5.0 or later cannot be opened by 2.0 to 2.3.
- [ ] Establish monitoring and workload-based acceptance thresholds before production rollout.

### 18. Further reading and source guide

| Document or source | Consult when… |
|---|---|
| [Developer tutorial](tutorial.md) | You want complete tested examples covering the library model and advanced scenarios |
| [Project Tracker sample](../samples/project-tracker) | You need a standalone application reference |
| [Configuration and operations guide](configuration-guide.md) | You need detailed setup, memory tuning and backends |
| [Specification](emf-model-partitioning-spec.md) | You need design rationale, invariants and extension requirements |
| [How Tessera manages partitions](partitions.md) | You want the state, lifecycle and storage model behind this guide |
| [Architecture](architecture.md) | You want the components and their interactions |
| [Sidecar shards](sidecars.md) | You need to size or tune the catalog and indexes |
| [Batch jobs](batch-jobs.md) | You import or transform large models under a budget |
| [EMF.Edit applications](emf-edit-guide.md) | You adapt an EMF.Edit or RCP editor to eviction |
| [Adapting a generated editor](generated-editor-recipe.md) | Your generated editor has hand edits |
| [Testing under eviction](eviction-test-kit.md) | You test your application with EvictionTestKit |
| [Workbench](workbench.md) | You profile cuts or benchmark budgets |
| [Code tour](code-tour.md) | You want to modify the framework |
| [Javadoc](https://sdybiec.github.io/Tessera/api/) | You need exact public method signatures |
| [Contribution guide](../CONTRIBUTING.md) | You want to run the larger test suites, codegen or docs build |

**Review scope:** Revision 2.1 applied an editorial review of 2.0 and was checked against Tessera 2.6.0's source,
tests and documentation. Revision 2.2 updates the versions, monitoring and Workbench sections for 2.7.0. The performance
figures are the study's, measured on release 2.0.1. The code examples were checked against the current API but not run
as written; the tested versions are in the tutorial, the configuration guide and the sample.
