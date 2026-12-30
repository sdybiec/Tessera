# Testing under eviction

For **developers** adopting Tessera in an existing EMF application. With an eviction budget, Tessera unloads
partitions as the application works, and code written for a model in one resource can then hold objects that are no
longer live. The eviction test kit, new in 2.5.0, finds where that changes what the application does: it runs the
application's own script of what it does with its model, with and without Tessera, and reports every step and every
stored object that differs.

The kit is `com.humanfactor.emf.partitioning.testkit.EvictionTestKit`, in the [API reference](api/index.html). For
what to change when it finds something in an EMF.Edit application, see the [EMF.Edit guide](emf-edit-guide.md).

## What it needs

The kit is in Tessera's own jar, from 2.5.0, so an application that depends on Tessera has it already:

```xml
<dependency>
  <groupId>com.humanfactor.emf</groupId>
  <artifactId>partitioning</artifactId>
  <version>2.6.1</version>
</dependency>
```

It needs no test framework: `assertNoDifferences` throws an `AssertionError`, which JUnit and TestNG both report as a
failure. It needs EMF.Edit only if the script uses it. In OSGi, the bundle exports
`com.humanfactor.emf.partitioning.testkit`.

## The cells

The kit runs the script once in each *cell*, each on its own copy of the model and its own store:

| Cell | The model | What it is for |
|---|---|---|
| `one resource` | In one XMI file, in a plain resource set, with no Tessera | What the application was written for: every other cell is judged against it |
| `Tessera` | Partitioned, with no eviction | Differences that partitioning alone causes |
| `Tessera, budget B` | Partitioned, with a `DefaultEvictionManager` keeping at most B partitions loaded | Differences that eviction causes, one cell for each budget given |

After the script, the kit reads each cell's stored model back in a fresh session, whole, and compares it with the
one-resource cell's.

## Setting it up

The application gives the kit its model, built in memory, a factory for its partition manager, the budgets, and a
directory for the cells' stores:

<!-- snippet: ../src/test/java/com/humanfactor/emf/partitioning/testkit/EvictionTestKitTest.java#test-kit -->
```java
return EvictionTestKit.builder()
        .model(() -> LibraryFixture.model(mm))
        .manager(base -> LibraryManagers.branchFragmenting(base, mm))
        .budgets(2, 8)
        .directory(dir);
```

| Method | What it gives |
|---|---|
| `model(supplier)` | The model each cell starts from. It is called once, and each cell gets its own copy. |
| `manager(base -> …)` | A partition manager over the store at `base`, configured as the application configures it: its packages and its partitioning strategy. It is called for every session a cell opens. The kit installs the eviction manager itself, so the factory should not. |
| `budgets(b…)` | The eviction budgets to run under, in partitions, besides no eviction. Each is at least 1. By default, 2. |
| `directory(dir)` | Where the cells' stores go, one subdirectory each. A JUnit `@TempDir` is the usual choice. |
| `run(script)` | Runs the script in every cell and returns the report. |

## Writing the script

The script is what the application does with its model, written against a `Session`. It works on the model the
session opened, records what the application would see, and saves and reopens as the application does:

<!-- snippet: ../src/test/java/com/humanfactor/emf/partitioning/testkit/EvictionTestKitTest.java#test-kit-script -->
```java
return session -> {
    AdapterFactoryEditingDomain domain = tesseraDomain && session.partitioned()
            ? new TesseraEditingDomain(LibraryFixture.adapterFactory(), ReportingCommandStack.rethrowing(),
                    session.manager())
            : new AdapterFactoryEditingDomain(LibraryFixture.adapterFactory(),
                    ReportingCommandStack.rethrowing(), session.resourceSet());
    List<EObject> branches = mm.many(session.root(), mm.branches);
    EObject selected = branches.get(0);
    session.observe("selection shown", () -> mm.getName(selected));
    session.step("browse", () -> branches.forEach(mm::getName));
    session.step("rename", () -> domain.getCommandStack().execute(SetCommand.create(domain, selected,
            selected.eClass().getEStructuralFeature("name"), "Renamed")));
    session.save();
    EObject reopened = session.reopen();
    session.observe("after reopening", () -> mm.getName(mm.many(reopened, mm.branches).get(0)));
};
```

| `Session` method | What it does |
|---|---|
| `root()` | The model's root, as this session opened it. |
| `resourceSet()` | The resource set the model is in: build the editing domain, or anything else, over it. |
| `partitioned()` | Whether Tessera partitions the model in this cell: `false` in the one-resource cell. |
| `manager()`, `eviction()` | The partition manager and the eviction manager, or `null` where the cell has none. |
| `observe(name, value)` | Records what `value` gives, by its text, or the exception it throws, by its class. |
| `step(name, action)` | Runs `action`, and records `done`, or the exception it threw, by its class. |
| `save()` | Saves as the application saves: Tessera's `save()`, or the one resource's. |
| `reopen()` | Opens the model again from what is stored, as a new session would, and returns its root. |
| `cell()` | The cell's name. |

Some things to know when writing one:

- **Observations are compared by their text.** Record what the user would see, such as names, counts and titles,
  not objects, identities or hash codes, which differ between cells even when nothing is wrong.
- **A name can be used more than once.** The second observation of the same name is recorded as `name #2`, and so on.
- **A failure doesn't stop the run.** `step` and `observe` record an exception and the script carries on. An exception
  the script throws itself is recorded as `(the script)`, and the stored model is still compared.
- **Hold the objects the application would hold.** The point is to catch code that keeps an object across work that
  evicts its partition, as the `selected` branch above does. Re-reading everything from `root()` at each step hides
  exactly that.
- **Save before the script ends** if the stored model should reflect its edits: the kit compares what is stored, not
  what is in memory.

## Reading the report

`report.assertNoDifferences()` passes when no cell differs. Otherwise it fails with the report as Markdown: each
cell's steps beside the one-resource cell's, the differing values in bold, then the list of differences. With a plain
editing domain, the script above gives:

| Step | one resource | Tessera | Tessera, budget 2 | Tessera, budget 8 |
|---|---|---|---|---|
| selection shown | Branch 0 | Branch 0 | Branch 0 | Branch 0 |
| browse | done | done | done | done |
| rename | done | done | **threw StaleObjectException** | done |
| after reopening | Renamed | Renamed | **Branch 0** | Renamed |

```text
- Tessera, budget 2: rename: expected done, was threw StaleObjectException
- Tessera, budget 2: after reopening: expected Renamed, was Branch 0
- Tessera, budget 2: stored model: expected /branches[0] : Branch | name=Renamed, was (absent or different)
- Tessera, budget 2: stored model: expected (absent or different), was /branches[0] : Branch | name=Branch 0
```

Under a budget of 2, browsing the other branches evicted the selected branch's partition, so the rename reached a
dead copy: Tessera refused it with `StaleObjectException`, and the stored model kept the old name. With a budget of 8
the whole library stays loaded, and with `TesseraEditingDomain`, whose commands act on live objects, no cell differs.

From 2.6.0, a write to a one-way reference on a dead copy, such as adding to a book's `relatedBooks`, is refused the
same way and shows as `threw StaleObjectException` on its step. In 2.5.0 Tessera let that write through and it was
lost, so the report showed only a stored-model difference. The same script can therefore report a step difference
under 2.6.0 where 2.5.0 had none: the cause is the same, only reported earlier. A write to a two-way reference on a
dead copy is still not refused, since EMF itself writes there to keep the other end consistent; if it is lost, it
shows only in the stored model.

**The stored model** is compared one line per object. Each line has the object's containment path from the root, its
class, its stored attribute values, and its references, each by its target's path. IDs, resources and partitions
don't appear, so the same logical model gives the same lines in every cell. Transient, derived and volatile features
are left out. A reference to an object outside the model shows as `(outside the model: Class)`, and one that can't be
resolved as `(unresolved Class)`.

To use the results in other ways, a `Report` also has:

| Method | What it gives |
|---|---|
| `hasDifferences()` | Whether any cell differs. |
| `differences()`, `differences(cell)` | Every difference, or those in one cell, each with its cell, what differed, and the expected and actual values. |
| `results()` | Each cell's observations and stored lines, the one-resource cell first. |
| `toMarkdown()` | The report as above, for a test log or a CI summary. |

## Choosing budgets

A budget is the most partitions the eviction manager keeps loaded. Two kinds are worth running:

- **The budget the application will use,** so the test checks what users will see.
- **A small one, such as 2,** which evicts on almost every step. It shows quickly whether the application holds
  objects across work that loads other partitions. A difference there that the real budget doesn't show still means
  the application depends on how much happens to stay loaded.

A budget large enough to hold the whole test model checks partitioning alone, like the `Tessera` cell.

## What it doesn't cover

- **One session at a time.** Each cell runs the script in one session. Two applications sharing a store, and saves
  that conflict, are not exercised.
- **Transactions are the script's.** The kit opens none: with a manager on EMF Transaction, the script runs its
  writes in transactions, as the application does, through the editing domain's command stack. The
  [EMF.Edit guide](emf-edit-guide.md#an-editor-on-emf-transaction) has such a script. In 2.5.0 the kit could not
  create the store for a manager on EMF Transaction; that is fixed in 2.6.0. Also from 2.6.0, the undo history
  holds only the partitions a command edited, not every partition it loaded, so a small budget now evicts what a
  script's commands only read, as it does with a plain editing domain. A script that passed under 2.5.0 on EMF
  Transaction can then report differences it hid before.
- **The script's coverage.** The kit checks what the script does, and only that. A script that walks the model once
  and saves finds little; one that does what users do, in the order they do it, finds what eviction changes for them.
