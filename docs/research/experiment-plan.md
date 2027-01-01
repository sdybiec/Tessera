<!-- SPDX-License-Identifier: EPL-2.0 -->

# Experiment plan: does Tessera's cost track the working set?

**Status:** plan, partly decided (see [Decisions](#decisions) and [Open questions](#open-questions)).
Workstream 2's runner exists ([how to run it](README.md)); no confirmatory data has been collected.
Once the open questions are answered, this file as committed is the **pre-registration**: hypotheses,
primary metrics, thresholds and analysis are fixed by it, and any later change is logged in a
`docs/research/deviations.md` with its reason, before the data it affects is collected.

## Decisions

| Date | Decision |
|---|---|
| 2026-11-30 | **Generator:** the experiments use an extension of `LibraryDataGenerator` ([Open question 1](#open-questions)). Until it exists, ported scenarios keep the model their harness used. |
| 2026-11-30 | **Runner location:** test-scoped code in `src/experiments/java` (added as a test source root), not a standalone project. It always measures the commit it was built from, can reuse the package-private benchmark classes, and cannot reach the published jar ([guardrail 2](#guardrails)). |
| 2026-11-30 | **JMH** goes in a Maven profile (`jmh`), test-scoped, in a later session. The runner's core does not depend on it. |
| 2026-12-01 | **Generator built:** `ExtendedLibraryGenerator` (`src/experiments/java`, package `benchmark.data`). At its defaults it reproduces `LibraryDataGenerator` object for object, which a test proves. The scenarios move to it with workstream 3; the ports keep `BenchmarkModel` until then. |
| 2026-12-01 | **Scenario ports done:** `cold-random-read`, `granularity-sweep` and `eviction-budget` join `cold-start`. Tessera's eviction is installed with `installEviction` and runs on every load, instead of the harnesses' manual `touch`/`onMemoryPressure`. The granularity sweep measures persisting and reading in separate forks. |
| 2026-12-01 | **Scenarios on the extended generator:** all four scenarios generate their models with `ExtendedLibraryGenerator`, from the run seed, with its IDs in every mode. Every scenario runs both hub policies side by side (`ROOT` and `SHARDED`, regions of 16 branches). Object implementation is a run option (`--implementation`, default dynamic). The granularity sweep becomes the **partition-size sweep** (`partition-size-sweep`): at a fixed N, branch partitions of about 10, 100 and 1,000 objects and a partition per book, with the monolith as baseline, under the 10⁵-partition cap. `measurements.csv`, `summary.csv` and `failures.csv` gain three columns, appended: `hub_policy`, `objects_per_partition`, `implementation`. This answers part of [Open question 2](#open-questions): both policies are measured; which one is the headline is still open. |
| 2026-12-01 | **H3 byte budget:** the partition-size sweep's read phase runs under a byte budget, the same at every level (smoke 32 KiB, full 512 KiB). It uses `setSizeEstimator` with on-disk partition bytes (`EvictionEstimators.fileBytes()`), and the root partition counts 0: it is protected anyway, and its size varies with the level and hub policy. A fourth column, `eviction_budget_unit` (`partitions` or `bytes`), is appended, and Tessera reads record `resident_bytes`. The pilot should check the full budget against the measured partition sizes. |
| 2026-12-01 | **Load options: deferred IDREF resolution in every mode.** The first pilot probe could not load the 10⁶-object monolith: with the empty load options this table first fixed, every reference to an `xmi:id` not yet parsed makes EMF scan the whole resource, so loading one resource is quadratic. Measured on the pilot host: 2.2 s at 10⁴ objects, 17 s at 3·10⁴, 155 s at 10⁵, and unfinished after nine minutes at 10⁶; with `OPTION_DEFER_IDREF_RESOLUTION` 0.20 s, 0.34 s, 0.83 s and 3.9 s (single loads, not yet pilot data). A competent EMF application sets it, so a baseline without it would be a strawman. Every mode now sets it as the resource set's default load options; Tessera's read paths (root load and proxy resolution) use those. |
| 2026-12-01 | **Pilot run** ([report](results/derived/2026-12-01-1b01175/pilot.md), raw data in `results/raw/2026-12-01-1b01175/`). The W = 8 steady-state read mix does not exist yet, so the pilot's cells are the built scenarios that span N: `cold-start` and `cold-random-read` at N = 10⁴ and 10⁶, both hub policies, monolith and Tessera, 30 forks each (`--profile pilot`), on a 4-vCPU shared cloud VM. 480 forks, none failed, every heap reading settled. **The gate fails, for time only.** Memory spread is at most 4% of the median at 10⁶ (5 to 26 forks reach a 2% half-width). 3 of the 8 timing cells at 10⁶ have an interquartile range above 20% of the median (13–26% across the 8), and several timing cells need the 50-fork cap. Per the plan, no confirmatory timing runs on this host; memory metrics are fit. [Open question 3](#open-questions) (hardware) now blocks the timing results. |
| 2026-12-01 | **Steady-state read mix built** (`read-mix`). `POINT_READ`, `BROWSE` and `QUERY` in `WorkloadDriver`'s 35 : 20 : 10 proportions over W hot branches, W ∈ {1, 8, 64, 256}, Tessera at B = 64 partitions, 10,000 operations, 5 warmup + 20 measured iterations; cells with W above the branch count are left out. `QUERY` reads the borrowers of unreturned loans: `WorkloadDriver`'s query follows a loan's item into other branches, which is fan-out. The hot set and the operation sequence use fixed seeds in every fork, rather than per-fork seeds, so fork variance is measurement variance. Loads and unloads during the operations are counted from EMF's `isLoaded` notifications, for the W > B manipulation check. A `working_set` column is appended. The pilot profile now includes the W = 8 cells. |
| 2026-12-01 | **Hand-split baseline built** ([workstream 1](#workstream-1-hand-split-emf-baseline)): `HandSplitModel`, plain EMF, 249 lines; the byte-identity gate passes. Its LRU is ordered by load, as Tessera's is under EMF navigation; it swaps an empty proxy in for an evicted tree; it is a third mode of every scenario. New scenario `update-save` (H2: change kinds A and S, k = 1, cold-open session, three modes) with `files_written` and `bytes_written` from a counting `URIHandler`, and a `change_kind` column. One shared constant, `XmiOptions`, holds the XMI load and save options for every mode. Found: at B = 1 both split modes evict the partition being read inside its own load. |
| 2026-12-01 | **Equivalence suite built** ([workstream 5](#workstream-5-equivalence-test)). It found four Tessera bugs, all in re-homing or eviction after `attachModel`, and they are fixed ([findings](#findings)). One fix, sparing the partition being loaded from its own load's eviction pass, also applies to the hand-split baseline, so the B = 1 cells now read. The performance scenarios now open Tessera with `attachModel`, as the equivalence arm does, so pilot figures taken before this change are not directly comparable. |
| 2026-12-01 | **Second pilot, on a dedicated workstation** ([report](results/derived/2026-12-01-d2a04d8/pilot.md), raw data in `results/raw/2026-12-01-d2a04d8/`; 3 h 23 min for 720 forks). The same cells as the first plus `read-mix` (W = 8), 30 forks, monolith and Tessera, on a 4-core i5-4670K with 23 GiB (JDK 21, 4 GiB heap). **The gate passes**: every cell at 10⁶ within 10.3% interquartile range of its median. This answers [Open question 3](#open-questions) for this host, pending the user's confirmation. Forks needed: cold timings up to 25 (above the floor of 20), warm timings 10, `heap_retained_delta` 5 (`rss_peak` up to 20). It measured commit `d2a04d8`, which predates the hand-split, the equivalence suite's Tessera fixes and workstream 3's designs and heap, so a pilot of the current design runs before the confirmatory runs and sets their fork counts. **An early signal against H1** (exploratory; two sizes, old code): Tessera's retained heap grows with N even under `SHARDED`, by 753 bytes per partition (read mix, W = 8: 0.42 MiB at 10⁴ to 9.2 MiB at 10⁶, a log–log slope of 0.67), and by 2,273 bytes per partition under `ROOT`. That would fail H1's 1.5× rule. It fits the predicted size-dependent terms (the root's proxy per partition, the sidecar catalog, the partition registry); workstream 4 is to attribute it. The monolith retains 338 bytes per object. |
| 2026-12-01 | **Workstream 3 built** ([details](#workstream-3-size-sensitive-experiments-in-three-modes-to-10⁶-objects)): the six size-sensitive experiments run in all three modes through the runner, at the plan's five sizes (3·10⁶ exploratory in the cold experiments), with the generator's locality as a factor and both heaps. Every mode runs at one **equal heap** (full: 1 GiB); a monolith that does not fit is recorded as an `OutOfMemoryError` result; every monolith cell also runs at a **large heap** (full: 12 GiB), labelled `large`. Reads follow references one hop, so locality matters, and draw from a fixed hot set (W = 64), uniform or Zipf. The JMH microbenchmarks move from `BenchmarkModel` to the extended generator and gain the hand-split, reversing the decision in [Open question 1](#open-questions). The extended library has no shelf level, so the granularity sweep's shelf-sized level is a branch of about 10 objects. The five replaced harnesses are deprecated. |
| 2026-12-01 | **Quick tier in CI:** a separate `equivalence` job in `ci.yml` runs the equivalence suite's quick tier on pull requests, on pushes to `main` and by hand (not on other branch pushes; it takes minutes), and uploads `equivalence.csv`, `summary.txt` and any divergences. A fresh-lookup divergence or nondeterminism fails the job. |
| 2026-12-01 | **JMH built:** `small-update` and `reference-hop` in `src/jmh/java`, found by the runner through `ServiceLoader`, smoke-tested in CI by a separate `-Pjmh` step. |
| 2026-12-01 | **Workstream 4 built and run once at full size** ([details](#built-heap-breakdown), [report](results/derived/2026-12-01-5a174b2/heap-breakdown.md), raw data in `results/raw/2026-12-01-5a174b2/`; one fork per cell). Heap dumps are split by a checked-in dominator analyser instead of MAT, and JOL is not used ([deviations](deviations.md)). **The proxy stubs grow linearly with N, in Tessera and the hand-split alike**: about 740 B per partition under `SHARDED` and 2,220 B under `ROOT`, which accounts for the second pilot's signal against H1. **Tessera's metadata also grows linearly with N once warm** (its 256 sidecar shards each hold P / 256 entries), at about a tenth of that. **Tessera retains evicted partitions' objects** (EMF's `unload()` proxifies in place and the parent still holds the old root), so eviction does not bound its heap; the fix needs its own reviewed change ([guardrail 1](#guardrails)). |
| 2026-12-01 | **Eviction fix: evicted partitions are released after a cold reopen.** On unload, Tessera swaps an empty proxy into the parent's list so the evicted tree can be collected; the swap missed when the parent was a proxy, which it is for any partition loaded from disk whose containment has a serialized container reference (the extended library's `parentBranch`). `ManagedResource.doUnload` now finds the live parent, without loading anything, before EMF's unload clears the container. A separate change to `src/main` ([guardrail 1](#guardrails)), with a regression test; the equivalence suite's quick tier passes. Heap results after eviction collected before it include the retained trees (`M_resident.evicted_subtree`). |
| 2026-12-01 | **Partition size is a factor of the heap breakdown** ([details](#built-heap-breakdown), [deviations](deviations.md)). At N = 10⁵ and 10⁶, partitions of 10 and 1,000 objects run beside the N sweep's 89, at R = 0, under both hub policies and in both split modes (16 more cells, 48 in all). The working set is held equal in objects (W = 570, 64 and 6 partitions), so the resident hot set does not move with the partition size. With N fixed the partition count moves on its own, so each term is fitted as a + b·N + c·P, and b (bytes per object) and c (bytes per partition) are reported beside the log–log slopes. H1's criterion is unchanged. |
| 2026-12-01 | **Heap breakdown rerun** with the eviction fix and the partition-size factor ([report](results/derived/2026-12-01-cb34fcc/heap-breakdown.md), raw data in `results/raw/2026-12-01-cb34fcc/`; 48 cells, one fork each). Under `SHARDED` every term's per-object coefficient is zero: Tessera's heap grows with the partition count, about 900 B per partition at `cold` and 1 KB after an eviction pass, and about 80% of that is EMF's (stubs, the root's entries, intern pools), which the hand-split pays to within 2%. Under `ROOT` the root's writers add about 17 B per object. Tessera's sidecar metadata is about 170–180 B per partition once every shard has been touched. No evicted tree is retained in any cell. |
| 2026-12-02 | **Third pilot: workstream 3's design, three modes, on the workstation** ([report](results/derived/2026-12-01-e600356/pilot.md), raw data in `results/raw/2026-12-01-e600356/`; 6 h 18 min for 1,440 forks). `cold-start`, `cold-random-read` (W = 64, B = 16) and `read-mix` (W = 8, B = 64) at N = 10⁴ and 10⁶, both hub policies, monolith (both heap series), hand-split and Tessera, 30 forks each, on the i5-4670K (JDK 21; equal heap 1 GiB, large heap 12 GiB). No fork failed, and every heap reading settled. **The gate passes:** all 80 cells within the 20% bound. **Fork counts for the confirmatory runs:** cold timings 20 (the floor), warm timings 10, memory 5 except the hand-split's sharded cells at 10⁶, which reach the cap of 50 (below). **Results** (exploratory: two sizes, a commit before the eviction changes of #31 and #32, which alter residency under B = 16): at 10⁶, Tessera is within 10% of the hand-split on every timing cell (0.90–1.02×), cold-starts in 8–21% of the monolith's time, and retains 8.7 MiB (`SHARDED`) or 24.5 MiB (`ROOT`) of heap against the monolith's 320 MiB; the read mix runs at 1.14× the monolith. At 10⁴ Tessera is up to 10% slower than the hand-split. **Two hand-split anomalies to explain before the confirmatory runs:** its retained heap in `cold-random-read` at 10⁶, `SHARDED`, is bimodal across forks (15 near 10.7 MiB, 15 near 12.0 MiB), which is what drives that cell to 50 forks; and in `cold-random-read` at 10⁴ it retains 3.0–3.2 MiB, about as much as the monolith, against Tessera's 0.9–1.1 MiB. `tools/research/pilot_report.py` now keys cells by heap series (it had pooled the monolith's two series into one cell), reads the per-series JVM entry, and shows sub-millisecond times in µs; the second pilot's report is regenerated with the same numbers. |
| 2026-12-02 | **Equivalence, second version: a jqwik property** ([workstream 5](#workstream-5-equivalence-test), [deviations](deviations.md)). Approved by the user: `TesseraEquivalenceProperties` replaces the custom suite, keeping its arms and dumps. jqwik generates the sequences, delta debugging shrinks a failing one, splits and merges join the operations, and the hand-split arm and the stale-handle condition leave the property. Its CI size (200 sequences of 50 operations) runs in every `mvn test`, so the separate `equivalence` job of `ci.yml` is removed. The long run goes through the runner (`--experiment equivalence`). |
| 2026-12-02 | **Five more Tessera bugs, found by the property and fixed** in [#31](https://github.com/sdybiec/Tessera/pull/31) ([findings](#findings) 5–9): a moved-then-promoted partition deleted, a merge leaving unsaved stale references, eviction saving a removed branch, removed subtrees leaving nested partitions, and a walk's load evicting the partition it was iterating. Each has a core test and a regression sequence. |
| 2026-12-02 | **Eviction spares what a reader is in the middle of** ([#32](https://github.com/sdybiec/Tessera/pull/32), [#33](https://github.com/sdybiec/Tessera/pull/33); finding 10). EMF's content iterators resolve one element ahead, so a load's eviction pass now also spares the partition loaded just before, and the last one loaded at each nesting depth; both modes, Tessera and the hand-split. **This changes what workstream 3's small-budget cells measure:** at B = 1 a read holds the root, the partition being read and the one read before it, 3 partitions, not 2 ([deviations](deviations.md)). The third pilot ran before it. |
| 2026-12-02 | **Two eviction APIs, from Part B:** `DefaultEvictionManager.suspend()`, a scope with no eviction for whole-model passes such as validation ([#34](https://github.com/sdybiec/Tessera/pull/34)), and `DefaultPartitionManager.hold(EObject...)`, which keeps the partitions of kept references resident ([#35](https://github.com/sdybiec/Tessera/pull/35)). Both in the configuration guide (§1.5, §1.7), with tested examples. Separate reviewed changes ([guardrail 1](#guardrails)). |
| 2026-12-02 | **Part B built: the [compatibility matrix](compatibility-matrix.md).** Nine EMF contracts in four columns (monolith, plain EMF on Tessera's partition files, Tessera with room, Tessera under a budget), each cell asserted by `ContractCharacterizationTest`. Tessera keeps the model, walks and opposites; under eviction it changes object references (adapters, identity, kept references), as the hand-split does, and holds keep them. Rows 2, 3, 5 and 7 are plain EMF's own behaviour on any split model. |
| 2026-12-02 | **Maven plugins pinned** ([#36](https://github.com/sdybiec/Tessera/pull/36)). CI failed twice to download the unpinned `maven-resources-plugin` 3.4.0, and once got HTTP 429 from Central; the default lifecycle plugins are now pinned. Central's rate limit still applies. |
| 2026-12-03 | **Injected storage failures** ([details](#workstream-5-equivalence-test), findings 32–36). A `FAULT` operation fails Tessera's n-th storage write or delete from then on, torn on files and whole on the object store; the property then requires that nothing in the logical model is lost and that the next save that succeeds leaves storage consistent. It found five Tessera bugs, all in what a failed write or delete leaves behind; each fix is a separate change ([guardrail 1](#guardrails)). |
| 2026-12-03 | **Two sessions on one store** ([details](#workstream-5-equivalence-test), findings 37–39). On object-store cells with plain access, an `OTHER` operation has a second Tessera session commit a content-only edit; this session refreshes what it wrote, or, with unsaved changes in the same partition, must report a conflict without overwriting the commit, which ends the sequence. It found two Tessera bugs (fixed, each a separate change, [guardrail 1](#guardrails)) and one gap left open: a merge deletes the merged partition's stored copy before the save writes its content elsewhere (finding 39). |
| 2026-12-03 | **The other session after a merge** ([details](#workstream-5-equivalence-test), findings 39–40). Finding 39 is fixed in Tessera: a merge leaves the merged partition's stored copy until the save, and the save conflicts rather than delete a copy another session changed. The property no longer holds the other session off after a merge; a partition this session deleted since its last save counts as an unsaved change. With merges left unsaved for longer it found one more Tessera bug, older than the fix (finding 40): a merge left its nested partitions naming the merged file as their parent. Each fix is a separate change ([guardrail 1](#guardrails)). 1,500 sequences on object-store cells with plain access pass. |
| 2026-12-03 | **Exhaustive short sequences** ([details](#workstream-5-equivalence-test), [how to run it](README.md#exhaustive-short-sequences)). The property samples long random sequences, and its failing ones shrink to two to six operations. `ExhaustiveSequences` runs every sequence of up to a depth instead, on a tiny model (5 small branches), with the same arms and checks, and adds two things the property left to chance: every storage write and delete of each passing sequence is failed in turn, and after every operation the stored model is read cold and must be the model as last saved, which is what a crash there would leave. Depth 2 runs in every `mvn test`; the long run is the runner's `exhaustive` experiment, at depth 3 by default, a fork a cell of hub policy, budget and storage. The result files gain a last column, `variant`, for the cell dimensions that have none (storage and access strategy). A crash inside a save is not checked: a save is not atomic across partitions. Depth 3 in all 16 cells (seed 1): the 8 with plain access, 87,548 sequences and 71,105 replays with a failed write, found no divergence; under EMF Transaction the four B = 4 cells found two Tessera bugs in undo (findings 41–42), each fixed as its own change ([guardrail 1](#guardrails)), and with the fixes nothing diverges in those cells either. It is exhaustive over a small alphabet of operations, not over the model. |
| 2026-12-04 | **Injected read failures** ([details](#workstream-5-equivalence-test), findings 48–55). A `FAULT_READ` operation fails Tessera's n-th storage read in the next operation; the exhaustive sequences fail every read in turn up to `exhaustive.readFaultDepth`. EMF hides a failed lazy load behind an unresolved proxy, and Tessera met the failure part way through its own changes. Tessera now reports it as a `PartitionReadException`, reads everything a change needs before it changes anything, and under EMF Transaction rolls the command back. Depth 2 with every read failed is clean in the four default cells, and depth 3 in all 16. |
| 2026-12-04 | **An EMF Transaction arm for workstreams 1–4** ([how it runs](README.md#running-experiments)). The performance scenarios (cold start, cold random read, the partition-size sweep's read phase, eviction budget, read mix, update and save, heap breakdown) run each cell in both access modes of spec §12.4, side by side, in a new last column, `access_mode`. Under `emf_transaction` every mode works in an EMF Transaction editing domain over its resource set: the monolith and the hand-split in EMF Transaction's own, Tessera in its strategy's. Each read is a read transaction of its own, and each edit a command recording undo, as an application's are. So the comparison between modes holds within an access mode, and the arm adds the cost an EMF Transaction application pays in each. A full run refuses to start without EMF Transaction unless `EXPERIMENT_ACCESS=PLAIN`. The sweep's persist phase (the initial partitioning) and the JMH microbenchmarks stay plain. The heap breakdown counts EMF Transaction's own objects as `M_metadata.transaction`, in Tessera and the hand-split alike. |
| 2026-12-05 | **What ADR 0015's EMF bookkeeping costs** ([design review, section 16](design-review.md#16-what-the-emf-bookkeeping-costs-2026-12-05), [how to run it](README.md#bookkeeping-cost)). The runner's `--bookkeeping map --bookkeeping emf` runs each Tessera cell of the performance scenarios under both bookkeepings in one run, sharing the prepared model, the EMF one with the variant `emf_bookkeeping`; `--mode` narrows a run to some modes. `bookkeeping_cost.py` pairs the cells. Cold start (22 cells, 20 forks a side) and update and save (40 cells, 5 forks a side), plain and under EMF Transaction, on the dynamic-EMF prototype: 120–130 bytes more heap per partition after a cold open (7% of what Tessera retains), opening within ±4% pooled but up to 2–3 µs per partition longer in some of the largest models, and no difference in the update and the save. The I/O of the save is identical. |
| 2026-12-05 | **The generated bookkeeping, with all its state, re-measured** ([design review, section 19](design-review.md#19-the-generated-bookkeeping-with-all-its-state-measured-2026-12-05)). All five performance scenarios, Tessera under both bookkeepings, plain and EMF Transaction, on commit `08f9c62`, with fewer forks than the full profile's. No measurable time cost anywhere (pooled ratios 1.00–1.03, every interval including 1). After a cold open the model retains 5.6% more heap, about 80–95 bytes a partition, down from the dynamic prototype's 7.2%; under an eviction budget it holds 0.1–0.2% more after the reads (the heap the reads retained had shown 1% less, because the model makes its records at open, before that scenario's first reading). `bookkeeping_cost.py` now pairs the read scenarios too. |
| 2026-12-07 | **H2's update-and-save grid built** ([how it runs](README.md#scenarios-and-their-metrics)). `update-save` gains change kinds X and O, k above 1 and the build session, with two columns appended to every result file, `changes` (k) and `session` (`cold_open` or `build_session`), the configuration's parameters `p.changes` and `p.session`. The grid: A, X, O and S at k = 1, cold open, both access modes (A and S at 10 forks, as before; X and O at 5); A at k = 4, 16 and 64, cold open, plain access, 5 forks; A at k = 1 and 16 in the build session, plain access, 5 forks. Not the full factorial of the plan's table (4 kinds × 4 k × 2 sessions), which would take several days a pass: k and the session are varied with change kind A, the primary outcome's. Details the plan left open: X re-points a branch's first loan of one of its own books to the next branch's first book; O moves the branch's first book by a shared writer to the next branch's first writer, so it changes three partitions, the shared writer's in the root under `ROOT` and in its region under `SHARDED`; the k changed branches are spread evenly from branch 2; under EMF Transaction each change is one command; the build session is built once a fork and changed back and forth by every iteration, so each changes as much as the first; it runs with plain access only. The prepared model no longer depends on what an update changes, so every `update-save` cell of a model shares one. |
| 2026-12-07 | **Minimum heap built** ([how it runs](README.md#minimum-heap)): `--min-heap` searches each selected configuration's minimum heap instead of measuring it, by geometric bisection from 32 MiB to 16 GiB, 3 forks a probe, as above. Details the plan left open, fixed before any data: "GC time" is the pause collectors' time (G1's young and full collections, not its concurrent cycles) over the workload's wall time, the copy of the model excluded; a probe fork runs the workload once, cold, and its settled-heap readings take one reading without `System.gc()`, so the collections counted are the workload's; a probe stops at its first fork that does not complete; the ends of the range are tried only when the search reaches them, and a workload that completes at the floor is reported there, flagged as an upper bound; the monolith's two heap series are one search. `heap-breakdown`, the experiments that time nothing and the microbenchmarks are refused. Results: `min-heap.csv`, and `min_heap` rows in `measurements.csv`. |
| 2026-12-07 | **Fan-out and full traversal built** ([how they run](README.md#scenarios-and-their-metrics)), the two exploratory H1 workloads of workstream 3, in all three modes, both hub policies and both access modes, at the five sizes, B = 64 for the split modes, 5 forks. `fan-out`: for 8 shared writers drawn from a fixed seed, read every book in `Writer.books`, recording the partitions the books span (`partitions_touched`), which grows with N under `ROOT` and is bounded by a writer region under `SHARDED`. `full-traversal`: every object under the root once, the monolith and the hand-split by `eAllContents()`, Tessera by `manager.walk(root)` (ADR 0014), as an application of each would walk, with `heap_peak` as the bound to read. In the smoke models every mode visits the same objects and the same books, and the two split modes make the same loads and unloads. |
| 2026-12-07 | **Fourth pilot: Tessera 2.0 on the workstation** ([report](results/derived/2026-12-07-9e58e25/pilot.md), raw data in `results/raw/2026-12-07-9e58e25/`; 6 h 22 min for 1,440 forks). Commit `9e58e25`, the released 2.0.0, whose `src/main` is the confirmatory runs' too. The pilot profile's cells (`cold-start`, `cold-random-read` W = 64, B = 16, and `read-mix` W = 8, B = 64, at N = 10⁴ and 10⁶, both hub policies, three modes, the monolith at both heaps), 30 forks each, plain access, with Tessera under the runner's defaults then, the map bookkeeping and `.properties` sidecars, not 2.0's (the EMF bookkeeping and XMI sidecars, `--bookkeeping emf --sidecars xmi`; their time cost measured at 0–3%, [design review §19–20](design-review.md)). No fork failed; every heap reading settled. **The gate passes:** all 80 cells at 10⁶ within the 20% bound, the largest spread 8.6%. **Fork counts for the confirmatory runs:** cold timings 20, warm timings 10, live heap at most 10; only `rss_peak`, context and not a primary metric, would want more (up to the cap of 50 in two cells). `read-mix` set no fork count of its own, so the full profile gave it 5; it now sets the warm floor, 10. **Exploratory results** (two sizes): the monolith's retained heap grows 99–102× from 10⁴ to 10⁶ objects (slope ≈ 1: the manipulation check's direction holds); the read mix's time is flat in every mode (0.97–1.02×). Tessera's retained heap in the read mix grows 20.7× under `SHARDED` (0.49 to 10.1 MiB, a log–log slope of about 0.66) and 40× under `ROOT`, as the hand-split's does (22.6× and 45.7×): the per-partition term of workstream 4, about 900 B a partition, 80% of it EMF's. By the 1.5× rule of H1 this fails, as the second pilot foresaw; how H1 is to be stated and judged ([Open questions](#open-questions) 2 and 5) is to be settled before the confirmatory runs. |
| 2026-12-07 | **`SHARDED` is H1's headline, and H1b is added** ([deviations](deviations.md)), after the fourth pilot and before any confirmatory data. [Open question 2](#open-questions) is answered: the headline H1 claim uses `SHARDED`, and `ROOT` is reported beside it. H1 and its rule stay as written and are reported whatever they show; the pilot expects them to fail. H1b, a secondary pre-registered outcome, fits `heap_used` at the heap breakdown's `touched` checkpoint as a + b·N + c·P per mode and claims b ≈ 0 for Tessera (its interval's upper bound under 2% of the monolith's retained bytes per object), the growth being c, bytes per partition, which the hand-split pays too; Tessera's c against the hand-split's falls under workstream 1's 25% rule. |
| 2026-12-07 | **The equivalence gate's first full-profile run fails** ([findings 58–60](#findings), raw data in `results/raw/2026-12-07-1b4ac23/`). Every cell diverged, in 70 minimal sequences: 67 were a gap in the harness's retry after an injected failure, when a write fault and a read fault were armed together, fixed; 3 are Tessera bugs under EMF Transaction, one of them (finding 58, an undo after a save) with no fault injected. Guardrail 6 holds the confirmatory results until they are fixed and the gate passes. |
| 2026-12-08 | **Open questions 3, 5, 6, 7 and 8 answered**, before any confirmatory data ([open questions](#open-questions), [deviations](deviations.md)). The host is the pilots' dedicated workstation (an i5-4670K, 23 GiB, Fedora 43, JDK 21); only the warm page-cache condition is reported. The thresholds are accepted with two changes: H1b's adequacy test allows a residual of 15%, not 10%, and H2's bytes-written condition gets a tolerance, a log–log slope whose CI lower bound is at most 0.10. Heap dumps are not archived. The plan is linked from the docs site's navigation. Scope (7) is answered as the grid is built: EMF Transaction is a factor, both access modes measured in workstreams 1 to 4; the object store is left to a follow-up. Open question 4 remains, no reviewer of the hand-split being named yet; the runs start without the review, on a written commitment to re-run every hand-split cell a change from it can affect. The primary outcomes are judged under plain access, the headline, with EMF Transaction reported beside them. |
| 2026-12-08 | **The equivalence gate passes on 2.1.0** ([findings](#findings), seventeenth round; raw data in `results/raw/2026-12-08-96ec048/`): 20,000 sequences in all eight cells, no divergence. The confirmatory runs stay on 2.0.1, whose gate passed in the sixteenth round. |
| 2026-12-09 | **The confirmatory runs measure 2.1.0, not 2.0.1**, decided before any confirmatory data ([runbook](confirmatory-runs.md)). 2.1.0's `src/main` is 2.0.1's plus the stores' listing (`PartitionStore.list`, `DefaultPartitionManager.storedPartitions()`): new methods that no workload calls, with no existing path changed, so the fourth pilot's verdict and fork counts carry over. Its gate is the seventeenth round's. The runbook checks out the `v2.1.0` tag (`b1ea4c5`), and `confirmatory.sh check` warns if Tessera's code is not that tag's. **Not applied** (2026-12-11): the runs had begun on `v2.0.1` the day before and measured it throughout ([deviations](deviations.md)). |
| 2026-12-11 | **The confirmatory runs complete, on 2.0.1** (`c6d3fa2`; [deviations](deviations.md)): 20 steps, 2026-12-08 to 2026-12-11 on the pilots' workstation, every checksum verified, no step missing, 50 forks out of memory (corrected 2026-12-13 from "60", a miscount) where the plan records it as an outcome (the monolith at 3·10⁶; fan-out under `ROOT` at 10⁶ in both split modes). Judged by the rules as written ([results](#confirmatory-results), [report](results/derived/2026-12-11-c6d3fa2-confirmatory/confirmatory.md)): H1 against, as predicted; H1b against, on its adequacy test; H2 against; H3 consistent. The manipulation check fails as written. |
| 2026-12-13 | **Tessera's save-time overhead traced** (exploratory; [follow-up](#follow-up-tesseras-save-time-overhead), raw data in `results/raw/2026-12-13-9c73c81-save-overhead/`): in the 7× cell, the save's check that each reference into an unloaded partition is still current reads that partition's location-index shard, about N / 256 object IDs. It costs 2.0 ms at 10⁴ and 3.5 ms at 10⁶, and is all of the save's growth with N; about 1.8 ms remains without it. Fixes are compared in [a proposal](proposal-save-location-check.md). |
| 2026-12-13 | **The exploratory steps analysed** ([exploratory steps](#exploratory-steps); [report](results/derived/2026-12-11-c6d3fa2-confirmatory/exploratory.md), `tools/research/exploratory_report.py`). Steps 9, 12, 13 and 15 to 20, scripted after the data and deciding nothing. No verdict changes under generated objects. Notable: memory after a full traversal is not bounded by B (Tessera 137.80 MiB, hand-split 37.86 MiB at 10⁶), and Tessera's save slope over N rises with the partitions changed. |
| 2026-12-14 | **Memory after a full traversal traced and fixed** (exploratory; [follow-up](#follow-up-memory-after-a-full-traversal), raw data in `results/raw/2026-12-14-c43f0d0-traversal-memory/`). Tessera's excess over the hand-split, about 100 MB at 10⁶ objects, was the location index keeping every loaded partition's object IDs, untrimmed because the walk ran outside any operation. Fixed after 2.1.0: a load drops the set, and a load outside any operation trims the sidecars. What grows in both modes is the handles each evicted partition leaves. |
| 2026-12-14 | **What evicted partitions leave reachable** (exploratory; [follow-up](#follow-up-what-evicted-partitions-leave-reachable), raw data in `results/raw/2026-12-14-facb403-fan-out-memory/`). The fan-out under `ROOT` grew because a loaded partition's cross-references kept dead copies of evicted partitions alive through their container chains; fixed after 2.1.0, each dead copy lets go of its container, and the fan-out completes at 10⁶ objects in 1 GiB. The hand-split's 138.80 MiB under EMF Transaction is EMF's detached-ID map left full of stale entries by a walk in one read transaction. |
| 2026-12-14 | **A long read under EMF Transaction no longer holds what Tessera evicts** (exploratory; [follow-up](#follow-up-what-evicted-partitions-leave-reachable), raw data in `results/raw/2026-12-14-6d4ef09-unrecorded-reads/`). Loads, unloads and the walk's resolves run in a read-only child transaction that collects no notifications; halfway through a walk at 3·10⁵ objects, 20.2 MB instead of 79.5. A walk with `eAllContents()` still holds what it resolved. |
| 2026-12-14 | **Read latency and heap at small partitions traced** (exploratory; [follow-up](#follow-up-read-latency-and-heap-at-small-partitions), raw data in `results/raw/2026-12-14-3a69d1f-read-latency-heap/`). At 10 objects a partition, two thirds of Tessera's partition load at 10⁶ objects is two sidecar shard reads, the location check before resolving and the catalog lookup; a shard grows with the model. H1b's extra cost per partition is mostly sidecar shards the working set read, counted as resident objects, bounded by the sidecar budget since #156, plus a bookkeeping record of about 90 bytes for every partition. |
| 2026-12-14 | **The equivalence gate passes after 2.1.0's memory fixes** ([findings](#findings), eighteenth round; raw data in `results/raw/2026-12-14-a41a287/`): 20,000 sequences on `a41a287`, with #156, #157 and #158, every cell clean. |
| 2026-12-14 | **What one shard read costs, and the catalog lookup measured** (exploratory; [follow-up](#follow-up-read-latency-and-heap-at-small-partitions), raw data in `results/raw/2026-12-14-a41a287-shard-read-cost/`). A shard read costs 0.1 to 0.3 ms plus what its size adds: a 55 KB location-index shard 1.6 to 2.4 ms once compiled. The catalog lookup on a first load can safely take the holder's model (R4; both suites pass), but skipping it left read time within the noise. Corrects the read-latency row's "two thirds": that was of CPU samples in fresh JVMs; once compiled, the two shard reads are about 2 to 3 ms of an 8 ms load. |
| 2026-12-14 | **T1 tested: more location-index shards** (exploratory; [follow-up](#follow-up-t1-more-location-index-shards), raw data in `results/raw/2026-12-14-42be5e4-t1-location-shards/`). 4,096 shards instead of 256 cut the read cell at 10⁶ objects by about 30% and halved the save's growth with N, but did not remove it, and slowed the read cell at 10⁴ (more, smaller shards mean more reads). T1 is partly supported; the cost is reads × (fixed cost + shard size). |
| 2026-12-18 | **The equivalence gate passes on `main` with both fixes** ([findings](#findings), twenty-seventh round; raw data in `results/raw/2026-12-18-26d356a/`): 20,000 sequences on `26d356a`, the merge of #204, every cell clean. The first round on code with both the stale-write guard fix (#203) and the undo-history fix (#204); the round for the next release. |
| 2026-12-18 | **The equivalence gate passes with the undo history holding only what a command changed** ([findings](#findings), twenty-sixth round; raw data in `results/raw/2026-12-18-0e99be4/`): 20,000 sequences on `0e99be4`, the head of `claude/history-holds-edits` (#204), every cell clean. Under EMF Transaction a command no longer keeps the partitions it only read loaded for its undo. |
| 2026-12-18 | **The equivalence gate passes with the stale-write guard covering one-way references** ([findings](#findings), twenty-fifth round; raw data in `results/raw/2026-12-18-f0a4988/`): 20,000 sequences on `f0a4988`, the head of `claude/stale-write-one-way` (#203), every cell clean. A write to a one-way reference of a dead copy now throws `StaleObjectException`, and nothing the harness compares changed. |
| 2026-12-17 | **The equivalence gate passes on the 2.5.0 release commit** ([findings](#findings), twenty-fourth round; raw data in `results/raw/2026-12-17-3da706e/`): 20,000 sequences on `3da706e`, the head of `claude/release-2.5.0` (2.4.0's code, which was never released, with the EMF.Edit helpers and Bindery's fixes from #196), every cell clean. It supersedes the twenty-third round as the round for 2.5.0. |
| 2026-12-17 | **The equivalence gate passes on 2.4.0's code with the eviction events** ([findings](#findings), twenty-third round; raw data in `results/raw/2026-12-17-0d7f1a0/`): 20,000 sequences on `0d7f1a0`, the head of #187 (ADR 0019's events, and `current` following a moved object), every cell clean. It supersedes the twenty-second round as the round for 2.4.0. |
| 2026-12-17 | **The equivalence gate passes on 2.4.0's code** ([findings](#findings), twenty-second round; raw data in `results/raw/2026-12-17-1a4523a/`): 20,000 sequences on `1a4523a`, the save journal with the format marker, every cell clean. `main` at the release, `810d603`, has the same source. |
| 2026-12-17 | **The equivalence gate passes on the save journal, after one failed round** ([findings](#findings), twentieth and twenty-first rounds; raw data in `results/raw/2026-12-17-9a813c4/` and `results/raw/2026-12-17-433147c/`): the round on `9a813c4` diverged 37 times (a harness error, a recovery bug that deleted a committed journal it could not read, and an error that lost its cause); after the fixes, 20,000 sequences on `433147c`, every cell clean. |
| 2026-12-17 | **The equivalence gate passes after the bookkeeping fix and the deferred-ID default** ([findings](#findings), nineteenth round; raw data in `results/raw/2026-12-17-e21cce7/`): 20,000 sequences on `e21cce7`, with #170, #171 and #172, every cell clean. |
| 2026-12-16 | **Registering a partition was quadratic in the EMF bookkeeping** (exploratory; raw data in `results/raw/2026-12-16-c22e688-emf-register`). Profiling the workbench bench found three quarters of partitioning a 10⁶-object model into 88,000 partitions spent in `EmfBookkeeping.register`: its `registered` list is generated unique, so each registration scanned the whole list. Fixed by appending a record that holds no partition without the scan (a record is listed exactly while it holds one). The H3 reference cells (Tessera, `SHARDED`, medium, plain, 10⁶, `--bookkeeping emf --sidecars xmi`) on a cloud machine, before (`9d17baf`) and after (`c22e688`): persist at s = 10 58.54 s → 13.32 s, at s = 89 7.77 → 7.33, at s = 1,000 6.32 → 6.11; p95 reads unchanged (11.08 → 10.81, 8.61 → 7.94, 14.80 → 14.86 ms). The confirmatory run measured 2.0.1 with this cost in it: its persist time at s = 10 (84.97 s) includes it. |
| 2026-12-16 | **Tessera defers ID references by default** (exploratory; raw data in `results/raw/2026-12-16-defer-idrefs-default`). Tessera's resource set loaded partitions with EMF's default, which resolves an ID reference met before its target by searching the partition; the study's runner set `OPTION_DEFER_IDREF_RESOLUTION` for every mode, so the study measured Tessera with an option it did not ship with. The manager now sets it by default, and every partition load takes the resource set's load options. The workbench bench at 10⁶ objects, with no option of its own, before and after: p50 read at s = 1,000 11.12 → 5.00 ms, p95 23.71 → 13.89 ms; s = 10 and 89 and persist times about unchanged. |
| 2026-12-15 | **Withdrawn (2026-12-16): "H3's read ranking on current code".** That row reported a rerun of the H3 reference cells that omitted the study's `--bookkeeping emf --sidecars xmi`, so it measured the map bookkeeping and `.properties` sidecars, not the study's cells. Rerun as the study ran them, at `9d17baf` on a cloud machine (raw data in `results/raw/2026-12-16-9d17baf-r3-runner-emf`), the cells give the study's ranking: fastest p95 reads at s = 89 (8.61 ms, against 11.08 at s = 10 and 14.80 at s = 1,000) and the lowest persist at s = 1,000, with ratios 0.73 to 1.08 times the confirmatory run's. Exploratory; the confirmatory result stands. Context in the workbench proposal's [settling of R3](proposal-workbench.md#settling-r3-the-result-written-after-the-run-2026-12-15-corrected-2026-12-16). |
| 2026-11-30 | **Smoke test in CI:** the runner's smoke profile runs in every default `mvn test` (a few seconds). |
| 2026-11-30 | **Monolith with IDs:** the monolith is saved with UUIDs, like Tessera's partitions. This is a deliberate change from the existing harnesses, so new numbers are not directly comparable with the README's. |
| 2026-11-30 | **Output:** smoke runs write under `target/`; only full runs write to `docs/research/results/raw/`. A full run allowed on a dirty tree is marked `-dirty`. Run metadata is `environment.json` (not CSV). |
| 2026-11-30 | **Memory method:** settled heap via repeated `System.gc()` and `MemoryMXBean`, GC deltas from `GarbageCollectorMXBean`s, and RSS where available ([Measurement methods](#measurement-methods)). `-XX:+AlwaysPreTouch` is dropped, because it makes RSS track the heap size. |
| 2027-01-01 | **The equivalence gate passes on `main` for 2.7.0** ([findings](#findings), twenty-eighth round; raw data in `results/raw/2027-01-01-21a25fa/`): 20,000 sequences on `21a25fa`, every cell clean. The first round on the run-time metrics (#218), the access listener (#219) and feature maps saved without loading what they link to (#225). |

## The claim under test

> With Tessera, the cost of ordinary EMF operations (memory, load, save) tracks the **working set**,
> not the model's **total size**.

"Tracks" is made testable here as a scaling statement: at a fixed working set, the cost's growth with
model size has a log–log slope near zero, and any size-dependent component is small, identified and
explained. The plan separates two claims a reviewer will want kept apart:

1. **Partitioning** makes cost track the working set. This is tested against a hand-written EMF split
   (workstream 1).
2. **Tessera** delivers that with acceptable overhead and without changing application semantics. This
   is tested by Tessera's overhead over that hand-written split, and by the equivalence test
   (workstream 5).

## Why the current evidence is not enough

The numbers the README showed before the confirmatory runs (a Benchmark section, since replaced by
[Measured results](../../README.md#measured-results), and the [Experiments](../../README.md#experiments) that
remain) come from the harnesses in
[`benchmark/`](../../src/main/java/com/humanfactor/emf/partitioning/benchmark/). They are honest about
being indicative, and these are the specific reasons a reviewer would reject them:

| Issue | Where | Consequence |
|---|---|---|
| One run per configuration, all in **one JVM**, configurations run back to back | `BenchmarkHarness.main` and the `*Harness` mains | JIT state, heap state and GC ergonomics carry over between modes; there is no variance estimate |
| "Peak heap" is `totalMemory − freeMemory` after three `System.gc()` calls, minus a baseline | `Bench.usedHeap()` | It is retained heap, not peak; it is a single sample; GC timing is uncontrolled |
| The monolith saves **without** IDs (plain `XMIResourceFactoryImpl`), while Tessera's partitions use UUID XMI | `BenchmarkHarness.newResourceSet`, `DefaultPartitionManager` | The two modes do not serialize the same information |
| Eviction is driven by hand (`touch` + `onMemoryPressure` after each read), not by `installEviction` | `BenchmarkHarness.randomReadPartitioned`, `EvictionBudgetHarness.run` | It does not measure what an application configuring Tessera would get |
| `BenchmarkModel` never sets `relatedBooks` (only `ReferenceCostHarness` chains one edge per branch) and has no IDs | `BenchmarkModel.populate` | There are no cross-partition references, which are the thing partitioning makes expensive |
| The largest model has 36,001 objects | `branchCounts = {50, 200, 800}` | The sizes span 1.2 decades, too few to show scaling |
| The only comparator is one monolithic XMI resource | all harnesses | It cannot separate "partitioning helps" from "Tessera helps" |

## Definitions

| Symbol | Meaning |
|---|---|
| **N** | Total model objects (all `EObject`s in the containment tree) |
| **P** | Number of partitions (resources) the model is split into |
| **s** | Partition size, in objects per partition (≈ N/P) |
| **W** | Working set: the number of distinct partitions a workload touches |
| **B** | Eviction budget: the maximum number of resident partitions (count), or bytes where stated |
| **H** | Session history: the number of distinct partitions touched since the session opened (H ≥ W once anything has been evicted) |
| **R** | Objects the application itself holds references to |
| **k** | Partitions changed between two saves |

**Modes** (the same three in every size-sensitive experiment):

- **Monolith**: one XMI resource holding the whole model.
- **Hand-split**: plain EMF resources and proxies, with no Tessera classes (workstream 1).
- **Tessera**: `DefaultPartitionManager` with eviction installed through `installEviction`.

## Hypotheses

| ID | Hypothesis | Primary prediction |
|---|---|---|
| **H1** | Memory tracks the working set | At fixed W, Tessera's live heap is flat in N (log–log slope ≈ 0); the monolith's grows linearly (slope ≈ 1) |
| **H2** | Save cost tracks changed partitions | At fixed k and fixed changed-partition size, save time and bytes written are flat in N |
| **H3** | Aggregate-sized partitions beat fine ones | At equal resident **bytes**, partitions of about 100–1,000 objects beat per-object partitions on persist cost and workload latency, and there is an interior optimum in s |
| **H4** | Partitioning is invisible to application code | The same edit sequence produces the same model, compared by persistent ID, monolithic or partitioned, at every checkpoint |

**Size-dependent terms predicted from reading the code.** The plan exists to measure these, not to
hide them. Each is a place where H1 or H2 could partly fail, and each gets its own measurement:

1. **The root aggregate.** The root partition holds the `Library.branches` list, with one entry (object
   or proxy) per branch partition, so it grows with P. With
   [`LibraryDataGenerator`](../../src/main/java/com/humanfactor/emf/partitioning/workload/LibraryDataGenerator.java)'s
   defaults it also holds the 20 shared ("system") writers. A book whose author is cross-partition
   (probability 0.2) points at one of them, and `Writer.books` is the opposite of `Book.author`
   (`extlibrary.ecore`). So the root's writers accumulate about 0.2 × (books) references, an O(N) term
   in a partition that is always resident.
2. **The registry scan on save.** `DefaultPartitionManager.saveAll()` iterates every *registered*
   partition (`registry.snapshot()`) to find the dirty ones. That is O(partitions registered), not
   O(k). In a session that built the model, every partition is registered.
3. **Handles left by eviction.** Eviction calls `resource.unload()`. The `Resource` stays in the
   `ResourceSet`, and its `DefaultPartition` stays in the registry. Memory for these handles grows with
   session history H, not W. A hand-written split has the same `ResourceSet` behaviour unless it
   removes resources.
4. **Sidecar shards.** The partition catalog and the reverse-reference index are spread over 256 shard
   files (`ShardedSidecar`), loaded lazily, each holding about P/256 entries. Once W reaches the
   hundreds, nearly every catalog shard is resident, an O(P) term the class documents at about 48 bytes
   per partition.
5. **Fan-out traversals.** `WorkloadDriver`'s `TRAVERSE` operation walks `author.books`. For a system
   writer, that list spans books in many branches, so its working set is not fixed. It is excluded
   from the fixed-W conditions and studied as a separate fan-out condition.

## Shared design

### Model generator

**Built** ([Open question 1](#open-questions), answered): `ExtendedLibraryGenerator` in
`src/experiments/java`, package `com.humanfactor.emf.partitioning.benchmark.data`, documented in
[README.md](README.md#model-generator). At `Config.defaults(seed, branches)` it reproduces
`LibraryDataGenerator.Config.scale(seed, branches)` object for object, from the same sequence of random
draws, and a test proves it. Its parameters:

- **Deterministic IDs.**
    - `assignIds` gives every object an `xmi:id` of the form `o<seed in base 36>-<index in base 36>`, in
      containment order, before partitioning.
    - `DefaultPartitionManager.captureIds` keeps an existing ID, so all three modes and every fork carry
      identical IDs. A test checks this by partitioning, reopening cold, and finding branches and books by
      their generated IDs.
- **Hub policy.**
    - `ROOT`: shared writers in the root, as today.
    - `SHARDED`: every `regionSize` branches get a *writer region* of their own, a library under the
      root's `branches` (so a partition), and their cross-partition authors come only from it. That bounds
      every partition's fan-in independently of N. A test checks the bound, and that under `ROOT` the
      root's fan-in grows with N.
    - Both are run, so the root-aggregate term can be measured and then controlled for.
- **Partition size.**
    - `withObjectsPerBranch(s)` sets each branch to exactly s objects in today's mix. Writers, books and
      borrowers each keep at least one, so the minimum is 4.
    - `forObjects` / `withObjects` pick the branch count for a target N.
    - Per-branch content stays fixed while N grows by adding branches, so k and W keep the same meaning
      at every N.
- **Cross-partition density.** `crossPartitionProbability` ∈ {0, 0.2, 0.5}. With
  `CrossAuthorTarget.OTHER_BRANCHES`, cross-partition authors are local writers of earlier branches, so
  `Book.author ↔ Writer.books` references also run branch to branch, as loans' items already do.
- **Object implementation.**
    - `LibraryMetamodel.dynamic()` uses dynamic EMF (`DynamicEObjectImpl`, from `extlibrary.ecore`).
    - `LibraryMetamodel.generated()` uses the generated `examples.extlib` classes, generated from the
      same `.ecore` with `containmentProxies="true"`.
    - Generated objects store features in fields and dynamic ones in a settings array, so their
      per-object memory differs. A test checks that both produce the same model.

With the current per-branch mix (1 branch, 8 writers, 40 books, 15 borrowers, 25 loans: 89 objects) and
21 root objects, N = 21 + 89 × branches.

| Target N | Branches | Books |
|--:|--:|--:|
| 10,000 | 112 | 4,480 |
| 30,000 | 337 | 13,480 |
| 100,000 | 1,123 | 44,920 |
| 300,000 | 3,371 | 134,840 |
| 1,000,000 | 11,236 | 449,440 |
| 3,000,000 (exploratory: hand-split and Tessera only) | 33,708 | 1,348,320 |

### What is held equal across modes

| Factor | Value for all three modes |
|---|---|
| Metamodel | `extlibrary.ecore` (dynamic), or `examples.extlib` (generated); one per run, recorded |
| Generator, seed, generator parameters | Identical; the generator's version is recorded |
| Object IDs | Identical, derived from the seed |
| XMI resource implementation | `XMIResourceImpl` with `useUUIDs() == true`, as Tessera's partition resources use |
| XMI load options | `XMLResource.OPTION_DEFER_IDREF_RESOLUTION = true` (`XmiOptions.LOAD`; see [Decisions](#decisions)) |
| XMI save options | The empty options map Tessera passes (`Collections.emptyMap()`; `XmiOptions.SAVE`) |
| Partition layout (hand-split and Tessera) | Same partition boundaries and identical file names (see workstream 1) |
| JVM flags | Identical per experiment: `-Xms = -Xmx`, `-XX:+UseG1GC`; the runner records the forks' actual flags and checks they match |
| Eviction budget (hand-split and Tessera) | Identical B in the same unit; the monolith has no budget, and that is listed |
| Dirty-partition policy on eviction | Save, then evict: Tessera's default `SAVE_THEN_EVICT`, and the same in the hand-split |
| Storage | Same filesystem, same directory depth, fresh directory per fork |

Any factor that cannot be held equal is listed under [Threats to validity](#threats-to-validity).

### Measurement methods

- **Time.** `System.nanoTime()` around the operation in a forked JVM. Time to build data and write it
  to disk is a separate *prepare* step, never inside a measured region.
- **Settled heap.** At each checkpoint:
    - Call `System.gc()`, pause 50 ms, and read heap used from `MemoryMXBean`.
    - Repeat until two consecutive readings each differ from the previous one by at most 1% or 256 KiB,
      for at most 10 rounds. The rounds taken and whether it settled are recorded with every reading.
    - The runner refuses `-XX:+DisableExplicitGC` and `-XX:+ExplicitGCInvokesConcurrent`, under which
      `System.gc()` would not run a full collection.
- **GC activity.** Collection counts and accumulated times from every `GarbageCollectorMXBean`, as
  deltas over the measured window. Pause collectors are reported separately from concurrent-cycle
  collectors (G1's `G1 Concurrent GC`).
- **Peak heap.** The maximum heap occupancy during the operation window, from a GC log. It depends on
  allocation rate and is reported as secondary. It is not implemented yet: settled heap does not
  capture it.
- **Limits of the memory method.** The README's [Memory method and its limits](README.md#memory-method-and-its-limits)
  covers them in full:
    - `System.gc()` is a request;
    - settled heap is the live set, not the peak;
    - small differences are noise;
    - the baseline includes the JVM and the runner;
    - collector time is not pure pause time;
    - RSS includes native memory and is Linux-only;
    - the page cache is not controlled.
- **Minimum heap.** The smallest `-Xmx` at which the workload completes, with GC time ≤ 25% of wall
  time. It is found by bisection from 32 MB to 16 GB, to a resolution of 8 MB or 5%, whichever is
  larger. This is the most reviewer-proof memory metric, because it needs no attribution or sampling.
  **Built:** the runner's `--min-heap` ([how it runs](README.md#minimum-heap)).
- **Process memory.** `VmRSS` and `VmHWM` from `/proc/self/status`, as context.
- **I/O.** Every mode's `ResourceSet` gets the same counting `URIHandler`, added from outside the
  framework to the front of its `URIConverter`. It counts files and bytes read and written. Tessera's
  sidecars also go through that converter, so they are counted on the same footing.
- **Not in timed regions.** `DefaultPartitionManager.statistics()` stats every registered partition's
  file, an O(P) filesystem walk. It is called only at checkpoints, outside timed regions.

### Statistics

- **Per cell.** Median, IQR, minimum, maximum and n. The 95% confidence interval of the median is a
  bootstrap (BCa, 10,000 resamples) over forks.
- **Between modes.** Ratios of medians, with bootstrap CIs.
- **Scaling.** The slope β of log(metric) against log(N) is estimated by Theil–Sen over per-fork values,
  with a bootstrap CI. β ≈ 0 is flat, β ≈ 1 is linear.
- **No outlier removal.** A fork that fails (out of memory, timeout or error) is a row with a status,
  never deleted.
- **Outcomes.** Each hypothesis has one pre-registered **primary outcome**. Everything else is reported
  as **exploratory**, so the paper does not have to correct for dozens of comparisons.
- **Manipulation checks.** Each experiment checks that it measured what it meant to:
    - the monolith's memory slope is about 1, or the memory measurement is broken;
    - the eviction count is above 0 when W > B;
    - the equivalence test actually exercised unloads and reloads.
- **Pilot.** Before the main runs, a pilot of 30 forks at two cells (N = 10⁴ and N = 10⁶, W = 8)
  estimates variance. Fork counts are then raised above the floors given below if needed, to reach a
  CI half-width of 5% of the median for time and 2% for memory, up to a cap of 50 forks.

## Workstream 1: hand-split EMF baseline

**Goal.** A baseline that represents what a competent team writes by hand: the same model and the same
resource layout as Tessera, using only EMF API.

**Built:** `HandSplitModel` in `src/experiments/java`, package `benchmark.handsplit`, and the
`hand-split` mode of every scenario. Plain EMF only: the class uses the JDK, EMF and its own package,
and a test (`HandSplitImportRuleTest`) fails if it names any other class of this project. The harness
passes in what it needs: the fragmenting references and the XMI options.

**Design.**

- **Resources.**
    - One `ResourceSet` with a UUID XMI resource factory; every resource has
      `setTrackingModification(true)`.
    - The initial split walks the model top-down. Each object held by a fragmenting containment reference
      (`branches`; `branches` and `books` at granularity `book`), and the model's root, becomes the root of
      its own resource. The object stays in its parent's list: EMF cross-document containment. Both
      implementations resolve containment proxies: `extlibrary.ecore` leaves `resolveProxies` at its default
      `true`, and the generated classes were generated with `containmentProxies="true"`. The constructor
      refuses a fragmenting reference that does not.
    - Moving an object between resources drops its `xmi:id`, and a UUID resource gives it a fresh one, so
      the split captures every ID first and puts it back afterwards, as Tessera does.
    - Opening the root resource and navigating loads the rest on demand, through EMF's own proxy
      resolution.
- **Layout parity.**
    - Files go to `partitions/` under the names Tessera's `DefaultPartitionUriResolver` gives the same IDs.
      The baseline re-implements that case-safe naming function, a threat noted below.
    - **Gate (passes):** `HandSplitParityTest` splits the same model with both and finds the same set of
      file names, every file **byte-identical**, at both granularities, under both hub policies, with
      dynamic and generated objects. Tessera's sidecars are not compared.
- **Eviction.** A hand-written LRU of loaded resources, under the same budget in the same unit as
  Tessera's: resources (the root counts 1) or on-disk bytes (the root counts 0). The root is never
  unloaded.
    - It runs on every load, from EMF's `isLoaded` notifications, as Tessera's `installEviction` does. On
      each load it evicts the least recently loaded resources until within budget. Each victim is saved
      first if modified (Tessera's default `SAVE_THEN_EVICT`), then unloaded.
    - **Ordered by load, not by access.** Under plain EMF navigation Tessera's LRU is ordered by load too.
      It reorders a partition only when it loads, or when application code calls `manager.resolve()`, and
      navigating to a loaded partition reaches neither. The baseline mirrors that, so a difference in
      results cannot come from the policy. `HandSplitModel.touch(EObject)` gives access order to
      applications that call it on every navigation; the workloads do not.
    - **No evicted tree left reachable.** EMF's `unload()` turns objects into proxies in place, and the
      parent's containment list still holds the old fragment root with its whole tree. The baseline swaps
      in a fresh, empty proxy, as Tessera does. Delivery is off on the parent and the proxy while they are
      linked, or EMF's modification tracking would mark the parent's resource modified.
- **Save.** Save every loaded resource whose `isModified()` is true.
- **XMI options.** One constant, `benchmark.XmiOptions`: `LOAD` (deferred IDREF resolution) and `SAVE`
  (empty, which Tessera's internal saves also use). Every mode uses it.
- **Size.** `HandSplitModel` is **249 non-blank, non-comment lines** (24 of them imports), tests
  excluded: a rough measure of what Tessera saves a team for these workloads alone. Application code
  calls into it at **5 places**: construction, `split`, `open`, `setBudget` and `save`.
- **What it deliberately lacks**, all work Tessera does (for Section 2 of the paper):
    - new fragment roots after the split (a new branch stays in its parent's resource);
    - moving objects between resources, and re-homing objects whose partition boundary moves;
    - reference repair: dangling proxies after a delete or a move, and cross-partition opposites kept
      consistent across unloaded resources;
    - the partition catalog (finding a partition by ID without loading its parents) and the
      reverse-reference index;
    - concurrency control and optimistic locking, and multi-host coordination;
    - crash-safe commits (manifests) and the storage abstraction (S3 and other object stores);
    - statistics, and the fairness and quota policies of the eviction managers.

    Workloads that need one of these, such as a move across partitions, are excluded from three-mode
    comparisons or run with documented manual handling. Which one is a per-workload decision, recorded in
    the design table.

- **The smallest budget, the same in both split modes.** With B = 1 the root fills the budget. Neither
  mode evicts the partition a load brings in during that load's own eviction pass, so a read keeps its
  partition, one over budget, until the next read loads another (`HandSplitModelTest`); likewise under
  a byte budget smaller than one partition. Both modes at first evicted it inside its own load, and the
  reader got an empty proxy. The equivalence suite showed that this broke Tessera whenever pins or
  held partitions filled the budget ([Findings](#findings)), and both modes were changed to match. B = 1
  cells measured before that change read nothing.
- **Fairness review.** The baseline's code is reviewed for competence before data collection, ideally
  by an EMF developer outside the project ([Open question 4](#open-questions)).

| | |
|---|---|
| **Hypotheses** | Attribution for H1 and H2 (partitioning versus Tessera); a code-burden reference for H4 |
| **Metrics** | All workstream 3 metrics in hand-split mode; baseline size in non-blank, non-comment lines, and the number of places application code must call into the split logic |
| **Independent variables** | As workstream 3 (the baseline is one level of the mode factor) |
| **Forks and iterations** | As workstream 3 |
| **Against the hypothesis** | Not a test by itself. If hand-split matches Tessera on memory and I/O, the paper must credit partitioning, not Tessera, for H1 and H2. If hand-split beats Tessera by more than 25% on a primary outcome at N = 10⁶, Tessera's overhead becomes a headline finding, and the term responsible must be identified from workstream 4 |
| **Deliverables** | Built: the baseline in `src/experiments/java`, the byte-identity gate as a test (passing), and the design note above, listing every deliberate omission |

## Workstream 2: repeated-run experiment runner

**Goal.** Every measurement runs in a fresh forked JVM, several forks per cell, with the environment
recorded and the raw data written once.

**Design.** Built so far: the scenario runner, the JMH microbenchmarks, the environment record, the
CSV outputs and both smoke tests. Usage and file formats are in [README.md](README.md). Still planned:
design tables, block randomization and the page-cache conditions, each marked below.

- **Two tools.**
    - **JMH** (built, in the test-scoped Maven profile `jmh`) for microbenchmarks that fit it.
        - **Built:** small-update save (`small-update`), and containment hop versus cross-reference resolve
          (`reference-hop`). Warm point reads are planned.
        - **Run:** the runner starts one host JVM per configuration with its flags and cleaned
          environment, and JMH forks `--forks` measurement JVMs from it with the same flags.
        - **Measurement:** average time, configured warmup and measured iterations, and `@Param` for mode
          and size.
        - **Output:** every measured iteration of every fork becomes a `measurements.csv` row, in `ns/op`.
    - **The scenario runner** (built: `ExperimentRunner`) for macro experiments that JMH does not fit:
      size sweeps to 10⁶, cold opens, minimum heap and heap dumps. It launches one child `java` per
      (configuration, fork), with exactly the configured flags. Variables in the environment that would
      add flags (`JAVA_TOOL_OPTIONS` and the like) are removed, and named in `environment.json`.
- **The runner's job.**
    - **Built:**
        - It expands each scenario's configurations for the selected profile (`smoke` or `full`).
        - It **shuffles the measurement forks** from a recorded seed.
        - It enforces a per-fork timeout.
        - It records every failed or timed-out fork in `failures.csv`, instead of dropping it.
    - **Planned:** a `design.csv` input, and blocked rather than plain randomization.
- **Prepare and measure are separate** (built).
    - A *prepare* fork builds and writes each configuration's model once into a cache directory.
    - *Measure* forks copy it to a fresh directory per iteration and open it cold. Build cost is
      measured in its own cells.
    - Inside a fork: warmup iterations (discarded), then measured iterations, each one recorded. Cold
      scenarios default to 0 warmup and 1 measured iteration, so every sample is a JVM that has never
      opened a model.
- **Page cache** (planned). Two conditions:
    - *warm*: one untimed read of every file before the measured fork;
    - *cold*: `drop_caches` before each fork.

    Cold needs root. Without it, only warm is reported, and that is stated.

- **Environment record** (built): one **`environment.json`** per run, beside the results.
    - **Recorded:**
        - JDK vendor and version, and the forks' actual JVM flags (`-Xms`, `-Xmx` and the GC chosen
          included), checked to be identical across forks, plus the collector names;
        - CPU model, logical processors, total RAM, OS, version and release;
        - the filesystem type of the work and results directories;
        - EMF bundle versions read from the jars' manifests, and the Tessera version;
        - git commit, the dirty flag and dirty paths, every seed, and start and end time.
    - **Planned:** CPU frequency governor and turbo state, transparent huge pages, VM or container
      detection, mount options, and load average at start.
    - **Never** a host name, a user name or an absolute path.
- **Dirty tree** (built). The **full** profile refuses to run from a dirty working tree (exit 2) unless
  `--allow-dirty` is given. An allowed run's directory ends in `-dirty`, and `environment.json`
  records the override and the dirty paths. Smoke runs and exploratory runs write to `target/`.
- **Output** (built): `measurements.csv` (one row per measured iteration and metric), `summary.csv`
  (count, median, quartiles, min, max and a 95% percentile-bootstrap CI for the median, per
  configuration and metric), `failures.csv`, `environment.json` and `sha256.csv`.
- **Seeds.** One data seed per N, the same across forks, so fork variance is measurement variance. Three
  additional data seeds run at N = 10⁵ and N = 10⁶ to check robustness to the data itself. The per-fork
  RNG seed for the workload is derived from (run seed, cell, fork).

| | |
|---|---|
| **Hypotheses** | None directly; this is the instrument all of them depend on |
| **Metrics** | The runner's own validation: re-running the existing `SmallUpdateHarness` and `ColdStartHarness` scenarios through it at the README's sizes. The aim is a variance estimate for the README tables, not to reproduce them exactly |
| **Independent variables** | None (instrument) |
| **Forks and iterations** | The runner defaults to 5 forks per configuration (`--forks` changes it). Confirmatory runs use these floors, raised by the pilot: **memory** 5 forks per cell; **minimum heap** 3 forks per bisection probe (success means 3 of 3); **cold single-shot timings** 20 forks; **warm steady-state timings** 10 forks × (5 warmup + 20 measured iterations); **heap dumps** 3 forks per cell |
| **Against** | If the pilot's between-fork spread for a primary metric exceeds 20% of the median at N = 10⁶, the environment is not fit for purpose: a noisy host, or an uncontrolled GC or page cache. That must be fixed before any confirmatory run |
| **Deliverables** | Built: the runner, the environment recorder, the CSV and summary writers, the cold-start scenario port, and the smoke test. Built since: the JMH microbenchmarks and their CI smoke test, and the remaining scenario ports (cold random read, granularity sweep, eviction budget), smoke-tested in every `mvn test`. Since: the pilot run and its report (`tools/research/pilot_report.py`). To come: warm point reads under JMH, and the analysis scripts that turn raw CSV into tables and figures |

## Workstream 3: size-sensitive experiments in three modes, to 10⁶ objects

**Goal.** Every experiment whose result depends on N, run in monolith, hand-split and Tessera modes,
from 10⁴ to 10⁶ objects.

**Workloads.**

| Workload | Description | Hypothesis |
|---|---|---|
| **Cold open + first access** | Open from disk and read one attribute in each of W partitions | H1 |
| **Steady-state read mix** (built: `read-mix`) | 10,000 operations of `POINT_READ`, `BROWSE` and `QUERY` over a hot set of W branches; no fan-out | H1 |
| **Fan-out traversal** (built: `fan-out`) | `TRAVERSE` through `author.books` (shared writers); W is not fixed | H1, exploratory |
| **Full traversal** (built: `full-traversal`) | Visit every object once with eviction on; time ∝ N in every mode; memory should be bounded by B | H1, exploratory |
| **Small update + save** (built: `update-save`, every change kind, k and session type below) | Edit k partitions, then save (change kinds below) | H2 |
| **Build + persist** | Generate and write the split model | Context, H3 |
| **Partition-size sweep** | Same N, different s (below) | H3 |

**H2 change kinds.**

- **A:** an attribute edit inside a branch.
- **X:** a cross-partition reference edit with no opposite (`Loan.item` to another branch's book).
- **O:** an opposite-maintaining edit across partitions (`Book.author` moved between writers in two
  branches). It dirties both, plus the root under hub policy `ROOT`.
- **S:** a structural add (a new loan), and a new branch, which is a new partition.

**H2 session types.**

- **Cold-open:** only touched partitions are registered.
- **Build-session:** every partition is registered. This exposes the registry scan.

**Independent variables and values.**

| Variable | Values |
|---|---|
| Mode | monolith, hand-split, Tessera |
| N | 10⁴, 3·10⁴, 10⁵, 3·10⁵, 10⁶ (3·10⁶ exploratory, hand-split and Tessera only) |
| W | 1, 8, 64, 256 |
| B | 64 partitions (so W = 256 > B tests that eviction bounds memory by B) |
| k (H2) | 1, 4, 16, 64 |
| Change kind (H2) | A, X, O, S |
| Session type (H2) | cold-open, build-session |
| Hub policy | `ROOT`, `SHARDED` |
| Partition size s (H3) | 1 (per book), ~10, ~100, ~1,000, ~10,000 objects, at N = 10⁵ and N = 10⁶, subject to the [fine-partition cap](#fine-grained-partitions-cap) |
| H3 budget | A **byte** budget (`DefaultEvictionManager.setSizeEstimator`), equal across s. A count budget would favour small partitions |
| Cross-partition probability (H3) | 0, 0.2, 0.5 |
| Object implementation | dynamic for the full grid; generated `examples.extlib` for the primary-outcome cells |

**Metrics.** Live heap, minimum heap, peak heap, RSS, operation time, and files and bytes read and
written. For Tessera also resident partition count, resolves and resolve misses, and saves, from
`statistics()` at checkpoints.

**Primary outcomes.**

- **H1:** the Tessera live-heap slope β over N ∈ [10⁴, 10⁶] at W = 8, B = 64, hub policy `SHARDED`,
  steady-state read mix. Its minimum-heap slope is reported alongside. `SHARDED` is the headline
  ([Open question 2](#open-questions), answered); `ROOT` is reported beside it as the measured cost of a
  model whose hub aggregate grows with N.
- **H1b** (secondary, pre-registered after the fourth pilot and before any confirmatory data;
  [deviations](deviations.md)): **where the heap that grows with N goes.** From `heap-breakdown`, under
  `SHARDED` at R = 0 and checkpoint `touched` (the W hot branches resident), `heap_used` is fitted per mode
  as a + b·N + c·P over every cell, the N sweep at 89 objects a partition and the partition-size cells
  (10, 89 and 1,000 objects a partition at N = 10⁵ and 10⁶), so that N and P vary apart
  (`tools/heap_breakdown_report.py`, `per-object-partition.csv`, 95% bootstrap intervals over forks). It
  claims: **b ≈ 0**, Tessera's heap at a fixed working set does not grow with the model's objects; what
  grows is **c**, bytes per partition, a cost of splitting the model into P partitions, which the
  hand-split pays too. Its outcomes are Tessera's b with its interval, and Tessera's c beside the
  hand-split's.
- **H2:** the Tessera save-time slope β over N at k = 1, change kind A, cold-open session.
- **H3:** steady-state read-mix p95 latency and persist time against s, at N = 10⁶ and an equal byte
  budget.

**Access mode.** Every primary outcome above, and the rules that judge it, is taken under **plain access**
(`access_mode` = `plain`), the headline. The same outcomes under EMF Transaction (`emf_transaction`) are
reported beside them, computed the same way, as the cost an EMF Transaction application pays; they do not
decide a hypothesis. Decided 2026-12-08, before any confirmatory data.

**Built** (the scenarios in `src/experiments/java`, the microbenchmarks in `src/jmh/java`; usage, columns
and metrics in [README.md](README.md#scenarios-and-their-metrics)). Six experiments, each in the three
modes, both hub policies, and the monolith at both heaps:

| Experiment | Cells (full profile) | Forks |
|---|---|--:|
| `cold-start` (cold open + first access) | 5 sizes; 3·10⁶ under `SHARDED` | 20 (3·10⁶: 5) |
| `cold-random-read` | K = 200 reads over W = 64 hot branches, B = 16; uniform and Zipf; 5 sizes; locality low and high at 10⁶ (`SHARDED`); 3·10⁶ (`SHARDED`) | 20 (3·10⁶: 5) |
| `small-update` (JMH, build-session) and `update-save` (cold-open) | edit one attribute / add one object (k = 1); JMH at 10⁴, 10⁵, 10⁶ (`SHARDED`); `update-save` at 5 sizes | 10 × (5 + 20) |
| `partition-size-sweep` (granularity) | partitions of 1 (book), ~10, 89 and ~1,000 objects at N = 10⁴, 10⁵, 10⁶ under the cap; persist and read phases; locality low and high at 10⁵ (`SHARDED`) | 10 |
| `eviction-budget` | N = 10⁵; B = 1, 4, 16, 64, 256, 1,024, all; 2,000 reads over every branch, uniform and Zipf; the monolith as reference | 10 |
| `reference-hop` (JMH) | containment hop vs. a reference into a cold partition; 10⁴, 10⁵, 10⁶ (`SHARDED`) | 10 × (5 + 20) |

Beyond the earlier ports:

- **Two heap series.** Every mode runs at the equal heap. A monolith that runs out of it is recorded
  in `failures.csv`: mode, size, `heap_series`, `xmx_mb`, `error_class` = `OutOfMemoryError`. Every
  monolith cell also runs at the large heap, so the paper can report both. Model-building (prepare)
  forks run at the large heap; they are not measured.
- **Locality** (`locality` column): high, medium and low keep 95%, 80% and 50% of a book's authors and
  a loan's items inside the referrer's partition (the generator's cross-partition probability 0.05,
  0.2, 0.5). Each model records the share realised over all its references.
- **New metrics:** `heap_peak` (the highest heap occupancy collectors reported during the operation),
  per-read latency percentiles, resources loaded, reloaded and unloaded, `write_amplification` against
  `logical_bytes_changed` (the changed object's own XMI element), the sidecar files and bytes written,
  and files deleted. Tessera's local configuration writes no manifest, so none is counted.
- **Constant working set.** Cold start touches one object; reads draw from a fixed hot set of 64
  branches; updates change one partition; the eviction sweep fixes N.

**Forks and iterations.** As in workstream 2: memory 5, minimum heap 3 per probe, cold timings 20, warm
timings 10 × (5 + 20).

**What counts against the hypotheses** (thresholds proposed; confirm in
[Open question 5](#open-questions)):

- **H1.**
    - The primary β's 95% CI lower bound is above 0.10, **or**
    - Tessera's median live heap at N = 10⁶ exceeds 1.5× its value at N = 10⁴ (same W, B and hub policy).

    Under hub policy `ROOT` a positive slope is *predicted*, from the root aggregate. It does not count
    against H1 if workstream 4 attributes it to the root aggregate and the paper scopes the claim
    accordingly, and it must be reported either way.

    H1 is judged by this rule as written, and its result is reported whatever it is. The fourth pilot
    already shows the retained heap at fixed W growing about 20× from 10⁴ to 10⁶ under `SHARDED`, in
    Tessera and the hand-split alike, so H1 is expected to fail; H1b says what the growth is made of.

- **H1b.**
    - Tessera's b has a 95% interval whose upper bound is above **2% of the monolith's retained bytes per
      object** (the monolith's `heap_retained_delta` in the confirmatory `read-mix` at N = 10⁶, W = 8,
      `SHARDED`, the equal heap, divided by N; about 335 B in the pilots, so about 7 B), **or**
    - the fit leaves more than **15%** of any cell's `heap_used` unexplained, so a + b·N + c·P is not an
      adequate description.

    The rule was written before it was tried on any data. Tried afterwards on the archived rerun
    `2026-12-01-cb34fcc` (code before 2.0, one fork a cell, `heap_used@touched`, `SHARDED`): b = −1.6 B per
    object for Tessera and −0.2 for the hand-split, both about 0; c = 987 and 827 B per partition (Tessera's
    19% above); the fit leaves at most 2.4% of a hand-split cell unexplained, but 13.2% of one of Tessera's
    (N = 10⁶ with partitions of 1,000 objects: 8.72 MiB against the fit's 7.57), so that run would have failed
    an adequacy test at 10%, the breakdown's residual tolerance, as first written. On 2026-12-08, before any
    confirmatory data, the bound was raised to 15% ([deviations](deviations.md)): the test is of whether three
    terms describe the heap, and a residual of 13% in one cell of a pre-2.0 run of one fork is the spread of
    that measurement, not a fourth term. `tools/heap_breakdown_report.py` reports each fit's largest residual
    share (`max_residual_share`).

    Tessera's c is compared with the hand-split's by workstream 1's rule: if Tessera's c exceeds the
    hand-split's by more than 25%, Tessera's per-partition overhead is a headline finding, and the term
    responsible is named from the breakdown's sub-terms. That is a finding about Tessera, not a test of
    H1b. Under `ROOT`, b > 0 is predicted (the root writers' references to every book, about 17 B per
    object in workstream 4's rerun) and reported.

- **H2.**
    - The primary β's 95% CI lower bound is above 0.10, **or** bytes written per save grows with N at
      fixed k beyond a tolerance: its log–log slope over N (Theil–Sen, with a bootstrap 95% CI, in each
      mode, change kind and k) has a CI lower bound above **0.10**, the bound the time slope is held to.

    The tolerance was added on 2026-12-08, before any confirmatory data ([deviations](deviations.md)). As
    first written, any growth counted, and some is expected that does not contradict H2: a save that
    changes an index entry rewrites that entry's sidecar shard whole, and a shard holds about P / 256
    entries, so its bytes grow with the number of partitions. Below the bound that term is reported, with
    its share of the bytes written at N = 10⁶; above it, it counts against H2 as any other growth.

    In build-sessions, a slope explained by the registry scan is reported with its per-partition cost
    (ns per registered partition). It does not count against H2 only if that cost stays below 10% of the
    save time at N = 10⁶.

- **H3.**
    - No interior optimum: the smallest s allowed by the cap has the best p95 latency **and** the lowest
      persist time at equal bytes, **or**
    - aggregate sizes (s ≥ 100) are within measurement noise (CIs overlapping) of the finest level on
      every primary metric.
- **Manipulation check:** the monolith's live-heap slope must have a 95% CI that includes 1 and
  excludes 0.5. If not, the memory instrument is not measuring the model, and no H1 conclusion is
  drawn.

### Fine-grained partitions: cap

**Proposal: at most 10⁵ partitions per model in confirmatory runs.** The per-book level (s = 1) then
runs at N ≤ 2.4·10⁵ (about 98,000 book partitions plus branches), and s ≈ 10 runs up to N = 10⁶
(P ≈ 10⁵). At N = 10⁶, s = 1 would be about 460,000 files. It runs at most once, as a single-fork
feasibility probe reported as exploratory.

**Why this cap:**

1. **H3 does not need s = 1 at 10⁶.** H3 compares granularities at equal N. Overlap across
   N = 10⁴ … 2.4·10⁵, more than a decade, is enough to estimate every level's slope.
2. **Past about 10⁵ files, the default flat layout measures the filesystem, not granularity.** All
   files go into one `partitions/` directory, so directory lookup, dentry cache and inode allocation
   costs dominate. The custom-layout constructor (a prefix-folded resolver) could avoid that, but
   making it a factor would double the matrix.
3. **Cost and footprint.** Each small XMI file takes at least one 4 KiB block, so 460,000 files is about
   2 GB of allocation per copy. Repeated across modes, forks, prepare caches and fresh directories,
   that exceeds a sensible local disk.
4. **The sidecars' own documentation puts the catalog at about 48 bytes per partition.** At 4.6·10⁵
   partitions that is a measurable, already-known term that would swamp the comparison.

## Workstream 4: memory split into four terms

**Goal.** Say which part of the heap grows with N at a fixed working set.

**The four terms.** Every live object at a checkpoint is assigned to exactly one term, by first-match
rules applied to a heap dump. Dumps come from `HotSpotDiagnosticMXBean.dumpHeap(file, live = true)` and
are analysed offline with Eclipse MAT in headless mode. The dominator tree attributes shared objects to
their common owner, so nothing is counted twice.

| Term | What it contains | Measured as |
|---|---|---|
| **1. JVM runtime** | Classes, the metamodel (`EPackage` and its contents), the EMF and JDK runtime, and the harness itself before any model is opened | Live heap at a checkpoint taken after loading classes and registering the metamodel, before opening the model (same fork) |
| **2. Tessera metadata** | `PartitionRegistry` maps and `DefaultPartition` objects; `Resource` handles of **unloaded** partitions; resident `ShardedSidecar` shards (catalog, reverse index); `statAccess` counters; concurrency-controller and eviction-manager structures; change adapters | Retained size of objects dominated by `com.humanfactor.emf.partitioning.*` instances, minus terms 3 and 4. Hand-split's equivalent (its LRU map and its unloaded `Resource` handles) is measured the same way |
| **3. Resident partition objects** | Model `EObject`s in loaded partitions; their feature storage (settings arrays, `EList`s, attribute values); each loaded resource's ID maps and UUID strings; proxies held inside loaded partitions (the root's branch list included) | Retained size of all instances of the metamodel's classes plus what they dominate, and loaded resources' ID maps |
| **4. Objects held by the application** | Objects reachable *only* through the application's holder, notably `EObject`s from partitions that have since been evicted (an unloaded proxy keeps its old subtree) | Retained size of the harness's application-holder object |

**Experimental conditions.**

- Mode (hand-split, Tessera; the monolith for terms 1 and 3 only).
- N ∈ {10⁴, 10⁵, 10⁶}, W ∈ {1, 64}, B = 64, hub policy `ROOT` and `SHARDED`.
- Session history H ∈ {W, 10·W}: touching more distinct partitions over the session at the same W, to
  separate the handle term from the working set.
- Application-held R ∈ {0, 1,000 objects}: the application keeps references to the last 1,000 objects
  it read, across evictions.

**Predictions to confirm or refute, per term.**

1. Constant in N.
2. Grows with H and, through catalog shards, with P once W is in the hundreds. It does not grow with N
   at fixed P.
3. Constant in N under `SHARDED`. Grows with N under `ROOT`, from the root aggregate.
4. Zero at R = 0. At R = 1,000 it can grow with the size of the evicted partitions those objects came
   from. This holds in hand-split and Tessera alike: it is how a partial-loading application can defeat
   eviction, and the paper should say so.

**Accessors.** None are needed for the primary analysis: heap-dump attribution works by class and
dominator, without framework hooks, and `statistics()` already exposes the registered and resident
partition counts. If dump attribution of the sidecar maps proves ambiguous, propose **one read-only,
documented addition** to `PartitioningStatistics`: the number of resident sidecar shards and the entries
they hold, with no behaviour change. It would be justified by term 2. It is a separate, reviewed change
in `src/main`, made before data collection and noted in the deviations log.

| | |
|---|---|
| **Hypotheses** | H1 (explains *which* term breaks flatness, if any) |
| **Metrics** | Bytes per term per checkpoint; per-term slope β over N; per-term slope over H |
| **Independent variables** | Above |
| **Forks and iterations** | 3 forks per cell (heap dumps are deterministic up to GC and allocation order; the spread is reported). Dump forks are never used for timing |
| **Against H1** | Term 2 or term 3 at fixed W, H, R and hub policy `SHARDED` has a slope whose 95% CI lower bound is above 0.10, or terms 2 + 3 at N = 10⁶ exceed 1.5× their value at N = 10⁴ |
| **Deliverables** | The dump-and-classify procedure (MAT queries checked into `src/experiments/java`), `memory-decomposition.csv`, and one stacked-area figure per mode |

### Built: heap breakdown

`heap-breakdown` runs the design above, adjusted as logged in [deviations](deviations.md). It runs
Tessera and the hand-split at N ≈ 10⁴, 10⁵, 10⁶ and 3·10⁶, with W = 64, B = 65 and R ∈ {0, 1,000},
under both hub policies, in 3 forks at the large heap. Each fork reads `M_runtime` (the settled heap
with an empty resource set and manager), then takes three checkpoints: `cold`, `touched` (the W hot
branches) and `evicted` (W further branches). Each checkpoint is a settled heap reading plus a live
dump, split in the fork by `benchmark.heap` (`HeapGraph`, `Dominators`, `HeapBreakdown`). Every term,
sub-term and the residual is its own metric ([how to read them](README.md#heap-breakdown)). The smoke
test requires the terms to sum to within 10% of the settled heap. The analyser matches MAT's shallow
and retained sizes exactly on the classes compared.

**First full-size run** (one fork; [report](results/derived/2026-12-01-5a174b2/heap-breakdown.md)).
Against the predictions:

1. Runtime: constant in N, as predicted (5.2 MiB).
2. Metadata: **refuted for Tessera.** Its sidecar shards grow linearly with N at fixed W: 256 shards,
   each holding P / 256 partitions' entries, stay loaded once touched. At `evicted` this is 55–73 B per
   partition. The registry and partition objects are flat. The hand-split's metadata is flat.
3. Resident: **refuted for `SHARDED`.** The root's proxy stubs grow linearly with N under both hub
   policies, at 1.05 stubs per partition under `SHARDED` and 9.0 under `ROOT`. With the root's ID-map
   entries and EMF's intern pools, the total is about 740 B (`SHARDED`) or 2,220 B (`ROOT`) per
   partition, the same in the hand-split. The hot set itself is flat (about 2.2 MiB for 64 branches).
4. Application: flat in N, as predicted (0.74 MiB at R = 1,000 in the hand-split). In Tessera the held
   objects are hidden inside retained evicted trees (next point).

Not predicted: **Tessera retained evicted partitions** (now fixed). The proxified tree
(`M_resident.evicted_subtree`, 1.84 MiB after 64 evictions) stayed until the branch was touched again;
the hand-split frees it. Tessera already swapped an empty proxy into the parent's list on unload
(`ManagedResource.doUnload`), but the swap missed for a model reopened from disk whose containment has
a container reference as its opposite (the extended library's `parentBranch`). Each child partition
saves that reference as an `href`, so a loaded branch's container is a *proxy* for the root, not the
live root whose list holds it, and EMF's unload then clears it. The fix finds the live parent before
the unload ([decision log](#decisions)); `EvictedPartitionTest` covers the case. After the fix, the
10⁴ `SHARDED` cell retains no evicted tree. The first full-size run above predates the fix, so its
Tessera `evicted` numbers include the term; it is reported separately and can be read out.

The residual is within 10% of the settled heap in 73 of 96 cells, and at most 18% at 3·10⁶. EMF's
global URI and string intern pools, which grow with the stubs, account for most of it; without them
the residual is at most 8.4%.

**Rerun with the fix and the factor** ([report](results/derived/2026-12-01-cb34fcc/heap-breakdown.md);
one fork per cell). Under `SHARDED`, b ≈ 0 for every term and c ≈ 900 B per partition at `cold` in
the heap (stubs 490, the root's own entries 155, intern pools 105); under `ROOT`, b ≈ 17 B per object
from the root writers' proxies to every book. Tessera's metadata is c ≈ 170–180 B per partition once
every sidecar shard has been touched. No evicted tree is retained.

**Partition size as a factor** (added after the first run). The N sweep keeps partitions at 89
objects, so N and the partition count P move together and the first run cannot say how much of a
term's growth is per object and how much per partition. At N = 10⁵ and 10⁶ the breakdown also runs
partitions of 10 and 1,000 objects (s ∈ {10, 89, 1,000}; P from about 100 to 100,000, inside the
[cap](#fine-grained-partitions-cap)), at R = 0, both hub policies, Tessera and the hand-split, 3
forks. The working set is held equal in objects, W(s) = 64 · 89 / s rounded (570, 64 and 6
partitions, about 5,700 objects), with B = W + 1, so the resident hot set does not change with s.
Each fork records P (`branch_partitions`). For each term, checkpoint, mode and hub policy the analysis
fits the cell medians as a + b·N + c·P by least squares (`tools/heap_breakdown_report.py`) and reports
b, bytes per object, and c, bytes per partition, with a bootstrap interval over forks in the
confirmatory analysis. The first run predicts c ≈ 740 B (`SHARDED`) and 2,220 B (`ROOT`) for
`M_resident` at `cold`, and b near 0. H1's criterion is unchanged; the decomposition says what a
failure of it is made of.

## Workstream 5: equivalence test

**Goal.** Show that the same edits give the same model, monolithic or partitioned. This is the hard
gate the spec already requires before any performance comparison is trusted
([§12.5](../emf-model-partitioning-spec.md#125-reporting)).

**Design.**

- **Two arms.**
    - A monolithic UUID XMI model and a Tessera model, generated from the same seed, with the same IDs.
    - Optional third arm: the hand-split, for the operations it supports.
- **Operations.** Weighted and seeded, in a stateful property-based test (jqwik `ActionSequence`, which
  shrinks a failing sequence to a minimal one), or a custom seeded generator with delta-debugging if
  jqwik is not used.
    - Set an attribute: title, pages, copies, category, loan dates, returned.
    - Add or remove a book; add or remove a loan; add a borrower.
    - **Move a book between branches**, which crosses partitions and exercises Tessera's re-homing.
    - **Change a book's author**: local or shared writer, across partitions, maintaining the opposite.
    - Point a loan's item at a book in another branch.
    - Reorder within a list.
    - Add a branch, which is a new partition. Remove a branch, only after removing inbound references,
      with the same semantics in both arms.
    - Save.
    - **Evict now**: Tessera with B = 1–2, so that partitions unload and reload constantly. A no-op for the
      monolith.
    - **Reopen**: both arms closed and reopened from disk in a fresh `ResourceSet` and a fresh manager.
- **Addressing.** Operations name objects by **persistent ID**. Before each operation both arms look the
  object up afresh, by walking the containment path of IDs from the root, using only the EMF API.
  No `EObject` handle is kept across operations in the default condition.
- **Checkpoints.**
    - Every 10 operations, both arms produce a **canonical dump**: one line per object, sorted by ID.
      Each line holds the object's class; container ID, containment feature and index; every attribute as
      a canonical string; and every reference as the ordered list of target IDs.
    - Every 50 operations, both arms save, reopen cold from disk and dump again. This catches persistence
      bugs that the in-memory comparison would miss.
- **Stale-handle condition**, reported separately. The test keeps `EObject` handles across operations,
  including across eviction, and compares the values read through them. This is plain EMF
  partial-loading behaviour (an unloaded object becomes a proxy), not necessarily a Tessera defect. The
  paper must state the result and scope H4 to it.
- **Determinism check.** Every seed runs in two separate forks, which must produce identical dumps.
  That catches iteration-order nondeterminism, for example over `HashMap`s.

**Built** (the second version; the first, a custom seeded suite, is described in the decision log and
found the bugs in [Findings](#findings) 1–4). Package `benchmark.equivalence` in `src/experiments/java`
(`EquivalenceRun`, `Op`, `Arm`, `Dump`, `Invariants`, `EquivalenceScenario`), and the property
`TesseraEquivalenceProperties` in `src/test/java`. How it departs from the design above
([deviations](deviations.md)), and why:

- **jqwik generates; delta debugging shrinks.** The property generates each sequence from the model's
  current state, one operation at a time (`ActionChain`). A failing sequence is shrunk by delta
  debugging over the operations as recorded, replayed exactly (`EquivalenceRun.minimize`), and written
  as a regression case. jqwik's own shrinking is off: it regenerates each state-dependent operation
  from a changed state, and with a planted one-operation fault it had not got below twenty operations
  after two minutes, where delta debugging reaches the one operation in about a second.
- **Two sizes.** The CI size runs in every `mvn test`: 200 sequences of 50 operations on a model of about
  500 objects, about 20 seconds. The long run goes through the experiment runner
  (`--experiment equivalence`; [README](README.md#equivalence-property)): in the full profile, 2,500
  sequences of 100 operations a cell, on 2,000 objects, one fork per cell of hub policy (`ROOT`,
  `SHARDED`) × budget (4, 64) × access strategy (plain, EMF Transaction), with its totals recorded as
  measurement rows. EMF Transaction is part of it: a full run refuses to start without it.
- **Checkpoints are operations.** Both arms are compared after every save, reopen, eviction pass, split
  and merge, which the generator draws among the edits, and at the end, saved and reopened cold. Every
  comparison after a reopen resolves every reference, and the end also checks invariants: no dangling
  reference, every opposite paired.
- **Tessera's own state is checked too** (added with the third round of findings). Right after a save,
  nothing is dirty or pending, and an eviction pass can bring residency down to the root. After every
  save and reopen, the persisted partitions, catalog and reverse-reference index agree with each other
  (`PersistedState`, which reads them back with plain EMF).
- **Storage is a dimension of the cell:** local files, or `S3PartitionStore` over an in-memory S3. The
  sidecars persist through the store as well.
- **Undo and redo** are operations on EMF Transaction cells (`UndoDriver`, whose implementation is in
  the profile's test sources): both arms edit as commands and undo or redo their last.
- **So are the access strategy and the eviction manager** (step 2 of the coverage plan). EMF Transaction
  wraps the arm's edits in write transactions and its dumps in read transactions; it is compiled only
  with `-Pemf-transaction`, so the property draws it only there, and CI runs the property with it fixed.
  The fair and weighted eviction managers group partitions three ways by a hash of their ID; after a save,
  an eviction pass may leave one partition per group beside the root.
- **Split and merge.** `SPLIT` promotes a book (or a branch merged earlier) to a partition of its own;
  `MERGE` inlines one back into its parent's. Both are no-ops for the monolith, so the logical model
  must not change.
- **Storage failures.** `FAULT n` fails Tessera's n-th storage write or delete from then on (n is 1 to 6),
  whichever operation makes it: a save, the save that ends an operation to evict, a merge's delete
  (`FaultInjector`). On files the failed write is torn, half its bytes reaching the file; on the object
  store a failed PUT writes nothing, as S3's writes are atomic; a failed delete deletes nothing. Tessera
  must report the failure, and lose nothing: the logical models are compared at once, and the invariants at
  rest checked. The checks that assume a save completed wait for the next save that succeeds, and then hold
  in full. A failure that left storage inconsistent and then crashed is not covered: that needs an atomic
  multi-partition commit.
- **Read failures.** `FAULT_READ n` fails Tessera's n-th storage read in the next operation, a partition's file or
  object or a sidecar shard, whatever reads it: a lazy load through a proxy, a split, a save, the save that ends an
  operation to evict. EMF hides a failed lazy load: it marks the resource loaded and empty, and its proxy resolution
  gives back the unresolved proxy. Tessera must report the failure, as a `PartitionReadException`, and lose nothing,
  and the operation must succeed when it is made again, as an application that is told to retry would. An edit
  under EMF Transaction, a command, must roll back, and is made again; Tessera's own calls are judged as after a
  failed write. Reads are not failed in plain edits: a plain edit is not atomic, and a read that fails part way
  leaves what was made before it, as in plain EMF. Nor in `OTHER`, the other session's commit.
- **Another session.** On object-store cells with plain access, `OTHER e` has a second Tessera session on the
  same store, as another host would open one, attach the model, make edit `e` and commit it; the monolith makes
  it too. The other session finds `e`'s objects in what is committed: one an unsaved change made leaves it
  nothing to edit, and the operation is skipped. Its edits change a partition's content only (an attribute, an
  order, a new borrower), so neither session changes the catalog, and the index only by dropping targets: Tessera
  has no way to refresh its sidecars after another host commits. Then, as an application told of the commit
  would, this session refreshes each partition the commit wrote that it holds loaded, and the arms are compared.
  Where this session has unsaved changes in such a partition, its save must instead throw `ConflictException`
  and leave the other session's commit in the store; the save is not atomic across partitions, so nothing can
  be compared after it, and the sequence ends. A partition this session has deleted since its last save (a
  merge, for one) counts as an unsaved change in it: the merged partition's stored copy stays until the save
  (finding 39), so the other session can commit to it, and this session's save must then conflict too. There is no
  other session while the store holds no consistent commit: after an injected failure, until a save succeeds.
- **Every short sequence.** Beside the random property, `ExhaustiveSequences` enumerates: every sequence of 1 to
  *d* operations on a tiny model (a cell under 110 objects: 5 branches of a few objects each, more partitions with
  the root than B = 4 keeps). Each step offers a fixed list of about 22 operations drawn from the state then, every
  type, on a few focus objects fixed at the start (two branches, a book in each, a loan), so that successive
  operations meet on the same objects; split or merge, whichever applies. A sequence that diverges is recorded once
  and nothing extending it is run. For each sequence that passes, each storage write and delete it made is failed
  in turn, by a replay with a `FAULT` before the operation that made it, and up to a depth set apart, each storage
  read too, by a replay with a `FAULT_READ`. And after every operation the stored
  model, read cold by a manager of its own, must be the model at an operation boundary since the sequence's last
  save (Tessera may have saved since, to evict): what a crash there would leave. That is not checked while the
  store holds no consistent commit, or another session's. A crash *inside* a save is out of scope: the save is
  not atomic across partitions, so Tessera promises nothing there. The alphabet is small on purpose, a few operands
  per type and not every one, as the count grows as its size to the depth: it is exhaustive over these
  operations, not over the model.
- **Two arms, fresh lookup only.** The hand-split arm and the stale-handle condition are gone from the
  property: the stale-handle condition is characterized in Part B, below, as a property of EMF's unload.
- **Kept from the first version:** B = 4 and 64 (the root counts toward B, and the widest operation needs
  the root and three partitions); pinning what an operation touches, as an application would; Tessera
  opened with `attachModel`; the steps of a removal derived from the monolith; resolving dumps.
- **Regression cases.** Each minimal sequence a failure produced is in
  `src/test/resources/equivalence/regressions/`, with a note on its cause and fix, and
  `EquivalenceRegressionTest` replays them all in every `mvn test`.

**Part B, EMF's contracts:** [compatibility matrix](compatibility-matrix.md). Nine contracts an
application relies on beyond the model's content (adapters, load notifications, traversals,
identity, validation, opposites, kept references), each in four columns: the monolith, plain EMF on
Tessera's partition files, Tessera with room, and Tessera under a budget. `ContractCharacterizationTest`
asserts every cell.

### Findings

**First round, the first version's suite (findings 1–4).** The first quick-tier runs diverged in the
fresh-lookup condition. Every divergence shrank to a few
operations, and each was a Tessera bug, not a harness one. All of them involve re-homing or eviction
in a session opened with `attachModel`, which no earlier test combined. Each minimal sequence is
replayed in `EquivalenceRegressionTest`, and each fix has a core-level test (`ReopenedReparentTest`).

1. **Saving under an eviction budget threw `ConcurrentModificationException`.** Minimal sequence:
   any move, then a save. The save looks for loaded resources that reference a moved object, meaning
   not to resolve proxies. But it read many-valued references through the live list, which resolves
   each element. So the scan loaded partitions, and each load evicted another partition while the
   scan was walking it.

    *Fix:* read through `basicIterator()`, as the reference-index scan already did.

2. **A moved book's referrers kept naming its old partition.** Minimal sequence: move a book to
   another branch, then save (or remove it). After a reopen, its writer's `books` no longer resolved.
    - The save only marked dirty the loaded referrers that held the book resolved. A referrer holding
      a proxy re-saved the stale href; an unloaded referrer kept it on disk.
    - The proxy rewrite that did exist skipped referrers not in the registry. After `attachModel` that
      is every partition not loaded yet. It also skipped the book's new partition.
    - Before the save, an opposite update could not find the book through the stale proxy.

    *Fix:* the save rewrites every referrer the reverse-reference index names, loading it if needed.
    A partition asked for an ID it does not hold looks in the other loaded partitions; IDs are unique
    in a model.

3. **Eviction got ahead of the save's maintenance.** Found by rerunning the quick tier on fixes 1 and
    2. Minimal sequences: move a book, then evict now; or add a branch, point a reference at one of its
       books, then evict now.
    - The partition holding the moved book, or the new branch, was saved and unloaded before `save()`
      reconciled it. By then the object was a proxy, so its referrers were never rewritten, and the
      branch was never made a partition.
    - An eviction save did not update the reverse-reference index, so later moves missed referrers
      that only an eviction had saved.

    *Fix:*

    - Eviction keeps resident a partition holding a new fragment root, or a moved object the
      reverse-reference index names referrers for, until `save()`. It already kept resident a partition
      whose save lost a store CAS.
    - Eviction saves update the index.
    - `save()` defers eviction until it has reconciled and saved.
    - Only moved objects have their referrers rewritten. EMF signals a move as a removal plus an add;
      a new object has no referrers on disk, and looking it up would build the index's whole reverse
      map on a save that only added objects.

    A resident set can therefore exceed its budget between saves, by the partitions that gained a moved
    object or a new branch since the last save.

4. **A load could evict the partition it was loading.** A first version of fix 3 kept every partition
   with any added object resident. The next quick-tier run failed lookups after a few additions at B = 4:
   the root and three held partitions filled the budget, so the eviction pass after each load evicted
   the only candidate, the partition just loaded. Workstream 1 had seen the same thing at B = 1 and
   recorded it as a property of the budget; it is a bug.

    *Fix:* the eviction pass a load triggers never evicts that partition
    (`DefaultEvictionManager.onAdmission`), so resident load can exceed the budget by that one
    partition, as the configuration guide already allows ("budget + partitions admitted since the last
    eviction pass"). The hand-split baseline gets the same rule, so the two split modes keep matching
    eviction semantics.

With all four fixes the first version's quick tier passed: 1,000 sequences, about 85,000 operations and 10,800
checkpoints per fork, with no fresh-lookup divergence, every sequence deterministic across two forks,
and unloads in every sequence (6.5 minutes on a 4-vCPU VM). As the design expected, the stale-handle
condition diverges in most of its sequences (233 of 248): a kept handle into an evicted partition is a
dead proxy.

**Second round, the jqwik property (findings 5–9).** The property adds splits and merges, and draws
reopens, evictions and saves among the edits. It diverged again, every divergence shrank to two to five
operations, and every one was a Tessera bug. All were fixed in [#31](https://github.com/sdybiec/Tessera/pull/31),
each with a core-level test (`RepartitionPendingEditsTest`, `RemovedPartitionTest`,
`NestedPartitionWalkTest`), and each minimal sequence is a regression case.

5. **A moved object promoted before the save lost its partition.** `reconcile` took the move's removal
   for a removal from the model and deleted the partition the object now roots. *Fix:* a removed object
   that has a container again is not deleted.
6. **A merge left unsaved references naming the deleted partition.** It rewrote the proxies only of
   referrers the persisted reverse index names. *Fix:* loaded proxies to the merged partition are
   rewritten too.
7. **Eviction saved a removed branch,** whose partition could reference an object removed after it
   (`DanglingHREFException`). *Fix:* a partition no longer in the model stays resident until `save()`
   deletes it.
8. **A removal left the partitions nested inside it** on disk and in the catalog. *Fix:* `reconcile`
   deletes them, loading any the session had not loaded.
9. **A walk's load evicted the partition it was iterating.** EMF's `unload()` proxifies in place, so the
   walk read dead proxies. *Fix:* an admission's eviction pass spares the loaded partition's ancestors;
   a partition loaded through a containment proxy is linked to its container only after its load
   returns, so its pass waits for the next admission.

**Part B (finding 10).** Characterizing `eAllContents` under a budget found that EMF's content iterators
resolve one element ahead, and that a load's eviction pass could unload that element before the walk
received it: at B = 2, a walk read 377 of 466 objects as proxies. *Fix:* the pass also spares the
partition loaded just before ([#32](https://github.com/sdybiec/Tessera/pull/32), one level
of partitions) and the last one loaded at each nesting depth
([#33](https://github.com/sdybiec/Tessera/pull/33)). Part B also led to two API additions,
not fixes: a scope suspending eviction for whole-model passes such as validation
([#34](https://github.com/sdybiec/Tessera/pull/34)), and holds keeping kept references
live ([#35](https://github.com/sdybiec/Tessera/pull/35)).

With fixes 5–9 the CI-size property passed six runs in a row on fresh seeds (1,200 sequences), and it
runs in every `mvn test` since.

**Third round, stronger checks and the object store (findings 11–16).** The property gained checks of
Tessera's own state, and the object store as a dimension. Every new failure reproduced on local files
as well; none was specific to the store. Each fix has a core-level test (`EvictionPersistenceTest`,
`NestedPartitionWalkTest`); the three minimal sequences that were kept are regression cases.

11. **Evicting a partition marked its parent modified,** so a model just saved had a dirty partition.
    Linking the fresh proxy for the evicted root into the parent's list notified on the proxy itself,
    where the containment has a container reference as its opposite, as the library's branches do.
    *Fix:* the proxy does not deliver while it is linked.
12. **A partition first written by eviction was missing from the catalog,** so a later session would
    take it for a model root. *Fix:* eviction's save records it.
13. **A merge dropped the merged partition's entry from the reverse-reference index.** Until the parent's
    next save, a target of the merged objects that moved was not held for re-homing, and its referrer
    kept a stale href. *Fix:* the entry is folded into the parent's.
14. **A partition root moved and then evicted before the save lost its partition.** Eviction detached the
    object the move recorded, and `reconcile` took that for a removal from the model. *Fix:* `reconcile`
    checks the partition's current root.
15. **A walk into an already resident partition, after a put-off eviction pass, could have that partition
    evicted under it** by the pass of a load inside it (finding 9's deferral left the pass without the
    parent). *Fix:* the manager records which partition holds each partition's root as a proxy, when the
    holder loads and when the partition is evicted, and tells the pass, which spares that parent and its
    ancestors.
16. **Eviction wrote a stale href** held by a reference made since the last save, to an object moved
    since its target's partition was evicted (finding 6's case, for a move instead of a merge). Reloaded
    with the moved object in the same file, the list held the object twice. *Fix:* before eviction saves
    a partition, stale proxies to pending moves are rewritten in it, and, for the objects moved into it,
    in every loaded partition.

With fixes 11–16 the CI-size property, at 2,000 sequences a run, passed every run on fresh seeds
(6,000 sequences in three runs, files and the store mixed).

**Fourth round, the access strategy and the eviction managers (findings 17–19).** The property
draws EMF Transaction, and the fair and weighted eviction managers, as well. CI had never built the
`emf-transaction` profile, so neither the transactional strategy's tests nor any test of the manager
under it ran there; the build job now runs the whole suite with it. Each fix has a core-level test
(`TransactionEvictionTest`, under the profile, and `EvictionPersistenceTest`), and each minimal
sequence is a regression case; the two found under EMF Transaction replay only with the profile.

17. **An eviction pass inside an EMF Transaction write transaction lost the transaction's moves.** The
    transactional change source delivers a transaction's changes when it commits, so an eviction pass
    before then, after an application moved an object and loaded another partition, saved and unloaded
    the partition the object had moved into: the move, reported at the commit, named a proxy, and its
    referrers' hrefs went stale. *Fix:* while a write transaction is open, eviction does not save a dirty
    partition (`ModelAccessStrategy.hasUndeliveredChanges`); clean ones are still evicted.
18. **A merge deleted its partition's file while hrefs to an object moved out of it still named the
    file.** The save re-homes a move; until then such an href names a file that no longer exists.
    Resolving it left an empty resource for the deleted file, which, under EMF Transaction, whose change
    recorder resolves a list whenever it changes, stayed marked loaded and hid the partition when a split
    created it again. *Fix:* the merge re-homes pending moves before deleting the file.
19. **Removing a branch left a new nested partition on disk** when that partition was still loaded and
    unsaved, kept resident by the fair manager's floor, but the branch had been evicted and reloaded:
    the reloaded branch holds a proxy for it with no file to load, and the walk for nested partitions
    skipped it. *Fix:* the walk takes a proxy naming a partition the session knows for that partition.

The round also corrected the harness: the persisted-state check counted a same-file `href="#id"`,
which XMI writes for an entry in a list that also references other files, as a reference to another
partition. With fixes 17–19 the property passed three runs of 2,000 sequences with the profile on,
one with EMF Transaction fixed.

**Fifth round, undo under EMF Transaction (findings 20–26).** Undo had to work under Tessera when an
application wants it, and be possible to turn off when it does not. A probe found the first two
findings; the property, with undo and redo as operations on EMF Transaction cells, found the rest.
The monolith arm makes its edits as commands on an editing domain of its own, and Tessera's undo
history holds at most B partitions, so B = 4 exercises its trimming. Each fix has a core-level test
(`TransactionUndoTest`, `UndoHistoryHoldsTest`), and each minimal sequence the property found is a
regression case.

20. **Tessera's writes were commands on the application's undo stack.** After a save or a split,
    the application's `undo()` undid Tessera's write instead of its own edit. *Fix:* Tessera writes
    in transactions of its own, not commands, recording no undo.
21. **An undo after an eviction was silently lost:** it replayed onto the dead copies EMF's
    `unload()` leaves. *Fix:* the domain's command stack holds the partitions its undo history
    changed, up to a limit (16 by default), and drops its oldest commands past it, so `canUndo()`
    turns false rather than an undo doing nothing. `setUndoEnabled(false)` turns undo off.
22. **An eviction pass inside a command was recorded with it,** and its undo put an unloaded tree
    back. *Fix:* no pass runs while a write transaction is open, the active one or an outer one.
23. **Undoing an edit of a cross-partition opposite listed the object twice:** EMF recorded the proxy
    the inverse update removed, and the undo restored it beside the live object. *Fix:* the recorder
    records the loaded object a proxy stands for, and no `RESOLVE`.
24. **Undoing a removal after the save brought back dead proxies:** the save had unloaded the removed
    partition. *Fix:* it detaches the content before deleting the file.
25. **The history's holds did not follow repartitioning:** a save made a new fragment root a
    partition, which was evicted under the undo of a move out of it. *Fix:* the manager tells the
    strategy after a save, a split and a merge, and the holds move with their objects.
26. **A redo brought back an added branch under a new id:** the save between undo and redo had made
    the undone branch, no longer in the model, a partition with a fresh id. *Fix:* the reconcile skips
    a new root in no resource.

**Sixth round, the partition invariants (findings 27–31).** The [design review](design-review.md) wrote down
the rules Tessera's in-memory state keeps between operations (`PartitionInvariants`), and the property now
checks them after every operation.

27. **A new partition's ID map named another partition's objects:** the save that made a new branch a partition
    recorded the ids of a book promoted inside it. *Fix:* fragmenting skips a child that already roots a
    partition.
28. **A removal undone and redone before the save left a nested partition on disk:** after the redo, EMF
    Transaction's change description holds the removed branch, and the save took a branch with a container for
    moved, not removed. *Fix:* a removal counts as a move only if the object's containers lead into the model.
29. **An undo after a merge put back a reference to the merged partition's deleted file:** the removed loan the
    undo kept held a proxy naming the book's old partition, which the merge rewrote only in loaded partitions.
    *Fix:* after a repartition, the undo history points the proxies in its recorded changes, and in the detached
    objects they would put back, at where their targets are now.
30. **Under `FORCE`, eviction lost a partition never saved,** and the save wrote its parent's reference to it
    dangling. Found by writing each partition's lifecycle down as checked transitions (design review, item 4).
    *Fix:* `FORCE` never discards a partition without a stored copy.
31. **An undo after the save lost a partition nested in the removed one, never loaded:** the save deleted its file
    while the removed branch held only a proxy for it. *Fix:* the save loads such partitions into the removed
    subtree before deleting them.

**Seventh round, injected storage failures (findings 32–36).** With `FAULT` among the operations, every
divergence was in what a failed write or delete leaves behind.

32. **A partition whose save failed looked saved:** EMF marks a resource saved once it has serialized it, before
    its output stream is closed or its bytes reach the store. A file write that failed at its close, or any
    failed PUT but a CAS conflict, left the partition clean, so the next save skipped it and eviction could
    unload it: its changes were lost, or a torn file was read back. *Fix:* a partition whose write fails is
    marked modified again.
33. **A failed partition delete left a half-deleted partition:** a merge whose delete of the merged partition's
    file failed left it registered, `DELETED` and loaded with no roots (on the object store, an unmanaged
    resource at its URI). *Fix:* the model lets go of the partition before its stored copy is deleted, and the
    next save deletes a copy that failed to.
34. **A failed delete stopped the plan's other deletions,** leaving a split book's partition under a removed
    branch registered, detached from the model, with no removal pending. *Fix:* every deletion runs; the first
    failure is reported after them.
35. **A failed delete of an emptied sidecar shard was swallowed:** the file kept the shard's old entries, and the
    catalog read back still listed a merged partition. *Fix:* the failure is reported and the shard stays dirty
    for the next save. The legacy single-file sidecar, deleted once after migration, is still deleted quietly.
36. **A queued delete was skipped for a partition made again:** a merge whose delete failed, then a split of the
    same branch, made the same partition; the save skipped the queued delete, expecting to write over the stale
    copy, but on the object store a new partition is written only where there is no copy, and the save
    conflicted. *Fix:* the save deletes every queued copy before it writes anything.

**Eighth round, two sessions on one store (findings 37–40).**

37. **A partition's index entry took on its loaded children's references:** the scan behind the reverse-reference
    index, and the proxy rewrites, walked a partition without resolving, but such a walk still descends into a
    child partition that is loaded. What the index recorded for the library depended on which branches were
    loaded at its save. *Fix:* the scans stop at a contained object in another resource.
38. **Every save rewrote the catalog shard of every partition it saved,** unchanged: a sidecar put marked its
    shard dirty whatever the value. Besides the needless write, with two hosts on one store the rewrite
    overwrote what the other had written to the shard. *Fix:* a put dirties its shard only when the value changes.
39. **A merge deleted the merged partition's stored copy before its content was saved elsewhere.** Until the
    save wrote the partition that now holds the content, the store had neither: another host read the branch
    empty, and a crash in between lost it. *Fix:* the merged partition leaves the model at once, and its stored
    copy is deleted last by the save, after the writes; until then a URI handler keeps this session from loading
    it. With the copy kept, the other session can commit to it in between, and the save's delete would lose that
    commit: on a store, the save first checks every copy it is to delete against the token this session saw, and
    conflicts, writing and deleting nothing, if one changed. Holding the other session off until the save is no
    longer needed.
40. **A merge left its nested partitions naming the merged file as their parent.** With a container reference, a
    partition names its parent by href in its stored copy, and in its root's container proxy once loaded from it.
    The merge rewrote cross-references to the moved objects, but not those container hrefs; reading the container
    later resolved a file that was gone (on main) or queued for deletion, which left an empty resource at its URI,
    and splitting the same object again then registered the partition twice. Found once merges stayed unsaved for
    longer, without the other session. *Fix:* the merge loads each partition nested directly in the merged one,
    resolves its container while the merged file is still loaded, and marks it for saving.

**Ninth round, exhaustive short sequences (findings 41–42).** Depth 3 in all 16 cells of the `exhaustive`
experiment: nothing diverged with plain access; both findings are under EMF Transaction at B = 4, in undo.

41. **A save that failed left the undo history not holding the partitions it had made.** The history is told to
    hold the partitions its commands' objects are in after a save's reconcile, which makes a new fragment root a
    partition; that call came after the writes, so a save that failed at a later write skipped it. The new
    partition, written and unheld, was evicted; the undo of the command that added its root changed a dead copy;
    EMF rolled the undo back and flushed the history, and the partition was left detached from its model. Found by
    failing every write of *add a branch, undo*. *Fix:* the history is told whether or not the writes succeed.
42. **The undo of a move lost the moved object once it was a partition of its own.** The history held the
    partitions of the objects a command changed: for a move, the two lists', not the moved book's. Split into a
    partition of its own, before or after the move, and evicted, the book the command's recorded changes refer to
    was a dead copy: the undo put that back and took the live one out, whose partition the save then deleted.
    Three operations, no failure injected. *Fix:* the history also holds the partitions of the objects a
    command's recorded changes refer to.

**Tenth round, reading the save, then a refresh operation (findings 43–46).** 43 to 45 were not found by a
run. Working out whether a split or a merge
should save at once meant reading what a `refresh` does between a split or a merge and the save, and after a
save that failed part-way. The property and the
exhaustive sequences refreshed only to recover from a conflict, so neither reached these; depth 4 in the eight
B = 4 cells, run the same day, is clean without them. The property and the exhaustive sequences then gained a
`REFRESH` operation, applied only while nothing has been edited since the last save, so that it drops no edit.
At depth 3 in one cell (`SHARDED`, B = 4, files) it found 43 to 45 on the code before their fixes, and on the
code after them, a case of 44 and finding 46. In all 16 cells it then found a case of 43 and a torn file the
fix of 46 left behind; with those fixed, depth 3 is clean in all 16 cells (208,866 sequences). Each is
reproduced in `RefreshAfterRepartitionTest` or `FailedSaveTest`.

43. **A refresh after a split or a merge was saved with references to where their targets had been.** A split
    and a merge point every reference to the objects they move at the objects' new partition, when they are
    called. A refresh after that reloaded a stored copy whose references name the old one, and the save stored
    them as they were: naming a partition that no longer held the object, or a file the save deleted. A session
    that had not loaded the partition holding the object could not resolve the reference; one that had, found
    the object by its ID, which is why no check saw it. The same for a nested partition's reference to its
    container. Three operations, no failure and no second session: *merge, refresh a referrer, save*. *Fix:*
    after reloading, `refresh` points the copy's proxies at where their targets are now.
44. **A refresh of the partition a split came out of left two copies of the split objects.** The reloaded copy
    holds them, and the split's partition, still registered, held them too and was saved: a reference led to
    one copy and the containment to the other. The same when another session had merged a partition back and
    this session refreshed its parent, and when a merge the refresh undid brought back a partition the split
    had come out of: *merge a branch, split its book, refresh the root*. *Fix:* a partition whose root a reloaded
    copy holds itself leaves the model, as a merge into the refreshed partition was already undone (#65).
45. **A refresh after a save that stored a merge and then failed brought the merged partition back.** The save
    had written the partition that took in the merged content, and failed at a sidecar; the queued delete still
    counted as an unsaved change, and a refresh of that partition undid it, beside a stored copy that already
    held the content. The merged partition then stayed, with its file and its catalog entry. *Fix:* a merge is
    no longer undone once the partition that took in its content is written.
46. **A refresh that undid the merge of a partition never saved failed to load it.** *Split a book, merge it
    back, refresh the branch*: the merge queued the delete of a stored copy the book's partition never had, and
    the refresh, undoing the merge, loaded that copy, which threw. Found by the `REFRESH` operation. *Fix:* the
    merge of a partition never saved queues no delete, unless a save that failed writing the partition left a
    torn file: that one is deleted at the next save, and no refresh or release brings it back. (The first fix
    queued nothing at all, and left the torn file an orphan; depth 3 in all 16 cells found it at once.)

The `REFRESH` operation is not applied after a failed write to a file until a save succeeds: a failed write to a
file is torn, and nothing reloads a torn file. `refresh` of a partition whose stored copy is torn throws, and
leaves the partition unloaded: what it held in memory, its unsaved changes, is gone, as the application asked.

A case of 43 needs a failed save: one that wrote a referrer, naming a split's new partition, and failed before
writing the partition the split came out of. With the referrer evicted, a refresh of that partition undid the
split and rewrote only the loaded referrers, and the evicted one kept naming a file never written. The `REFRESH`
operation found it on the object store (*merge a branch, a failed save, split a book, refresh its branch*). *Fix:*
a refresh that undoes a split rewrites the referrers the reverse-reference index names, loading them, as a merge
does.

**Eleventh round, depth 4 with the refresh operation (finding 47).** Depth 4 in the eight B = 4 cells, on the code
with findings 43 to 46 fixed and a split or a merge saving (ADR 0012). Every EMF Transaction file shard stopped at
its cap of 10 divergences, all one shape; the plain cells ran on.

47. **An undo after a refresh changed a dead copy.** *An edit, a save, a refresh of the edited partition, an undo.*
    The refresh reloads the partition, so its objects are new ones. The undo history's recorded change was to the
    old objects, and the undo changed those, leaving the live model as it was. Depth 3 cannot hold edit, save,
    refresh and undo in one sequence. The undo history holds its partitions against eviction, but a refresh reloads
    a partition however it is held. *Fix:* the manager tells the access strategy which partitions a refresh
    reloaded, or a release let go. The undo history then drops every command that touched one of them, and every
    older command, as undo goes newest first. It also drops the redo commands if any touched one.

With 47 fixed, depth 4 has found nothing more in the eight cells
([design review, section 12](design-review.md#12-depth-4-with-the-refresh-operation-2026-12-04)).

**Twelfth round, injected read failures (findings 48–55).** ADR 0015's step 5 asks how plans behave when a step
fails part way. A plan's steps that can fail are mostly reads, and nothing failed a read, so `FAULT_READ` came first:
every storage read of every sequence of up to two operations failed in turn, in the four default cells of the
exhaustive sequences. Each fix below went in with the read failures, as one change.

48. **A partition that could not be read was left loaded and empty, and nothing said so.** EMF marks a resource
    whose input stream fails loaded, and empty, and its proxy resolution swallows the failure and gives back the
    proxy. Navigation saw an unresolved proxy, no later access read the partition again, and an edit made through
    the proxy was lost. *Fix:* the partition is put back to unloaded, as an evicted one is, so the next access reads
    it again. The manager records a failure where EMF swallows it (a proxy's resolution, and a relocation) and
    reports it as a `PartitionReadException` when the outermost operation closes, or as the next one opens.
49. **A read that failed while a loaded partition was registered** left it loaded and unmanaged (R3), or registered
    with part of its records (R6). *Fix:* registration reads the catalog and location records it needs first.
50. **A save that failed reading a sidecar shard** left a partition written and marked saved, its sidecar entries
    not updated, so the next save skipped it. *Fix:* before writing a partition, the save reads the entries its
    write updates.
51. **A plan that failed reading part way left the model half changed:** a merge or a refresh with some objects
    re-homed and others not, or the maintenance it had drained lost. *Fix:* a plan reads everything first, and only
    then changes anything. It reads the sidecar entries of the partitions involved, and the whole reverse-reference
    and location indexes if it re-homes objects. It loads and holds the partitions that refer to what moves, and
    reads a reload's bytes before unloading anything. A plan that stops before changing anything puts the
    maintenance back.
52. **Two caching bugs in the sharded sidecars,** each met when a shard read failed: one marked every shard read
    before reading them all, the other kept a reverse map built from part of them. *Fix:* each publishes what it
    read only once all of it is read.
53. **Under EMF Transaction, a command whose read failed committed** what it had made through the unresolved
    proxy. *Fix:* a pre-commit listener rolls back a transaction in which a read failed and is not yet reported.
    The unload of the partition that failed waits for the transaction to end, as a rollback would undo it.
54. **The rollback was not exact,** two ways:

    - Tessera's change recorder records a replaced proxy as the loaded object it stands for, so that undo finds
      it in place. An edit made through the proxy, its target loaded by other navigation but not resolved there,
      had not changed the loaded object: the rollback added the book to its old author a second time. An
      application can do the same without a failed read, by setting a reference whose old value is an unresolved
      proxy, and undoing it. *Fix:* the loaded object is recorded only if its opposite end no
      longer refers to the object edited.
    - EMF's recorder copies a list, resolved, to record its old value. A proxy whose resolution failed there and
      succeeded later in the same transaction left the list holding the object, and the rollback put the proxy
      back in its place, clearing the object's opposite end. *Fix:* a proxy whose resolution failed stays
      unresolved until the failure is reported.
55. **The pass that ends an operation ran before its read failure was reported.** Its save, made to evict, was
    rolled back by the listener of finding 53, and that skipped the failed partition's unload and the report. And
    the report, thrown as a command's operation ended, replaced the command's `RollbackException`. *Fix:* the
    outermost operation takes the failure, runs the pass, then throws it; the command stack adds the rollback to
    the report as a suppressed exception.

With 48 to 55 fixed, depth 2 with every read and write failed in turn is clean in the four default cells
(seed 1, 66 objects, B = 4; a 4-vCPU cloud VM, 2026-12-04):

| Cell | Sequences | Replays with a failed read or write | Diverged |
|---|--:|--:|--:|
| Files, `SHARDED` | 571 | 4,869 | 0 |
| Object store, `ROOT` | 668 | 4,710 | 0 |
| Object store, `ROOT`, EMF bookkeeping | 668 | 4,710 | 0 |
| Files, `SHARDED`, EMF Transaction | 584 | 8,404 | 0 |

Depth 3 in all 16 cells, plain and EMF Transaction, is clean with the fixes too: 208,122 sequences and 38,325
replays with a failed write, none diverged.

56. **Under EMF Transaction, a command whose only change went through an unresolved proxy still committed.** Found
    on 2026-12-05, the first time depth 3 ran with every read failed up to depth 2 in all 16 cells: in the
    object-store cell with `SHARDED`, B = 4 and EMF Transaction, removing a branch and then adding a book to
    another, whose first read failed, lost the book. The book went to the unresolved proxy EMF gave back, which no
    resource holds, and the store's failed read left the partition's resource as it was: the transaction recorded a
    touch alone. EMF Transaction asks a pre-commit listener only about a transaction that recorded a change its
    filter lets through, so the veto of finding 53 never ran. The command committed, the report said nothing of a
    rollback, and the application had no reason to make its change again. *Fix:* the command stack aborts a
    command's transaction in which a read failed, which rolls it back as it commits, whatever it recorded, and
    throws the `RollbackException` the veto would.

57. **A refresh after a failed split resolved the reloaded copy's own references in the split.** Found on
    2026-12-06 by depth 4 on `8bae8a1`, in all eight object-store cells, `ROOT` and `SHARDED` with B = 4, plain and
    EMF Transaction, under both bookkeepings: two branches merged into the root, the split of one back out failing at
    its save's first write, then a refresh of the root. The failed save leaves the cut changed in memory and not
    stored, as ADR 0012 says, and the refresh reloads the root's stored copy, which holds the branch, and drops the
    split. As the copy loaded, a writer's books, named by ID before the books themselves, were looked up in the
    other loaded partitions, the fallback a proxy to a moved object needs, and found in the split's copies, with
    their author as opposite. The refresh dropped those copies, and the reloaded books lost their author. The same
    sequence on files does not diverge. All 48 diverged sequences, six a cell, were this one. *Fix:* a partition that is loading resolves its own IDs in itself, as EMF
    does at the end of the document; the fallback applies only once it is loaded.

Depth 4 in the 16 cells with B = 4 on `8bae8a1`, every write failed to depth 4 and every read to depth 2, ran
4,502,304 sequences and 28,410,176 replays with a failure. The 48 that diverged were all finding 57, and with its fix
all 48 replay clean. The file-store cells, and every cell without the object store, were clean.

**Thirteenth round, the first full-profile long run (findings 58–60).** The gate itself, on `1b4ac23` (2.0.0's
`src/main`), 2026-12-07 ([raw data](results/raw/2026-12-07-1b4ac23/)): the 8 cells of hub policy, budget and access
strategy, each sequence drawing its bookkeeping, sidecar format, storage and eviction manager. **Every cell diverged**,
4 to 10 times (a cell stops at 10), in 70 minimal sequences. Replayed one by one:

- **67 were the harness's.** A `FAULT` and a `FAULT_READ` armed together: the operation failed on one, and the
  harness's single retry met the other, firing for the first time, which Tessera reported as it should. The random
  property is the first to arm both: the exhaustive sequences fail one storage operation at a time. *Fixed in the
  harness:* a failed reopen is retried while a fault that had not fired fails it, at most once for each kind, and a
  write fault that interrupts the retry of an edit after its read failed is a failed save, as any other. Two cases are
  regression cases (`reopen-retry-meets-the-other-fault.seq`, `edit-retry-meets-a-pending-write-fault.seq`).
- **3 are Tessera's, all under EMF Transaction**:

58. **An undo after a save that deleted a removed branch's partitions restores the branch with a book emptied.** No
    fault at all: a book made a partition of its own (a split), its branch removed, another split (a save, which
    deletes the removed partitions' stored copies), then an undo of the removal. The monolith has the book whole;
    Tessera has it with every attribute unset and no author. `ROOT`, B = 64, the object store; whatever the store,
    eviction manager, bookkeeping and sidecar format. The book's partition was evicted after the branch was removed,
    which put a fresh proxy in the removed branch and recorded it as the partition's root. The save loads each
    partition nested in a removed subtree in its place before deleting it, so that an undo brings the subtree back
    whole (finding 31), but it took this proxy for a partition it knew and deleted the book's file without loading
    it: the undo put the branch back holding a proxy to the deleted file. Finding 31's fix covered a nested
    partition never loaded, and an evicted one whose branch had been reloaded since, whose proxy is another object
    than the root Tessera records. *Fix:* a nested partition whose root is a proxy is loaded in place like the
    others. Regression case `undo-restores-a-removed-branch-whose-nested-partition-was-evicted.seq`.
59. **A read that fails in the first edit after an undo leaves a partition `EVICTED` but loaded** (with 0 roots, and
    not counted against the budget: R2, R6 and R10 broken). B = 4, `ROOT`, files. The edit commits; the eviction
    pass that ends its operation saves, and the save's reconcile, in a write transaction, loads a referrer partition
    first, whose read fails. A partition whose read fails inside a write transaction stays loaded, empty, until the
    transaction is over, since a rollback would undo an unload made in it. The operation unloaded such partitions as
    it ended, but before its eviction pass, not after, so the one the pass failed to read stayed. The undo matters
    only in that it leaves the save a referrer to load. *Fix:* the outermost operation unloads them again once its
    pass is done, whether or not the pass failed. Regression case `failed-read-in-the-eviction-save-after-an-undo.seq`.
60. **The same, in an add** after a move, a save and an undo. B = 4, `ROOT`, files, the EMF bookkeeping. The same
    cause, and fixed with 59. Regression case `failed-read-in-the-eviction-save-of-an-add-after-an-undo.seq`.

With 58 to 60 fixed, the gate is to be run again, on the release that carries the fixes; until it passes, no
confirmatory result may be published ([guardrail 6](#guardrails)).

**Fourteenth round, the gate again (findings 61–63).** On `578e1ad`, the fixes for 58–60 (2.0.1's `src/main`),
2026-12-08 ([raw data](results/raw/2026-12-08-578e1ad/)). Three cells were clean; **21 sequences diverged in the other
five**: 1 each in plain `ROOT` with B = 64 and plain `SHARDED` with B = 4, 8 in EMF Transaction `ROOT` with B = 4, 10 (the
cap) in EMF Transaction `SHARDED` with B = 4, and 1 in EMF Transaction `SHARDED` with B = 64. The run kept 3 minimal
sequences: the property shrinks and writes a divergence only when it is a mismatch the harness reports, and the
runner keeps no fork's console, where the others were printed. Each of the three replays on 2.0.0 too: none came
with 58–60's fixes.

61. **A partition loaded by its URI, under a removed branch, was reported detached from its model.** No fault: a
    book split, its branch merged into the root's partition, then the branch removed, under `SHARDED` (plain or EMF
    Transaction, files or the object store). Removing it, the harness reads a loan's item, the book, which loads the
    book's partition by its URI, its root with no container while its containment proxy is in the branch. The root's
    partition, recorded as holding the book's, then held no proxy for it, and R5 reported it. The model was right: the
    proxy is in a subtree removed since the last save, which deletes the book's partition with it, and did. *Fix, in
    the check:* a partition loaded by its URI whose proxy a pending removal holds is that removal's. Regression case
    `loaded-by-uri-under-a-removed-merged-branch.seq`.
62. **A save whose read of a removed nested partition failed lost the removal.** Plain access, `ROOT`, B = 64: a book
    split, its branch removed, the save's read of the book's partition failing. The save's reconcile takes the
    removals from maintenance, then loads the partitions nested in each removed subtree to delete them (finding 31);
    a failure there escaped before the plan, whose own failures hand maintenance back what it took. The two partitions
    stayed, detached (R5), and no later save would have deleted them. *Fix:* a failure while the reconcile plans hands
    maintenance back what it took, too. A core test (`PartitionReadFailureTest`) and the regression case
    `failed-read-of-a-removed-nested-partition-keeps-the-removal.seq`.
63. **After a save that failed part way, a moved book could drop out of the location index's map.** EMF Transaction or
    plain, `ROOT`, B = 4: a book moved, and the eviction pass's save wrote the partition it moved to and failed writing
    the one it left. The index then lists the book in both entries, the changed one and the stored one, until the next
    save. Its map from object to partition, built in between, took whichever entry it read last, and when the next save
    rewrote the entry the book left, removed the book from the map. A writer's stored reference to the book's old
    partition, deleted later with its branch, then resolved nowhere (S2). *Fix:* building the map, the entry this
    session changed wins. A core test (`LocationIndexTest`) and the regression case
    `failed-save-leaves-a-moved-book-in-two-index-entries.seq`.

The 18 divergences the run did not keep, all but 3 in the two `SHARDED` cells with B = 4, were not written because
their shrinking failed. Run again directly, with its console kept, the EMF Transaction `SHARDED` cell with B = 4
diverged once in 800 sequences, on the fixes for 61–63, and its shrinking stopped on a gap in the harness: after a
read failure that Tessera holds for its next operation, the harness opens and closes one to collect the report, and
that operation's eviction pass may save and meet a write fault armed and not reached yet, which escaped the harness.
*Fixed in the harness:* that is a failed save, as anywhere else, with the held report in it. The same seed then
passes its 800 sequences: the divergence was the harness's. Whether the gate's other unkept divergences were too,
its next run says.

**Fifteenth round, the gate a third time (finding 64).** On `ea1a69e`, the fixes for 61–63 and the harness's,
2026-12-08 ([raw data](results/raw/2026-12-08-ea1a69e/)): 19,999 sequences, about 46,400 injected write faults and
7,500 read faults. Seven cells were clean. **One sequence diverged**, in EMF Transaction `SHARDED` with B = 4, and was
kept: the unkept divergences of the round before do not recur.

64. **Once every command was undone, trimming the undo history broke EMF's command stack.** No fault: two commands,
    both undone, then a merge that moved their objects into more partitions. The history, holding those partitions
    for the commands' undo and redo (finding 42), then held more than its limit, and dropped its oldest command,
    moving EMF's index of the top command down with it. But every command left was undone, to redo, so the index went
    below -1, and the next command failed in EMF's stack and rolled back. *Fix:* once every command left is to redo,
    the history drops them all, as none of the others can be redone without the oldest. A test of the stack
    (`HistoryTrimTest`) and the regression case `history-trimmed-after-every-command-is-undone.seq`.

**Sixteenth round, the gate a fourth time.** On `c0910c0`, the fix for 64, 2026-12-08
([raw data](results/raw/2026-12-08-c0910c0/)): 19,999 sequences, 1,844,457 operations applied, 441,170 comparisons, about
46,000 injected write faults and 7,600 read faults. Seven cells were clean. One sequence diverged, in plain `SHARDED`
with B = 64 on the object store, and it was the harness's: this session set a loan's returned flag to false and did not
save; another session set it to true, as it was stored, so its edit changed nothing and its save wrote nothing; and the
harness made the edit on the monolith all the same, overwriting this session's unsaved change, which Tessera kept, as
it should. *Fixed in the harness:* a commit that writes nothing is not made on the monolith. Regression case
`other-session-sets-what-is-stored.seq`. **No divergence of Tessera's is left: the gate passes on `c0910c0`'s
`src/main`**, the code 2.0.1 is to ship ([guardrail 6](#guardrails)).

**Seventeenth round, the gate on 2.1.0.** On `96ec048`, whose `src/main` is 2.1.0's: 2.0.1's and the stores'
listing (`PartitionStore.list`, `DefaultPartitionManager.storedPartitions()`), 2026-12-08
([raw data](results/raw/2026-12-08-96ec048/)). **Every cell clean**: 20,000 sequences, 1,847,135 operations
applied, 439,369 comparisons, about 46,300 injected write faults and 7,500 read faults, no divergence and no
failed fork. The confirmatory runs measure 2.0.1 (the `v2.0.1` tag), whose gate is the sixteenth round's; this
one is the release's own.

**Eighteenth round, the gate after 2.1.0's memory fixes.** On `a41a287`, `main` with #156 (the location index
keeps no object IDs of a loaded partition; a load outside any operation trims the sidecars), #157 (an unloaded
partition's dead copies let go of their containers) and #158 (a long read under EMF Transaction keeps none of
Tessera's own loads and unloads), 2026-12-14 ([raw data](results/raw/2026-12-14-a41a287/)). **Every cell clean**:
20,000 sequences, 1,846,891 operations applied, 439,242 comparisons, 46,141 injected write faults and 7,365 read
faults, no divergence and no failed fork.

**Nineteenth round, the gate after the bookkeeping fix and the deferred-ID default.** On `e21cce7`, `main`
with #170 (registering a partition no longer scans every registered one), #172 (partitions load with ID references
deferred by default) and #171 (the workbench bench's method), 2026-12-17
([raw data](results/raw/2026-12-17-e21cce7/)). **Every cell clean**: 20,000 sequences, 1,847,881 operations applied,
440,244 comparisons, 46,260 injected write faults and 7,530 read faults, no divergence and no failed fork.

**Twentieth round, the save journal's first gate: failed.** On `9a813c4`, the `claude/save-journal` branch
(ADR 0018: every save stages its writes, commits one journal, then applies it), 2026-12-17
([raw data](results/raw/2026-12-17-9a813c4/)). 17,027 sequences, 1,569,941 operations applied, no failed fork, but
**37 divergences**: plain access 10, 8, 10 and 5 (`root` and `sharded`, B = 4 and 64), and one in each EMF
Transaction cell. Replaying the minimal sequences found three causes:

1. **A harness error (31).** When a save's journal was committed but its writes in place failed, another session's
   open finished the journal; the harness counted those writes as the other session's edit. It now takes the other
   session's "before" snapshot after that session's open.
2. **A recovery bug (4, EMF Transaction).** Recovery that failed to read a committed journal took it for an
   uncommitted one and deleted it with its staged files, losing a committed save; and it marked itself done before
   running, so the open reported nothing and never retried. A failed read now fails the open or save, and the next
   one recovers.
3. **A lost cause (2).** A save that could not delete a leftover journal threw without the underlying failure, so the
   harness could not tell its injected fault from a bug. The error now keeps its cause.

Each cause has a regression case in `src/test/resources/equivalence/regressions/`. All 37 sequences replay clean on
the fixed code.

**Twenty-first round, the save journal after the fixes.** On `433147c`, 2026-12-17
([raw data](results/raw/2026-12-17-433147c/)). **Every cell clean**: 20,000 sequences, 1,845,445 operations applied,
438,463 comparisons, 46,529 injected write faults and 7,515 read faults, 11,525 commits by another session and 1,442
conflicts, no divergence and no failed fork.

**Twenty-second round, 2.4.0's code.** On `1a4523a`, the head of #182: the save journal with the store's format marker
(`xmi+journal`, which 2.0 to 2.3 refuse), 2026-12-17 ([raw data](results/raw/2026-12-17-1a4523a/)). `main` at the
release, `810d603`, differs from it only in the version it states. **Every cell clean**: 20,000 sequences, 1,845,693
operations applied, 439,129 comparisons, 46,999 injected write faults and 7,482 read faults, 11,485 commits by another
session and 1,426 conflicts, no divergence and no failed fork.

**Twenty-third round, 2.4.0's code with the eviction events.** On `0d7f1a0`, the head of #187: the twenty-second
round's code with ADR 0019's lifecycle listener, eviction advisor and `current`, and the fix that makes `current`
follow an object a merge or split has moved, 2026-12-17 ([raw data](results/raw/2026-12-17-0d7f1a0/)). The merge of
`main` into #187 afterwards, `4e15206`, has the same tree. **Every cell clean**: 20,000 sequences, 1,848,228
operations applied, 438,498 comparisons, 46,996 injected write faults and 7,535 read faults, 11,423 commits by another
session and 1,399 conflicts, no divergence and no failed fork. This is the round for 2.4.0.

**Twenty-fourth round, the 2.5.0 release commit.** On `3da706e`, the head of `claude/release-2.5.0`: the
twenty-third round's code with the EMF.Edit, JFace and test-kit helpers, the generated-editor templates, Bindery's
fixes (#196: `StaleObjectException` names the object and feature, and a URI handler loop is refused), and the
version stated as 2.5.0, 2026-12-17 ([raw data](results/raw/2026-12-17-3da706e/)). 2.4.0 was never released, so
this is the round for 2.5.0. **Every cell clean**: 20,000 sequences, 1,848,136 operations applied, 439,803
comparisons, 46,834 injected write faults and 7,474 read faults, 11,339 commits by another session and 1,399
conflicts, no divergence and no failed fork.

**Twenty-fifth round, the stale-write guard on one-way references.** On `f0a4988`, the head of
`claude/stale-write-one-way` (#203): 2.5.0's code with the stale-write guard rejecting a write to a one-way reference
of a dead copy, which it had let through and lost (found writing the batch jobs example), 2026-12-18
([raw data](results/raw/2026-12-18-f0a4988/)). **Every cell clean**: 20,000 sequences, 1,849,945 operations applied,
438,787 comparisons, 46,761 injected write faults and 7,542 read faults, 11,276 commits by another session and 1,397
conflicts, no divergence and no failed fork: the stricter guard changes nothing the harness's operations observe.

**Twenty-sixth round, the undo history holding only what a command changed.** On `0e99be4`, the head of
`claude/history-holds-edits` (#204): 2.5.0's code, with Bindery's command holds (#201), and `HistoryCommandStack`
holding the partitions of a command's edits only, not every partition the command read (found testing
`EvictionRefresher` on a transactional domain), 2026-12-18 ([raw data](results/raw/2026-12-18-0e99be4/)). **Every
cell clean**: 20,000 sequences, 1,844,724 operations applied, 439,089 comparisons, 46,234 injected write faults and
7,456 read faults, 11,230 commits by another session and 1,490 conflicts, no divergence and no failed fork. The
EMF Transaction cells include undos after evictions, so a partition the history wrongly let go would show as a
divergence.

**Twenty-seventh round, `main` with both fixes.** On `26d356a`, `main` after #204 merged: 2.5.0's code with
Bindery's command holds (#201), the stale-write guard rejecting writes to one-way references on dead copies (#203)
and the undo history holding only what a command changed (#204), 2026-12-18
([raw data](results/raw/2026-12-18-26d356a/)). Rounds 25 and 26 tested each fix on its own; this is the first round
on code with both, and the one the next release is gated on. **Every cell clean**: 20,000 sequences, 1,849,699
operations applied, 440,242 comparisons, 47,088 injected write faults and 7,763 read faults, 11,077 commits by
another session and 1,405 conflicts, no divergence and no failed fork.

**Twenty-eighth round, `main` for 2.7.0.** On `21a25fa`, `main` after 2.6.1's version was stated there, 2027-01-01
([raw data](results/raw/2027-01-01-21a25fa/)). Since round 27 the load path counts and times loads (#218), lookups
tell access listeners (#219), and saves, splits, merges and moves read a feature map's entries without resolving them
(#225). **Every cell clean**: 20,000 sequences, 1,848,528 operations applied, 439,533 comparisons, 46,243 injected
write faults and 7,421 read faults, 11,115 commits by another session and 1,414 conflicts, no divergence and no failed
fork. The property installs no access listener and its model has no feature map, so those two have their own tests
(`PartitionAccessListenerTest`, `FeatureMapTest`); the round covers what their changes do to every other model. The
2.7.0 release's compiled code is this commit's.

## Confirmatory results

The confirmatory runs, 2026-12-08 to 2026-12-11: all 20 steps of the [runbook](confirmatory-runs.md), on 2.0.1
(`c6d3fa2`, not 2.1.0 as decided on 2026-12-09; [deviations](deviations.md)), raw data in
`results/raw/2026-12-*-c6d3fa2*/`. Every number below is in the generated
[confirmatory report](results/derived/2026-12-11-c6d3fa2-confirmatory/confirmatory.md)
(`tools/research/confirmatory_report.py`), with its interval and the EMF Transaction figures beside it. Verdicts
are Tessera's, under plain access, by the rules in
[What counts against the hypotheses](#workstream-3-size-sensitive-experiments-in-three-modes-to-10⁶-objects) as
written.

| Hypothesis | Verdict | What decides it |
|---|---|---|
| H1: memory tracks the working set | **Against** (as predicted) | Live-heap slope 0.694 [0.694, 0.694] under `SHARDED`; the heap at 10⁶ is 22.3× that at 10⁴. The hand-split's grows alike (0.694, 22.6×) |
| H1b: the growth is per partition, not per object | **Against**, on its adequacy test | b = −2.80 [−2.81, −2.76] B per object, below the 6.7 B bound; but the fit leaves 19.9% of one cell unexplained (N = 10⁶, 1,000 objects a partition), above 15% |
| H2: save cost tracks changed partitions | **Against** | The primary save-time slope passes (0.109 [0.099, 0.120] under `SHARDED`). Bytes written per save grows with N for change kinds S, X and O (slopes 0.110 to 0.309; 0.955 for O under `ROOT`), and build-session saves grow with the registry scan (slope 0.136), whose cost these runs cannot show below 10% of the save |
| H3: aggregate-sized partitions beat fine ones | **Consistent** | At 10⁶ the best p95 read latency is at 89 objects a partition, the lowest persist time at 1,000; neither is at the finest size allowed (10) |

**The manipulation check fails as written.** The monolith's live-heap slope is 1.0040 with a 95% interval of
[1.0040, 1.0040]: it excludes 0.5, as required, but misses 1 by 0.0040. By the rule, no H1 conclusion is drawn,
and the H1 verdict above is the rule's result, reported and not concluded from. *Note written after the data
(2026-12-11), changing no rule:* the interval is that narrow because the monolith's retained heap varies between
forks by less than 0.01%, so the check fails on its interval's precision, not on what it guards against, a memory
instrument that does not see the model: a slope of 1.004 is the model's growth. H1's verdict would be the same
either way.

**Tessera against the hand-split** ([workstream 1](#workstream-1-hand-split-emf-baseline)'s rule: where the
hand-split beats Tessera by more than 25% on a primary outcome at 10⁶, Tessera's overhead is a headline finding):

- **Saving one change** (A, k = 1, cold open): 7.0× the hand-split's time under `SHARDED` (9.17 against 1.30 ms),
  6.1× under `ROOT`. Both write the same file and the same bytes (9,808 B under `SHARDED`), so the difference is
  not in what is written.
- **Read latency** (p95, the partition-size sweep): 6.5× at 10 objects a partition, 2.1× at 89, 1.1× at 1,000
  (`SHARDED`); persist time 6.4×, 1.3× and 1.2×.
- **Retained heap** (H1's cell): 1.30× (11.1 against 8.5 MiB) under `SHARDED`, 1.10× under `ROOT`. From workstream
  4's fit, Tessera's c is 1,502 B per partition against the hand-split's 811 (+85%), most of it resident objects
  (678 against 158 B per partition at checkpoint `touched`) and Tessera's metadata (94 B).

**Also measured:**

- **Minimum heap** (H1's cell): Tessera and the hand-split complete at the search's 32 MiB floor at every size to
  10⁶; the monolith needs 57, 152 and 490 MiB at 10⁵, 3·10⁵ and 10⁶. Censored at the floor, so it has no slope.
- **H1b's miss** is one cell: Tessera at N = 10⁶ with partitions of 1,000 objects holds 10.80 MiB at `touched`
  against the fit's 8.65, all of it in resident objects; the other seven cells are within 5.3%. The same cell was
  the 13.2% miss of the archived pre-2.0 rerun. The dumps are not archived ([Open question 6](#open-questions)), so
  which objects they are is not known from these runs.
- **Out of memory at the equal 1 GiB heap**, recorded as outcomes: the monolith at 3·10⁶ in `cold-start` and
  `cold-random-read` (as planned, with the large-heap series beside it), and **both split modes in the fan-out
  traversal under `ROOT` at 10⁶** (B = 64), where the shared writers' books span the whole model. Why the budget does
  not bound the traversal there is not established by these runs ([exploratory steps](#exploratory-steps)).

**Provisional:** the hand-split comparisons stand until the baseline's external review ([Open question
4](#open-questions)); if the review changes the baseline, the affected cells are run again, as committed.

### Exploratory steps

The steps outside the primary outcomes (9, 12, 13 and 15 to 20) are reported in the generated [exploratory
report](results/derived/2026-12-11-c6d3fa2-confirmatory/exploratory.md) (`tools/research/exploratory_report.py`,
scripted on 2026-12-13, after the data). They decide nothing. Plain access, `SHARDED` and 10⁶ objects unless stated:

- **Dynamic against generated objects (17 to 19): no verdict changes.** Generated ÷ dynamic at 10⁶ is 0.98 for
  Tessera's live heap in the read mix, 1.01 for its save time, and 0.91 to 1.08 on H3's cells; its bytes written are
  identical. The threat to internal validity does not bear on the verdicts.
- **Cold random reads (9).** Tessera's open-and-read time grows with slope 0.096 [0.089, 0.102] (hand-split 0.081,
  monolith 0.606), and its p95 read latency with 0.097 [0.090, 0.103] against the hand-split's 0.008. At 10⁶ it takes
  1.36× the hand-split's open-and-read time, with 1.86× its p95 read latency and 1.47× its live heap. At 3·10⁶ both
  split modes complete in 1 GiB.
- **Save time for change kinds X and O, and k changed partitions (12, 13).** Tessera's save is 8.73× the hand-split's
  for X and 12.07× for O. Over k = 1 to 64 its save time grows with slope 0.793 (hand-split 0.654), and its slope over
  N rises with k, to 0.334 [0.323, 0.342] at k = 64, while the hand-split's stays flat. That is consistent with the
  location check traced in the follow-up below, which runs for each reference a save writes into a partition that is
  not loaded, but k above 1 was not profiled.
- **Fan-out traversal (15).** Under `SHARDED`, Tessera takes 2.01× the hand-split's time, nearly flat in N (slope
  0.033). Under `ROOT`, both split modes' live heap grows with N (slopes 1.045 and 1.073, to 3·10⁵) while 64
  partitions stay resident: the memory is held outside the resident partitions, consistent with both running out at
  10⁶. The [follow-up](#follow-up-what-evicted-partitions-leave-reachable) traces what holds it.
- **Full traversal (16).** Time grows as expected (Tessera's slope 0.705; 1.14× the hand-split's). Memory is not
  bounded by B, against the plan's expectation: after the traversal, with 64 partitions resident, Tessera's live heap
  is 137.80 MiB (slope 0.785) and the hand-split's 37.86 MiB (0.556). Term 3 of the hypotheses, handles left by
  eviction, grows with the partitions visited; the [follow-up](#follow-up-memory-after-a-full-traversal) separates it.
- **Microbenchmarks (20).** A build-session update and save takes 695.9 µs in Tessera, 2.80× the hand-split's 249.0
  µs, with slope 0.312 against 0.163. A containment hop costs 21.1 ns in every mode, and a cross-reference into a
  partition that is not loaded 410.2 µs, 1.10× the hand-split's.

### Follow-up: Tessera's save-time overhead

Exploratory (2026-12-13; [raw data and method](results/raw/2026-12-13-9c73c81-save-overhead/),
[proposal](proposal-save-location-check.md)), on the cell of
the 7× save-time headline: change kind A, k = 1, cold open, `SHARDED`, plain, on `main` (2.1.0's library code), on a
4-core cloud machine rather than the workstation. It reproduces the gap: Tessera 4.88 and 6.65 ms at 10⁴ and 10⁶
objects, the hand-split 1.26 and 1.10 ms.

- **Where Tessera's save goes** (CPU samples inside the save): reading sidecar shards, 45% at 10⁴ and 53% at 10⁶;
  writing the XML, 43% and 31%; the rest is the save loop, the maintenance at the commit boundary and the eviction
  pass. The hand-split's is all XML writing.
- **What it reads:** every cold-open save reads four shards, three of the location index and one of the
  reverse-reference index. Two of the three location shards are read for the references the written file holds:
  each is written where its target is now (`DefaultPartitionManager.currentLocation`, lever 2 of the
  [design review](design-review.md#11-lever-2-derived-locations-as-far-as-they-go-2026-12-03)), and a target whose
  partition is not loaded is confirmed in its partition's location-index shard. A shard holds about N / 256 object
  IDs, so it grows with the model.
- **What that check costs:** with it skipped, in a scratch build, Tessera's save is 2.94 ms at 10⁴ and 2.98 ms at
  10⁶, against 4.95 and 6.43 ms with it. The check is 2.0 ms at 10⁴, 3.5 ms at 10⁶, and all of the save's growth with
  N, so all of H2's save-time slope in this cell. Skipping it is not a fix: since L4 was retired, a move does not
  rewrite the references to what moved, and this check is what corrects them as the files that hold them are saved.
- **What remains:** without the check Tessera's save is still about 1.8 ms above the hand-split's at both sizes: the
  reverse-reference index's shard, slower writing of the same bytes, and the maintenance and eviction steps. Not
  broken down further.

### Follow-up: memory after a full traversal

Exploratory, 2026-12-14, after the confirmatory data: single runs on a cloud machine with a scratch harness, raw data
and the harness in `results/raw/2026-12-14-c43f0d0-traversal-memory/` ([how they were
made](results/raw/2026-12-14-c43f0d0-traversal-memory/README.md)). Step 16's full traversal left Tessera with 137.80
MiB of live heap at 10⁶ objects and the hand-split with 37.86 MiB, both with 64 partitions resident ([exploratory
steps](#exploratory-steps)).

- **Reproduced:** after the same walk, Tessera retains 148.3 MB at 10⁶ objects and the hand-split 47.7 MB, with 64 of
  11,767 partitions loaded in both.
- **Tessera's excess is the location index.** Resolving a proxy into a partition that is not loaded asks that
  partition's location-index entry, and the index kept the entry's object IDs as a set, about 100 bytes an object;
  loading the partition did not drop it. A walk resolves into every partition, so the sets came to hold every object
  of the model: 28.8 MB of Tessera's heap at 3·10⁵ objects, by the heap analyser. The sidecar memory budget (16 MiB,
  ADR 0017 step 3) would have dropped them, but it trimmed only as an operation closed, and the walk runs in none:
  after it the sidecars held 116.4 MB at 10⁶. Closing one empty operation after the walk trims them to 15.4 MB, and
  Tessera's retained heap falls to 52.2 MB.
- **What grows in both modes** is what each evicted partition leaves: its unloaded `Resource` in the resource set,
  about 1.5 KB, and its stub in the parent, about 0.5 KB; 5.4 and 1.8 MB at 3·10⁵ objects in each mode. That is term 3
  of the [size-dependent terms](#hypotheses), handles left by eviction, which grows with the partitions a session has
  visited: a full traversal visits all of them, so the expectation that its memory is bounded by B was wrong for this
  workload. The hand-split also keeps about 81,000 entries, 9.8 MB at 3·10⁵ objects, that Tessera does not hold: stale
  entries of EMF's detached-ID map, traced in the [next follow-up](#follow-up-what-evicted-partitions-leave-reachable)
  (corrected on 2026-12-14 from "JDK `WeakHashMap`s keyed by `Class`").
- **Fixed** after 2.1.0, as two changes. Recording a partition's location entry, which its load and its save do, drops
  the set kept of it: a loaded partition answers for itself, through its ID map. And a load outside any operation
  trims the sidecars to their budget, as an operation's close does. With both, the walk leaves Tessera 20.3 MB at
  3·10⁵ objects (was 49.2) and 51.9 MB at 10⁶ (was 148.3), against the hand-split's 22.2 to 25.8 and 47.7 MB. The
  walk's time is unchanged within the runs' noise: 3.0 to 4.3 s at 3·10⁵ objects, in five alternating runs of each.
- **Not re-run:** the confirmatory runs measured 2.0.1 and stand as recorded.

### Follow-up: what evicted partitions leave reachable

Exploratory, 2026-12-14, after the confirmatory data: single runs on a cloud machine with a scratch harness, raw data
and the harness in `results/raw/2026-12-14-facb403-fan-out-memory/` ([how they were
made](results/raw/2026-12-14-facb403-fan-out-memory/README.md)). Two questions the steps above left open: what holds
memory in the fan-out under `ROOT`, where both split modes ran out of the equal heap at 10⁶ objects, and why the
hand-split's live heap after a full traversal was 138.80 MiB under EMF Transaction against 37.86 MiB under plain
access.

**The fan-out under `ROOT`.**

- **It grows faster than the model:** retained after the fan-out, Tessera 37.5, 114.2 and 330.0 MB at 3·10⁴, 10⁵ and
  3·10⁵ objects, the hand-split 45.8, 142.7 and 417.5 MB: at 3·10⁵ more than the whole model, so dead copies of
  partitions pile up.
- **Tessera: the shared writers' `books` lists hold them.** Under `ROOT` the shared writers are in the root partition,
  which is never evicted. EMF's unload turns a book into a proxy in place, and the proxy kept its container chain, its
  shelf and its branch, and through them the whole evicted tree. Tessera already put a fresh stub in the evicted
  root's place in its parent; nothing did the same for cross-references from partitions that stay loaded. At 10⁵
  objects, 99.6 MB of 107.4 MB of resident objects were such dead subtrees, and one writer with 1,364 books held 27.5
  MB, about one branch a book. Cutting the 3,959 book proxies the sampled writers held from their old containers took
  Tessera's retained heap to 14.3 MB at 10⁵ objects and 29.9 MB at 3·10⁵. Under `SHARDED` the writers are in region
  partitions that are evicted too, which is why it does not build up there.
- **The hand-split: its root resource's ID maps hold them.** The same cut changes nothing for it. Its root resource, a
  UUID XMI resource that is never unloaded, ends up with 267,589 proxies from other partitions in its ID maps at 10⁵
  objects, several copies of most of the model's objects; Tessera's root holds its 1,123 branch stubs there. How plain
  EMF puts them there is not traced. It is the baseline's behaviour, for the baseline's review ([Open question
  4](#open-questions)), not Tessera's.
- **Fixed** after 2.1.0: each object an unload turns into a dead copy lets go of its container, so one that a loaded
  partition still references keeps only itself and what it contains. The old tree keeps its contents, so code walking
  it down carries on. With it, the fan-out under `ROOT` leaves Tessera 8.6, 14.3 and 29.8 MB at 3·10⁴, 10⁵ and 3·10⁵
  objects, and completes at 10⁶ objects in 1 GiB, leaving 83.9 MB, where the code before it runs out of heap. The full
  traversal is unchanged: 20.4 MB at 3·10⁵ objects, 52.3 MB at 10⁶.

**The hand-split's full traversal under EMF Transaction.**

- **During the walk, EMF Transaction holds every evicted partition.** The scenario runs the whole walk as one read
  transaction, and EMF Transaction keeps every notification raised in a transaction until it closes, to give its
  listeners: halfway through the walk at 3·10⁵ objects, 412,960 of them, holding 86.1 MB, which name the unloaded
  objects. The settled heap there is 118.5 MB for the hand-split against 16.2 MB under plain access, and 79.6 MB for
  Tessera against 19.7 MB: both modes are held while the transaction is open.
- **After it, EMF's detached-ID map holds the hand-split's excess.** EMF's static
  `XMLResourceImpl.DETACHED_EOBJECT_TO_ID_MAP` gets an entry, object to ID, for every object a UUID resource unloads.
  Its keys are weak, but an entry and its ID stay until the map is next used. Under plain access that happens
  throughout the walk; inside one read transaction no key can go, so when it closes about 300,000 stale entries are
  left, 33.1 MB at 3·10⁵ objects. Clearing them takes the hand-split from 49.1 to 17.8 MB (plain: 23.5 to 15.2 MB) and
  Tessera from 21.0 to 20.7 MB: Tessera's resources leave nothing there.
- **So the hand-split's 138.80 MiB is mostly stale entries** that its next use of a UUID resource would clear; it
  overstates the baseline's steady-state memory under EMF Transaction. Not fixed for the hand-split, the baseline.
- **Fixed for Tessera** after 2.1.0, on top of the change above ([raw
  data](results/raw/2026-12-14-6d4ef09-unrecorded-reads/README.md)): Tessera loads and unloads partitions, and its
  walk resolves them, in a read-only child transaction that collects no notifications
  (`ModelAccessStrategy.unrecorded`), so the application's read keeps none of them; adapters still get every
  notification as it is raised. Turning delivery off for the unload alone changed nothing (79.1 MB): the load's and
  the resolve's notifications name the root too. With the change, halfway through the walk Tessera's heap under EMF
  Transaction is 12.9 MB at 10⁵ objects (was 31.5; plain 12.5) and 20.2 MB at 3·10⁵ (was 79.5; plain 19.7), and the
  read holds an empty list. A walk with EMF's own `eAllContents()` still holds what it resolved (78.2 MB at 3·10⁵):
  the list raises its resolve notification inside the application's iteration, where Tessera has no hook.
- **Not re-run:** the confirmatory runs measured 2.0.1 and stand as recorded.

### Follow-up: read latency and heap at small partitions

Exploratory, 2026-12-14, after the confirmatory data: on a cloud machine, on `main` after 2.1.0 (with the memory
fixes above), raw data in `results/raw/2026-12-14-3a69d1f-read-latency-heap/` ([how they were
made](results/raw/2026-12-14-3a69d1f-read-latency-heap/README.md)). Two of Tessera's headline overheads against the
hand-split: p95 read latency at fine partitions (6.47× at 10 objects a partition, `SHARDED`), and the cost per
partition in H1b's fit (1,502 against 811 bytes).

**Read latency at 10 objects a partition.**

- **Reproduced:** p95 read latency, Tessera 5.2 and 10.1 ms at 10⁴ objects and 12.3 and 15.1 ms at 10⁶ (two forks
  each), the hand-split 2.2 and 3.6 ms, then 2.1 and 2.3 ms. Of a run's 200 reads about 90 load a partition (a hot
  branch read for the first time, or one a reference points into); the others take about 10 µs, so p95 is the cost
  of a read that loads a partition. In the confirmatory runs Tessera's p95 at this size rose
  with N, 4.7, 6.7 and 15.3 ms at 10⁴, 10⁵ and 10⁶ under `ROOT`, while the hand-split's stayed near 2 ms.
- **Where Tessera's load goes** (CPU samples inside the timed reads, `read-profile.txt`): at 10⁶, 34% in the location
  check that comes before resolving a reference into another partition (`DefaultPartitionManager.currentLocation`,
  the same check as the save's) and 34% in the catalog lookup of the partition's model when it loads
  (`PartitionCatalog.modelIdOf` in `onPartitionLoaded`). Nearly all of both is reading a sidecar shard: 63% of the
  samples. Parsing the partition's own file is 13%. At 10⁴ the two lookups are 42% and the file 34%.
- **Why it grows with N:** a shard read parses the whole shard, and a shard holds the entries of about P / 256
  partitions. The save-time follow-up found the same cost. **Why fine partitions pay most:** at 10 objects a
  partition a read crosses into an unloaded partition far more often; at 1,000 loads are rare and the gap is 1.13×.
- **What would cut it:** options A and B of [the proposal](proposal-save-location-check.md) shrink what one lookup
  reads, for loads as for saves. The catalog lookup was the other candidate; it is avoidable, but saves little
  (below).
- **What one shard read costs** (later the same day, on `main` at `a41a287`, [raw
  data](results/raw/2026-12-14-a41a287-shard-read-cost/README.md)): the first read of a shard in a manager, timed
  once Java has compiled the code, median of 128 shards. A tiny shard costs 0.1 to 0.3 ms; above that the cost
  follows the shard's size. At 10⁶ objects with partitions of 89, a catalog shard (2.9 KB) costs 0.13 to 0.24 ms and
  a location-index shard (37 KB) 0.71 to 0.79 ms; with partitions of 10, 0.39 to 0.45 ms (22 KB) and 1.6 to 2.4 ms
  (55 KB). In a fresh JVM, before Java has compiled it, the first reads cost 2.4 and 3.0 ms in that last model.
- **The profile overstated the lookups.** Its 68% is of CPU samples in fresh forks, whose first 90 loads also pay
  for compiling Tessera's longer load path. Once compiled, the two shard reads of a load at 10⁶ objects with
  partitions of 10 cost about 2 to 3 ms of it, not 8 to 10.
- **The catalog lookup on a first load can be skipped, and saves little.** Invariant R4 already requires a
  partition's model to be that of the partition holding its root, and the bookkeeping records that holder for each
  child partition as its parent loads. With a scratch switch taking a first-loaded partition's model from its holder
  when the holder is loaded: both full suites passed (746 plain, 789 under EMF Transaction), and in neither did the
  holder's model differ from the catalog's, which the switch also checked on every such load. In this cell at 10⁶
  objects the profile shows no catalog read left, but the read phase took 780 ms against 771 ms without the switch
  (medians of 3 forks), p95 13.3 against 13.9 ms: within the noise. Whichever sidecar read comes first in a fresh
  JVM pays for compiling the parsing; without the catalog's, the location index's pays it. Once compiled, the
  catalog read is about 0.4 ms of a load that takes about 8 ms. Not worth a change of its own.
- **Part of the gap is warm-up.** This cell measures 200 reads in a fresh JVM, so part of Tessera's p95 gap at fine
  partitions is compiling a longer load path; a long-running process would see less of it. Not measured.

**Heap per partition.**

- **H1b's c is not only a cost per partition.** In its partition-size cells the working set is equal in objects, so
  at 10 objects a partition 570 partitions are loaded. The cell at 10⁵ objects reproduces the gap: Tessera 23.0 MB
  live against the hand-split's 16.5 MB, 6.5 MB over 8,839 partitions, about 730 bytes each.
- **About 600 of the 730 bytes are sidecar shards.** 570 loaded partitions touch 470 of the 512 catalog and
  location-index shards, so the sidecars hold an entry for 8,681 of the 8,839 partitions: catalog and location
  entries, the location index's ID lists, their strings and hash maps. The heap analyser counts them as resident
  objects, since a shard is a loaded EMF resource (ADR 0017); they are Tessera's own metadata. So the confirmatory
  "about 520 bytes of resident objects a partition" are mostly sidecar shards.
- **About 90 bytes are a bookkeeping record for every partition** of the model, loaded or not
  (`PartitionRecord`): a genuine cost per partition.
- **The sidecar part is bounded now.** It grows with the shards the working set reaches and stops at the sidecar
  budget (16 MiB). In 2.0.1 a load outside an operation never trimmed the sidecars, so at 10⁶ objects they grew to
  about 44 MB; on `main` (after #156) they hold 14.5 MB, and Tessera's live heap in that cell is 113.0 MB against
  2.0.1's 140.7 MB (the hand-split's 80.6 MB). With W = 8 the gap is about 180 bytes a partition, on `main` as on
  2.0.1: few shards are read.
- **What it means for H1b** (an inference, not tested): a term that rises with the shards reached and then stops at
  a budget is neither proportional to N nor to P. Forced into a + b·N + c·P it gives an impossible negative b
  (−2.80 bytes an object) and misses the cell with the fewest partitions, N = 10⁶ at 1,000 objects, by 19.9%.
- **Not explained:** the sidecar shards' hash maps hold many colliding keys: 11,916 treeified bucket nodes,
  retaining 1.4 MB, at 10⁵ objects.
- **Not re-run:** the confirmatory runs measured 2.0.1 and stand as recorded.

### Follow-up: T1, more location-index shards

Exploratory, 2026-12-14: the test of the whitepaper's theory T1 ([whitepaper, section
5.3](whitepaper.md#53-theories)), that the overhead is index lookups and that smaller shards would remove its growth
with the model. On a cloud machine, on `main` at `42be5e4` (2.2.0's code) with a scratch switch giving the location
index 4,096 shards instead of 256, the equal 1 GiB heap, `SHARDED`, plain access ([raw
data](results/raw/2026-12-14-42be5e4-t1-location-shards/README.md)). Medians: the
save cell over 3 forks of 20 iterations, the read cell over 3 forks.

| | 256 shards | 4,096 shards |
|---|--:|--:|
| Save one change, 10⁴ objects | 3.64 ms | 3.68 ms |
| Save one change, 10⁶ objects | 6.43 ms | 5.11 ms |
| Growth in save time, 10⁴ to 10⁶ | +2.79 ms | +1.43 ms |
| p95 read, 10 objects a partition, 10⁶ objects | 13.6 ms | 9.5 ms |
| Read phase, 10⁶ objects | 676 ms | 474 ms |
| Read phase, 10⁴ objects | 260 ms | 326 ms |

- **Partly supported.** At 10⁶ objects smaller shards help: the read cell is about 30% faster, and the save's growth
  with N halves. They do not remove the growth, as T1 predicted (about sixteenfold less); what remains is probably the
  save's other reads, a reverse-reference shard among them, whose index stayed at 256 shards. Not measured apart.
- **At 10⁴ objects more shards are slower** (326 against 260 ms). With 256 shards, partitions loaded together often
  share a shard, read once; with 4,096 nearly each has its own, so there are more reads, each paying the fixed 0.1 to
  0.3 ms.
- **So the cost is reads × (fixed cost + a shard's size),** not size alone: more shards cut the size and raise the
  reads where the model is small. A fixed 4,096 would trade small models' speed for large ones'. A count chosen per
  store from its size, or entries readable one at a time (option B), avoid the trade. Recorded in
  [the proposal](proposal-save-location-check.md).
- **A first attempt was discarded:** its models were prepared in the 256-shard layout (the switch did not reach the
  prepare forks), which made the lookups look cheap. The archive's README says how it was caught.

## Guardrails

1. **Framework behaviour is not changed to improve a measurement.** Nothing in `src/main` changes
   behaviour for the sake of a benchmark. If a measurement truly needs an accessor:
    - propose a narrowly scoped, read-only, documented one, saying why dump-based measurement cannot
      answer the question;
    - land it as its own reviewed change before data collection;
    - log it in the deviations file.

    The only accessor candidate identified was the sidecar-shard count in workstream 4, and it is not
    needed: the dump attributes the shards by class. Workstream 4 found one **behaviour** change that
    was needed: eviction must release the evicted tree ([Built: heap breakdown](#built-heap-breakdown)).
    It is a correctness fix, not a measurement aid, and went in as its own reviewed change.

2. **Benchmark-only code and dependencies stay out of the published artifact.** (Decided
   2026-11-30, replacing the earlier proposal of a standalone `experiments/` project.)
    - Experiment code lives in **`src/experiments/java`**, added as a **test** source root. It compiles
      only into `target/test-classes`, so it cannot reach the published jar, and it always measures the
      commit it was built from.
    - Benchmark-only dependencies (JMH, JOL, jqwik and the like) are **test-scoped and added only by a
      Maven profile** (`jmh` for JMH), so the default build never resolves them. The runner itself needs
      none.
    - Code it needs from today's `benchmark`/`workload` packages is used in place, from the same
      package, not exported from `src/main`.
    - The extended generator lives in `src/experiments/java` too, with a test proving that at today's
      default parameters it generates the same model as `LibraryDataGenerator`.

    The existing `benchmark` and `workload` packages are already in the published jar. Moving them out
    is out of scope for this plan; it is a candidate cleanup.

3. **Parity across modes.** All three modes use the same metamodel, generator, seed, IDs, XMI resource
   implementation and save options, JVM flags and eviction budget (see
   [What is held equal](#what-is-held-equal-across-modes)). Any difference is listed under
   [Threats to validity](#threats-to-validity).
4. **Raw results are immutable.**
    - Raw results of full runs go under `docs/research/results/raw/<YYYY-MM-DD>-<short-commit>/`, as CSV
      plus `environment.json`, written only by the runner and **never edited by hand**. Smoke runs write
      under `target/` and are never committed.
    - A `sha256.csv` beside them lists every file's checksum.
    - Derived tables and figures go under `docs/research/results/derived/`, produced by checked-in
      scripts from the raw files.
    - Heap dumps are too large to commit, and are not archived ([Open question 6](#open-questions)): each is
      deleted once it is classified. Their classified output (`memory-decomposition.csv`) is committed, and
      the dumps can be made again by running the heap breakdown on the same commit and seeds.
5. **Fine-grained partitions are capped** at 10⁵ partitions per model in confirmatory runs (see
   [Fine-grained partitions: cap](#fine-grained-partitions-cap)).
6. **The equivalence gate comes first.** No performance result is published from a commit whose
   workstream 5 long run (`--experiment equivalence`, full profile) has an unexplained divergence. The
   gate covers EMF Transaction as well as plain access: the full run has a cell of each.
7. **The README's indicative numbers stay** until confirmatory results replace them, and are then
   replaced from derived tables, not retyped.

## Threats to validity

**Internal**

- **Dynamic versus generated objects** differ in memory per object. Mitigation: the primary-outcome
  cells run on both, paired in one run ([how](README.md#dynamic-against-generated-objects)).
- **Hand-split naming.** The hand-split re-implements Tessera's file-naming function. Mitigation: the
  byte-identity gate.
- **Eviction implementations differ.** Tessera's LRU (with root protection and pinning) and the
  hand-written LRU are not the same code. Mitigation: the same budget, unit and dirty policy, and a
  check that the eviction counts are similar for the same access trace.
- **Tessera's internal loads use empty options.** Tessera loads referrer partitions for structural
  moves and reference scans with `Collections.emptyMap()`, so they do not get the deferred IDREF
  resolution the experiments set on the resource set. Its read paths do. Partitions are small, so the
  quadratic term is small there, but H2's structural-edit kinds (O and S) exercise those paths.
  Mitigation: report it; if H2 shows it, propose a narrowly scoped way to pass load options through.
- **Tessera does work the hand-split does not**: the catalog, the reverse index and maintenance. This is
  measured by design, not hidden. It must not be described as noise.
- **The monolith has no eviction budget.** That is inherent to the mode and stated in every table.
- **Generator structure confounds memory.** The root aggregate and hub writers make part of memory
  depend on N. Mitigation: hub policy is a factor, and workstream 4 attributes the effect.
- **Measurement perturbs timing.** Full GCs and heap dumps disturb timings. Mitigation: separate memory,
  dump and timing forks.
- **`statistics()` is O(P).** Mitigation: never called in a timed region.

**Construct**

- **What "memory" means.** Live heap after a full GC is not peak heap, and neither is RSS. All three are
  reported, with minimum heap as the primary cross-check.
- **Saves go to the page cache.** EMF writes files without `fsync`, so a save measures writes into the
  page cache. Saves are reported as "save returns", and one exploratory condition adds a
  `FileChannel.force` through the counting handler to approximate a durable save.
- **The workload is synthetic.** The operation mix and skew parameters are invented. Mitigation:
  parameters are published, and sensitivity is checked at three skew values.

**External**

- **One machine type, OS, filesystem and JDK family.** Mitigation: the environment is recorded, and the
  primary cells are repeated on a second JDK (17 and 21).
- **The flat partition directory at large P.** Mitigation: the cap; results are not extrapolated beyond
  it.
- **One metamodel family.** The extended library is realistic but small in class count. This is a
  limitation, stated as such.

**Statistical conclusion**

- **Many cells.** Mitigation: one pre-registered primary outcome per hypothesis; the rest is
  exploratory.
- **Fork variance from a noisy host.** Mitigation: the pilot gates the main runs, and a dedicated
  machine is used ([Open question 3](#open-questions)).

**Researcher**

- **The authors test their own framework.** Mitigation: pre-registration, an external review of the
  baseline, and publishing the raw data, runner and analysis scripts.

## Results layout

The runner writes the first five files today (formats in [README.md](README.md#output)). The rest
arrive with the workstreams that produce them. Extra configuration columns (W, k, change kind and so
on) are appended to the rows as those workstreams need them, as hub policy, partition size and object
implementation already are.

```text
docs/research/
  README.md                     how to run experiments; output formats; memory method and its limits
  experiment-plan.md            this file (the pre-registration)
  deviations.md                 every change to the plan after approval, with reasons
  results/
    raw/<YYYY-MM-DD>-<short-commit>[-dirty][-N]/
      measurements.csv          experiment, mode, model_size_objects, granularity, eviction_budget,
                                fork, iteration, metric, value, unit, hub_policy,
                                objects_per_partition, implementation,
                                eviction_budget_unit, working_set, change_kind            (built)
      summary.csv               per configuration and metric: count, median, p25, p75, min, max,
                                ci95_low, ci95_high                                       (built)
      failures.csv              configuration, fork, phase, exit_code, message            (built)
      environment.json          machine, JVM, software, commit, seeds, times              (built)
      sha256.csv                file, sha256                                              (built)
      min-heap.csv              configuration, probe_xmx_mb, fork, completed, gc_time_fraction,
                                wall_seconds, exit_code, error_class                     (built)
      memory-decomposition.csv  configuration, fork, term, bytes
                                (the equivalence long run writes its totals here too, as
                                experiment `equivalence`: sequences, divergences, operations,
                                checkpoints, unloads, splits, merges, moves               (built))
    derived/<same id>/          tables and figures generated from raw/ by checked-in scripts
```

## Order of work

| Step | Work | Depends on |
|---|---|---|
| 0 | Answer the [open questions](#open-questions); commit this plan (pre-registration) | — |
| 1 | Workstream 2: runner, environment record, CSV writers, JMH profile and microbenchmarks, and the four scenario ports (**built**); pilot | 0 |
| 2 | Extended generator (in `src/experiments/java`), with its equivalence-to-today test (**built**) | 0 |
| 3 | Workstream 1: hand-split baseline and byte-identity gate (**built**; external review pending) | 2 |
| 4 | Workstream 5: equivalence property (**built**; CI size in every `mvn test`), long run before results; Part B compatibility matrix (**built**) | 2, 3 |
| 5 | Workstream 3: sweeps (pilot first, then confirmatory) | 1, 3, 4 |
| 6 | Workstream 4: heap-dump decomposition | 1, 5 |
| 7 | Analysis, figures, paper tables; README numbers replaced from derived tables | 5, 6 |

**Compute estimate**, to be replaced by the pilot's measurement. The workstream 3 grid is roughly 3
modes × 5 sizes × 4 working sets for H1, plus the H2 and H3 sub-grids. That is a few hundred cells,
most of them under a minute per fork below N = 10⁶, and a few minutes per fork at 10⁶ (generation,
cold open and minimum-heap bisection dominate). Expect about 1–3 machine-days for one confirmatory
pass, on a dedicated host with at least 32 GB of RAM and local NVMe.

## Open questions

1. **Which model generator should the experiments use?** `BenchmarkModel`, `LibraryDataGenerator`, or
   an extension of one?

    **Answered 2026-11-30: extend `LibraryDataGenerator`**, as recommended. The extension lives in
    `src/experiments/java` and is proven identical to today's generator at its default parameters. The
    reasons for the recommendation:

    - **It has cross-partition references, `BenchmarkModel` has none.** `BenchmarkModel` declares
      `relatedBooks` but never sets it. Its model therefore has no cross-partition references, which are
      what partitioning makes expensive, what H2's change kinds X and O need, and what H4's opposite
      maintenance needs. `LibraryDataGenerator` has `Book.author ↔ Writer.books` (an opposite),
      `Loan.item`, `Loan.borrower ↔ Borrower.loans`, and a tunable cross-partition probability.
    - **It is already seeded and skewed**, and it has a correctness oracle (`LibraryVerifier`) and a
      workload driver whose operations map onto the workloads above.
    - **It has a generated-code twin.** Its metamodel, `extlibrary.ecore`, is the same file the
      generated `examples.extlib` classes come from, so the dynamic-versus-generated threat can be
      tested rather than only stated. `BenchmarkModel` is a four-class dynamic toy with one attribute.
    - **The extensions are needed either way:**
        - **Deterministic IDs**, which the equivalence test needs; neither generator has them.
        - **A hub policy**, because today's shared writers make the root grow with N, and H1 cannot be
          tested cleanly without controlling it.
        - **A partition-size parameter**, for H3.
        - **Branch-to-branch cross-references**: today every cross-partition author points into the root.

        `BenchmarkModel` would need all of these plus references and IDs. `LibraryDataGenerator` needs
        only these.

    - **What is lost.** `BenchmarkModel`'s shelf level, which gave the README its three granularities.
      H3 replaces that with a partition-size parameter, a cleaner variable. One calibration run of
      `BenchmarkModel` through the new runner keeps continuity with the published README tables.

    The scenarios and, since workstream 3 was built, the JMH microbenchmarks use the extension. Only
    the deprecated harnesses in `src/main` keep `BenchmarkModel`.

2. **Hub policy as the headline.** Should the paper's headline H1 claim use the `SHARDED` hub policy,
   with `ROOT` reported as the measured cost of a model with a growing hub aggregate? Or should `ROOT`,
   today's generator behaviour, be the headline?

    **Answered 2026-12-07: `SHARDED`**, with `ROOT` reported beside it as the measured cost of a model whose
    hub aggregate grows with N.
3. **Hardware.** A dedicated bare-metal machine, or a fixed-size non-burstable cloud instance? Will the
   runner have root, so the cold-page-cache condition can run?

    **Answered 2026-12-08: a dedicated bare-metal workstation**, the second to fourth pilots' and the
    confirmatory runs' host, as each run's `environment.json` records it:

    - CPU: Intel Core i5-4670K at 3.4 GHz, 4 cores, 4 hardware threads;
    - memory: 23 GiB (25,067,048,960 bytes);
    - OS: Fedora Linux 43 Workstation, kernel 6.18.5 (`6.18.5-200.fc43.x86_64` at the fourth pilot);
    - file system: btrfs, for the work and results directories alike;
    - JDK: Eclipse Adoptium (Temurin) 21.0.13.1, G1, the forks' heaps fixed (`-Xms` = `-Xmx`).

    The cold-page-cache condition is not built, so only the warm condition is reported, and the paper says
    so ([workstream 2](#workstream-2-repeated-run-experiment-runner), the page cache).
4. **Baseline review.** Who reviews the hand-split baseline for competence and fairness? Ideally an EMF
   developer outside the project.

    **Open as of 2026-12-08: no reviewer is named yet.** Workstream 1 asks for the review before data
    collection; the confirmatory runs start without it ([deviations](deviations.md)), on this commitment,
    made before they start: **if the review changes the hand-split baseline, every hand-split cell the change
    can affect is run again on the reviewed baseline**, with the same runner, profile and fork counts, on the
    same host. The first rows stay in their run directories, which are never edited; the derived tables
    and the paper use the re-run's, and say which cells were re-run and why. The review, the change and the
    re-run are logged in the deviations. A review that changes nothing is recorded as such.
5. **Thresholds.** Do you accept the proposed thresholds as the pre-registered decision rules? They
   are: a slope CI lower bound above 0.10, a 1.5× ratio from 10⁴ to 10⁶, the 10% registry-scan
   allowance, and the 25% hand-split margin.

    **Answered 2026-12-08: accepted, with two changes** ([deviations](deviations.md)), both before any
    confirmatory data: H1b's adequacy test allows a residual of up to 15% of a cell's `heap_used`, not 10%;
    and H2's bytes-written condition has a tolerance, a log–log slope whose 95% CI lower bound is at most
    0.10, where any growth counted before.
6. **Heap dumps.** Where should heap dumps be archived (they are too large for git), and for how long?

    **Answered 2026-12-08: they are not archived.** Each is deleted once the analyser has classified it; the
    classified output is committed with the run, and the dumps can be made again from the same commit and
    seeds.
7. **Scope extras.** Should the object-store backend (S3 request counts and costs) and the EMF
   Transaction access strategy be included as factors, or left to a follow-up paper?

    **Answered 2026-12-08, as the grid is built:**

    - **EMF Transaction is a factor.** Since the EMF Transaction arm was built (decision log, 2026-12-04),
      the performance scenarios of workstreams 1 to 4 run every cell in both access modes, plain and
      `emf_transaction`, side by side in the `access_mode` column, and the confirmatory runs measure both
      (steps 1 to 16 of the [runbook](confirmatory-runs.md)). The partition-size sweep's persist phase, the
      dynamic-against-generated threat cells and the JMH microbenchmarks stay plain.
    - **The object store is left to a follow-up.** Every confirmatory cell stores on local files; S3 request
      counts and costs are not measured. The object store is a dimension of the equivalence gate only
      (workstream 5), so Tessera's correctness on it is tested, not its cost.
8. **Publication of this plan.** It is on the docs site but not in its navigation. Should it be linked
   from the navigation, or kept unlisted until the paper is out?

    **Answered 2026-12-08: linked**, under Research in the docs site's navigation.
