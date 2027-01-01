<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/brand/tessera-logo-dark.svg">
  <img alt="Tessera — Large EMF models, one tile at a time." src="docs/brand/tessera-logo-light.svg" width="440">
</picture>

# Tessera — EMF Model Partitioning

> *Large EMF models, one tile at a time.*

**Tessera** is an EMF/Java framework that makes EMF's XMI file-based persistence
scale by **partitioning** a large monolithic model into many smaller,
independently loaded resources — along the model's containment hierarchy,
transparently to applications. Like tiles in a mosaic, each partition is a
disjoint piece of one complete whole, loaded only when it's touched.

Partitioning breaks a single large EMF resource into disjoint, complete
partitions so that:

- **Big models become usable** — you no longer need the entire model in memory to use any part of it.
- **Edits stay cheap** — a small change re-saves only the affected partition.
- **Memory is bounded** — unused partitions are evicted under a configurable budget.
- **Applications don't change** — partition layout is transparent to ordinary EMF code.

**Documentation:** browse the docs site at
**[sdybiec.github.io/Tessera](https://sdybiec.github.io/Tessera/)**:
the tutorial, the configuration guide, the architecture and specification, and the
[API reference](https://sdybiec.github.io/Tessera/api/) (Javadoc). Every code example
on it is generated from tested code.

The repository was named `EMF-Model-Partitioning` until December 2026. GitHub redirects its old links, except the
docs site's: use the address above.

## Specification

The full design lives in
**[docs/emf-model-partitioning-spec.md](docs/emf-model-partitioning-spec.md)**.

- **§0 — Conceptual Overview** (for stakeholders): the problem, the approach, the hypothesis, and the benefits, in plain language.
- **§1 onward — Implementation Design** (for engineers): boundary designation, migration, notification-driven maintenance, lazy loading and LRU eviction, self-describing proxy URIs, concurrency, pluggable transaction support (plain EMF vs. EMF Transaction), remote/distributed store backends, optional adaptive granularity, and a benchmark plan.

For **configuring and operating** a deployment — bounding memory, choosing granularity, eviction
policies, running a multi-model server, and what to monitor — see the
**[Configuration & Operations Guide](docs/configuration-guide.md)**.

## Build

Tessera builds with **Maven** (Java 17+):

```bash
mvn compile        # resolve EMF dependencies and compile
mvn test           # run the test suite
mvn package        # build the jar
```

**Module coordinates**

| | |
|---|---|
| Group ID | `com.humanfactor.emf` |
| Artifact ID | `partitioning` |
| Base package | `com.humanfactor.emf.partitioning` |

Core dependencies are Eclipse EMF (`org.eclipse.emf.common`, `.ecore`, `.ecore.xmi`)
from Maven Central. The optional **EMF Transaction** strategy (spec §11) lives behind
the `emf-transaction` Maven profile — EMF Transaction is an Eclipse p2 bundle not
published on Maven Central, so the default build uses the plain-EMF strategy only.

### Releases

Releases from 1.1.0 on are published to **Maven Central**, so a published version
needs only the dependency, with no repository entry and no token:

```xml
<dependency>
  <groupId>com.humanfactor.emf</groupId>
  <artifactId>partitioning</artifactId>
  <version>2.7.0</version>
</dependency>
```

From 2.0.0 the jar is also an **OSGi bundle**, `com.humanfactor.emf.partitioning`, for Eclipse
and Equinox applications. It imports only EMF packages (common, ecore and ecore.xmi, as in
Eclipse 2025-09 or later) and needs Java 17. It exports the framework packages; `internal`,
`examples`, `demo`, `benchmark` and `workload` stay inside the bundle.

**Upgrading to 2.7**: nothing to change, in code or in the store, which 2.5, 2.6 and 2.7 share. 2.7 adds the
[Workbench](docs/workbench.md)'s new commands, run-time metrics with an opt-in JMX bean
([configuration guide](docs/configuration-guide.md)), and a listener told of lookups across partitions. The bundle now
exports the `workbench` package too.

**Upgrading to 2.6.1**: nothing to change, unless a strategy fragments on a containment whose values a feature map
holds. That lost the objects' containers and is now refused with an `IllegalArgumentException`.

**Upgrading to 2.6**: nothing to change in the store, which 2.5 and 2.6 share. A write to a one-way
reference on a dead copy now throws `StaleObjectException`, as writes to attributes and containments already did;
in 2.5 it was lost with no error. Under EMF Transaction, `HistoryCommandStack` holds for undo only the partitions
a command changed, so those it only read can leave memory again.

**Upgrading to 2.5**: a store 2.5 has saved to is for 2.5 and later. Every save now commits
through a journal ([ADR 0018](docs/adr/0018-a-save-commits-through-a-journal.md)), which versions
before 2.5 cannot recover, so the store's `sidecar-format.properties` is marked `xmi+journal` on
2.5's first save, and Tessera 2.0 to 2.3 refuse to open it. Opening and reading a store changes
nothing. Upgrade every application that shares a store before any of them saves to it with 2.5.
The store also gains a `journal/` directory: back it up with the rest, and leave its files alone.
There is no 2.4.0: the changes made for it were released in 2.5.0.

**Upgrading to 2.0**: what an application may notice or need to change.

- **Eviction no longer saves changed partitions in the middle of edits made outside an operation.**
  They stay loaded, above budget if need be, until a save or the end of the next operation
  (`write`, `operation()`). Bracket edits that touch many partitions, or save at your own
  transaction boundaries. See
  [ADR 0011](docs/adr/0011-changed-partitions-leave-memory-between-operations.md).
- **Under EMF Transaction, each command, undo and redo is an operation,** when the command stack is
  Tessera's `HistoryCommandStack`. With another command stack, wrap commands in
  `manager.operation()`, or changed partitions stay loaded until a save.
- **One thread at a time per manager, in operations.** Under plain access, `manager.operation()`
  is exclusive: it waits for another thread's operation, and the manager's calls on other threads
  wait for it. To share a manager between threads, run each unit of work in an operation, and
  re-navigate (or hold) objects in each one. Edits from several threads at once, outside
  operations, were promised safe for distinct partitions; they are not, and are no longer
  supported. Under EMF Transaction nothing changes: the editing domain serializes access. See
  [ADR 0013](docs/adr/0013-one-thread-at-a-time.md).
- **A write to an object of an evicted partition throws `StaleObjectException`.** Eviction unloads
  a partition by turning its objects into proxies in place, and a reference your code kept across
  the eviction is a dead copy. In 1.x a write to an attribute or a containment through it changed
  the dead copy and was silently lost; now it throws, and from 2.6.0 so does a write to a one-way
  reference. A write to a two-way reference is not detected, since EMF itself writes there to keep
  the other end consistent. Re-navigate from a live object to get the
  reloaded one, or keep the partition loaded with `manager.hold(...)`.
  `manager.setStaleWritePolicy(StaleWritePolicy.IGNORE)` restores the 1.x behaviour. See the
  [configuration guide](docs/configuration-guide.md) on holds.
- **Under EMF Transaction, `refresh()` and `releaseModel()` trim the undo history.** A refreshed
  partition's objects are new ones, and a released one's are gone: the history drops the commands
  that changed them, and every older one, rather than undo them on dead copies.
- **Removed API:** `DirtySaver` and `DefaultEvictionManager.setDirtySaver` (use
  `DefaultEvictionManager.setSaver(BooleanSupplier)`, which the manager sets to its `save()`), and
  `DefaultMaintenanceCore.hasPendingNewRootIn` and `pendingMovesIn`, and `PartitionHolds.relocated` (a proxy
  keeps the URI it was made with: a save writes each `href` where its target is now, and resolution finds it
  there).
- **A split or a merge is a save.** `promoteToPartition` and `inlinePartition` save what is
  unsaved, change the cut, and save again: they return with the model saved, the new partition
  stored or the merged partition's file deleted, and they throw what `save()` throws
  (`ConflictException`, `UncheckedIOException`). A `save()` straight after one, as 1.x needed,
  writes nothing. If the second save fails, the cut is changed in memory and the next `save()`
  completes it; within a save the merged file is deleted last, after everything else is written.
  `promoteToPartitions` and `inlinePartitions` do several at once and write each parent once: use
  them in loops. Both are refused inside an open EMF Transaction write transaction: call them
  after it commits. See [ADR 0012](docs/adr/0012-split-and-merge-save.md).
- **A save can throw `ConflictException` for a partition this session merged.** On a store, if
  another session changed the merged partition's stored copy after this session read it, the save
  (the merge's own, or a later one) reports the conflict and writes nothing, as it does when another session changed a partition
  this session is writing. A partition this session deleted cannot be refreshed: release the model
  (`releaseModel`), attach it again (`attachModel`) and redo the change.
- **`refresh()` and `releaseModel()` undo an unsaved merge,** one whose own save failed. Both drop
  unsaved changes, and such a merge is one of them: `refresh()` of the partition the merge went into brings the
  merged partition back, loaded from its stored copy, and `releaseModel()` keeps that copy and its
  catalog and index entries. Before, the merged content could be lost.
- **`refresh()` undoes an unsaved split too, and may leave the partition changed.** After a split
  whose save failed, `refresh()` of the partition it came out of takes the split's partition out of
  the model again: a
  `Partition` you hold for it is no longer valid. A split or a merge elsewhere in the model is kept,
  and the refreshed partition's references to the objects it moved are pointed at where they are
  now, so the partition can be unsaved (`isDirty()`) right after a refresh. Before, such references
  were saved naming the old partition, and a refreshed split was stored twice.
- **The sidecars are stored as XMI, and a 1.x store migrates one way.** The catalog and the two indexes
  are written as XMI shards of Tessera's stored sidecar model (`<name>-<hh>.sxmi`), with a marker,
  `sidecar-format.properties`, naming the format and the model's version. A store written by 1.x is
  read as it is, and each of its `.properties` shards is rewritten as XMI the first time a save writes
  it, its old file then deleted. Tessera 1.x does not read the XMI shards: once 2.0 has saved to a
  store, open it with 2.0 or later only. Back up a 1.x store before 2.0 first saves to it. See
  [ADR 0017](docs/adr/0017-sidecars-as-sharded-emf-resources.md).
- **The sidecars' memory is bounded, at 16 MiB by default.** As an operation closes, if the sidecars
  hold more, Tessera drops what it can read again: the indexes' whole maps, then the least recently
  used shards with none of the session's unsaved changes. A session no longer keeps every sidecar
  shard it has read; one read again sees other sessions' writes since. Set
  `manager.setSidecarMemoryBudget(Long.MAX_VALUE)` to keep everything, as 1.x did
  ([configuration guide, §1.9](docs/configuration-guide.md)).

Every release is also on GitHub Packages, which needs a token with `read:packages`
even to read. [RELEASING.md](RELEASING.md) covers cutting a release: the
[release workflow](.github/workflows/release.yml) publishes a tag to GitHub Packages
and creates the GitHub Release, and the
[Central workflow](.github/workflows/central.yml) publishes it to Maven Central.

## Tutorial

New here? The [**developer tutorial**](docs/tutorial.md) partitions your first model step by
step — against a **generated**, typed extended-library model (real getters like
`library.getBranches()`, `book.getAuthor()`) — covering the core loop: designate boundaries →
partition → query cold with lazy loading → bound memory → edit and re-partition. Each snippet is a
real, tested method in the `examples.tutorial` package, and the metamodel is generated from
`extlibrary.ecore` (regenerate with `mvn -Pcodegen generate-sources`, which runs the
[ModelForge](https://github.com/sdybiec/ModelForge) EMF code generator). It also documents the one
genmodel setting (`containmentProxies="true"`) that makes a generated model fragmentable. **Part 2**
goes advanced: running over an S3 object store, optimistic concurrency with conflict/retry,
bounded whole-model traversal, observability/tuning, live partition split & merge, and re-partitioning
at a different granularity with a measured trade-off.

For the **consumer's-eye view** — a separate project with its own metamodel that pulls Tessera in as
an ordinary Maven dependency — see [`samples/project-tracker`](samples/project-tracker) (install the
framework with `mvn install` first, then `mvn -q package` in the sample). It's a minimal, copyable
starting point for your own project.

## Demo

A runnable, narrated end-to-end demo (`demo` package) partitions a sample Library, queries
it cold (loading partitions lazily and following a cross-partition reference), bounds
memory with LRU eviction, and re-partitions after an edit:

```bash
mvn -q compile dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.demo.TesseraDemo
```

```
=== 2. Query cold - partitions load on access ===
  Resident partitions after cold start: 1 (only the root).
  Touched 'Branch-0' -> resident now: 2.
  Followed a cross-partition reference: 'Book-0.0.0' -> 'Book-4.0.0' (resident: 3).
=== 3. Bound memory with LRU eviction ===
  Visited all 5 branches with budget 2 -> resident: 2 (bounded, not 6).
```

## Measured results

<!-- confirmatory:start -->
Measured on Tessera 2.0.1 (`c6d3fa2`; 2.1.0 adds only the stores' listing, which none of these paths calls), on the
dedicated workstation of the [experiment plan](docs/research/experiment-plan.md): the median over forks, plain access,
hub policy `SHARDED`, the equal 1 GiB heap. Each mode is a forked JVM; the hand-split is plain EMF split by hand into
the same partitions, the baseline that tells what partitioning buys from what Tessera adds. Intervals, both hub
policies, EMF Transaction and the verdicts: [the confirmatory
report](docs/research/results/derived/2026-12-11-c6d3fa2-confirmatory/confirmatory.md). This section is written by
`tools/research/confirmatory_report.py`; do not edit it by hand.

**Memory at a fixed working set** (the steady-state read mix over W = 8 hot branches; split modes keep B = 64
partitions resident). Retained heap:

| objects | monolith | hand-split | Tessera |
|--:|--:|--:|--:|
| 10,027 | 3.16 MiB | 0.38 MiB | 0.50 MiB |
| 99,994 | 34.20 MiB | 1.15 MiB | 1.47 MiB |
| 1,000,051 | 320.05 MiB | 8.53 MiB | 11.12 MiB |

The heap a workload needs to run at all (minimum heap, by bisection) is at most 32 MiB, the search's floor, for
Tessera and the hand-split at every size; the monolith needs 490 MiB at 1,000,051 objects. The retained heap still
grows with N in both split modes, by about 811 B (hand-split) and 1,502 B (Tessera) per partition (the heap
breakdown's fit): the cost of having P partitions at all, not of the objects in them.

**Saving one changed object** (an attribute edit in one branch, then save; a session that opened the model cold):

| objects | monolith | hand-split | Tessera | Tessera, bytes written |
|--:|--:|--:|--:|--:|
| 10,027 | 15.04 ms | 1.46 ms | 4.94 ms | 9.6 KiB |
| 99,994 | 136.62 ms | 1.41 ms | 5.82 ms | 9.6 KiB |
| 1,000,051 | 1,605.28 ms | 1.30 ms | 9.17 ms | 9.6 KiB |

**Partition size** at 10⁶ objects (s objects a partition; reads under an equal 512 KiB budget):

| s | hand-split p95 read | Tessera p95 read | hand-split persist | Tessera persist |
|--:|--:|--:|--:|--:|
| 10 | 2.5 ms | 16.3 ms | 13.3 s | 85.0 s |
| 89 | 6.5 ms | 13.7 ms | 6.2 s | 8.2 s |
| 1,000 | 21.3 ms | 24.1 ms | 5.2 s | 6.3 s |

**Cold start to first access** (open a saved model, touch one object):

| objects | monolith | hand-split | Tessera | Tessera, retained heap |
|--:|--:|--:|--:|--:|
| 10,027 | 197 ms | 46 ms | 67 ms | 0.32 MiB |
| 99,994 | 667 ms | 118 ms | 145 ms | 1.29 MiB |
| 1,000,051 | 3,711 ms | 293 ms | 374 ms | 10.82 MiB |

**Eviction budget** (10⁵ objects, 2,000 reads over every branch, uniform; B partitions kept resident):

| B | hand-split | Tessera |
|--:|--:|--:|
| 1 | 3,034 ms | 3,621 ms |
| 4 | 2,995 ms | 3,675 ms |
| 16 | 2,963 ms | 3,582 ms |
| 64 | 2,893 ms | 3,542 ms |
| 256 | 2,677 ms | 3,264 ms |
| 1,024 | 1,872 ms | 2,351 ms |
| 1,178 (all) | 1,819 ms | 2,288 ms |
<!-- confirmatory:end -->

How these were measured, and how to run them again: the [experiment plan](docs/research/experiment-plan.md) and
its [runbook](docs/research/confirmatory-runs.md).

## Experiments

A series of focused experiments (in the `benchmark` package, each a runnable `*Harness`
main with a smoke test) answers specific questions.

> **Indicative only.** These come from the old in-process harnesses (`*Harness`, deprecated), one JVM,
> forced GC and used-heap sampling. Where the [experiment runner](docs/research/README.md) has measured the same
> thing (memory, small-update saves, cold start, the eviction budget, partition size), the numbers are in
> [Measured results](#measured-results) and the old tables are gone; the experiments below have no confirmatory
> counterpart yet.

**#3 — Soak / leak** (2000 add-branch → save → remove-branch → save cycles). Partition count
returns to baseline (6 → 6) and resident heap stays flat (5.36 → 5.57 MB across 2000 cycles):
no leak in the partition maps, change adapter, or reverse-reference index.

**#7 — Concurrency** (parallel writers on distinct partitions, 4 cores). Per-partition locks
let writers proceed without contention; throughput scales with threads up to the core count:
~12M ops/s (1 thread) → ~29M (2) → ~37M (4), then plateaus at 8 (oversubscription). Confirms
§10.1's parallel-writer property.

**#8 — Cross-partition reference cost.** An intra-partition navigation is ~**48 ns/hop**;
following a reference across a **cold** partition boundary is ~**2,700 µs/resolve** — the cost
is the target-partition load. Boundary crossings are ~10⁴–10⁵× a pointer hop, so keeping
co-accessed objects in the same partition (larger aggregates) matters.

**#9 — Fleet-scale capacity** (many models in one store, §10.5). A server persists a large
fleet of partitioned models but touches only a working set. Resident partitions track the
**working set, not the fleet** (each touched model loads its root + the one branch touched):

| fleet | total files | working set | resident | footprint |
|--:|--:|--:|--:|--:|
| 200 | 1,800 | 20 | 40 | 0.35 MB |
| 800 | 7,200 | 80 | 160 | 0.57 MB |
| 2,000 | 18,000 | 200 | 400 | 1.43 MB |

Resident stays `2 × working set` as the fleet grows 10× — memory is bounded by what's actively
in use (~140k active models/GiB here), so one server backs a large fleet.

**#10 — Object-store request cost** (§13.5-5). On a request-priced store, finer partitions cost
more to build and traverse. The same model, metered over an in-memory S3:

| granularity | partitions | build PUTs | traverse GETs | $ / 1k cold traversals |
|--|--:|--:|--:|--:|
| branch | 21 | 23 | 22 | 0.018 |
| branch + shelf | 121 | 123 | 122 | 0.098 |

~6× the partitions ⇒ ~5.5× the requests and cost — the economics behind "coarser aggregates"
(§13.5-1). (Each cold load is one GET plus one HEAD — the ETag-token capture for cross-host CAS.)

```bash
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.SmallUpdateHarness
java -Xmx1g   -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.ColdStartHarness
java -Xmx256m -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.SoakHarness
java -Xmx1g   -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.EvictionBudgetHarness
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.ConcurrencyHarness
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.ReferenceCostHarness
java -Xmx1g   -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.FleetScaleHarness
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.benchmark.RequestCostHarness
```

## Statistics & tuning

Developers and administrators tuning the partitioning scheme need to see where the cost is.
`DefaultPartitionManager.statistics()` returns a **load-safe** snapshot (`observability`
package, §12): it reads on-disk file sizes, current residency, and in-memory counters —
it never forces a partition to load, so it is safe to call on a cold model or in a hot loop.

The snapshot (`PartitioningStatistics`) carries global counters — partition/resident counts,
total on-disk bytes, resolve **cache-hit ratio** (the key tuning number: fraction of boundary
crossings served without a reload), saves, and partition lifecycle — plus per-partition rows
(`PartitionStat`: size, resident/dirty/version, access count). `StatisticsReport` renders it
as text or HTML and derives **advisory tuning hints** (recommendations only — the administrator
or the `granularity` controller decides whether to act): a low hit ratio suggests a larger
eviction budget or coarser partitions; an over-large *hot* partition is a split candidate (§14);
a cluster of tiny, un-accessed partitions are merge candidates.

<!-- snippet: src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/AdvancedLibraryTutorial.java#observe -->
```java
PartitioningStatistics stats = manager.statistics();              // load-safe: forces no loads
double hitRatio = stats.cacheHitRatio();     // fraction of boundary crossings served without a reload
List<PartitionStat> splitCandidates = stats.largestPartitions(3);  // the largest partitions
String report = StatisticsReport.text(stats);                      // summary + rankings + advice
```

## Status

**2.7.0** implements the [specification](docs/emf-model-partitioning-spec.md) end to end, with
every component built and tested. What it does:

- **Partitioning.** A model is split into partition files at the boundaries a strategy names
  (§4, §5), with references between them as self-describing proxy URIs (§9). Edits are
  re-partitioned at the save, from EMF's notifications (§6), and splits and merges move a subtree
  in or out of a partition of its own at runtime, each a save (§14,
  [ADR 0012](docs/adr/0012-split-and-merge-save.md)). Stable IDs and a persisted reverse-reference
  index keep every reference valid as objects move, in partitions that are not loaded too.
- **Bounded memory.** Partitions load as they are navigated and leave memory under a budget, by
  count or bytes, with fair and weighted policies for many models in one process (§7.3). An
  application is told when partitions leave and return, can say which it is using, and can get
  the live object for one it kept (2.5,
  [ADR 0019](docs/adr/0019-events-when-partitions-leave-and-return.md)). Changed
  partitions leave only between operations
  ([ADR 0011](docs/adr/0011-changed-partitions-leave-memory-between-operations.md)), a walk
  evicts behind itself ([ADR 0014](docs/adr/0014-a-walk-that-evicts-behind-itself.md)), and the
  sidecars' own memory has a budget of its own
  ([ADR 0017](docs/adr/0017-sidecars-as-sharded-emf-resources.md)).
- **Storage.** A local file system or any S3-compatible object store, the latter through a
  dependency-free client, with a compare-and-set write per partition. A save commits through a journal,
  so a save that stops part way is finished or discarded on the next open
  ([ADR 0018](docs/adr/0018-a-save-commits-through-a-journal.md);
  [what a save guarantees](docs/partitions.md#3-storage)). A save is not isolated:
  another session that loads partitions while one is being applied can see some from
  before it and some from after. Nor is it forced to disk: a crash of the process is
  covered, but a power loss on a local disk can lose or reorder its writes. Two sessions on one store
  never overwrite each other: the second's save fails with a `ConflictException`, and
  `refresh` recovers ([ADR 0008](docs/adr/0008-optimistic-cas-no-last-write-wins.md)). Optional
  lease locks give pessimistic locking across hosts (§13.5). Either store lists what it holds, so
  `storedPartitions()` finds every stored partition without loading any (2.1).
- **Many models, many threads.** One manager serves many models, isolated from each other, and
  many threads, one operation at a time ([ADR 0013](docs/adr/0013-one-thread-at-a-time.md));
  `releaseModel`, `attachModel` and `deleteModel` manage each model's life (§10.5).
- **Plain EMF or EMF Transaction.** The same manager runs under either access strategy, with undo
  and redo through Tessera's command stack under EMF Transaction (§11).
- **Its own state as EMF models.** The bookkeeping is an EMF model
  ([ADR 0016](docs/adr/0016-bookkeeping-is-an-emf-model.md)), and the catalog and indexes are
  stored as XMI ([ADR 0017](docs/adr/0017-sidecars-as-sharded-emf-resources.md)). See
  [how Tessera manages partitions](docs/partitions.md).
- **EMF.Edit applications.** Helpers for editors over a model with an eviction budget (2.5):
  an editing domain whose commands act on live objects, undo after an eviction, an advisor for
  what is shown, one refresh after evictions, viewer comparison by object ID, and
  `TesseraEditorSupport`, which wires them into an editor; an eviction test kit that runs an
  application's own script with and without Tessera and reports what differs; and EMF's editor
  templates, changed so that a generated editor opens a Tessera store. See the
  [EMF.Edit guide](docs/emf-edit-guide.md) and [testing under eviction](docs/eviction-test-kit.md). EMF.Edit and
  JFace are optional dependencies.
- **Around it.** A [tutorial](docs/tutorial.md) on a generated model, which fails fast, naming the
  feature and the fix, where a generated containment cannot hold a child in another partition;
  statistics and an advisory report (§12); a seeded workload harness with a verifier
  (`workload` package); and the [Tessera Workbench](docs/workbench.md) (2.3), which inspects a
  store without changing it, profiles how a model would split, writes statistical twins of a
  model at any size, and measures candidate partitionings on a workload bench.

**How it is verified.** About 860 tests run in every build, 910 with EMF Transaction. They
include an equivalence property that checks random sequences of edits, saves, reopens,
evictions, splits, merges and a second session's commits against a monolith, every rule of
`PartitionInvariants` after every operation, and every failure found so far replayed as a
regression case. Exhaustive short sequences fail every write and read of every sequence of up to
three operations, in 32 configurations, before a release (CONTRIBUTING.md, "How much of the
equivalence testing to run"). The [compatibility matrix](docs/research/compatibility-matrix.md)
says what an application written against plain EMF sees.

**Research.** The [experiment plan](docs/research/experiment-plan.md) measures Tessera against a
monolith and a hand-split model up to 10⁶ objects. Its pilots and exploratory runs are in the
[research README](docs/research/README.md), and its confirmatory results, judged by the plan's
pre-registered rules, in [Measured results](#measured-results) and the plan's
[Confirmatory results](docs/research/experiment-plan.md#confirmatory-results).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) — it maps each package to its spec section, documents
the build/test/demo/benchmark commands, and lists the design invariants to preserve. To understand
the internals, start with the [guided code tour](docs/code-tour.md) and the
[architecture guide](docs/architecture.md) (sequence diagrams of the core runtime flows), with
[how Tessera manages partitions](docs/partitions.md) (its records, lifecycle, files and rules), and read
the [Architecture Decision Records](docs/adr/) for *why* the design is the way it is.

Cutting a release: [RELEASING.md](RELEASING.md). It is two commands —
`mvn -Pbump -Dnewversion=X.Y.Z validate` then `java tools/VersionGate.java --tag vX.Y.Z` — and
they are the same two that release this project's sibling libraries.

## License

Tessera is licensed under the **[Eclipse Public License 2.0](LICENSE)** (EPL-2.0) — the same
license as Eclipse EMF, which it builds on. See [`LICENSE`](LICENSE) for the full text; the
SPDX identifier is `EPL-2.0`.
