<picture>
  <source media="(prefers-color-scheme: dark)" srcset="brand/tessera-logo-dark.svg">
  <img alt="Tessera — Large EMF models, one tile at a time." src="brand/tessera-logo-light.svg" width="400">
</picture>

# Tessera — EMF Model Partitioning Framework · Specification

**Status:** Draft · **Audience:** Framework implementers (EMF/Java) · **Date:** 2026-07-12

> **Reading guide.** §0 is a **conceptual overview for stakeholders** — the problem, the approach, and the value, in plain language. §1 onward is the **implementation design** for engineers.

---

## 0. Conceptual Overview (for Stakeholders)

### 0.1 The problem, in one picture

Today a large model lives in a **single file**. To touch any part of it, you must load **all** of it into memory. As models grow, this gets slower, uses more memory, and makes every save heavier.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    subgraph Before["Today — one monolithic file"]
        M["Entire model<br/>(must load 100% to use any 1%)"]
    end
    subgraph After["Proposed — many partitions"]
        R["Root"]
        A["Aggregate A"]
        B["Aggregate B"]
        C["Aggregate C"]
        R -.load on demand.-> A
        R -.load on demand.-> B
        R -.load on demand.-> C
    end
    Before --> After
```

### 0.2 The idea

Split one big model into many smaller, self-contained pieces called **partitions**, and load each piece **only when it is actually used**. The model still looks and behaves like one model to applications — the splitting is transparent.

We split the model along its natural **parent–child (containment) structure**. A developer simply marks *which* parent–child relationships are the "cut points." Everything else is automatic.

### 0.3 Why this scales better

| Pain today (monolithic) | With partitioning |
|---|---|
| Must load the **whole** model to read one part | Load **only** the parts you touch |
| A tiny edit re-saves the **entire** file | Re-save **only** the changed partition |
| Migrating large models can exceed memory | Process piece-by-piece within a memory budget |
| Memory grows with **total** model size | Memory is capped by an **eviction budget** — unused pieces are dropped |

### 0.4 Our hypothesis

Not all splits are equal. Cutting the model into **too many tiny pieces** adds overhead (many files, many loads); too few pieces recreates the original problem. We believe the best results come from partitions sized to **meaningful business chunks ("domain aggregates")**. The framework makes this granularity **tunable**, and we will **measure** it (§12) to find the sweet spot.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    F["Too fine<br/>(many tiny files)"] -->|overhead| BEST["Right-sized<br/>aggregates ★"]
    C["Too coarse<br/>(back to monolith)"] -->|too much per load| BEST
```

### 0.5 What we rely on (low risk)

The approach is built on **standard EMF capabilities that already exist** — partial loading, references that resolve across files, dropping unused pieces from memory, and moving objects between files. We are **assembling and governing** these mechanisms, not inventing new persistence technology. That keeps implementation risk low and compatibility high.

### 0.6 What stakeholders get

- **Bigger models become usable** — size is no longer bounded by "must fit entirely in memory."
- **Faster, cheaper edits** — small changes cost small saves.
- **Predictable memory** — a configurable budget, not open-ended growth.
- **No application rewrite** — existing EMF code keeps working; partitioning is transparent.
- **Evidence-based tuning** — a benchmark proves where the approach wins and how to size partitions.

### 0.7 How it works, end to end (non-technical)

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
flowchart LR
    D["1. Developer marks<br/>the cut points"] --> P["2. Framework splits<br/>the model into partitions"]
    P --> U["3. Apps use the model<br/>normally — pieces load<br/>on demand"]
    U --> E["4. Edits save only the<br/>changed pieces; unused<br/>pieces are dropped"]
    E --> M["5. As the model changes,<br/>partitions are kept correct<br/>automatically"]
```

*The sections below turn this concept into a concrete engineering design.*

---

## 1. Purpose & Scope

### 1.1 Problem

An EMF model persisted as a single monolithic XMI document must be fully loaded into memory to be used. Memory grows linearly with model size. This limits three things:

1. **Migration** — full instances must be held in memory, capping migratable model size.
2. **Transactional updates** — even a minor change forces re-persisting the whole model.
3. **Access** — reading any part requires loading everything.

### 1.2 Solution

Partition a large model along its **containment hierarchy** into multiple EMF `Resource`s (**partitions**), each holding a disjoint subset of the model. Partitioning is:

- **Disjoint** — no object belongs to two partitions.
- **Complete** — every object belongs to exactly one partition.

References are **intra-partition** (within one partition) or **inter-partition** (across partitions).

### 1.3 Hypothesis

Model operations scale better when resources map to **larger domain aggregates** rather than fine-grained fragments. The framework must make partition granularity tunable, and the benchmark suite (§12) must test this hypothesis.

### 1.4 In Scope

- Designating partition boundaries (§4)
- Initial partitioning of a monolithic model (§5)
- Maintaining partitioning under modification (§6)
- Loading, lazy-loading, proxy resolution, and eviction (§7)
- Cross-partition querying (§8)
- Persistence layout (§9)
- Concurrency across threads/processes (§10)
- Pluggable transaction support — plain EMF vs. EMF Transaction, comparable head-to-head (§11)
- Benchmarking, including the comparative evaluation of both transaction strategies (§12)
- Pluggable persistence — local filesystem and remote/distributed store backends (§13)
- Adaptive granularity — optional runtime split/merge of partitions as the model evolves (§14)

### 1.5 Assumptions (EMF given)

Standard Eclipse EMF runtime. The framework may rely on: `Resource` / `ResourceSet`, `XMIResource`, proxy resolution via `eProxyURI`, **proxy-resolving containment references**, `EContentAdapter` notifications (plain path) or EMF Transaction `ResourceSetListener` batched notifications (transaction path, §11), inter-resource references through proxies, and the `URIConverter` / `URIHandler` seam for pluggable byte provisioning.

---

## 2. Definitions

| Term | Meaning |
|---|---|
| **Partition** | An EMF `Resource` holding a disjoint, complete subset of the model. |
| **Fragmenting feature** | A containment `EReference` designated to break the containment tree into a new partition. |
| **Fragment root** | An object whose *container edge* is a fragmenting reference; it becomes the root of a new partition. |
| **Intra-partition reference** | Reference whose source and target are in the same partition. |
| **Inter-partition reference** | Reference crossing a partition boundary; realized as an EMF proxy. |
| **Partitioning strategy** | The algorithm set that creates and maintains partitioning. |
| **Catalog-free** | Partition membership is derivable from self-describing proxy URIs — no separate index. |

**Trivial strategies:** *no partitioning* (whole model = one partition) and *total partitioning* (each object = its own partition). The framework's configurable strategy lies between these.

---

## 3. Architecture Overview

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph TB
    subgraph App["Application Layer"]
        API["Partitioning API"]
    end
    subgraph FW["Partitioning Framework"]
        PM["PartitionManager"]
        PS["PartitioningStrategy"]
        MC["Maintenance Core<br/>(delta stream)"]
        MAS["«SPI» ModelAccessStrategy<br/>PLAIN | EMF_TRANSACTION"]
        EV["EvictionManager<br/>(LRU)"]
        LK["ConcurrencyController<br/>(locks + versions)"]
        UR["URI Resolver<br/>(self-describing)"]
    end
    subgraph EMF["EMF Runtime"]
        RS["ResourceSet"]
        RES["XMIResource(s)"]
        PX["Proxy Resolution"]
    end
    subgraph Store["Persistence"]
        FS[("Pluggable store:<br/>local FS / remote")]
    end

    API --> PM
    PM --> PS
    PM --> MC
    PM --> MAS
    PM --> EV
    PM --> LK
    PM --> UR
    MAS -->|change source + commit boundary| MC
    PS --> RS
    MAS --> RS
    EV --> RS
    RS --> RES
    RES --> PX
    UR --> PX
    RES <--> FS
    LK <--> FS
```

**Responsibilities**

- **PartitionManager** — façade; owns the `ResourceSet`, coordinates all components.
- **PartitioningStrategy** — decides where boundaries fall (from designation, §4).
- **Maintenance Core** — consumes a normalized delta stream and incrementally recomputes partitioning; strategy-neutral (§6).
- **ModelAccessStrategy** — pluggable transaction support; supplies the change source (eager `EContentAdapter` vs. batched transaction listeners) and the commit boundary (§11).
- **EvictionManager** — LRU unloading to cap memory (§7.3).
- **ConcurrencyController** — per-partition locks + version stamps (§10).
- **URI Resolver** — builds/parses self-describing proxy URIs (§9.2).

---

## 4. Designating Partition Boundaries

A containment `EReference` becomes a **fragmenting feature** through **either** mechanism (both supported):

### 4.1 (a) Ecore EAnnotation — declarative

Mark the reference in the metamodel:

```
EAnnotation source = "http://humanfactor.com/emf/partitioning"
  key   = "fragments"
  value = "true"
```

Optional keys:

- `strategy` — named strategy override for this feature.
- `granularity` — hint (e.g., `aggregate`, `object`) for tuning.

### 4.2 (c) Programmatic API — runtime

```
PartitioningStrategy strategy = PartitioningStrategy.builder()
    .fragmentOn(Pkg.Literals.LIBRARY__BRANCHES)   // an EReference
    .fragmentOn(Pkg.Literals.BRANCH__CATALOG)
    .build();
partitionManager.setStrategy(strategy);
```

### 4.3 Rules

- **Only containment references** may be designated fragmenting. Cross-references are never fragmenting; they may *become* inter-partition proxies but do not define partitions.
- Annotation-based and API-based designations **union** together. The API may also *suppress* an annotated feature.
- A fragment root and everything reachable through **non-fragmenting** containment forms one partition, until the next fragmenting edge.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph TD
    L["Library (root)"] -->|branches ⬥frag| B1["Branch A"]
    L -->|branches ⬥frag| B2["Branch B"]
    B1 -->|shelves| S1["Shelf"]
    S1 -->|books| BK1["Book"]
    B1 -->|catalog ⬥frag| C1["Catalog A"]

    classDef frag fill:#ffe0b2,stroke:#e65100;
    class B1,B2,C1 frag;
```

*Partitions:* `{Library}`, `{Branch A, Shelf, Book}`, `{Branch B, …}`, `{Catalog A, …}`. The ⬥frag edges are inter-partition containment (proxy-resolving); the plain edges are intra-partition.

---

## 5. Initial Partitioning (Migration)

Transforms a monolithic model into partitions.

### 5.1 Preconditions

- Every object that can be referenced across a partition boundary carries a **stable, globally unique ID** (§9.3). Objects lacking one are assigned a UUID during migration.

### 5.2 Algorithm (pseudo-code)

```
function partition(rootResource, strategy):
    resourceSet = rootResource.getResourceSet()
    rootPartition = newPartitionFor(rootResource.rootObject)   # partition 0
    queue = [ (rootResource.rootObject, rootPartition) ]

    while queue not empty:
        (obj, partition) = queue.pop()
        assignToPartition(obj, partition)                      # membership
        for each containmentRef in obj.eClass.containments:
            for each child in obj.get(containmentRef):
                if strategy.isFragmenting(containmentRef):
                    childPartition = newPartitionFor(child)    # new file
                    queue.push( (child, childPartition) )
                else:
                    queue.push( (child, partition) )           # same file

    rewriteCrossReferencesAsProxies(resourceSet)               # §9.2
    for each partition: partition.resource.save()
```

- `newPartitionFor(obj)` creates an `XMIResource` whose URI is derived from `obj`'s ID (§9.1) and moves `obj` into it. Because the container edge is proxy-resolving containment, moving the child does **not** detach it from its parent.
    - This requires the fragmenting containment's list to support **cross-document containment**. Dynamic models (loaded from `.ecore`) always do. **Generated** models only do when the genmodel sets `containmentProxies="true"` (EMF then emits the `.Resolving` list variant); without it the list is non-resolving and the move detaches the child, silently dropping the parent→child link. The implementation therefore **verifies the link survives each fragmenting move and fails fast** — naming the feature and the `containmentProxies` fix — rather than producing an unnavigable model. See [tutorial](tutorial.md) §0.
    - A containment whose values a **feature map** holds can't be fragmented on either: EMF doesn't set an object's container when it resolves it from another resource through a feature map. `setStrategy` and `promoteToPartition` refuse it, and granularity control passes over it.
- Inter-partition **cross-references** are left as proxies pointing at the target's partition URI + fragment.
    - The save writes them without resolving, in feature maps too, where EMF's own save would resolve each entry and so load every partition a feature map links to.

### 5.3 Complexity

Single pass over the containment tree: **O(N)** objects, **O(E)** references. Peak memory during migration is bounded by streaming save + eviction (§7.3); the framework should save-and-evict completed partitions to keep migration below the full-model footprint.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
flowchart LR
    A[Load monolithic XMI] --> B[Assign stable IDs<br/>where missing]
    B --> C[Walk containment tree]
    C --> D{Fragmenting<br/>edge?}
    D -- yes --> E[New partition file]
    D -- no --> F[Same partition]
    E --> G[Rewrite cross-refs<br/>as proxies]
    F --> G
    G --> H[Save + evict<br/>completed partitions]
```

---

## 6. Maintenance Under Modification

Partitioning is **recomputed as the model is modified** and **enforced at the commit boundary**. The maintenance logic is **strategy-neutral**; the active `ModelAccessStrategy` (§11) supplies the *change source* and defines the *commit boundary*. This section specifies the behavior and invariants — not a single mechanism.

### 6.1 Mechanism — core + pluggable change source

Maintenance splits into a strategy-neutral **core** and a strategy-supplied **change source** (§11.2):

- **Maintenance core** — consumes a **normalized delta stream** and incrementally recomputes membership for the **affected subtree only**, never the whole model. Identical under both strategies; it never references `EContentAdapter` directly.
- **Change source** — provided by the `ModelAccessStrategy`:

| Strategy | Change source | Delivery |
|---|---|---|
| **`PlainEmfStrategy`** | an `EContentAdapter` on the `ResourceSet` | **eager**, one delta per `Notification` |
| **`EmfTransactionStrategy`** | a pre-commit trigger (`transactionAboutToCommit`) for in-transaction fixups + a post-commit `ResourceSetListener` (`resourceSetChanged`) | **batched**, one deduped delta set per transaction |

Both feed the same core, so both produce identical partitioning (verified by the equivalence cross-check, §11.4).

The plain `EContentAdapter` adapts **on resolve**, not eagerly: it attaches only to already-loaded objects and adapts each partition as it is actually resolved (via EMF's `RESOLVE` notification). So attaching the change source — e.g. re-attaching a model with `attachModel` to observe its edits — loads only the root and preserves lazy loading (§7); an object cannot be edited without first resolving, and thereby adapting, its partition, so no delta is missed.

**The change source observes genuine user edits only — never framework churn.** EMF fires `ADD`/`SET`/`REMOVE` notifications not just for edits but whenever the framework itself mutates the object graph: an XMI loader deserializing a partition reconstructs its whole containment tree and cross-references, eviction unloads a resource, and a structural re-partition (`promoteToPartition`/`inlinePartition`, §14) moves a subtree between resources. Feeding these back into maintenance is wrong twice over — they are not user intent, and re-partitioning moves are *already* partitioning, so reconciling them is circular. Under an eviction budget (§7.3) the harm compounds: every lazy reload re-emits its whole tree, and reconciliation never converges (an observed runaway whole-model scan). The change source therefore suppresses two classes of notification:

- **(De)serialization** — notifications whose notifier belongs to a resource that is not yet `isLoaded()` are dropped; a real edit always lands on a fully-loaded resource.
- **Framework-initiated moves** — the manager brackets its own load, eviction, and `promoteToPartition`/`inlinePartition` operations with `suspend()`/`resume()` on the change source (a nesting-safe counter), so no delta is emitted for the duration. Both change sources (plain and transaction, §11.2) honor the bracket.

Correspondingly, the manager's own membership scans (`referencesAny`, inter-partition target discovery) traverse **without resolving proxies** — inspecting only each resource's already-loaded objects — so observing or saving a partitioned model never forces its neighbors to load; unloaded referrers are reached through the reverse-reference index (§9.4), not by walking into them.

### 6.2 Events → actions

Mechanism-neutral: each row is a **delta** the core reacts to, whether delivered eagerly (plain) or batched (transaction).

| Delta | Condition | Action |
|---|---|---|
| `ADD` to containment | target feature is fragmenting | Create/attach child as new fragment root; new partition (lazily materialized at enforcement). |
| `ADD` to containment | feature not fragmenting | Child joins container's partition. |
| `REMOVE` from containment | child was fragment root | Mark orphaned partition for deletion at enforcement. |
| `MOVE` across containers | crosses partition boundary | Re-home object; update inter-partition proxies. |
| `SET`/`UNSET` on cross-reference | source & target differ in partition | Convert to inter-partition proxy (or back to intra). |
| Reparent under fragmenting edge | — | Split subtree into new partition. |

### 6.3 Two-phase timing

Maintenance has two phases under **either** strategy — **(1) recompute** membership, **(2) enforce** at the commit boundary. The strategies differ only in *when* phase 1 fires and *what* the boundary is:

| Aspect | `PlainEmfStrategy` | `EmfTransactionStrategy` |
|---|---|---|
| **Recompute (phase 1)** | eager, per notification | batched, post-commit listener (+ pre-commit trigger for in-tx fixups) |
| **Commit boundary** | explicit `save()` / `commit()` | write-transaction commit |
| **Enforcement (phase 2)** | at `save()` | at transaction commit |

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
sequenceDiagram
    participant App
    participant CS as ChangeSource<br/>(strategy-supplied)
    participant Core as Maintenance Core
    participant PM as PartitionManager
    participant Res as Resources

    App->>CS: eObject change(s)
    Note over CS: plain: eager per notification<br/>transaction: batched at commit
    CS->>Core: normalized delta stream
    Core->>Core: incremental recompute of<br/>affected subtree membership
    App->>PM: commit boundary<br/>(save() / tx commit)
    PM->>PM: reconcile deltas
    PM->>Res: create/delete/rewrite partition files
    PM->>Res: persist only dirty partitions (Layer-2 atomic)
```

- **Recompute phase:** keep the partition membership map consistent for the touched subtree. In transaction mode the model may be transiently inconsistent *within* a transaction — fine, since nothing persists before the boundary and invariants need only hold at commit (§6.4).
- **Enforcement phase:** materialize new partition files, delete orphaned ones, rewrite affected proxies, and persist **only dirty partitions** via the Layer-2 atomic multi-file commit (§13.5).

> **Implementation note (2026-12-17).** The Layer-2 commit is implemented as a save journal, not a manifest: the save stages every write, commits with one journal file listing them, then applies them in place, and an open finishes a committed journal left by a save that stopped. A save is crash-consistent but not isolated: a reader on another host can see a save half applied. See [ADR 0018](adr/0018-a-save-commits-through-a-journal.md) and [what a save guarantees](partitions.md#3-storage).

### 6.4 Invariants (must always hold at commit)

1. **Disjoint** — each object in exactly one partition.
2. **Complete** — no object without a partition.
3. **Proxy fidelity** — every inter-partition reference is a resolvable proxy; every intra-partition reference is direct.
4. **Boundary correctness** — partition boundaries fall exactly on a fragmenting edge **or a dynamic per-instance root** (§14). Boundary set = `designated features ∪ dynamic roots`; an inter-partition proxy on a non-fragmenting containment edge that corresponds to a persisted dynamic root is legitimate, not an error to reconcile away.
5. **ID stability** — a cross-referenceable object keeps its ID across moves and reloads.

---

## 7. Loading, Proxies & Eviction

### 7.1 Lazy loading

Partitions are `XMIResource`s in one shared `ResourceSet`. Navigating an inter-partition reference (containment or cross-ref) triggers EMF proxy resolution, which loads the target partition on demand. Unaccessed partitions stay as lightweight proxies.

### 7.2 Proxy resolution

- **Inter-partition containment** — relies on EMF **proxy-resolving containment references**: the parent holds a proxy child; accessing it loads the child's partition; the parent-child link is preserved without eviction from the parent's resource.
- **Inter-partition cross-references** — standard EMF proxy resolution (`eProxyURI` → `ResourceSet.getEObject(uri, true)`).

### 7.3 Eviction (LRU)

The `EvictionManager` caps resident memory by unloading least-recently-used partitions, replacing their objects with proxies.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
stateDiagram-v2
    [*] --> Proxy
    Proxy --> Loaded: access (resolve)
    Loaded --> Loaded: touch (update LRU)
    Loaded --> Evicting: LRU pressure
    Evicting --> Saved: dirty? save first
    Evicting --> Proxy: clean? unload
    Saved --> Proxy: unload
```

- **Dirty-partition eviction is configurable**: `SAVE_THEN_EVICT` (default), `REFUSE_DIRTY`, or `FORCE` — chosen via policy.
- **Only the pass that ends an operation evicts a changed partition** (since 2.0). Every other pass, such as the one a load runs, evicts unchanged partitions only, so eviction never writes a partition on its own, mid-edit. Under `SAVE_THEN_EVICT`, the pass at the end of an operation evicts unchanged partitions first and, if that is not enough, runs the manager's whole `save()` (maintenance first, then each changed partition, with the store's CAS) before evicting. Operations: `operation()` scopes, plain access's `write`, EMF Transaction's commands, undos and redos, and the manager's own save, split and merge.
- A resident-partition budget (count or estimated bytes) drives eviction.
- Eviction must not break in-flight resolution; evicting a partition with live references only replaces contents with proxies, so later access re-resolves.
- **An evicted partition is not kept in memory by its parent or by the manager.** EMF's unload turns a resource's objects into proxies *in place*, contents and all, so whatever still points at the root (its parent's containment list, the manager's partition record) would keep the whole unloaded tree alive, and evicting partitions under a resident root would free nothing. On unload, a managed partition therefore puts a fresh, empty proxy with the same URI in its root's place in the parent's list (a set, invisible to maintenance and to modification tracking) and in its record. The old tree keeps its contents, so code still walking it down (a traversal that triggered the eviction) carries on, and it becomes garbage when that code lets go. But each of its objects lets go of its container: what a *loaded* partition still references across the boundary (a non-containment reference into the evicted partition, such as a writer in the root holding books from every branch) stays reachable as a dead proxy with what it contains, and no more. Before this, such a proxy kept the whole evicted tree alive through its container chain, one dead copy for every load of the partition (fixed after 2.1.0).
- **`Partition.root()` follows the resource**: while loaded, the object actually in the resource, so after an evict-and-reload it is the reloaded root (and the manager's root index is re-keyed to it); while unloaded, the proxy that stands for it, the same one its parent's list holds. Resolving it through that list puts the reloaded root back in place, with its container.
- **An unloaded partition is never dirty.** Unloading a modification-tracking resource removes its contents, which marks it modified; that is not an unsaved edit, and saving it would overwrite the partition's file with an empty model. So `isDirty()` is false for an unloaded partition, eviction skips a partition that is already unloaded (one a caller unloaded with `resource().unload()`, say) and never saves it, and `save()` skips unloaded partitions (§6.3).
- **Transaction-aware pinning** — under `EmfTransactionStrategy` (§11), a partition **pinned by an active transaction** must not be evicted; run eviction outside active write transactions (or as an unprotected transaction). Under `PlainEmfStrategy`, the `ConcurrencyController` provides the equivalent guard (§10.4).

Pseudo-policy:

```
function onMemoryPressure():
    while resident > budget:
        p = lru.evictCandidate()        # skips pinned, held and changed partitions
        if p == null: break
        unload(p)
    if betweenOperations and resident > budget:   # only the pass that ends an operation
        switch dirtyPolicy:
            SAVE_THEN_EVICT: manager.save(); evict unchanged as above
            REFUSE_DIRTY:    nothing
            FORCE:           unload changed, stored partitions   # discards unsaved changes
```

**Fairness across models (§10.5).** When many models share one budget, a plain global LRU can evict a cold model to zero residency because its partitions sit at the LRU head. `FairEvictionManager` groups partitions by model (via a classifier — typically the model's root-partition id) and protects each group's *N* most-recently-used partitions (`minResidentPerGroup`), so every model keeps a resident floor while a hot model still yields its coldest partitions first. Floors take priority over the soft budget; size the budget for at least `groups × floor`.

The manager exposes **two independent, composable policy axes**:

- **Budget unit** — `sizeOf(partition)` decides how much each partition draws from the budget. By default each counts as `1` (a partition-*count* budget); supply a byte estimate (`setSizeEstimator`, e.g. `EvictionEstimators.heapBytes(factor)`) for a **byte-budget**, and the budget value is then read as bytes. Eviction unloads until the summed resident size is within budget.
- **Protection** — the `isProtected(partition)` hook holds partitions resident regardless of LRU order. `FairEvictionManager` gives every model an equal floor; **`WeightedEvictionManager`** divides the budget by a per-model **weight** (`quota = budget × weight ÷ Σ weight` over the resident models), so a more-important or busier model keeps a larger share and a low-weight one yields first. Because quotas accumulate through `sizeOf`, weighting composes with either budget unit — weighted byte-shares included.
- **In-use root protection (default on)** — a model's *root* partition (the one whose id is its model id) is the navigation hub and holds the child proxies, so evicting it under a live traversal causes reload churn. The default holds it resident **while the model is in use** — i.e. while any other partition of the same model is resident — so forgetting to `pin` the root is not a silent performance cliff. It is deliberately scoped to in-use models: a fully idle model (only its root resident) keeps its root evictable, so this does not pin an entire fleet's roots resident (§10.5) — resident memory still tracks the working set. Opt out with `setProtectRoots(false)` for pure LRU.

**Automatic enforcement.** `PartitionManager.installEviction` wires the eviction manager into the load path: every partition that is materialized, loaded, or resolved is accounted against the budget, and eviction runs at each admission — no manual `onMemoryPressure` call. A **low-water mark** adds hysteresis (trigger at the budget, free down to the low-water mark). Eviction is reactive, so peak resident load is the budget plus the partitions admitted since the last pass; bounding per-partition size (§14) and keeping a low-water margin makes the budget an effective hard cap. See the **Configuration & Operations Guide** for the full recipe. (Invariant: an *unloaded* partition is never persisted — unloading marks a tracking resource modified, so `save` skips unloaded partitions to avoid overwriting a file with empty content.)

---

## 8. Cross-Partition Querying

### 8.1 Navigation

Ordinary EMF navigation (`eGet`, iterators, `EcoreUtil`) works transparently: crossing a boundary resolves the target partition. Callers need not know partition layout.

### 8.2 Whole-model traversal

`EcoreUtil.getAllContents` over the root, when containment is proxy-resolving, walks into fragments on demand. The framework provides a traversal that cooperates with eviction (§7.3) so a full scan never exceeds the memory budget.

### 8.3 Catalog-free lookup

There is **no separate index**. Proxy URIs are self-describing (§9.2): the target partition URI is computable from the referenced object's stable ID, so "which partition holds X?" is answered by constructing X's partition URI — without loading any partition.

---

## 9. Persistence Layout

### 9.1 File-per-partition

One file per partition. The partition URI/filename is derived by **either**:

- **From fragment-root ID** — `partitions/{fileName(rootId)}.xmi` (default, deterministic, catalog-free), where
  `fileName` makes the id **case-safe**: each ASCII upper-case letter is written `~` and the letter in lower case,
  and `~` as `~~` (`_OgMzA` → `_~og~mz~a`). Ids are case-sensitive and many file systems are not (Windows; macOS
  by default), and EMF's time-based UUIDs often differ only in case, so files named after the raw id could be one
  file for two partitions, the second overwriting the first. The mapping is reversible, and an id without upper
  case or `~` is its own name. A model written by Tessera 1.1.1 or earlier names its files after the raw id; the
  manager's default layout finds each such partition where it is and leaves it there, giving case-safe names
  only to new partitions ([ADR 0010](adr/0010-case-safe-partition-file-names.md)), or
- **Programmatic API** — caller supplies a `PartitionURIProvider` for custom naming/foldering.

The provider is the **write** side and is installed together with the `PartitionUriResolver` that
reads the same layout back, because a load has only an id to go on (§8.3): both halves must agree on
`id -> partition URI`, and the implementation checks that on every partition it creates rather than
letting a mismatch produce a file no load can find. Two things follow. A custom layout is a resolver
change that the provider follows — prefix-folded directories, a different extension, a remote
scheme/authority (§13) — and not an independent naming scheme. And no provider can place two
fragment roots in one resource: §9.2 names the file after the *target* root's own id, so a shared
file is not addressable, and the check refuses it.

The root partition has a well-known name (e.g., `model.root.xmi`).

### 9.2 Self-describing proxy URIs

An inter-partition proxy URI encodes everything needed to locate the target with no index:

```
<base>/partitions/<targetFragmentRootId>.xmi#<targetObjectId>
```

- `<targetFragmentRootId>` — ID of the fragment root owning the target ⇒ the file.
- `<targetObjectId>` — the target's stable ID ⇒ the fragment within the file.

Because both come from stable IDs, the URI is reconstructable and survives reloads.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    P["Proxy in Partition A"] -->|eProxyURI| U["base/partitions/branchB-uuid.xmi#book-uuid"]
    U --> F["File: branchB-uuid.xmi"]
    U --> O["Object: book-uuid"]
```

### 9.3 Stable identifiers (required)

Every object that may be referenced across a partition boundary **must** carry a stable, globally unique ID (e.g., UUID as `xmi:id`). Configured via `XMIResource.setUseUUIDs(true)` or an intrinsic ID feature — no preference. IDs are assigned at creation and preserved across moves, so proxies never dangle.

### 9.4 Move semantics

Moving an object across partitions preserves its ID; only its partition URI changes. Proxies to it are rewritten at the enforcement phase (§6.3). Since containment is proxy-resolving, re-homing does not silently detach it from a still-proxied parent.

---

## 10. Concurrency

The spec addresses concurrent access to **different partitions** by multiple threads/processes. Both models are supported and **configurable** (via policy; see §10.3).

### 10.1 (a) Per-partition locking

- File-level lock (OS advisory lock / lock-file) per partition.
- **One writer, many readers** per partition. Readers share; a writer excludes.
- Different partitions are independent — parallel writers on distinct partitions proceed freely.

### 10.2 (b) Optimistic concurrency

- Each partition file carries a **version stamp** (monotonic counter or content hash) in its header.
- On save, the framework compares the on-disk version to the version read; **mismatch ⇒ conflict**, save is rejected, caller reconciles and retries.

### 10.3 (c) Configurable / combined

Policy selects `PESSIMISTIC` (10.1), `OPTIMISTIC` (10.2), or a hybrid (locks for hot partitions, version stamps elsewhere).

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
sequenceDiagram
    participant W1 as Writer 1
    participant W2 as Writer 2
    participant P as Partition file

    W1->>P: acquire write lock (PESSIMISTIC)
    W2->>P: request write lock → blocks
    W1->>P: save (version n→n+1), release
    W2->>P: lock granted, re-read
    Note over W2: OPTIMISTIC alt: no lock<br/>save checks version and rejects on mismatch
```

### 10.4 Thread-safety within a process

**One thread at a time per manager** ([ADR 0013](adr/0013-one-thread-at-a-time.md)). A `ResourceSet` is not thread-safe, and a partitioned model is one `ResourceSet` whose partitions load and unload as any thread navigates. So under the plain strategy, a thread's unit of work runs in `manager.operation()`, which is exclusive: it takes the manager's structural lock until it closes, so another thread's operation, and the manager's own calls on other threads, wait for it. Objects a thread obtained in an operation are valid in it; in the next one it re-navigates from a root, or holds them (`manager.hold`). Under the EMF Transaction strategy (§11), the editing domain runs one transaction at a time, and operations add no lock.

Before 2.0 this section promised that content edits to distinct partitions could run in parallel. They cannot: one thread's load can unload a partition another is using, two loads race in the shared `ResourceSet`, and a save on one thread serializes a partition another is changing. The concurrent equivalence property (docs/research/proposal-thread-contract.md) showed it. The `MaintenanceCore` still records deltas under a monitor.

### 10.5 Many models in one `ResourceSet` (server embedding)

A common deployment hosts **many independent domain models in a single `ResourceSet`** behind one `PartitionManager` (a model server). Two invariants make this safe:

- **Structural serialization.** The manager holds a re-entrant *structural lock* around every operation that mutates its bookkeeping or the shared `ResourceSet` — initial partitioning, split/merge, `save`, and the registration of what loads — and, under the plain strategy, around each application operation (§10.4). Request threads share one manager by running each request in `manager.operation()`.
- **Global id uniqueness.** Because a partition file is addressed solely by its fragment-root id (§9.2), two models must never mint the same id or their files collide. The manager rejects a duplicate fragment-root id fail-fast rather than overwriting, turning a silent data-loss hazard into an immediate error.

These give **blast-radius containment**: one model's edit re-saves only its own partitions (persist-only-dirty, §6.3), a corrupt partition file fails only when that partition is touched, and one model's re-home rewrites only its own referrers (the reverse-reference index is keyed by globally-unique id, §9.4). Eviction fairness across models is provided by the eviction policies (§7.3): `FairEvictionManager` gives each model a resident floor so a hot model cannot starve a cold one, `WeightedEvictionManager` divides the budget by a per-model weight, and either composes with a count or byte budget.

**Model lifecycle.** Every partition records the id of its model's root (`modelId`), so a whole model can be operated on as a unit without loading it. A long-lived server adds and removes models continually, so two teardown primitives keep memory and the store bounded:

- **`releaseModel`** unloads a model and drops all of its in-memory bookkeeping (registry maps, per-partition access counters, resource-set handles) while leaving its files and reverse-index entries on the store — a server sheds an idle model without deleting it.
- **`deleteModel`** additionally deletes every partition file and prunes the reverse-index — permanent removal with no residue in memory or on disk.

Both reclaim per-model structure completely, so churning models to a flat baseline leaks nothing (the `retainedAccessCounters` diagnostic returns to zero).

**Re-attach.** A released or freshly-reloaded model comes back under full management the moment it is touched. A persisted `partitionId → modelId` catalog lets any partition that loads — via `attachModel`, plain proxy navigation, or a cold reload — re-register under its model without walking the tree (**register-on-load**). `attachModel` loads a model's root and returns it managed; its other partitions re-attach lazily as they are navigated, so re-attach preserves lazy loading. `deleteModel` consults the catalog, so it removes even partitions that were never re-loaded this session. Version stamps and locks are forgotten on release/delete, so re-attach starts a fresh optimistic epoch and no per-partition state leaks.

**Heterogeneous metamodels.** The models a server hosts need not share a metamodel: one manager registers many `EPackage`s and one strategy names the fragmenting feature of each, so every model fragments on its own boundary and coexists — a `Library` branch partition resident beside an `Org` department partition, each resolving to its own type. **Fleet-scale capacity** follows from lazy loading: resident memory tracks the actively-touched *working set*, not the fleet on disk (experiment #9 holds resident partitions at `2 × working set` while the fleet grows 10×), so one server backs a large fleet.

The robustness suite (`multitenant` tests) exercises isolation, namespace separation, concurrent structural access, concurrent content edits, eviction fairness (equal-floor, weighted, and byte-budget), lifecycle churn, re-attach, and metamodel heterogeneity across many models; the fleet-scale harness (§12) measures the capacity.

---

## 11. Pluggable Transaction Support & Comparative Evaluation

Whether to adopt **EMF Transaction** (`org.eclipse.emf.transaction`) is a major architectural decision. Rather than decide by argument, the framework supports **both** a plain-EMF path and an EMF-Transaction path behind one interface, so the two can be compared with hard performance, scaling, and usability tests (§12.4).

### 11.1 Why both are feasible

The two paths **share ~80% of the framework**. They diverge only at a thin seam:

| Concern | Shared across both paths? |
|---|---|
| Boundary designation, migration, proxy URIs, lazy load, eviction, **Layer-2 atomic multi-file save**, version stamps, benchmarks | ✅ shared |
| Change observation (eager vs. batched) | ❌ diverges |
| Access wrapping (direct vs. transactions) | ❌ diverges |
| Commit boundary (explicit `save()` vs. transaction commit) | ❌ diverges |
| In-process locking (per-partition vs. domain-wide) | ❌ diverges — **and is a measured variable** |

> **Note.** Persistence atomicity (Layer-2 multi-file commit: temp-write → fsync → atomic rename, gated by version stamps) is **not** an EMF-Transaction feature. It lives in the shared core, so the comparison isolates the transactional layer instead of conflating it with save mechanics.

### 11.2 The seam — `ModelAccessStrategy`

`PartitionManager` and the maintenance core depend only on an SPI. The maintenance core consumes a **normalized delta stream**, never `EContentAdapter` directly — so either feeder drives the same recompute logic.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph TB
    APP["Application / Benchmark harness<br/>(one uniform API)"]
    PM["PartitionManager + shared core<br/>(algorithm · URIs · lazy load · eviction · Layer-2 save)"]
    SPI["«SPI» ModelAccessStrategy<br/>read(...) · write(...) · onCommitBoundary · deltaStream()"]
    A["PlainEmfStrategy<br/>EContentAdapter (eager) ·<br/>per-partition locks · no-op access wrap"]
    B["EmfTransactionStrategy<br/>ResourceSetListener (batched) ·<br/>domain lock · tx access wrap"]
    APP --> PM --> SPI
    SPI --> A
    SPI --> B
```

A single config switch selects the strategy; everything else is identical:

```
accessMode = PLAIN | EMF_TRANSACTION
```

### 11.3 Strategy responsibilities

| Aspect | `PlainEmfStrategy` | `EmfTransactionStrategy` |
|---|---|---|
| ResourceSet ownership | framework-owned `ResourceSet` | `TransactionalEditingDomain`-owned |
| Change source → delta stream | `EContentAdapter`, eager per-notification | pre-commit trigger (in-tx fixups) + post-commit listener (batched delta) |
| Commit boundary | explicit `save()`/`commit()` | write-transaction commit |
| `read()` / `write()` | near-no-op pass-throughs | open read / write transactions (`OPTION_UNPROTECTED` for internal loads) |
| Invariant enforcement (§6.4) | asserted at save | pre-commit validation vetoes ⇒ rollback |
| In-process locking | per-partition locks (parallel writers on distinct partitions) | domain-wide write lock (writes serialize; reads concurrent) |
| Cross-partition atomic write | framework-coordinated | native (single transaction spans the domain) |
| Undo/redo | none (or minimal change-recorder) | native command stack |
| Partition loads, unloads and walk resolves | run as they are | in a read-only child transaction that collects no notifications, inside an application's read: EMF Transaction would otherwise keep each partition's notifications, and so the partition, until the read closes (`ModelAccessStrategy.unrecorded`) |

### 11.4 Fairness requirements (must hold for a valid comparison)

1. **No transaction tax on plain mode.** `read()`/`write()` in `PlainEmfStrategy` are near-no-op; measure wrapper overhead separately so it does not leak into every metric.
2. **Do not abstract away locking.** Domain-wide vs. per-partition locking is the dependent variable; each strategy uses its **natural** locking, not a lowest-common-denominator lock.
3. **Correctness cross-check.** Run both strategies on the same workload and **diff the resulting partition sets** — they must be byte-for-byte equivalent. This proves eager and batched maintenance converge and catches a mode that silently does less work.
4. **Undo is transactional-only.** Scope undo/redo workloads to `EmfTransactionStrategy`, or give plain mode a minimal change-recorder — do not fabricate a shared baseline that does not exist.
5. **Keep Layer-2 save shared.** It is neutral ground; both strategies persist through the same multi-file commit.

### 11.5 Feasibility verdict

**High.** Plain mode is essentially what §6 already specifies, so the marginal cost is (a) refactoring maintenance onto the normalized delta stream and (b) implementing `EmfTransactionStrategy`. The payoff is an apples-to-apples experiment that de-risks the adoption decision with data.

---

## 12. Benchmarking

Validates the hypothesis that **larger-aggregate partitions scale better**, and provides the head-to-head evaluation of the two transaction-support strategies (§11).

### 12.1 Metrics

- **Peak memory** (resident heap) as a function of model size and partition granularity.
- **Load time** (cold, to first meaningful access).
- **Save time** for a given change set.
- **Store request count & cost** (remote backends, §13) — number of backend operations and monetary cost per workload; request-priced stores shift the granularity sweet spot economically, not just for performance.

### 12.2 Workloads

| Workload | Description |
|---|---|
| **Create** | Build/migrate a model of size N into partitions. |
| **Random-access read** | Resolve K randomly chosen objects from a cold set. |
| **Small update** | Modify one object; measure save cost. |
| **Full traversal** | Visit every object once (eviction-cooperative). |
| **Growing hot aggregate** | Repeatedly grow and hammer one partition past the split threshold; measure whether adaptive granularity (§14) keeps load/memory/contention bounded vs. a static partitioning that lets the aggregate bloat. |

### 12.3 Baselines & variables

- **Baseline:** monolithic single XMI resource.
- **Comparators:** partitioned at several granularities — fine (near total partitioning) → coarse (large aggregates).
- **Independent variables:** model size N, partition granularity, eviction budget.
- **Expected result:** for small update and random-access read, partitioned ≪ monolithic in peak memory and save time; coarse aggregates beat fine fragments once per-file overhead dominates — locating the granularity **sweet spot**.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    subgraph Sweep["Granularity sweep"]
        G1[Fine<br/>many small files]
        G2[Medium]
        G3[Coarse<br/>large aggregates]
    end
    G1 -->|high per-file overhead| R[Measure:<br/>mem/load/save]
    G2 --> R
    G3 -->|fewer, bigger loads| R
    R --> S[Identify sweet spot]
```

### 12.4 Comparative evaluation — PLAIN vs. EMF_TRANSACTION

Runs the same workloads (§12.2) through the same uniform API (§11.2) under each `accessMode` to make the adoption decision empirical. Adds axes where the two strategies genuinely differ:

| Axis | What it exposes |
|---|---|
| **Write throughput under contention** | N parallel writers on *distinct* partitions — surfaces domain-lock serialization vs. per-partition parallelism |
| **Cross-partition atomic write** | one transaction touching K partitions: success latency, and abort/retry rate under optimistic mode |
| **Maintenance cost** | eager-per-change (plain) vs. batched-per-commit (transaction) recompute time |
| **Usability** | client-code burden — lines/wrapping needed for a safe read and a safe write in each mode (developer-ergonomics proxy) |
| **Correctness cross-check** | partition-set equivalence between the two strategies on identical workloads (§11.4-3) — a pass/fail gate, not a performance number |

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    W["Shared workloads<br/>(§12.2) + contention axes"] --> P["accessMode = PLAIN"]
    W --> T["accessMode = EMF_TRANSACTION"]
    P --> R["Compare:<br/>throughput · atomic-write latency ·<br/>maintenance cost · usability"]
    T --> R
    P --> X["Diff partition sets"]
    T --> X
    X --> G{"Equivalent?"}
    G -- no --> FAIL["Correctness bug — gate"]
    G -- yes --> R
    R --> D["Adoption decision (data-backed)"]
```

### 12.5 Reporting

Tabulate each metric × workload × configuration; plot peak-memory and save-time vs. granularity to show the sweet spot and the crossover point where partitioning beats the monolith. Report the PLAIN-vs-EMF_TRANSACTION axes (§12.4) side by side, with the partition-set equivalence result stated as a hard gate before any performance comparison is trusted.

### 12.6 Realistic test data & workload harness

The abstract metrics above need a **realistic, large model** and a **realistic workload** to exercise. Rather than a synthetic toy metamodel, the harness uses the canonical EMF **extended-library** domain — libraries, branches, writers, books, borrowers, and loans — which has exactly the properties the framework targets: a deep containment hierarchy to fragment on (`Library → branches → …`, plus recursive sub-branches), and *many* cross-cutting non-containment references (`Book.author`, `Loan.item`/`borrower`, the `author ↔ books` opposite) that become the **cross-partition references** whose lazy resolution and consistency are the whole point.

- **Metamodel (`ExtendedLibraryMetamodel`).** The metamodel ships as `extlibrary.ecore` on the classpath and is loaded **dynamically** (no code generation), keeping the framework metamodel-agnostic. It fragments on `Library.branches`, so each branch (and its books/loans/borrowers) is one partition.
- **Data generator (`LibraryDataGenerator`).** Synthesizes a model at any `scaleFactor` from a **seed** (fully deterministic — same seed ⇒ structurally identical model, so runs are reproducible and diffable). Access is deliberately **skewed** by a power-law (a few hot writers/books) so caching, eviction, and fairness behave as they would in production, and a tunable `crossPartitionProbability` controls how often a book's author or a loan's item lives in a *different* branch — dialing the cross-partition reference density that stresses boundary resolution.
- **Workload driver (`WorkloadDriver`).** Runs a weighted, realistic op-mix (§12.2 made concrete): `POINT_READ`, `BROWSE`, cross-partition `TRAVERSE`, `QUERY`, and the `CHECKOUT`/`RETURN`/`RECATALOG` writes — from many worker threads across one or more **hosts** (managers) sharing a store, reporting per-operation **latency percentiles** (p50/p95/p99), throughput, and cross-host conflicts, with writes retried on `ConflictException`. A single manager wraps one EMF `ResourceSet` — a single-threaded-access resource, like a database connection — so threads sharing a host serialize on it; **scalability comes from adding hosts**, each with its own manager coordinating through the store's compare-and-set (§13). This is the open-loop, multi-host contention model the distributed backend is designed for.
- **Correctness oracle (`LibraryVerifier`).** Turns the harness from a stopwatch into a **reliability** test: after (or during) a run it walks every branch and asserts the invariants that partitioning and concurrent editing must preserve — no dangling/unresolved cross-partition references, and consistent `author ↔ books` opposites — so a concurrency or re-home bug surfaces as a hard failure, not a silent corruption.
- **End-to-end harness (`WorkloadHarness`).** Generates → partitions → drives the concurrent workload → verifies, on both the **local filesystem** (single host) and an **S3 store** (multi-host, exercising cross-host CAS and reattach), and is a runnable `main` for larger scales that also prints store request cost (§12.1) and the framework's own cache-hit statistics (§12 observability).

---

## 13. Remote / Distributed Store Backend

The persistence store is pluggable. Because proxy URIs are **self-describing** (§9.2), the store is backend-agnostic — only the URI **scheme/authority** changes (`file://…` → `s3://…` / `partition://cluster/…`). A remote backend is therefore a new stream provider plus a concurrency-token mapping, **not** a rewrite of the save/load pipeline.

### 13.1 When to go distributed (drivers)

| Driver | Why local filesystem falls short |
|---|---|
| **Storage scalability** | Total partition bytes/count exceed one node's disk. |
| **Multi-host concurrency** | Processes/users across machines edit different partitions; FS locks don't span hosts. |
| **Durability & availability** | Partitions must survive node loss (replication, no SPOF); RPO/RTO targets. |
| **Elastic/ephemeral compute** | Cloud/CI/serverless nodes are disposable; storage must outlive any node. |
| **Shared source of truth** | One logical model served to a distributed team or set of services. |
| **Geo-distribution & residency** | Regional locality, latency, and data-residency/compliance. |

### 13.2 Non-functional requirements a backend must meet

- **Consistency** — *read-after-write* per partition (proxy resolution right after save) and a **compare-and-set** primitive for the §10.2 version stamps. Eventual consistency breaks both.
- **Atomicity** — atomic single-object writes at minimum; ideally multi-object transactions for the Layer-2 multi-file commit (§6.3, §7).
- **Latency** — per-partition GET sits on the navigation critical path; must be low or hidden by caching/prefetch.
- **Throughput** — migration and full traversal move many partitions.
- **Cross-host concurrency control** — optimistic CAS or a distributed lock service (extends §10).
- **Security** — authn/authz, encryption in transit + at rest, per-partition ACLs, tenant isolation.
- **Cost efficiency** — request-priced stores punish fine granularity (§13.5).
- **Observability** — tracing/metrics for a failure surface the local FS never had.

### 13.3 The seam — custom `URIHandler`

The primary integration point is a custom `URIHandler` registered on the `ResourceSet`'s `URIConverter`. The `XMIResource` save/load pipeline is untouched; only byte provisioning changes.

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph LR
    RS["ResourceSet + XMIResource<br/>(unchanged)"] --> UC["URIConverter"]
    UC --> UH["Custom URIHandler<br/>(per scheme)"]
    UH --> OS["Object store<br/>(ETag CAS)"]
    UH --> KV["KV / document store<br/>(version CAS)"]
    UH --> DFS["Distributed FS"]
    LOCK["etcd / Redis<br/>lease locks"] -. optional pessimistic .-> UH
    CACHE["Local-disk read cache<br/>(source of truth = remote)"] -.-> UH
```

- `createInputStream` / `createOutputStream` / `exists` / `delete` — map to store get/put/exists/delete.
- `getAttributes` / `setAttributes` — carry the store's **native concurrency token** (ETag / version), so the §10.2 version stamp maps directly to a store-native CAS — still no separate index.
- Optional `Resource.Factory` swap to a binary/compressed serialization to cut wire size (XMI is verbose).
- **Handlers beside Tessera's.** Tessera's save journal and pending-delete guard put themselves first among the
  converter's handlers and pass what they don't serve to the first other handler that can. An application handler
  that passes requests on must pass them to the handlers *after itself*; one that passes to the first handler other
  than itself sends them back. Tessera stops that loop with an `IllegalStateException` naming the handler, rather
  than a stack overflow (`HandlerChain`, from 2.5).

### 13.4 Backend options

| Option | Fit | Concurrency token | Watch-outs |
|---|---|---|---|
| **Object store** (S3/GCS/Blob) | one object per partition — maps 1:1 to file-per-partition | **ETag** / conditional PUT (If-Match) | whole-object writes, per-request cost & latency, paginated LIST |
| **KV / document** (DynamoDB, Cassandra, Mongo) | partition keyed by `rootId` | CAS on a `version` attribute | item-size limits → large partitions chunk or spill to blob |
| **Distributed FS / NAS** (EFS, CephFS, HDFS) | closest to current code — still paths | native but weak | network `flock` unreliable; less elastic/cheap |
| **RDBMS / CDO** | partition as BLOB + version column | row version, **multi-row transactions** | BLOB-in-DB scaling; CDO is arguably a whole alternative framework |
| **Coordination svc** (etcd/ZooKeeper/Redis) | *not* for bytes — distributed **locks / version registry** | lease locks w/ TTL | only if pessimistic cross-host locking is required |

### 13.5 Key considerations

1. **Latency → coarser aggregates.** Every proxy resolution can be a network round-trip. Mitigate with the LRU cache (now a network cache), containment-based **prefetch** (load a whole aggregate on first touch), and **batched multi-get**. Round-trips punish fine partitions — *reinforcing the "larger aggregates" hypothesis* in both latency and cost.
2. **CAS vs. no-CAS.** Optimistic stamps need conditional writes + read-after-write (modern S3 provides both). Without them, fall back to **lease-based distributed locks** (pessimistic §10.1) via etcd/Redis, with TTLs so a crashed holder's lock expires. A loser recovers by **reloading the one contended partition** (`refresh(partition)`), which discards the failed edit and re-reads the store's current version as the new CAS baseline — no whole-model re-attach. A partition's CAS token is (re)captured on every load, so an evicted-then-reloaded partition also picks up a concurrent writer's version instead of conflicting on the next save.
3. **Multi-partition atomicity → manifest commit.** Object/KV stores lack cross-object transactions, so the **Layer-2 commit becomes a compensating / two-phase protocol**: write new partition versions to staging keys, then atomically flip a **manifest object** (single-object CAS) naming the committed versions; on failure, drop staging keys. A transactional RDBMS backend makes this native.
4. **Enumeration needs a manifest.** Catalog-free resolution still answers "where is X" from the URI (§8.3), but "list *all* partitions" (orphan GC, full traversal) wants a **root manifest** or a LIST call, since object-store LIST is paginated/looser. The manifest from §13.5-3 doubles as this index.
5. **Cost model.** Add **request count and $/workload** to the benchmark (§12.1) — request-priced backends change the granularity sweet spot economically.
6. **Security & tenancy.** Inject auth via the `URIHandler` (never in the URI); per-prefix/bucket isolation; encryption at rest + TLS.
7. **Partial failure.** Idempotent writes (CAS makes retries safe), timeouts, backoff, circuit breakers — the framework's existing retry/backoff policy extends here.
8. **Optional local-disk cache tier.** "Remote = source of truth, local FS = read cache" cuts latency and cost; invalidate on the version token.

### 13.6 Recommendation

Target an **object store first**: cheapest path to the drivers, clean 1:1 partition mapping, ETag-as-version-stamp CAS. Implement it as a `URIHandler` with a **manifest object** for atomic multi-partition commit and enumeration; reach for a coordination service only if pessimistic cross-host locking proves necessary. Keep the store behind the same URI / `ModelAccessStrategy` seam (§11) so it is swappable and benchmarkable against the local filesystem.

### 13.7 Reference implementation (object store)

The object-store backend is implemented against the same `PartitionStore` / `ManifestCommit` interfaces as the local filesystem. The manager's save uses `PartitionStore`'s conditional write for each partition, through a save journal; it does not use `ManifestCommit` (see the note in §6.3):

- **`S3PartitionStore`** — one S3 object per partition, addressed by an `s3://bucket/key` URI; the object **ETag** is the version token (§13.2) and a conditional PUT performs the compare-and-set (§13.5). It fails fast on a stale token (like the local store) and enforces the CAS atomically at PUT via `If-Match` / `If-None-Match`.
- **`S3ManifestCommit`** — the §13.5 manifest commit: stage content-addressed objects, then publish atomically with a **single `If-Match` CAS on one manifest object**; a losing concurrent commit is rejected, never producing a partial state. The manifest doubles as the enumeration index (§13.5-4).
- **`S3Api`** — a small dependency-free SPI (HEAD/GET/PUT/DELETE/LIST + `Precondition`). **`HttpS3Api`** implements it over the JDK HTTP client with **SigV4** signing (`AwsV4Signer`, validated against AWS's published test vector), so it talks to any S3-compatible endpoint — AWS S3, MinIO, or a test server like ladon-s3-server — with **no AWS SDK dependency**.

**`PartitionStoreUriHandler`** wires any `PartitionStore` into the manager's `ResourceSet` via the §13.3 seam: `PartitionManager.installStore(store)` registers it on the `URIConverter`, so with an `s3://` base URI the unchanged XMI save/load pipeline provisions partition bytes from S3. The manager then partitions to S3 and lazily loads partitions — including cross-partition proxy resolution — directly from the object store.

The reverse-reference index (§9.4) and partition catalog (§10.5) sidecars persist through the same `URIConverter`, so they live on the store too — a fresh manager over an `s3://` store re-attaches models and rewrites unloaded referrers from S3, not just the local disk.

Each sidecar is **spread over 256 shard files** (`<name>-<hh>.sxmi`, `hh` from the key's specified `String` hash; `<name>-<hh>.properties` before 2.0, read and migrated a shard at a time, [ADR 0017](adr/0017-sidecars-as-sharded-emf-resources.md)), and a save writes only the shards it changed — none, when nothing did ([ADR 0009](adr/0009-sharded-sidecars.md)). This is what makes §6.3's persist-only-dirty and the blast-radius containment above true of the sidecars and not only of the partitions: held in one file each, a cold open read the whole catalog to answer one lookup, and every save rewrote both files in full. The two whole-sidecar operations that remain — `partitionsOf` (by model) and `referrers` (by target) — are reverse lookups that run per model lifecycle, not per save.

**Cross-host optimistic concurrency.** When a store is installed, the manager saves each partition with a **conditional write on its ETag** (§13.5): it records the token seen at load and writes `If-Match` that token, so a save succeeds only if the object is unchanged since this manager loaded it. Two managers on different hosts editing the same partition therefore cannot silently lose an update — the loser's save fails with a `ConflictException` (the partition stays dirty to reload and retry), mapping the §10.2 version stamp directly onto the store-native CAS. Eviction's `SAVE_THEN_EVICT` uses the same conditional write, so a dirty partition whose CAS conflicts is kept resident rather than clobbering the concurrent write (`DirtySaver` hook, §7.3).

**Pessimistic fallback (§13.5-2).** For hot partitions where optimistic retries thrash, the `coordination` package provides TTL-bounded **lease locks**: `manager.lockPartition(id, ttl, wait)` takes a fleet-exclusive hold before editing, and the TTL frees a crashed holder's lock. `ObjectStoreLeaseLockService` builds the lock on the object store itself via conditional PUT (create-only acquire, `If-Match` steal of an expired lock, delete to release) — no separate etcd/ZooKeeper/Redis. **Cost (§13.5-5):** the `RequestCostHarness` (experiment #10) meters store requests per granularity, showing finer partitions cost proportionally more to build and traverse on a request-priced store — the economics reinforcing §13.5-1.

Tested with an in-memory `S3Api`, an embedded S3 server over real sockets, an env-gated integration test against a live endpoint, and end-to-end manager round-trips that partition to, reload from, and re-attach over S3 — plus a two-manager test proving a cross-host lost update is rejected. Configuration is in the **Configuration & Operations Guide** (§7).

---

## 14. Adaptive Granularity

**Optional, opt-in (phase 2).** Static designation (§4) sets the *initial* boundaries; adaptive granularity keeps them near the §12 sweet spot as the model evolves — splitting a partition that grew hot/large at runtime, and merging ones that cooled. It is a feedback controller, not a required feature, and is **off by default**.

### 14.1 What it adds beyond static designation

A partition is a containment-subtree region bounded by containment edges, so a runtime split can only cut **at a containment edge**. Two flavors:

- **Feature-level** — promote a containment `EReference` to fragmenting *globally*; affects **all** instances (≈ re-running the static strategy). Too coarse for one hot aggregate.
- **Instance-level dynamic root** — promote **one specific child object** to its own fragment root, independent of whether its container feature is globally fragmenting. This is the operative mechanism, and it is why invariant §6.4-4 is generalized to `boundary set = designated features ∪ dynamic roots`.

The re-partitioning **mechanism already exists**: a split is the §6.3 enforcement path (move subtree → new resource, rewrite crossing references as proxies, Layer-2 atomic commit) triggered by a *policy* rather than a *user edit*. What is new is the controller and the invariant generalization.

### 14.2 Detection

| Signal | Source |
|---|---|
| **Size** — object count / serialized bytes / in-memory footprint per partition | save + eviction metrics (§7.3) |
| **Write contention** — lock-wait time, optimistic **abort/retry rate** | concurrency controller (§10) |
| **Hotness** — load frequency, access rate | lazy-load / observability (§7) |
| **Load latency** exceeding budget | remote-backend telemetry (§13) |

### 14.3 Action

- **Split** the hot partition at a chosen internal containment edge (instance-level root promotion).
- **Merge** — inverse, for aggregates that cooled/shrank: inline the child back, drop its file, proxies → direct references.
- **Rebalance / re-home** — move some children to a sibling partition.

### 14.4 Policy — and why size alone is unsafe

Splitting converts some **intra-partition references into inter-partition proxies**. If the aggregate is large *because it is internally cross-linked and co-accessed*, splitting it makes navigation **worse** (more proxy resolution, more round-trips on a remote backend). The policy must therefore distinguish **large-but-cohesive** (do not split) from **large-with-separable-cold-sub-aggregates** (split there).

Strategies, simplest → smartest:

1. **Largest-subtree promotion** — promote the biggest contained sub-tree under a candidate feature until the parent drops below threshold. Cheap; locality-blind.
2. **Bin-packing** — split children into N roughly-equal partitions.
3. **Access-locality clustering** — trace co-access, cut along cold seams. Best results; needs access tracing.

A split must be **gated by a cohesion/separability check** regardless of strategy.

**Stability (anti-thrash):** split-threshold > merge-threshold with a **dead band**, a per-aggregate **cooldown**, and a rate limit on re-partitioning operations.

### 14.5 Mechanics & concurrency

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
flowchart LR
    M["Metrics<br/>(size · contention · hotness)"] --> C{"GranularityController<br/>threshold + hysteresis"}
    C -- below --> M
    C -- exceeded --> PLAN["Choose cut edge<br/>(size + cohesion check)"]
    PLAN --> COW["Copy-on-write:<br/>build split partitions<br/>off a snapshot"]
    COW --> CRIT["Short critical section:<br/>lock affected partitions ·<br/>move subtree · rewrite proxies"]
    CRIT --> COMMIT["Layer-2 atomic<br/>manifest flip"]
    COMMIT --> M
```

- **Reuses existing enforcement** (§6.3) + Layer-2 atomic multi-file commit (§13.5) so no reader observes a half-split model.
- **Runs under proper isolation** — source + target partitions locked (§10), or one EMF-Transaction write transaction spanning them (§11).
- **Identity preserved** — EMF `move` keeps the *same* `EObject` instance and only changes its `eResource`; live Java references and resolved cross-references stay valid. Stable IDs (§9.3) make this safe.
- **Copy-on-write** minimizes lock hold time: build the split partitions in the background off a snapshot, then a brief critical section flips the manifest.

### 14.6 Durable boundaries stay catalog-free

Once split, the parent **holds a proxy for the promoted child** (the child now lives in its own resource), so the boundary is **self-describing** on reload (consistent with §8.3 / §9.2) — no separate index. The only rule change is the generalized invariant §6.4-4: maintenance must treat a persisted inter-partition proxy on a non-fragmenting edge as a **legitimate dynamic root**, not merge it back. Enumeration/GC still uses the §13.5 manifest.

### 14.7 Recommendation

Provide a pluggable `GranularityController` that watches size/contention metrics, uses **largest-subtree promotion guarded by a co-access/cohesion check**, applies splits/merges through the existing move + Layer-2 commit under locking with copy-on-write, and relies on self-describing proxies for durable boundaries — with hysteresis to prevent thrashing. **Ship it off by default**; good static aggregate sizing (validated by §12) may make it unnecessary.

### 14.8 Implementation status & live-model semantics

The framework implements adaptive granularity as a controller over the existing move + reference-rewrite path (`DefaultGranularityController`, `manager.promoteToPartition` / `inlinePartition`). What holds today, and where the implementation is narrower than §14.1–§14.6:

**Supported on a live, loaded, request-serving model:**

- **Instance-level split** (largest-subtree promotion, §14.4-1) and **merge** (inline back into parent, §14.3). Both preserve object identity via stable ids (§9.3) and rewrite crossing references to proxies for the new layout — **including referrers in *unloaded* partitions**, resolved through the persisted reverse-reference index (§9.4), so the rest of the model stays cold.
- **Atomicity against concurrent work on the same manager:** split/merge execute under the manager's structural lock (§10.5), the same lock that serializes saves and proxy-resolving loads, so no reader observes a half-moved model.
- **Anti-thrash:** cohesion-gated split (§14.4), a split/merge dead band, and a per-partition cooldown.
- **A split or a merge is a save** (2.0, [ADR 0012](adr/0012-split-and-merge-save.md)): `promoteToPartition`, `inlinePartition` and their batch forms `promoteToPartitions`, `inlinePartitions` save what is unsaved, change the cut, and save again, so the stored model never lags a cut the call has returned from; a save that fails leaves the cut changed in memory for the next `save()`. They are refused inside an open EMF Transaction write transaction.

**Not yet implemented / narrower than the design above:**

- **No copy-on-write background build + brief manifest flip (§14.5).** The move happens *inside* the structural lock rather than off a snapshot with a short critical section, so the lock is held for the whole operation. This is correct and safe, but coarser-grained than the aspirational mechanics — appropriate for occasional adjustment, not high-frequency repartitioning.
- **`REBALANCE` / re-home to a sibling (§14.3) is not implemented** — `RepartitionAction.REBALANCE` throws `UnsupportedOperationException`. Only `SPLIT`, `MERGE`, `NONE`.
- **No autonomous scheduler.** The controller is driven (`observe` → `evaluate` → `apply`); the host application decides when to tick it.
- **Feature-level global re-fragmentation (§14.1) is not a live operation.** `setStrategy` designates boundaries for the *initial* `partition(monolith)` walk only; it does not re-cut an already-partitioned live model. Changing the global scheme means an offline rebuild — load the model whole, consolidate it into one document (deep copy), and re-`partition()` with the new strategy into a fresh location, then swap. See the [configuration guide §2.2](configuration-guide.md) for the step-by-step procedure.
- **Cross-host coordination gap.** Split/merge is coordinated only within one manager. Across hosts, the store's `If-Match` CAS (§13.5) prevents lost writes, but no protocol notifies peers of a layout change; a peer picks up the new boundaries only on cold reload. Recommended practice: perform structural repartitioning from a single designated host, optionally under a `lockPartition` lease (§13.5-2), and let peers observe the new layout on reload. A coordinated multi-host re-fragmentation (re-cut + lease + a scheme-version stamp peers check on load) is future work.

See the [configuration guide §2.1](configuration-guide.md) for the operational how-to.

---

## 15. Cross-Cutting Requirements

- **Transparency** — clients use ordinary EMF APIs; partition layout is invisible except where explicitly queried.
- **Correctness** — the §6.4 invariants hold after every commit.
- **Determinism** — default URIs derive from stable IDs, giving reproducible layouts and enabling catalog-free resolution.
- **Failure atomicity** — a save that fails validation or a concurrency check leaves prior persisted state intact (write to temp, atomic rename). As implemented, a save of several partitions commits through a journal: one that stops part way is finished or discarded on the next open (see the note in §6.3).
- **Loud read failures** — a partition or sidecar shard that cannot be read is reported as a `PartitionReadException`, never hidden behind an unresolved proxy, which EMF's lazy loading would give back. A lazy load's failure is reported as the outermost operation closes (`operation()`), and a manager call's at once. Tessera reads everything a change needs before it changes anything (a registration, a save, a split or merge plan), so a failed read leaves its records as they were and the partition unloaded: the operation can be made again. Under EMF Transaction, the command in which a read failed rolls back ([design review §15](research/design-review.md#15-failed-reads-2026-12-04)).

---

## 16. Implementation Steps Plan

```mermaid
%%{init: {"theme":"base","themeVariables":{"primaryColor":"#F5E6C8","primaryBorderColor":"#E8A33D","primaryTextColor":"#2E3440","lineColor":"#7B8494","secondaryColor":"#D8EDEB","tertiaryColor":"#F7F5F0","fontFamily":"Segoe UI, Helvetica, Arial, sans-serif"}}}%%
graph TD
    S1[1. Metamodel annotation<br/>+ Strategy API] --> S2[2. Stable ID enforcement]
    S2 --> S3[3. PartitionManager +<br/>ResourceSet wiring]
    S3 --> S4[4. Self-describing URI<br/>resolver]
    S4 --> S5[5. Initial partitioning<br/>migration]
    S5 --> S6[6. Normalized delta stream<br/>+ maintenance core]
    S6 --> S7[7. Save/commit<br/>enforcement + invariants]
    S7 --> S8[8. Lazy load +<br/>proxy resolution]
    S8 --> S9[9. LRU eviction +<br/>dirty policy]
    S9 --> S10[10. Concurrency:<br/>locks + versions]
    S10 --> S11[11. ModelAccessStrategy seam<br/>+ PLAIN & EMF_TRANSACTION]
    S11 --> S12[12. Cross-partition<br/>query/traversal]
    S12 --> S13[13. Benchmark harness<br/>+ comparative eval]
    S13 --> S14[14. Remote backend URIHandler<br/>+ manifest commit optional]
    S14 --> S15[15. Adaptive granularity<br/>controller optional]
```

1. **Designation** — implement EAnnotation reader (`source=http://humanfactor.com/emf/partitioning`) and the programmatic `PartitioningStrategy` builder; union + suppression semantics (§4).
2. **Stable IDs** — enforce/assign UUIDs (or intrinsic ID feature) on referenceable objects; configure `XMIResource` accordingly (§9.3).
3. **PartitionManager** — façade owning the `ResourceSet`; membership map; component wiring (§3).
4. **URI resolver** — build/parse self-describing proxy URIs from stable IDs; default file-per-partition provider + pluggable `PartitionURIProvider` (§9.1–9.2).
5. **Initial partitioning** — the migration walk (§5), with save-and-evict to bound migration memory.
6. **Maintenance core** — the normalized **delta stream** abstraction feeding an incremental recompute of affected subtrees (§6.1–6.2); designed so both change sources (§11.2) drive it.
7. **Enforcement** — save/commit reconciliation: create/delete partition files, rewrite proxies, persist only dirty partitions (**Layer-2 atomic multi-file save**); assert the §6.4 invariants.
8. **Lazy loading** — verify proxy-resolving containment + cross-ref resolution load partitions on demand (§7.1–7.2).
9. **Eviction** — LRU `EvictionManager` with configurable dirty policy (`SAVE_THEN_EVICT` / `REFUSE_DIRTY` / `FORCE`) and a resident budget (§7.3).
10. **Concurrency** — per-partition locking, version stamps, and the configurable/hybrid policy; thread-safe structural mutation + eviction coordination (§10).
11. **Transaction support** — the `ModelAccessStrategy` seam with `PlainEmfStrategy` and `EmfTransactionStrategy`; single `accessMode` switch (§11).
12. **Querying** — eviction-cooperative whole-model traversal and transparent navigation; catalog-free lookup helper (§8).
13. **Benchmarking** — harness for the metrics/workloads/baselines of §12; run the granularity sweep and the PLAIN-vs-EMF_TRANSACTION comparative evaluation (§12.4); publish the hypothesis report and the adoption decision.
14. **Remote backend (optional)** — a `URIHandler` mapping the self-describing URIs to an object store; ETag-as-version-stamp CAS, manifest-based atomic multi-partition commit + enumeration, and the local-disk read-cache tier (§13).
15. **Adaptive granularity (optional)** — a `GranularityController` driving instance-level split/merge via the existing move + Layer-2 commit, with cohesion-gated policy, copy-on-write, and hysteresis; off by default (§14).

---

## 17. Open Questions / Future Work

- Conflict-resolution UX for optimistic mode (three-way merge of partition versions).
