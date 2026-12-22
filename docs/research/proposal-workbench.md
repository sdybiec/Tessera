<!-- SPDX-License-Identifier: EPL-2.0 -->

# Proposal: Tessera Workbench, tools to analyse a model's partitioning

**Status:** draft, for decision. Phase 1 is built, and phase 2 has begun with the statistical twin and the bench;
its done-criterion is not yet met (section 7); the user guide is [Tessera Workbench](../workbench.md).

**The decision asked for:** whether to build a workbench of analysis tools for Tessera's users, in the shape and
order below, and the open questions in section 8.

**Recommendation:** an analysis engine with no user interface, inside Tessera's repository, driven first by a
command line that writes text and HTML reports; then a trace recorder and a replay bench built on the research
runner; then an advisor; an Eclipse view last, over the same engine. Tessera itself gains one read-only inspection
API and richer run-time metrics, which the engine and any other tool use.

## 1. Why

Granularity, where a model is cut into partitions, is the main performance lever Tessera offers, and the
[experiments](whitepaper.md) show it is an empirical choice: the best size depends on the model, the workload, the
store and the JVM. At 10⁶ objects, Tessera's p95 read latency was 13.7 ms with partitions of 89 objects, 16.3 ms
with 10 and 24.1 ms with 1,000, and its overhead against a hand-written split ran from 1.1× to 7.9× with partition
size. Today an adopter has three aids: `statistics()` and its
advisory `StatisticsReport`, an adaptive granularity controller that is off by default, and research harnesses that
run only on the study's library model. None answers the adopter's question, *how should I partition my model, for
my workload?*, and none shows what is in a store without opening it for editing.

## 2. Scope

**In scope:**

- **Inspecting a store**, read-only: its partitions and their sizes, its models, its sidecars and their shards, and
  whether they agree.
- **Profiling a model's structure:** for each containment reference that could be a partition boundary, how many
  partitions it would make, how large, and how many references would cross between them.
- **Observing a running application:** what Tessera's loads, lookups and evictions cost, as metrics.
- **Recording a workload and replaying it** against candidate partitionings, measured as the study measured them.
- **Generating synthetic models and workloads** that match a real model's statistics, at any size, to show what
  each Tessera setting does to them (section 6).
- **Advising:** a recommended partitioning and budget, the trade-offs between candidates, and what a change would
  cost to migrate to.
- **Checking a store's integrity:** Tessera's invariants and the sidecars' validity.

**Out of scope:** editing models; a modelling IDE; changing a store (migration is advised, not done, until a later
phase decides otherwise); monitoring dashboards, for which the metrics are exported to tools that exist; general
test-data generation.

## 3. Who uses it, and for what

| User | Question | Tool |
|---|---|---|
| Developer adopting Tessera | Which references should be partition boundaries? | Structure profiler |
| Developer tuning | Which candidate partitioning is fastest for my workload, and at what memory? | Recorder and replay bench |
| Operator | What is in this store, and is it healthy? | Store inspector, integrity check |
| Operator | Is the sidecar budget right? Why are reads slow? | Run-time metrics, advisor |
| Maintainer | Did a release change a store's layout or cost? | Inspector reports compared over time |

## 4. Architecture

```text
  command line      HTML / text reports      (later) Eclipse views, JMX console
        \                  |                      /
         +--------- analysis engine (workbench) -+
         |   inspector  profiler  bench  advisor  simulator
         |
  Tessera's inspection API (read-only)   Tessera's run-time metrics   research runner (forks, statistics)
```

- **The engine** is plain Java with no user-interface dependency. Each tool is a class that takes an input (a store,
  a model, a trace) and returns a result record; reports render results; front ends only parse arguments and call
  the engine. So the same analysis serves the command line, CI, a notebook and, later, an IDE.
- **Where it lives.** Phase 1 is a package, `com.humanfactor.emf.partitioning.workbench`, in Tessera's artifact, as
  `observability` and `granularity` are: it needs no dependency Tessera does not have. When a phase brings one (an
  Eclipse target platform, a charting library), the workbench moves to a module of its own.
- **Through an API, not internals.** The engine reads a store only through the inspection API (section 5), never
  through Tessera's package-private classes, so a change to Tessera's internals changes one API's implementation,
  not the tools.
- **Scale.** The engine analyses models larger than its own heap. The inspector reads sidecars and file sizes and
  loads no partition. The profiler works on a model that fits in memory in phase 1; a later version walks a stored
  model with Tessera's evicting walk.

## 5. What it needs from Tessera

### 5.1 A read-only inspection API

`com.humanfactor.emf.partitioning.core.StoreInspection` (new, public):

```java
StoreInspection.Report report = StoreInspection.inspect(URI base);           // a store on the file system
StoreInspection.Report report = StoreInspection.inspect(URIConverter c, URI base);  // any store EMF can read
```

`Report` is a snapshot of records:

- `format`: the sidecars' format, from the store's marker (`xmi`, `properties`, or none);
- `partitions`: for each partition file, its ID, file size, model (from the catalog), the number of objects it holds
  (from the location index) and the number of objects in other partitions it refers to (from the reverse-reference
  index);
- `models`: for each model, its partitions and their total size;
- `sidecars`: for each sidecar, its shard files, their total size and its entries;
- `findings`: disagreements, each a line: a partition file with no catalog entry, a catalog entry with no file, a
  location entry for a partition that is not stored.

**It never writes.** It opens no manager, takes no lock, writes no marker and migrates no shard, so it is safe on a
store a running application is using; what it reports is that moment's files, which a concurrent save may change.
It loads no partition.

### 5.2 Richer run-time metrics

`PartitioningStatistics` gains the quantities the study found decide granularity, all counters or timers kept
without loading anything:

- loads, and the time they take, split into reading the partition and the sidecar lookups a load makes;
- boundary crossings (proxy resolutions), and how many found their partition already loaded (the hit ratio it
  already reports);
- objects loaded, against objects a load's caller then touched, where cheap to know;
- sidecar shard reads, hits and the memory held (`sidecarMemoryHeld()` today).

They are exported as Java Management Extensions (JMX) beans, so an operator's monitoring reads them without a
dependency in Tessera. Phase 1 does not include them; phase 2 needs them.

Built for 2.7.0, as `DefaultPartitionManager.metrics()` (a `PartitioningMetrics` record of counters, separate from
`statistics()` so polling it lists no partitions) and `JmxMetrics.register`, an opt-in bean. Objects a load's caller
then touched are not counted: knowing them needs a hook on every access, which the trace hook (5.3) would provide.
The bench reports loads, objects per load, mean load time, evictions and sidecar shard reads for each cell.

### 5.3 Later

A trace hook (phase 2): a listener on the access strategy that records which objects an operation touched, by ID,
without holding them. A read-only walk over a stored model (phase 3), for profiling models larger than the heap.

The read-only walk is built for 2.7.0, ahead of the rest of phase 3: `workbench profile <store>` profiles a stored
model with two passes of Tessera's evicting walk under a budget, holding each object's ID and partitions rather than
the objects, and gives the same profile as the model held in memory. Fitting a mix to a recorded trace is built too:
`workbench fit` takes the share of lookups and saves and the Zipf skew of lookups over partitions, the parameters a
trace shows; the calibrated simulator is begun as well: `workbench simulate` replays a mix through an LRU cache of the
budget's size, partition by partition, and turns loads into time with a line (a fixed cost plus a cost per object)
fitted to a bench CSV. Across 32 cells of the library model its loads were within 12% of the bench's and ranked the
cells the same way. It models loads only, not a `follow`'s cross-reference lookups, the sidecars or saves.

The trace hook is built for 2.7.0, on the manager rather than the access strategy: `addAccessListener` tells of each
lookup across a partition boundary (a proxy resolved as the application navigates, or `resolve`), which is what a
partitioning makes cost differently. Reads inside a loaded partition are field reads that EMF does not report, so the
hook cannot see them; that also leaves 5.2's objects touched per load uncounted. `TraceRecorder` writes the lookups,
saves and eviction passes to a trace file, `workbench bench --trace` replays it on each candidate, and
`workbench export` writes a stored model out with its IDs, so that a trace from the store replays on it.

## 6. Synthetic data and workloads

A user deciding on settings rarely has a production-sized model and a production workload to hand, and running
every candidate against the real thing is slow. The workbench can instead generate representative data and
workloads, then show what each Tessera setting does to them. The recommendation is a *statistical twin*: profile
the user's own model and workload, generate synthetic ones with the same statistics at any size, and replay them
under each setting. Most of the machinery exists: the research runner's model generator and scenarios, and phase 1's
profiler.

### 6.1 Generating the data

| Option | How it works | Strength | Weakness |
|---|---|---|---|
| **A. From the metamodel alone** | Fill each containment from a size distribution; add cross-references at a chosen density and locality | Needs only the `.ecore`; works before any data exists | Every parameter is a guess |
| **B. Statistical twin** (recommended) | Profile a real model, then generate new ones with the same statistics at any size | Realistic structure at the sizes that matter; copies no values | Matches only the statistics it measures |
| **C. Clone and scale** | Copy real subtrees with new IDs up to the target size | The most realistic structure | Copies the user's data; repeats its patterns exactly |
| **D. The study's library generator** | Reuse the research runner's generator: hub policies, partition sizes, locality, skew | Validated, and comparable with the [whitepaper](whitepaper.md) | Not the user's metamodel |

A twin must capture the statistics that drive Tessera's costs, as the study found them:

- the size distribution of each fragmenting containment, which sets the partition sizes;
- the fan-out of the other containments;
- cross-reference density, and how far references reach: the same partition, a nearby one, or anywhere;
- hubs: objects that many others reference;
- attribute sizes, which drive bytes on disk and heap, generated as lengths only, never copied values;
- the number of models in a store.

The phase 1 profiler computes some of these already; recording per-reference distributions gives option B its input.
Option A is B's fallback when there is no model yet. Option C is offered only with an explicit warning that it
copies data.

### 6.2 Generating the workloads

| Option | How it works | Trade-off |
|---|---|---|
| **Templates** | The study's scenarios as presets: cold random reads, the update-save change kinds A, X, O and S, build sessions, full traversal, fan-out | Comparable with published results; may not match the user's application |
| **A parametric mix** | An operation mix (navigate, read, edit, add, move, delete, save) with access skew (uniform or Zipf), locality and session length | Flexible; its parameters are still guesses |
| **Recorded traces** | Record the real application with phase 2's recorder, then replay the trace, or fit a parametric mix to it so it scales | The most faithful; needs instrumentation, and traces hold object IDs |

### 6.3 The settings it compares

- **Granularity:** which references fragment the model, and so how large partitions are.
- **Eviction:** the budget B and the eviction policy.
- **Sidecars:** their format, and later their shard count (the whitepaper's T1).
- **Access mode:** plain access or EMF Transaction.
- **Store:** the local file system, or S3 with its latency, real or simulated.
- **JVM:** heap size and garbage collector.

### 6.4 Considerations

1. **Validity is the main risk.** Synthetic data is realistic only in the statistics it models. Every report
   compares the twin's profile with the real model's, says which statistics were not matched, and describes its
   results as holding under those assumptions, not as predictions.
2. **Measure with the study's rigour.** Forked JVMs, warm-up (T6 showed that JIT compilation inflates latency in a
   fresh JVM), repeated runs and confidence intervals, through the research runner rather than new harness code.
   Show differences against a baseline setting, with their intervals, rather than declaring a winner.
3. **Simulate first, then measure.** A cost model calibrated by the bench gives instant what-if sweeps: the
   whitepaper's lookup cost, shard reads × (fixed cost + a part that grows with shard size), plus per-load and
   per-partition heap terms. Real replays then confirm the two or three best candidates. Sweeping every combination
   of settings with real runs costs too much.
4. **Generation must scale.** Building a monolith first fails at 10⁶ to 10⁷ objects (the monolith needed 490 MiB
   at 10⁶), so the generator writes straight into a partitioned store, a partition at a time. Each configuration
   needs a store of its own, which costs disk and time.
5. **Generated models must be valid.** Random generation breaks `eOpposite` pairs, required features, multiplicity
   bounds, abstract classes and the user's own `EValidator` and OCL constraints. The generator enforces the
   structural rules; for the rest the options are to ignore them, to repair what fails, or to take a factory the
   user supplies for their domain objects. It uses generated code or dynamic EMF as the application does; the
   study found little difference between them, but the twin should not assume it.
6. **Reproducibility.** Each report records the seed and every generator parameter.
7. **Privacy.** A twin keeps statistics, never values. Traces keep object IDs, which can be hashed.
8. **The environment.** A laptop with local files advises poorly for production on S3. The bench can inject store
   latency, and is meant to run where production runs.
9. **Scope.** This generates data for performance experiments; it is not a general test-data tool. It models only
   the statistics that move Tessera's costs.

### 6.5 Where it fits the phases

- **Phase 2:** the twin generator (option B, with A as its fallback), the workload templates and a parametric mix,
  replay on the bench, and the profile extended to record per-reference distributions. Built for 2.7.0: the mix, with
  skew, session length and four presets (`browse`, `edit`, `build`, `churn`). The presets stand in for the
  templates: the study's own scenarios (cold reads, the update-save change kinds, build sessions, traversal and
  fan-out) are not offered as presets, since the generic `read`, `update` and `walk` workloads already cover the
  ones that apply to any model.
- **Phase 3:** the calibrated simulator for what-if sweeps, and fitting a mix from recorded traces.
- **Validation first:** generate twins of the study's library model and check that the bench reproduces the
  whitepaper's partition-size and eviction results before trusting it on other models.

## 7. Phases

**Phase 1: inspect and profile** (built; see [Tessera Workbench](../workbench.md)).

- The inspection API (5.1), with tests on stores of each format and on a store with disagreements.
- `StructureProfiler`: given a model in memory and candidate fragmenting references, for each candidate set the
  number of partitions, the distribution of their sizes (objects), and the share of cross-references that would
  cross a partition boundary; flags partitions that are too fine or too coarse against the study's guidance.
- Reports: text and a self-contained HTML page.
- A command line: `inspect <store>` and `profile <model> <metamodel> --fragment Class.reference ...`.
- Done when: both commands run on the library sample and on a store written by each format, with tests, and a docs
  page tells a user how to run them.

**Phase 2: measure.** The run-time metrics (5.2) and their JMX beans; a trace recorder; a replay bench that
partitions a model each candidate way into its own store and replays a trace in forked JVMs with warm-up, built on
the research runner, reporting p50 and p95 latency, heap, save time and bytes, with confidence intervals; the
synthetic twin generator (begun: `workbench twin`, from the metamodel and a real model, in memory) and workload
templates (section 6). Begun: `workbench bench`, with generic workloads (open, read, follow, update, walk) in
forked JVMs, which gives the same choice between candidates on a twin as on its original; and the run-time metrics
with their JMX bean (5.2), which the bench reports for each cell; the trace recorder (5.3), whose traces the
bench replays; and a parametric mix with presets (`--mix`, section 6.2). Done when the bench
reproduces the study's partition-size result on the library model, from a twin as well as from the original.

#### Phase 2's done-criterion, written before the runs (2026-12-15)

The bench must reproduce the study's partition-size result ([H3](whitepaper.md)) on the study's own models, and on
twins of them. The runs and the rules are fixed here, before any of them, so the outcome is a test.

**The models.** The partition-size sweep's: the extended library, `SHARDED` hubs, medium locality, with every branch
scaled to 10, 89 or 1,000 objects, written as XMI by `WorkbenchValidationModels` (seed 1). Tier A is at 10⁵ objects
and tier B at 10⁶.

**The sources.** For each model: the original; its twin at scale 1 (`workbench twin`, seed 1); and in tier B, a
twin at scale 10 of the tier A model, the case the workbench is for: measure a small model, predict a large one.

**The bench, set as the study's cells were.** Candidate `Library.branches`; `--budget-bytes 512k` (the root
excluded, as in the study); workloads `follow` (each read resolves the object's cross-references, as the study's
read follows a book's author or a loan's item and borrower) and `persist` (partitioning the whole model, the
study's persist time); `--hot 64 --read-class Book --read-class Loan --reads 200 --warmup 0`, the study's hot set,
classes, reads and cold start; plain access; dynamic objects. Forks: 10 a cell in tier A, 5 in tier B (its
partitioning at 10 objects a branch takes over a minute a fork). Heap: `1g` in tier A, `3g` in tier B, where a
fork holds the whole 10⁶-object model while it partitions it.

**The reference.** The study's Tessera cells (plain, `SHARDED`, medium), medians of 10 forks:

| Objects | p95 read latency, s = 10 / 89 / 1,000 | Persist time, s = 10 / 89 / 1,000 |
|---|---|---|
| 10⁵ | **7.53** / 9.68 / 25.11 ms | 3.07 / 1.37 / **1.12** s |
| 10⁶ | 16.29 / **13.73** / 24.13 ms | 84.97 / 8.24 / **6.25** s |

**The rules,** for each tier and source, on medians across forks:

1. **R1:** the size with the lowest p95 read latency is the study's: 10 at 10⁵, 89 at 10⁶.
2. **R2:** the size with the lowest persist time is the study's: 1,000 at both.
3. **R3:** each ratio to s = 89, for p95 read latency and persist time at s = 10 and s = 1,000, is within a factor
   of 1.25 of the study's ratio (10⁵: 0.78, 2.59, 2.24, 0.82; 10⁶: 1.19, 1.76, 10.31, 0.76).

A source **reproduces** the result if R1, R2 and R3 all hold, **reproduces its ranking** if R1 and R2 hold, and
otherwise **does not reproduce** it. Absolute values are not compared: these runs are on another machine.

**Done** when, in tier B, the original and its twin at scale 1 reproduce the result, and the twin at scale 10
reproduces at least its ranking. Tier A checks the setup and is reported, but does not decide.

#### Outcome, written after the runs (2026-12-15)

**By the rules as written, the done-criterion is not met.** In both tiers, every source reproduces the study's
ranking (R1 and R2 hold) but not its ratios (R3 fails). The rules stay as they were written; what follows explains
the failure and what would settle it. The runs, their data and their judgement are
[archived with the results](results/raw/2026-12-15-fe447a5-workbench-validation/README.md).

| Tier B, 10⁶ objects | p95 read, s = 10 / 89 / 1,000 | Persist, s = 10 / 89 / 1,000 | Verdict |
|---|---|---|---|
| Study | 16.29 / 13.73 / 24.13 ms | 84.97 / 8.24 / 6.25 s | |
| Original | 14.34 / 8.89 / 28.36 ms | 36.07 / 8.86 / 6.37 s | ranking only |
| Twin, scale 1 | 12.48 / 9.42 / 29.10 ms | 37.44 / 9.41 / 7.86 s | ranking only |
| Twin, scale 10 of the 10⁵ model | 14.22 / 8.87 / 30.77 ms | 38.73 / 9.34 / 7.58 s | ranking only |

Tier A, at 10⁵, also reproduced the ranking for both sources, with the read ratio at s = 1,000 outside the factor.

**Where R3 fails.** Two of the four ratios miss in every source:

- **Persist at s = 10:** the bench took 36–39 s, against the study's 85 s, so its ratio to s = 89 is about 4
  against 10.3. At s = 89 and s = 1,000 the bench and the study agree within 8% and 25%.
- **Reads at s = 1,000:** the ratio is 3.1–3.5 against 1.76, because the bench's reads at s = 89 are faster than
  the study's (8.9 against 13.7 ms) while those at s = 1,000 are slower (28–31 against 24 ms).

**What the runs do show.** The twin built from the 10⁵-object model and scaled up ten times predicts the 10⁶-object
original closely: its medians are 0.99 to 1.19 times the original's on all six measures, and 0.87 to 1.23 for the
twin at scale 1. Measuring a small model to predict a large one, the case the workbench is for, holds on this model.
The bench also reproduces which partition size is best for reads and for persist at both sizes.

**Likely causes, not yet tested:**

1. **Heap.** The study's persist ran in 1 GiB beside the model it had just generated; the bench gave its forks 3 GiB,
   as the criterion set. Partitioning at s = 10 makes 88,000 partitions, where garbage collection under a small heap
   would weigh most.
2. **Code.** The study measured 2.0.1; the bench ran current `main`, with the memory fixes of #156 to #158 (the
   location index's cache, the sidecar trim, the evicted copies' containers), which matter most with many partitions.
3. **The read path.** The bench reads each object by its URI and follows every cross-reference; the study navigates
   from the root through the branch and follows the book's author or the loan's item and borrower.
4. **The machine:** a shared cloud machine against the study's workstation.

**What would settle it:** running the study's own runner for these cells on the same machine and code as the bench.
If the runner gives the bench's ratios, the gap is the version and the machine, not the bench, and the bench could
then be judged against that reference under a new criterion, written before its run.

#### Settling R3, written before the run (2026-12-15)

**The run.** The study's own runner, on the machine and at the commit of tier B, for exactly the study's reference
cells: `--experiment partition-size-sweep --mode tessera --only size>=900000 --only hub=sharded --only
locality=medium --only access_mode=plain`, full profile, the runner's own forks, heap and settings. Nothing about
the cells is changed.

**How it is read.** Take the runner's medians and the four R3 ratios from them, as for the study.

1. **The bench is consistent with the study's method** if each of tier B's original-model ratios is within a factor
   of 1.25 of the runner's ratio on this machine. Then the R3 misses come from the version, the heap or the machine,
   not from the bench, and the bench is recorded as reproducing the result on this machine.
2. **Otherwise the bench differs from the study's method**, and the ratios that miss name where: reads (the read
   path) or persist (the persist path).

The runner's own ratios against the study's say how far the version and the machine moved the result, whichever way
it falls. This settles R3's cause; it does not change phase 2's done-criterion, which stays not met as written.

#### Settling R3: the result, written after the run (2026-12-15, corrected 2026-12-16)

**A correction first.** The first run, on 2026-12-15, omitted the options the study's cells ran with:
`--bookkeeping emf --sidecars xmi`, Tessera 2.0's defaults, which the [runbook](confirmatory-runs.md) sets for every
Tessera cell. It measured the runner's own defaults instead, the map bookkeeping and `.properties` sidecars, so it did
not reproduce the study's cells, and what was concluded from it here (that the bench differs from the study's method,
and that reads at 10⁶ are now fastest at s = 10) is withdrawn. Its output stays
[archived](results/raw/2026-12-15-423f728-r3-runner/summary.csv) as a measurement of that other configuration. The
rule above was then applied as written, to a run with the study's options:
[60 forks at `9d17baf`, none failed](results/raw/2026-12-16-9d17baf-r3-runner-emf/summary.csv) (Tessera's code as at
tier B). Medians at 10⁶ objects:

| s = 10 / 89 / 1,000 | p95 read latency | Persist time |
|---|---|---|
| Study (2.0.1, workstation) | 16.29 / **13.73** / 24.13 ms | 84.97 / 8.24 / **6.25** s |
| Study's runner, this machine and code | 11.08 / **8.61** / 14.80 ms | 58.54 / 7.77 / **6.32** s |
| Bench, tier B original | 14.34 / **8.89** / 28.36 ms | 36.07 / 8.86 / **6.37** s |

| Ratio to s = 89 | Bench | Runner | Bench ÷ runner | Within 1.25 | Study | Runner ÷ study |
|---|--:|--:|--:|---|--:|--:|
| p95 read latency, s = 10 | 1.61 | 1.29 | 1.25 | no (just over) | 1.19 | 1.08 |
| p95 read latency, s = 1,000 | 3.19 | 1.72 | 1.86 | no | 1.76 | 0.98 |
| Persist time, s = 10 | 4.07 | 7.54 | 0.54 | no | 10.31 | 0.73 |
| Persist time, s = 1,000 | 0.72 | 0.81 | 0.88 | yes | 0.76 | 1.07 |

**The study's result holds on this machine and code.** The runner ranks the sizes as the study did, reads fastest at
s = 89 and persist cheapest at s = 1,000, and its ratios are 0.73 to 1.08 times the study's.

**By the rule, the bench still differs from the study's method**, but not where the withdrawn run said. Reads at
s = 1,000 are the clear miss: the bench's p95 is 28 ms against the runner's 15, where at s = 89 the two agree.
Persist at s = 10 misses the other way: the bench partitions in 36 s where the runner takes 59 s. Diagnostic runs
(exploratory, not part of this test) found that neither keeping the model's XMI IDs, nor reading by navigation, nor a
1 GiB heap moves the bench at s = 10, so those are ruled out; why reads at s = 1,000 are slower is not yet measured.

**A defect in Tessera found on the way.** Profiling the bench's persist at s = 10 showed three quarters of its time in
`EmfBookkeeping.register`, whose `registered` list is generated unique, so every registration scanned the whole list:
time in the square of the number of partitions. It explains much of what the EMF bookkeeping costs here: partitioning
at s = 10 takes 59 s with it and 15 s with the map bookkeeping. It is fixed as a change of its own.

Phase 2's done-criterion stays not met. The next step for the bench is to find why its reads at s = 1,000 are
slower than the runner's and its persist at s = 10 faster, then judge it again under a criterion written before that
run.

#### Why the bench differed (exploratory, 2026-12-16)

Diagnostic runs on the same cloud machine, not a test of any rule, with the bench and the runner both on the
bookkeeping fix ([data](results/raw/2026-12-16-bench-diagnosis/README.md)). Both gaps are explained.

**Persist at s = 10 was the bookkeeping defect.** The bench and the runner both paid the quadratic registration, in
different amounts. With it fixed, the bench partitions in 12.9 / 7.2 / 5.6 s at s = 10 / 89 / 1,000, against the
runner's 13.32 / 7.33 / 6.11 s with the same fix: 0.92 to 0.97 of the runner's.

**Reads at s = 1,000 were a load option.** The runner sets EMF's `OPTION_DEFER_IDREF_RESOLUTION` on Tessera's resource
set, so an ID reference is resolved once its partition's file is read. The bench's measuring fork did not, so EMF
searched the partition for each reference the parser met before its target, a cost that grows with the partition.
Profiles of one fork each at s = 1,000 show both runs reading the same partitions (25 MB in about 220 loads, from 93
and 95 distinct files) while the bench spent about four times the runner's CPU parsing them. With the option set in
the fork (`1d07574`), three forks a size:

| s = 10 / 89 / 1,000 | p50 read latency | p95 read latency |
|---|---|---|
| Bench, without deferral | 0.26 / 2.39 / 11.12 ms | 11.84 / 7.67 / 23.71 ms |
| Bench, with deferral | 0.27 / 2.10 / 5.17 ms | 13.21 / 8.83 / 17.90 ms |
| Study's runner, bookkeeping fix (`c22e688`, 10 forks) | | 10.81 / 7.94 / 14.86 ms |

The runner's median read at s = 1,000 is 5.49 ms; the bench's is now 5.17.

**What it meant for Tessera.** Tessera did not set this option on its own resource set, so an application that
loaded partitions with Tessera's defaults got the slower path: at 1,000 objects a partition its reads took twice as
long here. The study set the option for every mode, so its results are for Tessera with the option, not as it
shipped. Tessera now sets it by default (#172), measured in
[its own archive](results/raw/2026-12-16-defer-idrefs-default/README.md); the bench still sets it itself, which
changes nothing now and keeps it independent of the default.

#### Re-judging phase 2, written before the run (2026-12-16)

A second test of the bench, now that both gaps are explained. Phase 2's done-criterion above stays as written, and
not met; this test is reported beside it, under its own name.

**The runs,** both on one commit of `main` with the bookkeeping fix and `1d07574`, on one machine:

1. **The reference:** the study's runner for the 10⁶-object reference cells, with the study's options:
   `--experiment partition-size-sweep --mode tessera --bookkeeping emf --sidecars xmi --only size>=900000 --only
   hub=sharded --only locality=medium --only access_mode=plain`, its own 10 forks a cell.
2. **The bench:** `tools/research/workbench_validation.sh <output> B`, as tier B: the original, its twin at scale 1
   and the twin at scale 10 of the 10⁵-object model, 5 forks a cell, now reading by navigation.

**The rules,** on medians across forks, against the runner on the same commit and machine:

1. **R1:** the size with the lowest p95 read latency is the runner's.
2. **R2:** the size with the lowest persist time is the runner's.
3. **R3:** each ratio to s = 89, for p95 read latency and persist time at s = 10 and s = 1,000, is within a factor
   of 1.25 of the runner's ratio.
4. **R4,** for the original only: each of its six medians (p95 read latency and persist time at the three sizes) is
   within a factor of 1.25 of the runner's.

**Passed** when the original meets R1 to R4, the twin at scale 1 meets R1 to R3, and the twin at scale 10 meets R1
and R2. The runner's ratios against the study's are reported beside, as before.

#### Re-judging phase 2: the result, written after the run (2026-12-17)

**The test is passed.** Both parts ran on `e21cce7`, `main` with #170, #171 and #172, with no failed fork
([data](results/raw/2026-12-17-e21cce7-rejudge/README.md)). Medians at 10⁶ objects:

| s = 10 / 89 / 1,000 | p95 read latency | Persist time |
|---|---|---|
| Study's runner, 10 forks | 11.45 / **8.52** / 16.35 ms | 13.20 / 6.79 / **5.97** s |
| Bench, original, 5 forks | 12.45 / **8.11** / 15.99 ms | 13.60 / 7.04 / **6.11** s |
| Bench, twin at scale 1 | 13.34 / **9.16** / 19.29 ms | 15.80 / 9.17 / **8.16** s |
| Bench, twin at scale 10 of the 10⁵ model | 12.70 / **9.04** / 20.64 ms | 16.04 / 9.19 / **8.41** s |

- **The original meets R1 to R4.** Each of its six medians is 0.95 to 1.09 times the runner's, and each ratio to
  s = 89 is 0.99 to 1.14 times the runner's.
- **The twin at scale 1 meets R1 to R3**, as required: its ratios are 0.89 to 1.10 times the runner's.
- **The twin at scale 10 meets R1 and R2**, as required, and R3 as well (0.90 to 1.19).

**What it shows.** On one commit and machine, the bench measures what the study's runner measures, to within 10%
cell by cell, and twins rank the partition sizes as the original does. Twins do not reproduce absolute persist time:
they partition 1.20 to 1.41 times slower than the runner, so a twin's absolute persist numbers should be read as
indicative. Why is not measured here. R4 was required of the original only, and the twins' misses are reported in
[the judgement](results/raw/2026-12-17-e21cce7-rejudge/bench/rejudge.md).

**What it does not change.** Phase 2's done-criterion, judged against the study's own numbers from its workstation
and 2.0.1, stays not met as written:
[the bench's own judgement](results/raw/2026-12-17-e21cce7-rejudge/bench/result.md) finds every source reproducing
the study's ranking, but not its ratios, because Tessera's persist at s = 10 is now
far faster than the study measured (13.2 against 85.0 s, after the bookkeeping fix). The runner's ratios against
the study's show the same.

**Phase 4: in the IDE** (begun). Eclipse views over the same engine, as plug-ins in `workbench-ui`, for Eclipse
2026-09. Built: the Tessera Store view, the inspection of a store directory as a summary, a table of partitions and
the findings; and the Tessera Profile view, the profile of a model file under the candidates typed in it. Each saves
its HTML report. Next: the bench and simulator results as views.

## 8. Open questions

1. **Where the workbench lives after phase 1:** a module of this repository, or a repository of its own. Decided for
   phase 4: its Eclipse views are plug-ins in this repository (`workbench-ui`), built with Tycho, beside the editor
   sample; the engine stays a package of the core jar, which exports it from 2.7.0.
2. **Versioning:** released with Tessera, or on its own schedule against the inspection API.
3. **Whether it may change a store** in a later phase (repartitioning, migration), and under what safeguards.
4. **Which Eclipse release** phase 4 targets. Decided: 2026-09, the editor sample's, so one target platform serves
   both.
5. **How a user supplies valid domain objects** to the generator when their constraints go beyond the metamodel's
   structure: repair, a factory hook, or both (section 6.4).

## 9. Risks

- **Scope.** A workbench invites becoming an IDE. The scope above is the guard: analyse and advise on partitioning.
- **Misleading measurements.** A bench run on a laptop advises poorly for production on an object store. Reports say
  where they were measured, and the bench is meant to run where production runs.
- **Unrepresentative synthetic data.** A twin that misses a statistic that matters gives confident, wrong
  advice. Reports compare the twin with the real model and name what was not matched (section 6.4).
- **Drift from Tessera's internals.** The inspection API is the boundary; its tests run with Tessera's.
- **Reading a store in use.** The inspector's report is a moment's view and may show a save half done; it says so,
  and re-reading is the remedy.
