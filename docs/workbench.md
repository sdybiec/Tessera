# Tessera Workbench

For **developers** choosing how to partition a model, and **operators** checking a stored one. The workbench is a
set of tools in the core library. From 2.3.0 it has a profile of how a model would split under candidate fragmenting
references, an inspection of what a store holds, a synthetic *twin* of a model at any size, and a bench that measures
what different settings do to workloads on a model. 2.7.0 adds recording an application's workload and replaying it,
workload mixes, a simulator, profiles of stored models, and Eclipse views. The full plan is in the
[workbench proposal](research/proposal-workbench.md).

None of the commands writes to an existing store or changes a model; `twin` and `export` write only the file they
are given, and `bench` only the stores it makes under its work directory. Each prints text, and
`inspect` and `profile` take `--html` to also write one self-contained page, with no scripts or external files,
that you can keep or share.

## Running it

From a checkout of Tessera:

```bash
mvn -q compile exec:java -Dexec.mainClass=com.humanfactor.emf.partitioning.workbench.Workbench \
    "-Dexec.args=inspect /path/to/store"
```

From your own project, put Tessera and EMF on the classpath and run the same class:

```bash
java -cp "partitioning-2.7.0.jar:<EMF jars>" com.humanfactor.emf.partitioning.workbench.Workbench --help
```

The exit status is 0 on success, 1 when `inspect` has findings, and 2 on a usage or input error, so either command
can gate a script.

## Profile a model before partitioning it

`profile` reads a model and its metamodel, and reports how the model would split under each candidate set of
fragmenting containment references. It doesn't partition anything or change a store.

```text
workbench profile <model.xmi | store-directory> <metamodel.ecore> [--fragment Class.reference]...
                  [--candidate name=Class.ref,Class.ref]... [--fine n] [--coarse n] [--html <file>]
                  [--model id] [--budget n]
```

From 2.7.0, `profile` also takes a store directory, to profile a model already partitioned, how it is stored or how
another candidate would split it, without loading it whole. It walks the model twice with Tessera's evicting walk,
keeping at most `--budget` partitions loaded (default 64): once to find which partition each candidate puts each
object in, once to count the cross-references that cross them. It holds each object's ID and its partitions, not
the objects: an estimated 150 bytes or so an object, more for long IDs, so it profiles models larger than the heap.
`--model` chooses the model when the store holds several. On the same model it reports what profiling the file
reports.

- `--fragment` options together form one candidate, named `given`.
- Each `--candidate` names another, so one run compares several.
- References are written `Class.reference`, as in the metamodel, and must be containment references.

For each candidate it reports:

- **Partitions:** a partition starts at each root and at every object held by a candidate reference.
- **Sizes:** objects in each partition, as minimum, median, p90, maximum and mean, and as a histogram in the page.
- **Crossing references:** the share of cross-references whose target would sit in another partition. Following
  one of those loads the other partition. References that leave the model count as crossing.
- **Flags:** a median under `--fine` (default 30 objects) or over `--coarse` (default 1,000), partitions beyond
  them, more than half the cross-references crossing, or a single partition.

For example, on a library of 300 branches:

```text
candidate        partitions   median      max   crossing
given                   301       24      264      99.1%
shelves                2245        5       12      99.9%
books                  8212        1       57     100.0%
```

The thresholds are a starting point, not a rule. In Tessera's own study, read latency was best near 89 objects a
partition and several times worse at 10, while saves were cheapest at 1,000; see the
[whitepaper](research/whitepaper.md). The best choice depends on your workload, so treat the profile as a way to
narrow the candidates, then measure the ones left.

## Inspect a store

`inspect` reports what a Tessera store on the local file system holds, reading only its files.

```text
workbench inspect <store-directory> [--html <file>]
```

It reports:

- **The store:** the sidecar format its marker names, the number of partitions and their bytes, the objects (from
  the location index) and the sidecars' bytes.
- **Models:** for each, its partitions, bytes and objects, largest first.
- **Sidecars:** for each of the three, its shard files, bytes and entries. See [Sidecar shards](sidecars.md).
- **Partition sizes** and the largest partitions.
- **Findings,** where the files and the sidecars disagree:
    - a partition file with no catalog entry;
    - a catalog entry, or a location-index entry, with no partition file;
    - shard files still in the `.properties` format of a store from before 2.0.

A finding means the store and its indexes disagree, for example after a copy that missed files or a crash
outside Tessera's control. The inspection doesn't repair anything.

## Generate a synthetic twin

`twin` measures a model's statistics, writes a synthetic model with the same statistics at a chosen size, and
compares the two. Use it to try settings on a model larger than the one you have, or to share a model's shape without
sharing its contents.

```text
workbench twin <model.xmi> <metamodel.ecore> --out <twin.xmi> [--scale x] [--seed n]
               [--fragment Class.reference]... [--candidate name=Class.ref,Class.ref]...
```

- `--scale` multiplies the number of children each root holds; everything below follows the measured distributions.
  The default is 1.
- `--seed` picks the random sequence; the same model, scale and seed always give the same twin. The default is 1.
- `--fragment` and `--candidate` work as in `profile`, and add a comparison of how the original and the twin would
  partition.

A twin keeps:

- how many children each containment holds, and of which classes;
- how many targets each cross-reference has, and how far they reach: the depth of the source's and target's common
  ancestor. Partitions are subtrees, so this keeps the share of references that cross a partition boundary under
  any choice of fragmenting references;
- how long string values are. The values themselves are random letters: nothing of the original is copied.

The comparison lists each statistic for the original and the twin, with the ratio expected: the scale for counts of
objects and references, 1 for means. A statistic more than 15% off, or a mean reach more than a quarter of a level
off, is marked `!`. For example, a twin ten times the size of a library of 300 branches:

```text
statistic                                  original         twin     ratio  expected
children per Branch.shelves, mean              6.48         6.84      1.06         1
children per Library.branches, mean             300         3000     10.00        10
objects                                       10156       106803     10.52        10
targets per Book.relatedBooks, mean            0.50         0.50      0.99         1
```

A twin does not yet keep hubs (objects that many others reference) beyond what the reach implies, values other than
string lengths, or constraints beyond the metamodel's structure, such as a domain's own validators. It is built in
memory, so the heap bounds its size. Profile the twin as you would the original, then partition it with Tessera to
try settings; measuring workloads on it is the next step of the [proposal](research/proposal-workbench.md).

## Measure candidates with the bench

`bench` measures what Tessera's settings do to workloads on a model: the original, or a twin of the size you care
about. For each candidate set of fragmenting references, it partitions a copy of the model into a store of its own
under `--work`. Then, for each eviction budget, it runs each workload in a fresh JVM, repeated, and reports the
median of the runs with the lowest and highest.

```text
workbench bench <model.xmi> <metamodel.ecore> --work <dir> [--fragment Class.reference]...
                [--candidate name=Class.ref,Class.ref]... [--budget n]... [--workload name]...
                [--repeats n] [--reads n] [--warmup n] [--updates n] [--heap size] [--seed n]
                [--budget-bytes size]... [--hot n] [--read-class Class]... [--read-by uri|navigation] [--csv file]
```

- `--budget` is the number of partitions Tessera keeps loaded; 0, the default, means no eviction. Give several to
  compare them.
- `--repeats` (default 3) runs each cell that many times, each in a fresh JVM with `--heap` (default `1g`).
- `--work` must be empty or absent; the stores stay there afterwards for you to inspect.
- `--budget-bytes` gives the budget in bytes of partition files instead, the root not counted.
- `--hot n` confines reads to n partitions picked once from the seed, and `--read-class` to objects of those classes.
- `--read-by navigation` reads each object by walking from the root through containment, loading each partition on
  the way as an application navigating the model does; the default, `uri`, resolves each object's URI directly.
- `--csv` appends every repeat's metrics to a file, for your own analysis.

The workloads are generic, so they run on any model:

| Workload | What it does | What it reports |
|---|---|---|
| `open` | Opens the store and loads the root, from a cold start | open time, heap |
| `read` | After `--warmup` reads, reads `--reads` random objects by their URIs | p50 and p95 per read, total |
| `follow` | As `read`, and resolves every cross-reference each object holds | as `read`, references followed |
| `update` | Changes a string attribute of a random object and saves, `--updates` times | save p50 and p95, bytes written |
| `walk` | Visits the whole model with Tessera's evicting walk | walk time, objects visited, heap |

`read`, `follow`, `update` and `walk` also report what Tessera did while they were measured, from its run-time
counters (`manager.metrics()`): `loads`, `objects per load`, `load ms mean`, `evictions` and `sidecar shard reads`.
They explain a latency: a candidate whose reads are slow because each load brings in a large partition shows it in
objects per load, and one whose budget is too small shows evictions close to its loads.

For example, on a library of 300 branches with a budget of 32 partitions, partitioning by branch or by shelf:

```text
Workload update
  candidate      budget       bytes written p50   ...   save p50 ms
  given          32          3375 [2772, 10253]   ...   4.75 [4.46, 5.93]
  shelves        32              589 [581, 632]   ...   5.06 [4.94, 5.28]

Workload walk
  candidate      budget   ...   walk ms
  given          32       ...   561 [559, 687]
  shelves        32       ...   1707 [1467, 1764]
```

Finer partitions write less per save but take three times as long to walk. A twin of the same library gave
3,309 and 642 bytes, and 549 and 1,718 ms: close enough to choose between the candidates the same way.

Read the numbers with care:

- They hold for the machine they ran on. Run the bench where production runs, against its kind of store.
- Bytes written count every byte Tessera writes, partitions and sidecars alike.
- Heap is measured after two garbage collections, so it is approximate.
- The forks load the metamodel from its `.ecore` file, so they measure dynamic EMF objects. Tessera's study found
  generated code within a few percent of them.
- `update` changes the candidate's store; each repeat picks the same objects with new values.

## Describe a workload as a mix

Between the generic workloads and a recorded trace, `--mix` describes a workload by its parameters: a mix of
operations, how skewed their choice of partition is, and how many run in each operation scope. From 2.7.0:

```bash
workbench bench model.xmi library.ecore --work /tmp/bench --mix read=60,follow=20,update=15,save=5 \
    --zipf 1.0 --session 5 --operations 1000 --fragment Library.branches --budget 32
```

Each operation acts on an object the skew picks:

| Operation | What it does |
|---|---|
| `read` | looks the object up, loading its partition if it is not loaded |
| `follow` | as `read`, and resolves every cross-reference the object holds |
| `update` | sets one of its string attributes to a new value |
| `add` | creates an object in one of its containment lists: a new partition if the list fragments |
| `delete` | removes an object an `add` of the same run created, so nothing else refers to it |
| `save` | closes the scope, saves, and opens a new one |

- `--zipf s` skews the choice of partition. At 0, the default, every partition is as likely. Above 0, the partitions
  are ranked in an order drawn once from `--seed`, and the `r`-th is picked in proportion to `1 / r^s`, so a few
  are hot. Within a partition, each object is as likely.
- `--session n` (default 1) runs n operations in each operation scope, as an application groups the steps of one
  user action. Eviction happens between scopes.
- `--operations n` (default 500) is how many operations a run measures.

Instead of weights, `--mix` takes a preset. Each is only a guess at a kind of application:

| Preset | Mix |
|---|---|
| `browse` | `read=80,follow=20` |
| `edit` | `read=50,follow=10,update=30,save=10` |
| `build` | `read=20,add=60,update=10,save=10` |
| `churn` | `read=30,add=25,delete=25,update=10,save=10` |

With `--mix` and no `--workload`, the bench runs only `mix`. It reports, for each operation done, its p50 and p95
time and its count, the whole run's time (`mix ms`), and the operations `skipped` because they could not apply to
the object picked: an update of an object with no string attribute, an add to one with no containment list of a
concrete class, a delete with nothing added. Like the other workloads, it also reports the run-time counters. A mix
is a model of a workload, with guessed parameters: where you can, record your application and replay the trace.

## Record your application's workload and replay it

From 2.7.0 the bench can replay what your application actually does, instead of its generic workloads. Record a
trace while the application runs, against its store:

```java
try (TraceRecorder trace = TraceRecorder.start(manager, Path.of("orders.trace"))) {
    ... // the application runs as usual
}
```

The trace records each lookup across a partition boundary, each save and each eviction pass, with its time:

- **A lookup** is EMF resolving a proxy as the application navigates into another partition, or a call to
  `manager.resolve`. These are what each partitioning makes cost differently. Reads inside a partition already
  loaded are plain field reads that EMF does not report, so they are not recorded.
- **Objects are recorded by their IDs,** never by their values. The IDs are the store's, so a trace is as private as
  they are.
- **Changes are not recorded,** only the saves. The replay times the saves, which write nothing new.

The recorder uses `DefaultPartitionManager.addAccessListener`, a hook any tool can use. With no listener installed it
costs nothing; with one, each lookup also checks its caller's stack, so record a representative session rather than
leave it on.

To replay, the bench needs the model with the same object IDs as the store the trace was recorded on. `export`
writes a stored model as one XMI file, every object keeping its ID:

```bash
workbench export /path/to/store library.ecore --out model.xmi
workbench bench model.xmi library.ecore --work /tmp/bench --trace orders.trace \
    --candidate branches=Library.branches --candidate shelves=Library.branches,Branch.shelves --budget-bytes 64m
```

`export` loads the whole model to write it, so it needs the heap for it; `--model` chooses one when the store holds
several. With `--trace` and no `--workload`, the bench runs only `replay`. It replays each lookup, of the same object
by its ID, in an operation of its own, and each save, and reports:

| Metric | What it is |
|---|---|
| `lookup p50 ms`, `lookup p95 ms` | how long one lookup took, loading included |
| `replay ms` | the whole trace, lookups and saves |
| `lookups`, `lookups unmatched` | lookups replayed, and those of an ID the model does not have |
| `saves`, `save ms total` | the saves replayed, and their time |

It also reports the run-time counters every other workload does: loads, objects per load, mean load time, evictions
and sidecar shard reads. A replay goes as fast as it can, so it measures the cost of the lookups, not the
application's own pacing.

### Fit a mix to a trace

A trace replays one session as it was. To run a workload like it for longer, or on a twin of another size, fit a
mix to it. `fit` reads the trace and the store it was recorded on, and prints the mix. Its report looks like this
(the numbers are illustrative):

```text
$ workbench fit orders.trace /path/to/store library.ecore
Trace: 12,480 lookups, 96 saves
Partitions: 4,210 in the store, 1,388 of them looked up
Busiest tenth of partitions: 71.4% of lookups in the trace, 70.9% under the fitted skew
Fitted mix: --mix read=992,save=8 --zipf 1.12 --session 1 --operations 12576
```

The fit takes what a trace shows: the share of lookups and saves, and how the lookups concentrate on partitions,
as the Zipf skew that best matches the trace's share of lookups in its busiest 1, 2, 5, 10, 20 and 50% of
partitions. It walks the stored model, under `--budget` partitions (default 64), to find each object's partition.
What a trace cannot show stays out: lookups become reads, there are no updates, adds or deletes, and the session is
1. Add them to the mix by hand if the application makes them, and compare the fitted mix's results with the trace's
own replay before relying on it.

## Sweep settings with the simulator

The bench takes minutes a cell, so it suits comparing a few settings. From 2.7.0, `simulate` estimates in
milliseconds what a mix would make Tessera load, for every candidate and budget you give it, so you can sweep many
and then measure the best few on the bench:

```bash
workbench simulate model.xmi library.ecore --fragment Library.branches \
    --candidate shelves=Library.branches,Branch.shelves --budget 16 --budget 64 --budget 256 \
    --mix browse --zipf 1.0 --operations 10000 --calibration bench.csv
```

It replays the mix at the level of partitions, without EMF. Each operation that looks an object up picks a
partition as the bench's `mix` does, and the simulator looks it up in a cache of the budget's size: the root's
partition stays loaded and counts in the budget, and a load over the budget evicts the least recently used. For each
candidate and budget it reports the loads, the share of lookups that found their partition loaded, and the objects
a load brings in.

With `--calibration`, a CSV from `bench --csv`, it also estimates the loads' time. It fits a load's time as a fixed
cost plus a cost per object, from the bench's own `objects per load` and `load ms mean`. Run that bench on the
machine and store you care about, with candidates of different sizes, so the line has a spread to fit.

**How far to trust it.** On the library model, across 32 cells (two mixes, two skews, two session lengths, two
candidates, two budgets), the simulator's loads were within 12% of the bench's, and ranked the cells the same way;
a test keeps them within 20%. It leaves out what it cannot see without EMF: a `follow`'s lookups of cross-reference
targets, the sidecars, saves and the time of anything but loads. Use it to narrow the candidates, not to predict a
latency.

## In Eclipse

The Workbench's Eclipse views are plug-ins in this repository's
[`workbench-ui`](https://github.com/sdybiec/Tessera/tree/main/workbench-ui) folder, for Eclipse 2026-09. The first,
**Tessera Store**, shows what `inspect` reports: a summary line, the partitions largest first in a table, and the
findings. Its toolbar opens a store directory, reads it again, and saves the HTML report. Like `inspect`, it loads no
partition and changes nothing. The second, **Tessera Profile**, shows what `profile` reports for a model file and the
candidates you type, and saves its HTML report too. The views need a Tessera bundle that exports the `workbench`
package, as releases do from 2.7.0. They are not published themselves: build them from the repository, as the
folder's README describes.

## From code

Both are plain APIs:

```java
StoreInspection.Report store = StoreInspection.inspect(Path.of("/path/to/store"));
StructureProfiler.Profile profile = new StructureProfiler()
        .profile("branches", resource.getContents(), Set.of(libraryPackage.getLibrary_Branches()));
String page = WorkbenchReport.html(List.of(profile));
List<EObject> twin = new TwinGenerator(ModelStatistics.of(resource.getContents()), 10, 1).generate();
```

`StoreInspection` is in `com.humanfactor.emf.partitioning.core`; the profiler, reports, command line, and the trace
recorder and its `Trace` reader are in `com.humanfactor.emf.partitioning.workbench`.

## What's not here yet

The bench runs on local stores only, not S3, and the mix's presets are guesses, not the study's own scenarios. The
simulator models loads only; what else phase 3 of the [proposal](research/proposal-workbench.md) might add to it is
open. The Eclipse views cover inspecting a store and profiling a model file; the bench and the simulator have no view
yet.
