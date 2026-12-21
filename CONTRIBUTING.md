# Contributing to Tessera

Tessera makes EMF's XMI persistence scale by **partitioning** a monolithic model into
disjoint, complete, lazily-loaded resources. This guide maps the code to the design and
explains the conventions.

## Start here

1. **[The specification](docs/emf-model-partitioning-spec.md)** is the source of truth.
   §0 is a plain-language overview; §1 onward is the engineering design. Every package and
   most methods cite the section they implement (e.g. `(§7.2)`).
2. **[Guided code tour](docs/code-tour.md)** — the order to read the source in, following one full
   runtime lifecycle through the packages. The fastest way in for a new contributor.
3. **[Architecture guide](docs/architecture.md)** — sequence diagrams of the core runtime flows
   (partition, cold resolve, save/reconcile, eviction, promote): who calls whom as it runs.
   **[How Tessera manages partitions](docs/partitions.md)** is its companion: what those flows act on,
   the bookkeeping's records, a partition's lifecycle, the files and sidecars, and the rules
   (`PartitionInvariants`). Its diagrams are generated from the code; when one is out of date,
   `PartitionsPageDiagramsTest` fails, and `-Ddocs.update=true` on that test writes it again.
4. **[Architecture Decision Records](docs/adr/)** — *why* the internals are built the way they are,
   especially where the obvious approach is wrong. Read the relevant record before changing how
   maintenance, proxies, scans, or commits work — each names what breaks if reversed.
5. **[README](README.md)** — quick pitch, build/run, benchmark and demo results.
6. **Run the demo** (below) to see the whole lifecycle end to end.

## Project layout

```
docs/emf-model-partitioning-spec.md   the design spec (§0–§17)
docs/code-tour.md                     guided reading path through the source
docs/architecture.md                  runtime sequence diagrams of the core flows
docs/partitions.md                    the records, the lifecycle, the files and the rules
docs/adr/                             architecture decision records (the "why")
docs/brand/                           Tessera logo + brand sheet
pom.xml                               Maven build (Java 17, EMF from Maven Central)
src/main/java/com/humanfactor/emf/partitioning/
  strategy/      uri/       core/         maintenance/  access/
  eviction/      concurrency/ store/      granularity/  observability/
  coordination/  benchmark/   workload/   examples/     demo/
src/test/java/.../partitioning/
  testutil/LibraryMetamodel.java        shared dynamic metamodel fixture
  <package>/<...>Test.java              per-package tests
samples/project-tracker/               standalone consumer app (own pom, depends on the artifact)
```

The `samples/project-tracker` module is **not** part of the reactor — it's a separate project that
depends on Tessera as an installed artifact (the external-consumer view). Build it with
`mvn install` at the root, then `mvn -q package` in the sample directory.

Each package has a `package-info.java` cross-referencing its spec sections. Public
interfaces define contracts; `Default*` / `Local*` classes implement them.

## Package ↔ spec map

| Package | Spec | Key types |
|---|---|---|
| `strategy` | §4 | `PartitioningStrategy` (+`Builder`), `PartitioningAnnotations` |
| `uri` | §9 | `PartitionUriResolver`, `PartitionUriProvider` |
| `core` | §3, §5, §9.4, §10.5 | `Partition`, `PartitionManager` (façade + migration walk), `ReverseReferenceIndex`, `PartitionCatalog` (re-attach), `ShardedSidecar` (both of those, 256 shards, ADR 0009) |
| `maintenance` | §6 | `PartitionDelta`, `DeltaSource`, `MaintenanceCore`, `NotificationDeltaSource` |
| `access` | §11 | `ModelAccessStrategy`, `AccessMode`, `PlainModelAccessStrategy` |
| `eviction` | §7.3 | `EvictionManager`, `DirtyPolicy`, `FairEvictionManager` (equal floor), `WeightedEvictionManager` (weighted quotas), byte-budgets via `setSizeEstimator` |
| `concurrency` | §10 | `ConcurrencyController`, `ConcurrencyPolicy`, `ConflictException` |
| `coordination` | §13.5-2 | `LeaseLockService` (pessimistic cross-host locks); in-memory + `ObjectStoreLeaseLockService` |
| `store` | §13 | `PartitionStore`, `ManifestCommit`; local (`LocalFileSystemStore`/`LocalManifestCommit`) and S3 (`S3Api`, `S3PartitionStore`, `S3ManifestCommit`, `HttpS3Api`+`AwsV4Signer`) |
| `granularity` | §14 | `GranularityController`, `PartitionMetrics`, `RepartitionAction` |
| `observability` | §12 | `PartitioningStatistics`, `PartitionStat`, `StatisticsReport` (load-safe snapshot + advisory report) |
| `benchmark` | §12 | `BenchmarkHarness` (monolith vs. partitioned) + `*Harness` experiments |
| `workload` | §12 | extended-library metamodel (`ExtendedLibraryMetamodel` ← `extlibrary.ecore`), `LibraryDataGenerator` (seeded, skewed), `WorkloadDriver` (concurrent multi-host op-mix), `LibraryVerifier` (correctness oracle), `WorkloadHarness` |
| `examples` | [tutorial](docs/tutorial.md) | `examples.extlib` (generated typed model from `extlibrary.ecore`/`.genmodel`), `examples.tutorial` (`LibraryTutorial` + `AdvancedLibraryTutorial` Part 2, `SampleLibrary`, `IntegrateExistingModel`, `RepartitionWholeModel`). Regenerate with `mvn -Pcodegen generate-sources` (ModelForge; see *Regenerating the generated models*). |
| `demo` | — | `TesseraDemo` (runnable end-to-end walkthrough) |
| `internal.bookkeeping` | [ADR 0016](docs/adr/0016-bookkeeping-is-an-emf-model.md) | Tessera's bookkeeping model, the default (`-Dtessera.bookkeeping=map` selects the maps until they are retired), generated from `tessera-bookkeeping.ecore`/`.genmodel` and never hand-edited; not public API, and left out of the Javadoc. Regenerate with `mvn -Pcodegen generate-sources`. |

`DefaultPartitionManager` is the hub: it owns the `ResourceSet`, runs the migration walk,
wires the plain maintenance path, and coordinates eviction, concurrency, and granularity.

## Build, test, run

```bash
mvn test              # compile + run the suite
mvn -q compile        # compile only

# classpath for running mains
mvn -q compile dependency:build-classpath -Dmdep.outputFile=cp.txt

# demo (narrated end-to-end)
java -cp "target/classes:$(cat cp.txt)" com.humanfactor.emf.partitioning.demo.TesseraDemo

# benchmark (give a fixed heap)
java -Xmx1g -cp "target/classes:$(cat cp.txt)" \
  com.humanfactor.emf.partitioning.benchmark.BenchmarkHarness
```

`.mvn/maven.config` makes Maven retry a download that Maven Central refuses for the moment: 8 tries instead of 3,
from 10 s apart, backing off to at most 5 minutes (the resolver retries 429 and 503, and honours `Retry-After`).
A cold build downloads a lot, and Central rate-limits busy addresses, CI runners among them, with 429 Too Many
Requests; without the retries one of those fails the build before it compiles anything.

## Working in Eclipse

The Maven build is the source of truth, and Eclipse reads it through m2e, which every Eclipse IDE package includes.
Eclipse's own project files (`.project`, `.classpath`, `.settings`) are not committed: m2e makes them on import.
[`tessera.setup`](tessera.setup) does all of the steps below from the Eclipse Installer (see the end of this
section).

You need an Eclipse 2026-09 or later, run on JDK 21, with JDK 17 also installed, since the library compiles for 17.
The *Eclipse Modeling Tools* package adds the Ecore and genmodel editors, which you need only to change a model.

**The library.** File → Import → Maven → Existing Maven Projects, with the repository as the root directory. Select
`/pom.xml`, and `samples/project-tracker/pom.xml` if you want the sample. Keep the project names m2e gives,
`partitioning` for the library: the editor sample's genmodel finds the editor templates at
`platform:/resource/partitioning/templates/emf-editor`.

- `src/experiments` (the benchmark harness and the equivalence runner) is a source folder like the others: the
  build adds it with `build-helper-maven-plugin`, which m2e follows.
- **The EMF Transaction strategy** (`src/emf-transaction`) is compiled only under the `emf-transaction` profile. In
  Project → Properties → Maven → Active Maven Profiles, enter `emf-transaction`, then Maven → Update Project. Its
  sources and tests appear, and EMF Transaction resolves from `lib/repo` (see
  [EMF Transaction strategy](#emf-transaction-strategy-opt-in)). Clear the profile to work as `mvn test` builds.
- Run the tests with Run As → JUnit Test on `src/test/java`, or on one class. The equivalence tests and the
  property tests run as they do under Maven, with their defaults.
- The `codegen`, `pit`, `bump` and release profiles are for the command line; leave them off in Eclipse.

**The generated editor** (`samples/project-tracker-editor`) is four Eclipse plug-ins built with Tycho:

1. Import them as Maven projects too: select `samples/project-tracker-editor/pom.xml` and its four modules (not
   `generator`, which only regenerates their code). m2e sets them up as plug-in projects through its PDE
   integration, *M2E - PDE Integration* in the Eclipse release repository; install it first if your package lacks it.
2. Open [`tracker-editor.target`](samples/project-tracker-editor/tracker-editor.target) and click *Set as Active
   Target Platform*. It holds the Eclipse release and Tessera's bundle that the Tycho build uses, from
   `download.eclipse.org` and Maven Central.
3. Run the editor with Run As → Eclipse Application on `tracker.editor`, and its test with Run As → JUnit Plug-in
   Test on `tracker.editor.tests`.

To regenerate its code in Eclipse, open `tracker/model/tracker.genmodel` and use Generate All; the result should be
what `samples/project-tracker-editor/regenerate.sh --check` accepts, as CI checks.

**With the Eclipse Installer.** In the installer's advanced mode, add [`tessera.setup`](tessera.setup) to the
*Projects* page with the green plus, by its raw URL
(`https://raw.githubusercontent.com/sdybiec/Tessera/main/tessera.setup`) or from a clone; choose *Eclipse Modeling
Tools* on the *Product* page. The setup asks for a JDK 17 and a JDK 21, installs m2e with its PDE integration, PDE
and the EMF SDK if the package lacks them, clones the repository, imports the library, both samples and the editor's
plug-ins with the project names above, and makes `tracker-editor.target` the target platform. It leaves the
`emf-transaction` profile off; turn it on as above.

## Docs site

The Markdown under `docs/` (plus the root README, CONTRIBUTING and RELEASING) also builds a docs
site with [MkDocs](https://www.mkdocs.org/) and Material for MkDocs ([`mkdocs.yml`](mkdocs.yml)):

```bash
python3 -m venv .venv && .venv/bin/pip install -r requirements-docs.txt
mvn -q javadoc:javadoc               # optional locally: the API reference under api/
.venv/bin/mkdocs serve               # live preview on http://127.0.0.1:8000
.venv/bin/mkdocs build --strict      # what CI runs
```

Keep writing for GitHub first: relative links to other docs, to `../src/...` and to root files all
work on both. [`tools/mkdocs/hooks.py`](tools/mkdocs/hooks.py) adapts them for the site and turns
the PNG + folded mermaid diagrams in `architecture.md` into live ones. The strict build fails on a
broken link, a missing anchor or a link to a repository file that does not exist, and the **Docs**
workflow runs it on every pull request and every push to `main`. A pull request that changes only
documentation (`docs/`, Markdown files, `mkdocs.yml`, `tools/mkdocs/`) runs the Docs workflow
alone; the **CI** build runs when anything else changes. Two Python-Markdown habits differ from
GitHub: put a blank line before a list, and indent a nested list by four spaces.

The site serves its own copy of [Mermaid](https://mermaid.js.org/), so readers' browsers fetch
nothing from a CDN. The first build downloads the pinned release from the npm registry into
`~/.cache/tessera-docs` and every build checks it against npm's integrity hash; later builds work
offline. To upgrade, change `MERMAID_VERSION` and `MERMAID_INTEGRITY` in the hook (it explains how);
stay on 11.x, which is what Material for MkDocs 9 drives.

**Code snippets come from the tested code.** The code blocks in the tutorial and the configuration
guide are generated from the classes in `examples.tutorial` (`LibraryTutorial`,
`AdvancedLibraryTutorial`, `ConfigurationGuideExamples`, `IntegrateExistingModel`,
`RepartitionWholeModel`), each run by its own test. In the Java, `// snippet:start NAME` … `// snippet:end NAME`
marks a region; a line ending in `// snippet:hide`, or a `// snippet:hide:start` …
`// snippet:hide:end` span, is test bookkeeping left out of the docs. In the Markdown, a comment
above a code block names the region(s) it shows, and is invisible on GitHub:

````markdown
<!-- snippet: ../src/main/java/com/humanfactor/emf/partitioning/examples/tutorial/LibraryTutorial.java#setup,partition -->
```java
(generated from the two regions)
```
````

After changing a marked region, regenerate the blocks with `python3 tools/mkdocs/snippets.py`
(standard library only). The **Docs** workflow fails when a block is out of date with its source.

## Regenerating the generated models

The typed model in `examples.extlib`, the bookkeeping model in `internal.bookkeeping` and the
sample's `com.example.tracker` are generated from their `.genmodel` and checked in. After editing an
`.ecore`, regenerate with the `codegen` profile:

```bash
mvn -q -Pcodegen generate-sources                                 # examples.extlib, internal.bookkeeping
(cd samples/project-tracker && mvn -q -Pcodegen generate-sources)  # the sample's model
```

The bookkeeping model is generated as it is and never edited: `BookkeepingGenerationTest` generates
it again in every `mvn test` and fails if the checked-in code differs.

The profile runs [ModelForge](https://github.com/sdybiec/ModelForge)'s `modelforge:generate`. It
merges into `src/main/java` with JMerge, so `@generated NOT` edits survive. It then deletes the
Eclipse-plugin scaffolding EMF writes beside the code (`plugin.xml`, `META-INF/MANIFEST.MF`, …).

ModelForge resolves from Maven Central like any other plugin, so the profile needs no token or
`settings.xml` entry. Check that a regeneration you did not intend to change anything leaves
`git status` clean.

## Design invariants to preserve (§6.4)

Any change to partitioning must keep these true after every `save()`:

1. **Disjoint** — each object in exactly one partition.
2. **Complete** — no object without a partition.
3. **Proxy fidelity** — every inter-partition reference is a resolvable proxy; intra-partition
   references are direct.
4. **Boundary correctness** — boundaries fall on a fragmenting feature *or* a dynamic
   per-instance root (`designated features ∪ dynamic roots`).
5. **ID stability** — a cross-referenceable object keeps its id across moves and reloads.

Two properties that are easy to break and worth guarding:

- **Lazy loading** — never resolve proxies you don't need. (A global `ECrossReferenceAdapter`
  was removed for exactly this reason; see `markInboundReferencesDirty` for the
  non-resolving alternative.) When in doubt, add a demo/benchmark check on resident count.
- **Persist only dirty** — `saveAll()` skips unmodified partitions and bumps version stamps
  only on save; keep modification tracking accurate.
- **Never persist an unloaded partition** — unloading a tracking-modification resource (eviction)
  marks it *modified*, so `saveAll()` must skip `!isLoaded()` partitions or it overwrites the
  file with empty content. Any new save path must respect this.
- **Load-safe statistics** — `statistics()` must stay cheap and force no loads: read file
  sizes off disk, residency/version from resource state, and counters — never walk objects
  or resolve proxies. It has to be safe to call on a cold model.
- **Manager thread-safety** — the manager may host many models in one `ResourceSet` and be
  called from many threads (§10.5). Any method that touches the bookkeeping maps or the shared
  `ResourceSet` (partition, split/merge, `save`, `resolve`, snapshots) must run under the
  re-entrant structural lock; a new fragment-root id must be globally unique (fail-fast on a
  duplicate). See the `multitenant` suite (`ModelIsolationTest`, `NamespaceIdentityTest`,
  `ThreadSafetyTest`).
- **Eviction policies** — many models sharing one resident budget must not starve one another.
  `DefaultEvictionManager` has two composable extension points: the `isProtected(Partition)` hook
  (protection) and `sizeOf`/`setSizeEstimator` (budget unit — count by default, or bytes). New
  protection policies (`FairEvictionManager` equal-floor, `WeightedEvictionManager` weighted
  quotas) override `isProtected` and accumulate quotas through `sizeOf` so they work under either
  budget; extend those hooks rather than reimplementing the LRU. See `EvictionFairnessTest` and
  `EvictionPolicyTest`. `PartitionManager.installEviction` drives eviction automatically on every
  load (`AutoEvictionTest`); operator-facing tuning lives in the
  [Configuration & Operations Guide](docs/configuration-guide.md).
- **Leak-free lifecycle** — every partition carries its model's id (`modelId`), so a model can
  be torn down as a unit: `releaseModel` (memory only) and `deleteModel` (memory + files) must
  reclaim *every* per-model structure — the three registry maps, the `statAccess` counters, the
  reverse-index entries, and the resource-set handles. When you add per-partition or per-model
  state, prune it in `unregister`/`deletePartition` too, and cover it in `ModelLifecycleTest`'s
  churn loop (`retainedAccessCounters()` is the leak probe).
- **Heterogeneous metamodels** — a manager may register several `EPackage`s; one strategy names
  each metamodel's fragmenting feature (`fragmentOn(lib.branches).fragmentOn(org.departments)`).
  The `testutil.OrgMetamodel` fixture is a second, distinct metamodel; see
  `HeterogeneousMetamodelTest`. The `FleetScaleHarness` (experiment #9) measures that resident
  memory tracks the working set, not the fleet.
- **Register-on-load & re-attach** — any partition file loaded through the manager's resource set
  (proxy navigation, cold reload, or `attachModel`) auto-registers via the load-callback, using
  the persisted `PartitionCatalog` (`partitionId → modelId`) to recover its model without walking
  the tree. Keep the catalog in step with `saveAll`/`deletePartition`, and remember that
  `reconcile` must skip proxies and existing partition roots (proxy resolution under observation
  can otherwise be mistaken for a new fragment root). Release/delete must `forget` the partition's
  version stamp + lock so a re-attach starts a fresh optimistic epoch. See `ModelReattachTest`.
- **Concurrent content edits** — `DefaultMaintenanceCore` records deltas on the editing thread, so
  its pending sets are monitor-guarded; parallel edits to distinct partitions must not corrupt
  recording. See `ConcurrentEditTest` (a `@RepeatedTest`).

## Testing conventions

- **Fixture:** `testutil.LibraryMetamodel` builds a dynamic `Library → Branch → Shelf → Book`
  (+ Book→Book cross-ref) with real `EReference`s — no code generation. It has
  `create/setName/getName/add` and `annotateFragmenting` helpers.
- **File-backed tests** use JUnit `@TempDir` and a `file:` base URI.
- **Reload pattern** — the strongest tests partition with one manager, then create a *fresh*
  `DefaultPartitionManager` on the same base dir (simulating a new process) and verify
  navigation/resolution across partition boundaries. Follow this for any persistence change.
- Every new behavior gets a test; `mvn test` must stay green.

### How much of the equivalence testing to run

The exhaustive short sequences ([how they work](docs/research/README.md#exhaustive-short-sequences)) can
take many hours in every cell. Development runs three tiers of them:

1. **Every change.** `mvn test` and `mvn -Pemf-transaction test`. They run the equivalence property, every
   regression case in `src/test/resources/equivalence/regressions`, and the exhaustive sequences at depth 2
   in the default cells, with XMI sidecars, the format Tessera writes from 2.0. A regression case found with
   `.properties` sidecars runs in both: as found, and in XMI. CI runs the same.
2. **Before a pull request that changes the save, eviction, undo, transactions, the bookkeeping, or how a
   failed read or write is handled.** Depth 3, with every write failed up to depth 3 and every read up to
   depth 2, in two cells: `SHARDED` at B = 4 on files with plain access, and `SHARDED` at B = 4 on the
   object store under EMF Transaction, both with XMI sidecars, the format Tessera writes from 2.0. When the
   change touches the bookkeeping, add the second cell under the EMF bookkeeping too; when it touches the
   sidecars' stored formats (ADR 0017), add both cells again with `.properties` sidecars, the format a 1.x
   store is read in. Run it with `tools/exhaustive.py`, which splits the cells into shards of a few
   minutes, runs one on each core, and resumes where it stopped if it is interrupted. On four cores it
   takes about 20 minutes:

    ```bash
    python3 tools/exhaustive.py run --tier 2    # or --tier 2-bookkeeping, or --tier 2-sidecars, for the others
    ```

    Or run the **Exhaustive sequences** workflow from the Actions tab, on the branch to test. The run ends
    with a table of the cells; a sequence that diverges is written as a regression case, and the exit code
    is not 0. [How the script works](docs/research/README.md#exhaustive-short-sequences).
3. **Before a release, and for the research results once the design settles.** Every cell under both
   bookkeepings at depth 3, with XMI sidecars: `python3 tools/exhaustive.py run --tier 3`, or the workflow's
   tier 3 on eight runners. For the research results, also the B = 4 cells at depth 4: the runner's
   `exhaustive` experiment runs them and records the totals
   with the run ([the long run](docs/research/README.md#exhaustive-short-sequences)). These take many
   hours: `--parallel` runs one cell on each core you give it.

Tier 2 follows where the exhaustive sequences have found bugs. They saved twelve regression cases, 11 at
B = 4 and 10 under `SHARDED`. Eight came from tier 2's two cells: five from the cell on files, three from
the EMF Transaction cell on the object store. The other four came from cells tier 2 leaves out:

- `SHARDED`, B = 4 on the object store, plain access;
- `SHARDED`, B = 64 on files (a torn file);
- `ROOT`, B = 4 on the object store, EMF Transaction;
- `ROOT`, B = 4 on files, EMF Transaction, at depth 4 (finding 47).

A bug saved from one cell may also show in others, but the runs do not record that. Tier 2 can miss what
only those cells, or only depth 4, reach, so tier 3 is still the final check.

## Adding or implementing a component

1. Put the contract in a public interface in the right package, citing the spec section.
2. Add a package-private/`Default*` implementation.
3. Wire it into `DefaultPartitionManager` if it participates in the lifecycle.
4. Add a test (interface contract + a reload-verified integration case where relevant).
5. Update the README status list and, if behavior changes, the spec.

## License headers

Tessera is [EPL-2.0](LICENSE). Every Java file carries an SPDX identifier on its first lines:

- **Hand-written** files start with `// SPDX-License-Identifier: EPL-2.0` and a blank line, above
  the `package` line (and above the Javadoc, in a `package-info.java`).
- **Generated** files get the header from EMF itself: `extlibrary.genmodel`,
  `tessera-bookkeeping.genmodel` and the sample's `tracker.genmodel` set
  `copyrightText="SPDX-License-Identifier: EPL-2.0"`, which the generator
  writes as the file comment. Don't hand-edit it. Note that JMerge **keeps an existing file's
  header** when regenerating, so changing `copyrightText` later only reaches files the generator
  creates fresh; to restamp existing ones, delete the generated files and rerun `-Pcodegen`.

## EMF Transaction strategy (opt-in)

The `EMF_TRANSACTION` `access` strategy (§11) is implemented in
`EmfTransactionModelAccessStrategy` + `TransactionChangeSource` under `src/emf-transaction`,
compiled and tested only under the `emf-transaction` Maven profile:

```bash
mvn -Pemf-transaction test    # compiles and RUNS the transaction path
```

It targets the stable `TransactionalEditingDomain` / `RecordingCommand` /
`ResourceSetListener` API, reuses `NotificationDeltaSource.normalize` so its batched deltas
match the plain path (§11.4), and skips EMF's commit-time validation (`OPTION_NO_VALIDATION`)
to keep the runtime dependency set minimal. The default build uses `PlainModelAccessStrategy`
and never touches these sources.

EMF Transaction 1.10.0 (which links with modern EMF) is vendored into a project-local Maven
repository at `lib/repo`, since Maven Central only carries the 2007 1.1.0. Its remaining
runtime deps (`emf.edit`, `emf.ecore.change`, `equinox.common`, `core.runtime`) come from
Central.

## Known limitations / future work

- **Cross-partition reference integrity on re-home** is handled for the granularity
  split/merge path (`promoteToPartition` / `inlinePartition`) by a persisted
  `ReverseReferenceIndex` (§9.4): it locates and fixes even *unloaded* referrers, with object
  ids preserved across the move (§9.3). Reparenting through a non-fragmenting reference (a user
  edit EMF performs directly) remains best-effort — only loaded referrers are updated — because
  EMF reassigns the object's id when it lands in a new resource.
- `GranularityController` implements SPLIT/MERGE; REBALANCE is unimplemented.
- The EMF Transaction path is validated on standalone EMF (no OSGi) with commit-time
  validation disabled; running under a full Eclipse/OSGi runtime is untested here.
- The S3 store is wired into the manager via `PartitionStoreUriHandler` + `installStore`, so an
  `s3://` base URI makes the manager persist partitions — and the reverse-reference/catalog
  sidecars (routed through the `URIConverter`) — to and from S3, with saves using an `If-Match`
  ETag CAS for cross-host optimistic concurrency (`S3BackedManagerTest`); eviction's
  `SAVE_THEN_EVICT` saves through the manager's `save()`, and so the same conditional write. For high contention,
  `coordination` adds pessimistic lease locks. The S3 client is verified by an in-memory `S3Api`,
  an embedded S3 server over real sockets, and a SigV4 test vector; run `S3EndpointIntegrationTest`
  (env-gated) against a real endpoint such as ladon-s3-server.

## Commits

Write clear, imperative commit messages that say what changed and why, and reference the
spec section when relevant. Keep the build green (`mvn test`) in every commit.
