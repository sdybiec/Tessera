# Tessera Configuration & Operations Guide

Practical guidance for **developers** integrating Tessera and **administrators** tuning a
running deployment. It complements the [specification](emf-model-partitioning-spec.md) (the
"why"); this document is the "how". Section references like *(§7.3)* point into the spec.

Its code blocks are generated from tested examples —
[`ConfigurationGuideExamples`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java),
[`IntegrateExistingModel`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java),
[`RepartitionWholeModel`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java)
and the tutorial's classes — and the docs build checks them against that code, so what you read
here compiles and runs. The configuration values (budgets, thresholds) are the ones the examples use.

**Audience shortcuts**

- *"How do I put my existing model on this?"* → [Integrating an existing model](#integrating-an-existing-model).
- *"How do I stop the process from running out of memory?"* → [§1 Bounding in-memory footprint](#1-bounding-in-memory-footprint).
- *"How big should a partition be?"* → [§2 Choosing partition granularity](#2-choosing-partition-granularity).
- *"Many models on one server"* → [§5 Running a multi-model server](#5-running-a-multi-model-server).
- *"What should I graph / alert on?"* → [§6 Observability & tuning](#6-observability--tuning).
- Every knob in one place → [Appendix: knob reference](#appendix-knob-reference).

---

## Integrating an existing model

**Key fact:** a `DefaultPartitionManager` **creates and owns its own `ResourceSet`** (wired with a
UUID XMI resource factory, a register-on-load callback, the reverse-reference index, and the
maintenance adapter). There is no constructor that adopts an existing `ResourceSet`, and
`partition(Resource)` requires the resource to already live in the manager's `ResourceSet`. So you
don't hand the manager your `ResourceSet` — **you bring your model into the manager's**, then drive
through the manager. Common setup:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java#setup -->
```java
DefaultPartitionManager manager = new DefaultPartitionManager(base);
manager.resourceSet().getPackageRegistry().put(ExtlibPackage.eNS_URI, ExtlibPackage.eINSTANCE); // your metamodel
manager.installStore(new S3PartitionStore(s3));        // optional: persist to an object store (§7)
manager.setStrategy(PartitioningStrategy.newBuilder()
        .fragmentOn(ExtlibPackage.eINSTANCE.getLibrary_Branches())
        .build());
// carry over any custom URIHandlers you rely on:
manager.resourceSet().getURIConverter().getURIHandlers().add(0, myAuthUriHandler);
```

A custom handler that passes requests on must pass them to the handlers *after itself* in `getURIHandlers()`, not to
the first handler other than itself: during a save Tessera's journal goes first and passes on to the handlers after it,
so the second idiom sends a request back, and Tessera fails it with an `IllegalStateException` naming the handler
(spec §13.3).

**Load options.** Every partition load takes the manager's resource set's load options, under any options passed to
the load itself. By default they include `XMLResource.OPTION_DEFER_IDREF_RESOLUTION`: an ID reference in a partition
is resolved once the partition's file is read, rather than by searching the partition for each reference met before
its target, which doubled read time at 1,000 objects a partition. To turn it off, or to add options of your own, set
them on `manager.resourceSet().getLoadOptions()`.

Then get your model into that `ResourceSet` — the path affects object identity. All three below are
runnable and tested in
[`IntegrateExistingModel`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java):

- **A — load an on-disk model (recommended).** Load the file *through the manager*, so its UUID XMI
  reader populates its id map from your `xmi:id`s — **identities are preserved** (each fragment
  keeps its original id):
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java#from-file -->
    ```java
    Resource monolith = manager.resourceSet().getResource(file, true);
    manager.partition(monolith);
    ```
- **B — adopt a model already loaded in another `ResourceSet`.** Move its root into a fresh resource
  in the manager's `ResourceSet`, then partition. Cross-references are preserved; ids are regenerated
  (EMF's id map is per-resource), which is fine unless you depend on specific ids:
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java#adopt -->
    ```java
    Resource monolith = manager.resourceSet().createResource(base.appendSegment("adopted.xmi"));
    monolith.getContents().add(existingRoot);   // detaches it from your old resource
    Partition root = manager.partition(monolith);
    ```
- **C — re-open a model already partitioned on the store** (a previous run persisted it):
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/IntegrateExistingModel.java#reattach -->
    ```java
    Partition root = reopened.attachModel(rootId);   // loads only the root; the rest stays lazy
    ```

From then on, work through `manager.resourceSet()`: navigate with ordinary getters, edit, and call
`manager.save()`.

**Constraints & gotchas**

- **Stable, globally-unique ids (§9.3).** Partition files are addressed by fragment-root id; a
  colliding id is rejected fail-fast. Path A honors existing UUID `xmi:id`s.
- **Generated metamodels must be fragmentable.** A generated model needs `containmentProxies="true"`
  in its genmodel on the containment you fragment, or partitioning fails fast (see the
  [tutorial](tutorial.md) §0).
- **Feature maps** (groups and mixed content of an XML Schema, `EFeatureMapEntry`) can hold text, links and contained
  objects. An object that a feature map contains can't be a partition of its own, because EMF doesn't give it its
  container again when it loads it from another file: `setStrategy` and `promoteToPartition` refuse it. Fragment on a
  containment above it. Links in a feature map are saved without loading the partitions they lead to, from 2.6.1.
  EMF still loads them when your code goes through the map or uses `eContents()` or `eAllContents()`,
  since it resolves a feature map's entries as it passes them; `manager.walk(root)` follows only containment.
- **The model now lives in the manager's `ResourceSet`.** `ResourceSet`-level adapters/listeners you
  had don't move (per-`EObject` `eAdapters` do); re-attach any you need. Don't override the manager's
  `.xmi`/default resource factories.
- **Threading.** One thread at a time per manager: share one between threads by running each unit
  of work in `manager.operation()`, which is exclusive under plain access
  ([ADR 0013](adr/0013-one-thread-at-a-time.md)). Scale writes with multiple managers or hosts over a
  shared store (§4).
- **Many models, one manager.** Register every `EPackage`, add each root, `partition()` each (§5).

---

## 1. Bounding in-memory footprint

**Goal:** the aggregate size of all resident partitions must never exceed available memory,
even as models grow in size and number.

Memory used = Σ (heap footprint of each **resident** partition). Bounding it is an
**admission + eviction** problem with four levers that must all line up.

### 1.1 Turn on automatic eviction

By default the manager loads partitions lazily but never unloads them. Install an eviction
manager so the manager bounds memory **on every load/access** — no manual calls (§7.3):

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#eviction -->
```java
DefaultPartitionManager manager = new DefaultPartitionManager(base);
register(manager);   // … register packages, setStrategy …

DefaultEvictionManager eviction = new DefaultEvictionManager();
eviction.setSizeEstimator(EvictionEstimators.heapBytes(6.0)); // bytes, calibrated (see 1.3)
eviction.setResidentBudget(700 * 1024 * 1024);                // 700 MiB high-water
eviction.setLowWaterMark(500 * 1024 * 1024);                  // free down to 500 MiB
eviction.setDirtyPolicy(DirtyPolicy.SAVE_THEN_EVICT);         // always able to reclaim
manager.installEviction(eviction);
```

Once installed, every partition that is materialized, loaded, or resolved is accounted against
the budget, and eviction runs at each admission to bring resident load back within budget.

### 1.2 Use a byte-budget, not a count budget

A partition **count** budget (the default) does not bound memory because partitions vary in
size. Set a `sizeEstimator` so the budget is read in **bytes** (§7.3). Then
`setResidentBudget(N)` means *N bytes of resident partitions*.

### 1.3 Calibrate the heap estimator

`EvictionEstimators.heapBytes(factor)` estimates heap as *on-disk XMI bytes × factor*. A loaded
EMF graph occupies **2–10×** its serialized size (object headers, feature lists, adapters), so:

1. Load a representative partition, measure resident heap vs. its file size, and use that ratio
   as `factor`. `EvictionEstimators.DEFAULT_EXPANSION_FACTOR` (4.0) is a starting point, not a
   guarantee.
2. **Round up.** Underestimating the factor is the single most common way a byte-budget
   silently overshoots.

### 1.4 Set the budget as a fraction of the JVM heap

The byte-budget is a *governor*; the JVM `-Xmx` is the *hard wall*. Size the budget to leave
room for estimator error, non-partition heap, and GC:

```
residentBudget ≈ Xmx × 0.5 – 0.6
```

Treat `OutOfMemoryError` as the backstop and the budget as what keeps you far from it. The
low-water mark (§1.1) adds hysteresis: eviction triggers at the budget and frees down to the
low-water mark, so it runs in bursts and leaves headroom before the next admissions.

### 1.5 Keep the *protected* set below the budget

Eviction can only reach the budget if what it cannot evict fits under it:

- **In-use model roots (automatic).** By default a model's *root* partition is held resident while
  the model is in use (any other partition of it is resident) — it is the navigation hub and holds
  the child proxies, so evicting it under a live traversal thrashes. **You no longer need to pin the
  root manually.** It is scoped to in-use models, so an idle model's lone root stays evictable and
  resident memory still tracks the working set, not the fleet (§5). Disable with
  `DefaultEvictionManager.setProtectRoots(false)` for pure LRU. Budget for one protected root per
  concurrently-navigated model.
- **Pins** — a pinned partition is never evicted. With roots auto-protected, you generally do *not*
  pin the root; reach for `pin`/`unpin` to hold a **non-root** hot aggregate you are actively working
  with, to keep a partition resident under an in-flight transaction, or to keep an *idle* model's
  root warm (auto-protection releases it once the model has no other resident partition). Pin
  narrowly and `unpin` promptly; keep `Σ(pinned sizes)` well under budget.
- **Holds — keep references live across evictions.** Eviction unloads a partition with EMF's
  `unload()`, which turns its objects into proxies in place. A reference your code keeps across an
  eviction is then stale: it reads its attributes as last loaded, a write through it to an attribute,
  a containment or a one-way reference throws `StaleObjectException` rather than be lost
  (`setStaleWritePolicy(StaleWritePolicy.IGNORE)` lets it be lost silently, as EMF does; a write to a
  two-way reference cannot be told from EMF keeping the other end consistent, and is not detected; a
  write to a one-way reference was not detected up to 2.5.0), it is no longer `==` to the object
  navigation returns, and adapters
  attached to it are gone (an
  `EContentAdapter` on the resource set attaches itself to the reloaded objects). Re-navigate from a
  resident root to get the live object, or hold the objects you keep, which keeps their partitions
  resident until the scope closes:
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#hold -->
    ```java
    Book book = root.getBranches().get(0).getBooks().get(0);
    try (DefaultEvictionManager.Hold held = manager.hold(book)) { // its partition stays resident
        readEveryBranch(root);   // … loads that evict other partitions …
        book.setTitle("Second edition"); // book is still the live object, not a stale proxy
    }
    ```
  Holds are counted pins: each scope releases only its own, and closing one never unpins what you
  pinned. Held partitions count against the budget, as pins do. A hold does not stop a partition from
  being deleted, merged into another or refreshed from the store.
- **Floors / quotas** — with `FairEvictionManager` floors are additive (`groups × floor`); bound
  them. With `WeightedEvictionManager` quotas are *shares of the budget*, so they are
  self-bounding — prefer it for a hard-cap deployment (§3).
- **Changed partitions leave memory only between operations** (since 2.0). Eviction never writes a
  partition on its own: the only pass that evicts a changed partition is the one that ends an operation,
  and under `SAVE_THEN_EVICT` (the default) it first evicts unchanged partitions and, only if that is not
  enough, runs the manager's `save()` and then evicts. Every other pass, such as the one a load runs,
  evicts unchanged partitions only. Operations are `manager.operation()` scopes;
  `accessStrategy().write(...)` under plain access runs its action as one, under EMF Transaction each
  command, undo and redo through Tessera's command stack is one, and so are `save()`, splits and
  merges. Inside an operation, eviction keeps the partitions you change loaded and evicts the ones you
  only read, so a change is never saved half way through, while a walk stays bounded. Resident load can
  exceed the budget by the partitions the operation changed, which an operation that changes them has
  to hold anyway.
- **Edits outside any operation stay loaded until a save** (since 2.0; before, a load's pass saved and
  evicted them, one partition at a time). Bracket edits that touch many partitions, or `save()` at your
  own transaction boundaries, or the resident set grows past budget by the partitions they changed.
  [Batch jobs](batch-jobs.md) shows an import and a transformation sized this way.
- **Dirty policy** — `SAVE_THEN_EVICT` (the default) saves the model between operations when it must.
  `REFUSE_DIRTY` never evicts a changed partition, so a burst of edits holds memory above budget until
  you save. `FORCE` discards unsaved changes between operations, but never a partition made since the
  last save (a split, or a new fragment root's). Such a partition has no stored copy, so discarding it
  would lose it and leave its parent's reference to it dangling; it stays loaded until the save. For the
  same reason, unloading or refreshing one throws.
- **What a reader is in the middle of is spared** — the eviction pass that follows a load never
  evicts:
    - the partition just loaded, so a reader is never handed an empty proxy, even when pins fill the
      budget;
    - the partitions that contain it, which a reader navigating down from a parent is still iterating;
    - what a walk has resolved but not yet received. EMF's content iterators (`eContents()`,
      `eAllContents()`, a resolving `EcoreUtil.getAllContents`) resolve one element ahead at every level
      of the tree, so the pass also spares the partition loaded just before, and the last one loaded at
      each level of partition nesting.

    Without this, a walk would carry on through an evicted tree, reading proxies with their last-loaded
    values. Resident load can exceed the budget by these partitions until the next pass: the one just
    loaded, the one before it, and one per level of nesting (§1.6). Code that keeps its own references
    across loads, beyond what an iterator holds, must pin what it holds.

### 1.6 Cap per-partition size for a true guarantee

Eviction is **reactive** (evict-after-load): a partition must be admitted before anything can be
evicted, so peak resident load is `budget + partitions admitted since the last eviction pass`.
To collapse that overshoot to a single partition:

- Keep the low-water mark at least one max-partition below the budget, so there is always room
  for the next admission.
- **Bound each partition's size** so no single partition can blow the headroom. This is what the
  granularity controller is for (§2, §14): split any partition whose footprint grows past a
  ceiling. Without a per-partition ceiling, one oversized partition can exceed the budget by
  itself and no eviction can help.

**Net:** weighted (self-bounding) byte-budget = `Xmx × ~0.55`, a calibrated heap estimator,
`SAVE_THEN_EVICT`, disciplined pinning, a granularity byte-ceiling, and auto-eviction on load.
Resident footprint then stays at `budget + one in-flight partition ≤ Xmx` — the strongest bound
possible when a partition is the smallest loadable unit.

> **Note on initial partitioning.** `partition(monolith)` migrates a model that is *already in
> memory*, so that one-time operation peaks at roughly the monolith's size regardless of the
> budget. The cap governs the ongoing, lazily-loaded resident set across many models.


### 1.7 Run whole-model passes in a suspension scope

Some passes need the whole model resident at once, and no budget short of the whole model can serve
them. EMF's `Diagnostician` resolves every cross-reference and then checks the target, so under a
budget the next resolution can evict the previous target first, and validation reports an
unresolved proxy that is not. Exporting or copying the model, and `EcoreUtil.resolveAll`, are
others. Run such a pass with eviction suspended:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#whole-model-pass -->
```java
Diagnostic diagnostic;
try (DefaultEvictionManager.Suspension whole = eviction.suspend()) { // no eviction until closed
    EcoreUtil.resolveAll(root);  // the default Diagnostician walks without resolving
    diagnostic = Diagnostician.INSTANCE.validate(root);
}                                // closing it evicts back within the budget
```

While the scope is open, every partition the pass loads stays resident, so memory grows to the whole
model: the model must fit in the heap. Closing the scope runs an eviction pass, which brings resident
load back within the budget. The scope applies to the eviction manager, and so to every thread using
it; scopes nest, and eviction resumes when the last one closes.

`resolveAll` comes first because EMF's default `Diagnostician` walks the model without resolving
proxies while its own checks resolve them. On a model whose partitions are not all loaded it fails,
with or without Tessera: it reports each containment proxy it has not resolved as unresolved, and
where a check has just replaced one, it throws. It is reported to EMF as
[eclipse-emf/org.eclipse.emf#126](https://github.com/eclipse-emf/org.eclipse.emf/issues/126).

**For validation, call `manager.validate(root)` instead.** It validates with a
`ResolvingDiagnostician`, which walks the model as EMF's default mode does but resolves as it goes,
so it needs no `resolveAll` first; and it runs the pass as one operation, with eviction suspended,
as above. It returns the diagnostic `Diagnostician.validate` would on the same model held in one
resource. To validate with your own validator registry or checks, pass a `ResolvingDiagnostician`, or
a subclass of one: `manager.validate(root, diagnostician)`. `ResolvingDiagnostician` works on plain
EMF too, on any model whose containment crosses resources.

### 1.8 Walk the model with `manager.walk`

A pass that only needs each object once, in turn, does not need the whole model resident. Walk it with
`manager.walk(root)`, which visits what `root.eAllContents()` visits, in the same order, and keeps
loaded only the partitions it is inside
([ADR 0014](adr/0014-a-walk-that-evicts-behind-itself.md)):

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#bounded-walk -->
```java
int objects = 0;
try (PartitionWalk walk = manager.walk(root)) {
    while (walk.hasNext()) {
        EObject object = walk.next(); // loaded when the walk reaches it, let go when it leaves
        objects++;
    }
}
```

It loads a partition only when it reaches its root, holds it while it is inside it, and lets it go
when it leaves, so an eviction pass can evict it at once. Under a budget B it keeps at most B
partitions, or, where partitions nest deeper than that, the ones it is inside. `eAllContents()` works
under a budget too, but resolves one element ahead and does not say where it is, so the eviction
manager spares partitions it might still need, and keeps more loaded.

An object the walk returned stays live while the walk is inside its partition. Keep it longer with
`manager.hold(object)`. `walk.prune()` skips the contents of the object last returned, and loads none
of them. A walk that runs to its end lets go of everything; close one you leave part way, as above.

### 1.9 Bound what the sidecars keep

The eviction budget counts partitions, not Tessera's sidecars: the catalog, the reverse-reference index and the
location index. A session reads their shards as it needs them, and a save that moves objects
between partitions reads both indexes whole: about 15 MB at 10⁶ objects. The location index also builds a map
from every object to its partition when a reference is not where it was, about 93 MB at 10⁶ objects.

`manager.setSidecarMemoryBudget(bytes)` bounds what they keep between operations, by estimate. As the
outermost operation closes, and after a partition is loaded outside any operation (a walk, or EMF resolving a
proxy), if they hold more, Tessera drops those maps, then the least recently used shards
that hold none of the session's unsaved changes. What it drops is read again from the store when it is next
needed, with other sessions' writes since. The default, 16 MiB, keeps both indexes of a model of about 10⁶
objects whole. A lower budget saves heap at the cost of reading again: at 10⁶ objects, the next save that moves
objects reads each index in 75 to 110 ms. `Long.MAX_VALUE` keeps everything a session reads.
`manager.sidecarMemoryHeld()` gives the estimate now. How the shards work, what they cost at each partition size,
and how to size this budget: [Sidecar shards](sidecars.md).

---

## 2. Choosing partition granularity

Granularity is the primary performance and memory lever (§4, §12).

- **Designate boundaries** by marking containment references as fragmenting — by annotation
  (`@partition fragments=true`, `PartitioningAnnotations`) or programmatically:
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#boundaries -->
    ```java
    manager.setStrategy(PartitioningStrategy.newBuilder()
            .fragmentOn(pkg.getLibrary_Branches())
            .fragmentOn(pkg.getLibrary_Books())
            .build());
    ```
- **Generated models must enable cross-document containment.** A fragmenting containment holds its
  child in a separate file, so its list must support EMF *cross-document containment*. Dynamic
  models (loaded from `.ecore`) do this automatically. **Generated** models only do if the genmodel
  sets `containmentProxies="true"` — otherwise EMF emits non-resolving lists that detach the child
  on move. Fragmenting such a feature would silently drop the parent→child link, so the manager
  **fails fast** (naming the feature and this fix) instead. See the [tutorial](tutorial.md).
- **Coarser (larger) partitions** — fewer boundary crossings (a cross-partition resolve is
  ~10⁴–10⁵× a pointer hop, experiment #8), fewer files, but more heap per load and less sharing.
- **Finer (smaller) partitions** — smaller working set and eviction granularity, but more
  cross-partition references and reload churn (experiment #6 shows diminishing returns as the
  budget rises), and more sidecar lookups: each load reads two shards that grow with the model
  ([Sidecar shards](sidecars.md)).
- **Rule of thumb:** put objects that are *accessed together* in the same partition (large
  domain aggregates), and split along boundaries that are *navigated across but rarely together*.
- **Runtime adaptivity (§14):** the `GranularityController` can split a hot partition that grew
  too large or merge a small cold one. Enable it with hysteresis so it does not thrash, and give
  it a byte ceiling that agrees with the eviction headroom (§1.6). See §2.1 for live, incremental
  changes and §2.2 for an offline whole-model re-cut.

### 2.1 Runtime repartitioning of a live model

The partitioning scheme can be adjusted **while the model is loaded and serving requests**, but only
*incrementally* — one partition at a time (split or merge). Re-cutting the whole model at a different
granularity is a different, **offline** operation covered in
[§2.2](#22-re-cutting-the-whole-model-offline); know which one you need.

**Supported live — incremental split / merge (§14).** These change the scheme at the margin and
are safe to run against a live model:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/AdvancedLibraryTutorial.java#split-merge -->
```java
Book hotBook = system.getBranches().get(0).getBooks().get(0);
Writer authorBefore = hotBook.getAuthor();

Partition promoted = manager.promoteToPartition(hotBook);   // SPLIT: +1 partition, saved

manager.inlinePartition(promoted);                          // MERGE: −1 partition, saved

// The book's cross-partition author still resolves to the same live writer after both moves.
boolean consistent = hotBook.getAuthor() == authorBefore && !hotBook.getAuthor().eIsProxy();
```

or drive them from live metrics via the controller (`observe` → `evaluate` → `apply`):

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#controller -->
```java
DefaultGranularityController g = new DefaultGranularityController(manager);
g.setSplitThreshold(2 * 1024 * 1024);   // bytes; split above this…
g.setMergeThreshold(64 * 1024);         // …merge below this (dead band prevents thrash)
g.setCohesionCeiling(0.6);              // only split a *separable* partition (§14.4)
g.setCooldownTicks(3);                  // per-partition anti-thrash cooldown
g.setEnabled(true);
// then, per metrics tick:
g.observe(p, metrics);
RepartitionAction action = g.evaluate(p);   // SPLIT, MERGE or NONE
g.apply(p, action);
```

Why this is safe on a live model:

- **Atomic against other work on the host.** Split/merge run under the manager's structural lock —
  the same lock that serializes saves and proxy-resolving loads — so no request thread observes a
  half-moved model. The lock is **coarse**: for the duration, other structural work on that manager
  blocks. Fine for occasional adjustment; not for high-frequency churn.
- **References survive.** The moved subtree keeps its stable ids (§9.3), and every referrer's proxy
  is rewritten to the new partition — **including referrers in *unloaded* partitions**, located via
  the persisted reverse-reference index. Nothing dangles, and the rest of the model stays cold.
- **Lazy loading preserved.** Only the partitions that actually reference the moved objects are
  loaded to fix their hrefs.

**Operational caveats (live split/merge):**

- **No autonomous scheduler.** The controller is *driven* — you (or a ticker you wire) must call
  `observe`/`evaluate`/`apply`. Nothing repartitions on its own.
- **`REBALANCE` is not implemented** — only `SPLIT`, `MERGE`, and `NONE`. Re-homing children to a
  *sibling* partition throws `UnsupportedOperationException`.
- **Cross-host coordination is the sharp edge.** Split/merge is coordinated only *within* one
  manager. Across hosts (the multi-host S3 model, §7.1) the store's `If-Match` CAS still prevents
  lost writes, but there is no protocol that notifies *peers* that a partition was split or merged;
  a peer holding the old layout learns of it only on its next cold load. **Run structural
  repartitioning from a single designated host** (optionally under a `lockPartition` lease, §4), and
  let peers pick up the new layout on reload.

### 2.2 Re-cutting the whole model (offline)

Changing *which containment features are boundaries* and re-cutting an already-partitioned model is
**not** a live operation. `manager.setStrategy(...)` only sets the boundaries used by the *initial*
`partition(monolith)` walk; calling it on a live model does **not** re-fragment existing partitions.
To change the global scheme, rebuild the model offline.

**Procedure.** Runnable and tested in
[`RepartitionWholeModel`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java):

1. **Load the model whole.** Attach it and resolve every partition so the entire object graph is in
   memory:
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java#load-whole -->
    ```java
    Library whole = (Library) loader.attachModel(rootId).root();
    for (var it = whole.eAllContents(); it.hasNext(); ) {
        it.next(); // touch every object → every partition loads
    }
    ```
2. **Consolidate into one document.** A deep copy collapses the cross-document containment back into
   a single tree and fixes up internal cross-references:
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java#consolidate -->
    ```java
    Library consolidated = EcoreUtil.copy(whole);
    ```
3. **Re-partition with the new strategy**, into a *fresh* location (build the new set beside the old,
   don't mutate it in place):
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java#rebuild -->
    ```java
    DefaultPartitionManager v2 = new DefaultPartitionManager(newBase);
    v2.resourceSet().getPackageRegistry().put(pkg.getNsURI(), pkg);
    v2.setStrategy(PartitioningStrategy.newBuilder()
            .fragmentOn(pkg.getLibrary_Branches())
            .fragmentOn(pkg.getLibrary_Books())     // the new, finer boundary
            .build());
    Resource rebuilt = v2.resourceSet().createResource(newBase.appendSegment("source.xmi"));
    rebuilt.getContents().add(consolidated);
    Partition newRoot = v2.partition(rebuilt);
    ```
4. **Swap.** Point the application (and peers) at `newBase`; retire the old partition set once nothing
   references it. Building beside the old set keeps the switch atomic and reversible.

Re-cutting the sample this way takes it from **5 partitions** (per branch) to **17** (per branch and
per book) with cross-partition references intact. The deep copy **regenerates ids** (a re-cut is a
new layout), so any *external* referrers-by-id must be redirected.

> **⚠️ This procedure requires the whole model to fit in memory.** Both the `EcoreUtil.copy`
> consolidation *and* `partition(monolith)` itself (which loads and walks the entire source before
> saving) are O(model-size) in memory — there is no streaming through a monolithic file, since
> `partition` would just load it back whole. Use this only when the model comfortably fits.

**Out-of-core re-cut (models larger than memory).** The whole reason to partition is to handle
models too big to hold at once, so those are exactly the models a re-cut should not have to
materialize. The design principle is that partitioning's memory floor is the **largest single
partition**, not the whole model — so a correct re-cut *streams* one aggregate at a time. When the
new boundaries **refine** the old ones (add finer cuts within existing partitions), each old
partition is re-cut independently: `promoteToPartitions` the new sub-roots within it, one call a
partition, which saves it, and let eviction shed it before the next, so peak memory ≈ the largest
single aggregate. A **coarsening** re-cut is the inverse (`inlinePartitions` per parent). This is runnable and tested in
[`RepartitionWholeModel#recutStreamingToFinerGranularity`](../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java)
— it re-cuts a model to per-book granularity under a fixed eviction budget with **peak resident
equal to the budget**, not the model size, and cross-partition references intact.

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/RepartitionWholeModel.java#streaming -->
```java
int budget = 4;                                     // peak memory ≈ this, regardless of model size
DefaultEvictionManager eviction = new DefaultEvictionManager();
eviction.setResidentBudget(budget);
manager.installEviction(eviction);

Library root = (Library) manager.attachModel(rootId).root();
for (Library branch : root.getBranches()) {        // each loads lazily, evicts as you advance
    // One split for the branch's books, saved: refs are preserved even when targets are cold, and the
    // branch is written once, not once a book. Eviction sheds it next.
    manager.promoteToPartitions(new ArrayList<>(branch.getBooks()));
}
```

> **Caveat.** An arbitrary **cross-cutting** re-layout (new aggregates drawing from many old
> partitions) needs an external-sort-style regroup that has no turnkey support yet. Refinement and
> coarsening (shown above) are bounded and supported.

---

## 3. Eviction policies

All policies build on `DefaultEvictionManager` via two composable axes (§7.3):

| Concern | Knob | Options |
|---|---|---|
| Budget unit | `setSizeEstimator` | count (default) · bytes (`EvictionEstimators.heapBytes`) |
| Dirty candidates | `setDirtyPolicy` | `SAVE_THEN_EVICT` (default) · `REFUSE_DIRTY` · `FORCE` |
| Hysteresis | `setLowWaterMark` | free down past the budget when triggered |
| Pinning | `pin` / `unpin` | never evict an in-use partition |
| Fairness across models | subclass | `DefaultEvictionManager` · `FairEvictionManager` · `WeightedEvictionManager` |

**Fair (equal floor)** — every model keeps at least *N* most-recently-used partitions, so a hot
model cannot starve a cold one:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#fair -->
```java
FairEvictionManager e = new FairEvictionManager(Partition::modelId);
e.setMinResidentPerGroup(2);
```

**Weighted (proportional quotas)** — divide the budget by a per-model weight; a busier or more
important model keeps a larger share. Quotas are shares of the budget, so they compose with a
byte-budget:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#weighted -->
```java
Map<String, Double> weight = Map.of(rootIdA, 3.0, rootIdB, 1.0);
WeightedEvictionManager e = new WeightedEvictionManager(
        Partition::modelId, g -> weight.getOrDefault(g, 1.0));
e.setSizeEstimator(EvictionEstimators.heapBytes(6.0));
e.setResidentBudget(700 * 1024 * 1024);
```

Use `Partition::modelId` as the group classifier — every partition of one model shares it.

---

## 4. Concurrency & transactions

- **Strategy-agnostic manager (§11).** The default `PlainModelAccessStrategy` has no transaction
  tax; the `emf-transaction` Maven profile swaps in `EmfTransactionModelAccessStrategy` (batched
  notifications, bulk commit). Choose per the comparison in §11–§12.
- **Undo under EMF Transaction (§11.3).** The application's edits are its commands on the editing
  domain's command stack, and `undo()` undoes them, including across saves, splits and merges:
  Tessera's own writes are never commands on that stack. Eviction would make an undo replay onto
  the dead copies an evicted partition leaves, so the stack keeps the partitions its undo history
  changed resident, up to a limit of distinct partitions (16 by default,
  `setUndoHistoryPartitionLimit`). Past the limit the oldest commands leave the history:
  `canUndo()` turns false sooner, and the undo is never silently lost. Held partitions count
  against the eviction budget, like any hold (§1.5), so keep the limit well under it.
    - Create the editing domain with `EmfTransactionModelAccessStrategy.over(resourceSet)`, or
      `newEditingDomain(resourceSet)` if the application builds the strategy itself: a domain with
      another command stack does not hold the history's partitions, and undo is unsafe once one is
      evicted.
    - Install the eviction manager before editing: holds taken earlier go to no eviction manager.
    - No eviction pass runs while a write transaction is open: an unload there would be recorded
      with the application's command and replayed by its undo. The pass waits for the next load or
      pass after the commit, so a long command that loads many partitions can exceed the budget
      until it commits.
    - **Turn undo off** with `setUndoEnabled(false)` when the application does not need it. EMF
      Transaction then records nothing, no partition is held for the history, and editing a list
      of cross-partition references no longer loads every partition they point to: with undo on,
      EMF's change recorder reads a changed list resolved, to record its old value. A command run
      without recording undo flushes the history, since nothing before it can be undone correctly
      past its changes.
- **Long reads under EMF Transaction.** EMF Transaction keeps every notification raised in a
  transaction until it closes, for its listeners. Tessera loads and unloads partitions, and its
  walk (§1.8) resolves them, in a read-only child transaction that keeps none, so a whole-model
  read stays within the eviction budget while it is open; adapters still get each notification
  as it is raised, and only the read's listeners do not hear of Tessera's loads and unloads. A
  walk with EMF's own `eAllContents()` in one read transaction still keeps, until the read
  closes, each partition it resolved: its list's resolve notification names the partition's
  root. Walk with `manager.walk`, or in shorter read transactions.
- **Per-partition locking (§10.1).** Writers on *distinct* partitions never contend
  (`concurrencyController().acquireWrite(partition)`); distinct partitions have independent
  locks.
- **Optimistic version stamps (§10.2).** `verifyAndBump` rejects a stale save with
  `ConflictException`; retry with the fresh version. Choose `ConcurrencyPolicy.PESSIMISTIC`,
  `OPTIMISTIC`, or a hybrid via `configure`.
- **Recovering from a conflict (§13.5).** On a `ConflictException`, call
  `manager.refresh(manager.partitionOf(edited))` to reload just the contended partition from the
  store — discarding the failed local edit and refreshing its compare-and-set token — then
  re-navigate from a live root, re-apply, and `save()` again. This is a single-partition operation;
  it does not re-attach the whole model. (A reload also refreshes the token, so an evicted-then-
  reloaded partition won't spuriously conflict after another host wrote it.)
- **Manager thread-safety (§10.5).** Many request threads can share one manager if each runs its
  unit of work in `manager.operation()`. Under plain access an operation is exclusive: opening one
  waits for another thread's to close, and the manager's own calls (save, split, merge, refresh,
  loads) wait for it too. Open and close it on the same thread; operations nest. Objects obtained
  in an operation are valid in it: in the next, re-navigate from a root, or keep them with
  `manager.hold(...)`. Edits outside operations, from several threads at once, are not supported,
  to distinct partitions or not: one thread's load can evict another's partition, and its save can
  serialize a partition another thread is changing. Under EMF Transaction, the editing domain
  serializes access, and operations add no lock.
- **Scale out, not just up.** The domain `EList`s reached through the model (e.g.
  `branch.getBooks()`) are ordinary EMF collections — not safe for concurrent structural mutation
  of the *same* object. Treat a manager like a database connection: single-threaded-access for a
  given object graph. Scale write throughput by adding **hosts** — each its own manager over the
  same store — and let the store's compare-and-set (§7.1) mediate cross-host writes, retrying on
  `ConflictException`. The `workload` package's `WorkloadHarness`/`WorkloadDriver` (spec §12.6) is
  a reference implementation of this multi-host model and a reliability/latency test for it.

---

## 5. Running a multi-model server

Hosting many domain models in one `ResourceSet` behind one manager (§10.5):

- **Lifecycle.** `attachModel(rootId)` brings a persisted model under management (lazily);
  `releaseModel(member)` sheds an idle model from memory but keeps its files; `deleteModel(member)`
  removes it permanently. Churn models freely — teardown reclaims every per-model structure, so
  memory returns to baseline.
- **Working-set capacity.** Resident memory tracks the *working set*, not the fleet on disk
  (experiment #9). Size the server by the working set plus headroom, not the total model count.
- **Global id uniqueness.** Partition files are addressed by fragment-root id; the manager
  rejects a duplicate id fail-fast. Use UUID xmi:ids (the default) so distinct models never
  collide.
- **Heterogeneous metamodels.** Register every `EPackage` you host and name each metamodel's
  fragmenting feature in one strategy; models of different metamodels coexist and fragment on
  their own boundaries.
- **Isolation.** One model's save, edit, or on-disk fault does not touch another's; combine with
  fair or weighted eviction (§3) so no model starves another under a shared budget.

---

## 6. Observability & tuning

`manager.statistics()` returns a **load-safe** snapshot (it never forces a load), suitable for a
hot loop, a dashboard, or an alert (§12):

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/AdvancedLibraryTutorial.java#observe -->
```java
PartitioningStatistics stats = manager.statistics();              // load-safe: forces no loads
double hitRatio = stats.cacheHitRatio();     // fraction of boundary crossings served without a reload
List<PartitionStat> splitCandidates = stats.largestPartitions(3);  // the largest partitions
String report = StatisticsReport.text(stats);                      // summary + rankings + advice
```

Watch these signals:

| Signal | Source | What it tells you |
|---|---|---|
| **cache hit ratio** | `cacheHitRatio()` | fraction of boundary crossings served without a reload — the key tuning number. Low ⇒ raise the budget or coarsen partitions. |
| resident vs. total | `residentCount` / `partitionCount` | how much of the fleet is in memory. |
| total on-disk bytes | `totalFileBytes()` | store growth over time. |
| largest / hottest | `largestPartitions` / `hottestPartitions` | split candidates (large **and** hot). |
| retained access counters | `retainedAccessCounters()` | leak probe — returns to zero once models are released/deleted. |

`StatisticsReport.advise(stats)` turns these into tuning hints (low hit ratio, oversized hot
partitions to split, tiny cold ones to merge). Hints are advisory — the administrator or the
`GranularityController` decides whether to act.

### Run-time metrics and JMX

From 2.7.0, `manager.metrics()` returns the run-time counters the study found decide granularity: loads and the time
they take, split into reading the partition and registering it (the sidecar lookups a load makes); the objects each
load brings in; calls to `manager.resolve` and how many found their partition loaded; evictions; saves; sidecar
shard reads and the lookups served from memory; and the sidecars' memory. It lists no partitions and reads no file
sizes, so unlike `statistics()` it is cheap enough to poll. The counts run from the manager's creation: subtract two snapshots
with `minus` to measure an interval.

`resolves` and its hit ratio, here and in `statistics()`, count `manager.resolve` only. Navigation that follows EMF's
own proxies into another partition is not counted there; the partitions it loads are in `loads`.

`JmxMetrics.register` exports them as a JMX bean, for JConsole, VisualVM, or an agent that forwards JMX to your
monitoring. Tessera registers nothing itself, and the bundle imports JMX optionally.

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#metrics -->
```java
try (JmxMetrics.Registration jmx = JmxMetrics.register(manager::metrics, "library")) {
    // monitoring now reads com.humanfactor.emf.partitioning:type=PartitionManager,name="library"
    PartitioningMetrics before = manager.metrics(); // counters only: cheap enough to poll
    try (PartitionWalk walk = manager.walk(root)) {
        walk.forEachRemaining(object -> { });
    }
    PartitioningMetrics during = manager.metrics().minus(before); // what the walk made Tessera do
}
```

Read them together:

| Signal | Source | What it tells you |
|---|---|---|
| **objects per load** | `meanObjectsPerLoad()` | how much each load brings in: large ⇒ partitions coarser than reads need. |
| **load time** | `meanLoadMillis()`, `loadReadNanos` / `loadRegisterNanos` | what a miss costs; registration time that rivals reading points at the sidecars. |
| **resolve hit ratio** | `resolveHitRatio()` | as `cacheHitRatio()` above, over an interval: of `manager.resolve` calls, those that loaded nothing. |
| **evictions** against **loads** | `evictions()`, `loads()` | close together ⇒ the budget is too small for the working set (thrashing). |
| **sidecar hit ratio** | `sidecarHitRatio()`, `sidecarShardReads()` | low ⇒ the sidecar memory budget is too small for the partitions in use. |

The [Tessera Workbench](workbench.md)'s bench reports these for each candidate it measures.

---

## 7. Storage backend

The store is an interface, `PartitionStore`; two backends ship. With none installed, a manager over a `file:` base
URI writes through EMF directly: in place and unconditionally.

- **Local filesystem.** `LocalFileSystemStore` (`manager.installStore(new LocalFileSystemStore())`), with
  content-hash CAS tokens; each write is a temporary file renamed into place (§13).
- **A save is crash-consistent, not isolated,** with either backend or none: it commits through a journal under
  `journal/` in the store ([ADR 0018](adr/0018-a-save-commits-through-a-journal.md)). See
  [what a save guarantees](partitions.md#3-storage). `LocalManifestCommit` and `S3ManifestCommit` implement an
  atomic multi-partition commit as standalone utilities; the save does not use them.
- **Layout.** Partitions live under `{base}/partitions/{id}.xmi`, the id written case-safely (`A` as `~a`, `~` as
  `~~`, so ids that differ only in case stay two files on Windows and macOS; spec §9.1). Three sidecars sit next to
  them, each in 256 shards stored as XMI: `xref-index-<hh>.sxmi` (unloaded-referrer index, §9.4),
  `partition-catalog-<hh>.sxmi` (`partitionId → modelId`, for re-attach, §10.5) and `location-index-<hh>.sxmi`
  (which objects each partition holds), with `sidecar-format.properties`, the marker naming their format. A store
  written by Tessera 1.x has `.properties` shards instead, each rewritten as XMI the first time a save writes it.
  From 2.5 the marker names `xmi+journal`, so a store 2.5 has saved to is refused by 2.0 to 2.3, which cannot
  recover a save's pending journal (ADR 0018).
  Back these up with the partitions.
- **Listing (2.1).** `PartitionStore.list(directory)` returns the resources directly in a directory, leaving out
  writes in progress; both backends implement it. `manager.storedPartitions()` uses it to return every partition
  stored under the base URI, loaded or not, without loading any: through the installed store, or the file system
  when there is none. A tool that must find all of a model's partitions, such as a migration that runs as they
  load, uses it instead of listing a directory itself, so it works on an object store too. A `PartitionStore`
  written before 2.1 inherits a `list` that throws `UnsupportedOperationException`; implement it to list.

### 7.1 Object store (S3)

`S3PartitionStore` backs Tessera with any S3-compatible object store (§13.7) — one object per
partition, the ETag as the version stamp, and an `If-Match` conditional write on each. The
client is dependency-free (JDK HTTP + SigV4), so no AWS SDK is pulled in. `S3ManifestCommit`,
shown below, commits several objects atomically through one manifest; the manager's save
does not use it.

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#s3-client -->
```java
S3Api s3 = new HttpS3Api(
        endpoint,                                // e.g. https://s3.us-east-1.amazonaws.com
        "my-bucket", "us-east-1",
        System.getenv("AWS_ACCESS_KEY_ID"),      // null ⇒ anonymous endpoint
        System.getenv("AWS_SECRET_ACCESS_KEY"));
PartitionStore store = new S3PartitionStore(s3);
ManifestCommit commit = new S3ManifestCommit(s3, "models/library");
commit.stage(partitionA, contentA);              // staged: not yet visible to readers
commit.stage(partitionB, contentB);
commit.commit();                                 // one If-Match PUT of the manifest publishes both
```

Back the **manager** with the store so it persists partitions to S3 through the `URIHandler`
seam (§13.3) — use an `s3://` base URI and call `installStore` before partitioning:

<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#s3-manager -->
```java
URI base = URI.createURI("s3://my-bucket/models/library");
DefaultPartitionManager manager = new DefaultPartitionManager(base);
manager.installStore(store);                     // route s3:// I/O to the store
register(manager);                               // … register packages, setStrategy …
Partition root = manager.partition(monolith);    // partitions save to and load from S3
```

Partition objects **and** the reverse-reference index / partition-catalog sidecars persist to
the store, so a fresh manager over the same `s3://` base re-attaches models and resolves across
partitions entirely from S3.

- **Endpoint** — real AWS, MinIO, or a pure-Java test server such as
  [ladon-s3-server](https://github.com/mindmill/ladon-s3-server). Use path-style addressing
  (the default); the bucket must exist.
- **Credentials** — pass access/secret keys; never put them in the URI (§13.5-6). Pass `null`
  for an anonymous test endpoint.
- **Consistency** — the backend must offer read-after-write and conditional PUT (modern S3 and
  MinIO do); without them, fall back to a coordination service for pessimistic locking (§13.5-2).
- **Cross-host writes (optimistic)** — with a store installed, the manager saves each partition
  with an `If-Match` ETag CAS, so two hosts editing the same partition can't lose an update: the
  loser's `save()` throws `ConflictException` and its partition stays dirty — reload and retry.
  Eviction's `SAVE_THEN_EVICT` saves through `save()`, so it uses the same CAS: on a conflict the
  changed partitions stay resident instead of clobbering the concurrent write, and your next `save()`
  reports it.
- **Cross-host writes (pessimistic)** — when a partition is so contended that optimistic retries
  thrash, take a fleet-exclusive lease first (§13.5-2):
    <!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/ConfigurationGuideExamples.java#lease -->
    ```java
    manager.installLockService(new ObjectStoreLeaseLockService(s3, "locks", hostId));
    try (var lease = manager.lockPartition(partitionId, Duration.ofSeconds(30), Duration.ofSeconds(5))) {
        // load, edit, save — no other host holds this partition; renew for long edits
        branch.setName("Edited under lease");
        manager.save();
    }
    ```
  The lock lives on the object store itself (conditional PUT), or use a coordination service; the
  TTL frees a crashed holder's lock.
- **Request cost** — object stores are request-priced; the `RequestCostHarness` (experiment #10)
  meters GET/PUT/HEAD per granularity. Finer partitions mean more round-trips to build and
  traverse, so favour coarser aggregates on a remote store (§2, §13.5-1).
- **Cost & latency** — object stores are request-priced and every proxy resolution can be a
  round-trip, so favour **coarser aggregates** and enable the eviction cache as a network cache
  (§1, §13.5-1).
- **Testing your integration** — run the env-gated `S3EndpointIntegrationTest` against a live
  server: set `TESSERA_S3_ENDPOINT`, `TESSERA_S3_BUCKET` (and optional
  `TESSERA_S3_REGION`/`TESSERA_S3_ACCESS_KEY`/`TESSERA_S3_SECRET_KEY`), then
  `mvn test -Dtest=S3EndpointIntegrationTest`. It self-skips when unconfigured.

### 7.2 Other backends (§13)

KV/document stores, distributed filesystems, and RDBMS/CDO are viable per §13.4; each needs the
non-functional properties in §13.2 (atomic commit, CAS, read-after-write). Implement `S3Api` (for
an object store) or `PartitionStore` directly.

---

## Appendix: knob reference

| Knob | API | Default | Section |
|---|---|---|---|
| Fragmenting features | `PartitioningStrategy.newBuilder().fragmentOn(ref)` | — | §2 |
| Auto-eviction | `manager.installEviction(em)` | off | §1.1 |
| Budget unit / bytes | `DefaultEvictionManager.setSizeEstimator` | count | §1.2, §3 |
| Heap estimator | `EvictionEstimators.heapBytes(factor)` | factor 4.0 | §1.3 |
| Resident budget | `DefaultEvictionManager.setResidentBudget` | unbounded | §1.4 |
| Low-water mark | `DefaultEvictionManager.setLowWaterMark` | = budget | §1.4 |
| Dirty policy | `DefaultEvictionManager.setDirtyPolicy` | `SAVE_THEN_EVICT` | §1.5, §3 |
| Protect in-use roots | `DefaultEvictionManager.setProtectRoots` | on | §1.5 |
| Pinning | `EvictionManager.pin` / `unpin` | — | §1.5 |
| Sidecar memory budget | `manager.setSidecarMemoryBudget` | 16 MiB | §1.9 |
| Fair floor | `FairEvictionManager.setMinResidentPerGroup` | 0 | §3 |
| Weighted quotas | `new WeightedEvictionManager(classifier, weightOf)` | — | §3 |
| Transaction strategy | `-Pemf-transaction` / access-strategy factory | plain | §4 |
| Undo history limit | `EmfTransactionModelAccessStrategy.setUndoHistoryPartitionLimit` | 16 partitions | §4 |
| Undo on/off | `EmfTransactionModelAccessStrategy.setUndoEnabled` | on | §4 |
| Concurrency policy | `ConcurrencyController.configure` | `PESSIMISTIC` | §4 |
| Model lifecycle | `attachModel` / `releaseModel` / `deleteModel` | — | §5 |
| Statistics | `manager.statistics()` / `StatisticsReport` | — | §6 |
| Run-time metrics | `manager.metrics()` / `JmxMetrics.register` | — | §6 |
| Partition load options | `manager.resourceSet().getLoadOptions()` | ID references deferred | Integrating |
