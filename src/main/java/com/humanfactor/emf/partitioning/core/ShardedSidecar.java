// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.resource.URIConverter;

import com.humanfactor.emf.partitioning.concurrency.ConflictException;
import com.humanfactor.emf.partitioning.store.PartitionStore;
import com.humanfactor.emf.partitioning.store.PartitionStoreUriHandler;

/**
 * A {@code key -> value} sidecar spread over 256 shard files, loaded and written one shard at a time.
 *
 * <p>The sidecars this backs — the partition catalog (§10.5) and the reverse-reference index (§9.4) —
 * are both accessed almost entirely one key at a time: a partition loads and asks which model it
 * belongs to; a partition saves and records the targets it references. Held in a single properties
 * file, each of those costs the whole file. Measured on a 50,327-object model fragmented into 25,312
 * partitions, the two sidecars are <b>1.2 MB and 2.5 MB</b>, and:
 *
 * <ul>
 *   <li><b>a cold open read the whole catalog</b> to answer one lookup for the root partition, which
 *       put 129 bytes an object — 40% of cold residency — into a map a cold start has no use for; and
 *   <li><b>every {@code save()} rewrote both files in full</b>, including a save with nothing dirty,
 *       because {@code save} loads before it stores.
 * </ul>
 *
 * <p>The second of those contradicts something the spec already promises. §6.3 is persist-only-dirty
 * and §13.6 calls the result <em>blast-radius containment</em> — "one model's edit re-saves only its
 * own partitions". The partitions, yes; the sidecars beside them were rewritten whole. So this is not
 * a new design decision, it is the implementation catching up with one already recorded.
 *
 * <p>Sharded, a point lookup or a point write touches <b>one file of 256</b>, and a save writes only
 * the shards that changed — none, when nothing did. Whole-sidecar operations still exist and are
 * still whole: {@code PartitionCatalog.partitionsOf} (a reverse lookup, used when deleting a model)
 * and {@code ReverseReferenceIndex.referrers} (used when an object is re-homed) call {@link #entries}
 * and read all 256. Both are rare, both are per-model-lifecycle rather than per-save, and leaving
 * them whole is the right trade: sharding a reverse lookup means persisting the inverse direction too,
 * which doubles the writes on the common path to speed up the rare one.
 *
 * <p><b>The shard of a key is {@code String.hashCode()} and that is a deliberate choice of a
 * specified function.</b> It is fixed by the Java Language Specification, so a store written by one
 * JVM is readable by another and by a later release — which an unspecified hash, {@code Object}'s
 * included, would not guarantee. The ids being sharded are random (§9.3), so the low byte spreads
 * evenly; taking the id's leading characters would not, since a generated id begins {@code p-}.
 *
 * <p><b>Shard count is a constant and the arithmetic is worth seeing.</b> 256 shards over the 25,312
 * partitions above is 48 bytes a partition, so about 5 KB a shard. The same model at a million tracks
 * is roughly 3.2 million partitions, 152 MB of catalog, and <b>580 KB a shard</b> — 256 times better
 * and still linear in the library. Sharding moves the constant; it does not change the shape. A store
 * that needs it to can raise {@link #SHARD_COUNT}, at the cost of reading the old layout (see below).
 *
 * <p><b>Each shard is a {@link SidecarResource}</b> (ADR 0017, step 1): its entries are records of Tessera's stored
 * sidecar model, one a partition, of the class the sidecar stores ({@code CatalogEntry}, {@code ReferenceEntry} or
 * {@code LocationEntry}), found by the partition's ID. The resource reads and writes the shard's bytes, as
 * {@code .properties}, the format before ADR 0017; this class decides which shards to read and write, keeps the log
 * of this session's changes by record ID, and merges it over the store's copy at a save. Each shard read is checked
 * by {@link SidecarValidator}; one that fails the check fails the read, as a shard that cannot be read does, and is
 * read again next time.
 *
 * <p><b>An existing store still opens.</b> A single unsharded {@code <prefix>.properties} written by
 * an earlier version is read on first access, its contents are spread across the shards, and every
 * shard is marked dirty so the next save writes the new layout and deletes the old file. That costs
 * one whole-file read, once, for a store that has one — and it is the only path on which this class
 * reads everything without being asked to.
 */
final class ShardedSidecar {

    /**
     * Shards per sidecar. Two hex characters of the key's hash, matching the 256-way split a
     * partition store uses for its own directories, so a human looking at both sees one scheme.
     */
    static final int SHARD_COUNT = 256;

    /** How many times a save tries a shard that other sessions keep writing before it fails with a conflict. */
    static final int ATTEMPTS = 5;

    /** Where the shards are, and in which format. */
    private final SidecarStore store;
    private final URIConverter converter;
    private final URI directory;
    private final String prefix;
    /** The class of the entries this sidecar stores, one of the stored sidecar model's. */
    private final EClass entryClass;

    /**
     * Loaded shards, by shard name: {@code <prefix>-<hh>}, without the extension of a format. A shard absent from here
     * has not been read.
     */
    private final Map<String, SidecarResource> shards = new HashMap<>();

    /** Shards changed since the last save. */
    private final Set<String> dirty = new HashSet<>();

    /**
     * The log of what this session changed in each dirty shard since the last save, by record ID: each partition's new
     * value, or {@code null} for an entry removed. The save replays these, and only these, over the shard as the store
     * holds it then.
     */
    private final Map<String, Map<String, Object>> changes = new HashMap<>();

    /**
     * Shards whose last write or delete failed. What the store holds for one is not known: a write that failed part
     * way leaves a torn file, and merged over that, the entries torn away would be lost for good. Its next save writes
     * this session's whole copy, as before shards merged, and merging resumes once that succeeds.
     */
    private final Set<String> unknown = new HashSet<>();

    private boolean legacyChecked;
    private boolean everything;

    /**
     * @param entryClass the class of the entries it stores: {@code CatalogEntry}, whose value is a model ID, as a
     *                   {@code String}; or {@code ReferenceEntry} or {@code LocationEntry}, whose value is an
     *                   {@link com.humanfactor.emf.partitioning.internal.IdList}
     */
    ShardedSidecar(SidecarStore store, String prefix, EClass entryClass) {
        this.store = store;
        this.converter = store.converter();
        this.directory = store.directory();
        this.prefix = prefix;
        this.entryClass = entryClass;
        SidecarResource.valueAttribute(entryClass); // refuse a class that is not a sidecar entry, now
    }

    /**
     * In {@code .properties}, the format before ADR 0017, for a store with no marker: for the tests of that format. A
     * manager's sidecars take their store's format from the switch ({@link SidecarStore#fromSwitch}).
     */
    ShardedSidecar(URIConverter converter, URI directory, String prefix, EClass entryClass) {
        this(new SidecarStore(converter, directory, SidecarFormat.PROPERTIES), prefix, entryClass);
    }

    /** Whether anything persists at all; an in-memory sidecar has no converter or no directory. */
    private boolean persistent() {
        return converter != null && directory != null;
    }

    /** The value stored for {@code key}, or {@code null} if none is. */
    Object get(String key) {
        return shardFor(key).get(key);
    }

    /**
     * Set {@code key}'s value. The shard is written at the next save only if the value changed: a save that
     * re-states what the shard holds (a partition saved again, with its catalog entry and targets unchanged) writes
     * nothing, and so cannot overwrite what another host has since written to the shard.
     */
    void put(String key, Object value) {
        String name = baseName(key);
        if (shard(name).put(key, value)) {
            changed(name, key, value);
        }
    }

    void remove(String key) {
        String name = baseName(key);
        if (shard(name).remove(key)) {
            changed(name, key, null);
        }
    }

    /** Whether this session changed {@code key}'s entry since its shard was last written. */
    boolean changedSinceSave(String key) {
        Map<String, Object> log = changes.get(baseName(key));
        return log != null && log.containsKey(key);
    }

    private void changed(String name, String key, Object value) {
        dirty.add(name);
        changes.computeIfAbsent(name, n -> new HashMap<>()).put(key, value);
    }

    /**
     * Every entry, which means reading all 256 shards.
     *
     * <p>The one operation this class cannot make cheap, and callers should treat it as the whole-file
     * read it is: it belongs on a reverse lookup or a whole-model operation, not on a save or a load.
     */
    /** Read every shard not read yet, and keep them, as {@link #entries} does, without copying them out. */
    void readAll() {
        loadEverything();
    }

    Map<String, Object> entries() {
        loadEverything();
        Map<String, Object> all = new LinkedHashMap<>();
        for (SidecarResource shard : shards.values()) {
            shard.entries().forEach((key, entry) -> all.put(key, shard.valueOf(entry)));
        }
        return all;
    }

    /**
     * Writes the shards that changed, and nothing when none did.
     *
     * <p><b>Merged on write, by record ID.</b> A shard is written whole, and another session may have written it since
     * this one read it: written back as this session holds it, the other session's entries would be lost. So each shard
     * is read again from the store into a resource of its own, this session's log of changes is replayed over it,
     * record by record, and that is written, and kept as this session's copy. A key both sessions changed takes the
     * value of the one that saves last; for the catalog and the indexes a key is a partition, whose own file the
     * store's compare-and-set guards (§13.5).
     * After a write of a shard fails, the store's copy of it is not trusted: the next save writes this session's whole
     * copy, as before. The cost is one read of each shard the save writes, just before it writes it; a save that
     * writes nothing reads nothing.
     *
     * <p><b>In the store's format</b> ({@link SidecarStore}). A store that is to be written in a format other than
     * {@code .properties} is marked as such first. A shard written in it from its {@code .properties} file, a shard
     * migrating, then has its {@code .properties} file deleted.
     *
     * <p><b>Written conditionally</b> (ADR 0017), where the shard is in a {@link PartitionStore} with tokens: the
     * shard's token is read with it, and the write succeeds only if the store still holds that token. So two sessions
     * saving one shard at the same moment cannot lose one's entries: the second write conflicts, and that session
     * reads the shard again, with the first one's entries, merges again, and writes again, up to
     * {@value #ATTEMPTS} times; then the save fails with a {@link ConflictException}, and the shard stays changed for
     * the next save. A shard on a plain file URI, with no store installed, has no token, and is overwritten as before.
     * An emptied shard's file is deleted unconditionally: the store has no conditional delete.
     *
     * @return how many shard files were written, which is the figure the tests assert on. A count
     *         rather than a timestamp or a length: rewriting a shard with the same bytes changes
     *         neither of those, so neither can witness the write that this class exists to avoid.
     */
    int save() {
        if (!persistent() || dirty.isEmpty()) {
            return 0;
        }
        store.beforeWrite();
        int written = 0;
        for (String name : new ArrayList<>(dirty)) {
            for (int attempt = 1; ; attempt++) {
                try {
                    shards.put(name, saveShard(name));
                    break;
                } catch (ConflictException e) {
                    // Another session wrote the shard since this one read it, and nothing was written: the store's
                    // copy is whole, so read it again and merge again.
                    unknown.remove(name);
                    if (attempt == ATTEMPTS) {
                        throw new ConflictException("sidecar shard " + name + " changed under " + ATTEMPTS
                                + " attempts to save it: " + e.getMessage());
                    }
                }
            }
            written++; // a delete is a write to the store as much as a store is
            changes.remove(name);
            dirty.remove(name);
            SaveJournal journal = SaveJournal.recordingOn(converter);
            if (journal != null) {
                // Not stored after all if the save fails before its commit: this session's copy is then the one to
                // write, whole, as after a failed write.
                journal.onFailed(() -> {
                    dirty.add(name);
                    unknown.add(name);
                });
            }
        }
        // The legacy single file is superseded only once the shards are on the store, so a crash
        // mid-migration leaves the old file to be read again rather than a store with neither.
        deleteQuietly(legacyFile());
        return written;
    }

    /**
     * Write one shard, in the store's format: the store's copy, or after a failed write this session's own, with this
     * session's changes over it; on condition of the token read with it, where the store has tokens. Then, in a store
     * of another format, delete the shard's {@code .properties} file, if it has one. Returns the shard as written.
     *
     * @throws ConflictException if the shard changed in the store since it was read here
     */
    private SidecarResource saveShard(String name) {
        SidecarFormat format = store.format();
        URI file = file(name, format);
        boolean conditional = converter.getURIHandler(file) instanceof PartitionStoreUriHandler;
        String token = conditional ? token(file) : null;
        SidecarResource shard = unknown.contains(name)
                ? copyOf(name, format) // after a failed write: this session's copy
                : stored(name).shard(); // as the store holds it now, other sessions' writes included
        if (conditional && !Objects.equals(token, token(file))) {
            throw new ConflictException("sidecar shard " + name + " changed while it was read");
        }
        changes.getOrDefault(name, Map.of()).forEach((key, value) -> {
            if (value == null) {
                shard.remove(key);
            } else {
                shard.put(key, value);
            }
        });
        unknown.add(name); // until the write below is known to have succeeded
        shard.setFormat(format);
        if (shard.isEmpty()) {
            delete(file); // an emptied shard leaves no file behind
        } else {
            Map<String, Object> options = conditional
                    ? Map.of(PartitionStoreUriHandler.OPTION_EXPECTED_TOKEN,
                            token == null ? PartitionStoreUriHandler.ABSENT : token)
                    : Map.of();
            try (OutputStream out = converter.createOutputStream(file, options)) {
                shard.save(out, Map.of());
            } catch (IOException e) {
                throw new UncheckedIOException("failed to save sidecar shard " + name, e);
            }
        }
        unknown.remove(name);
        if (format != SidecarFormat.PROPERTIES) {
            // Migrated: the shard's .properties file is superseded. A delete that fails leaves the shard dirty, and the
            // next save writes it again, from the new file, and deletes the old one then.
            delete(file(name, SidecarFormat.PROPERTIES));
        }
        return shard;
    }

    /** The store's token for {@code file}: its version, or {@code null} if nothing is there. */
    private String token(URI file) {
        Object token = converter.getAttributes(file, Map.of(URIConverter.OPTION_REQUESTED_ATTRIBUTES,
                Set.of(PartitionStoreUriHandler.ATTRIBUTE_ETAG))).get(PartitionStoreUriHandler.ATTRIBUTE_ETAG);
        return token == null ? null : token.toString();
    }

    /** This session's copy of shard {@code name}, as a resource of its own: none read yet is an empty one. */
    private SidecarResource copyOf(String name, SidecarFormat format) {
        SidecarResource held = shards.get(name);
        return held != null ? held.copy() : newShard(name, format);
    }

    private SidecarResource shardFor(String key) {
        return shard(baseName(key));
    }

    /**
     * Shard {@code name}, read the first time it is asked for. One read from its {@code .properties} file in a store of
     * another format is migrating: every entry is logged as changed, so that the next save writes it in the store's
     * format, and deletes the old file.
     */
    private SidecarResource shard(String name) {
        migrateLegacy();
        SidecarResource loaded = shards.get(name);
        if (loaded != null) {
            loaded.lastUsed = store.tick();
            store.countHit();
            return loaded;
        }
        Stored stored = stored(name);
        SidecarResource read = stored.shard();
        if (stored.fromProperties()) {
            dirty.add(name);
            read.entries().forEach((key, entry) -> changed(name, key, read.valueOf(entry)));
        }
        read.lastUsed = store.tick();
        shards.put(name, read);
        return read;
    }

    /**
     * A shard as the store holds it, and whether it was read from its {@code .properties} file in a store of another
     * format.
     */
    private record Stored(SidecarResource shard, boolean fromProperties) {
    }

    /**
     * Shard {@code name} as the store holds it: from its file in the store's format; or, in a store of another format
     * and with no file in it, from its {@code .properties} file; or empty, with neither. Checked as it is read.
     *
     * @throws UncheckedIOException if the file cannot be read, or what it holds fails the check
     */
    private Stored stored(String name) {
        SidecarFormat format = persistent() ? store.format() : SidecarFormat.PROPERTIES;
        if (persistent()) {
            URI file = file(name, format);
            if (converter.exists(file, Map.of())) {
                return new Stored(read(file, name, format, shardNumber(name)), false);
            }
            URI old = file(name, SidecarFormat.PROPERTIES);
            if (format != SidecarFormat.PROPERTIES && converter.exists(old, Map.of())) {
                SidecarResource migrating = read(old, name, SidecarFormat.PROPERTIES, shardNumber(name));
                migrating.setFormat(format);
                return new Stored(migrating, true);
            }
        }
        return new Stored(newShard(name, format), false);
    }

    /** An empty shard {@code name}, in {@code format}. */
    private SidecarResource newShard(String name, SidecarFormat format) {
        URI file = directory == null ? URI.createURI(name) : file(name, format);
        SidecarResource shard = new SidecarResource(file, entryClass,
                "Tessera " + prefix + " shard " + name + "." + SidecarFormat.PROPERTIES.extension());
        shard.setFormat(format);
        return shard;
    }

    /** Shard {@code name}'s file in {@code format}. */
    private URI file(String name, SidecarFormat format) {
        return directory.appendSegment(name + "." + format.extension());
    }

    /** The number of shard {@code name}, from the two hex digits that end it. */
    private int shardNumber(String name) {
        return Integer.parseInt(name.substring(prefix.length() + 1, prefix.length() + 3), 16);
    }

    private void loadEverything() {
        if (everything) {
            return;
        }
        migrateLegacy();
        for (int i = 0; i < SHARD_COUNT; i++) {
            shard(String.format("%s-%02x", prefix, i));
        }
        everything = true; // only once every shard is read: one whose read failed is read again next time
    }

    /**
     * Reads a pre-shard {@code <prefix>.properties} once, if one is there.
     *
     * <p>Everything it holds is spread over the shards and every touched shard marked dirty, so the
     * next save writes the new layout; the old file is removed at the end of that save rather than
     * here, so an interrupted migration re-reads it instead of losing it.
     */
    private void migrateLegacy() {
        if (legacyChecked) {
            return;
        }
        legacyChecked = true;
        if (!persistent()) {
            return;
        }
        URI legacy = legacyFile();
        if (!converter.exists(legacy, Map.of())) {
            return;
        }
        SidecarResource old = read(legacy, prefix, SidecarFormat.PROPERTIES, -1);
        SidecarFormat format = store.format();
        old.entries().forEach((key, entry) -> {
            String name = baseName(key);
            Object value = old.valueOf(entry);
            shards.computeIfAbsent(name, n -> newShard(n, format)).put(key, value);
            changed(name, key, value); // written over whatever shard the store has
        });
        // Every shard is now known from the legacy file, so none needs reading from the store.
        for (int i = 0; i < SHARD_COUNT; i++) {
            shards.computeIfAbsent(String.format("%s-%02x", prefix, i), n -> newShard(n, format));
        }
        everything = true;
    }

    /**
     * Read {@code file}, in {@code format}, into a shard resource of its own, and check it ({@link SidecarValidator}):
     * its entries must belong to shard {@code shardNumber}, or to any for {@code -1}.
     *
     * @throws UncheckedIOException if the file cannot be read, or what it holds fails the check
     */
    private SidecarResource read(URI file, String name, SidecarFormat format, int shardNumber) {
        SidecarResource shard = new SidecarResource(file, entryClass,
                "Tessera " + prefix + " shard " + name + "." + SidecarFormat.PROPERTIES.extension());
        shard.setFormat(format);
        store.countRead();
        try (InputStream in = converter.createInputStream(file, Map.of())) {
            shard.load(in, Map.of());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load sidecar " + file.lastSegment(), e);
        }
        List<String> violations = SidecarValidator.check(shard, shardNumber);
        if (!violations.isEmpty()) {
            throw new UncheckedIOException(new IOException("sidecar " + file.lastSegment() + " holds what it cannot: "
                    + String.join("; ", violations)));
        }
        return shard;
    }

    /**
     * Delete an emptied shard's file. A delete that fails throws, and the shard stays dirty for the next save: the
     * file still holds the entries the shard has lost, and read back they would come back with it.
     */
    private void delete(URI file) {
        if (!converter.exists(file, Map.of())) {
            return;
        }
        try {
            converter.delete(file, Map.of());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to delete emptied sidecar shard " + file.lastSegment(), e);
        }
    }

    private void deleteQuietly(URI file) {
        if (!persistent() || file == null || !converter.exists(file, Map.of())) {
            return;
        }
        try {
            converter.delete(file, Map.of());
        } catch (IOException e) {
            // Only the legacy single file is deleted quietly, once its shards are written. One that will not
            // delete is migrated again on the next open, entries and all (not yet handled).
        }
    }

    private URI legacyFile() {
        return directory == null ? null : directory.appendSegment(prefix + ".properties");
    }

    /** The name of the shard {@code key} belongs to, with the extension of the store's format: its file's name. */
    String shardName(String key) {
        return baseName(key) + "." + (persistent() ? store.format() : SidecarFormat.PROPERTIES).extension();
    }

    /** The name of the shard {@code key} belongs to: {@code <prefix>-<hh>}. */
    private String baseName(String key) {
        return String.format("%s-%02x", prefix, shardOf(key));
    }

    /** The shard a key belongs to: the low byte of its specified {@code String} hash. */
    static int shardOf(String key) {
        return (key == null ? 0 : key.hashCode()) & (SHARD_COUNT - 1);
    }

    /** Shard names that have been read, without an extension, for the tests that assert how little a lookup touches. */
    List<String> loadedShardsForTesting() {
        return new ArrayList<>(shards.keySet());
    }

    // --- the memory budget (ADR 0017, step 3) ------------------------------------------------------------------

    /** A shard held in memory that a trim may drop: when it was last asked for, and the heap it holds. */
    record Held(ShardedSidecar sidecar, String name, long lastUsed, long bytes) {
    }

    /** The heap the shards held in memory are estimated to hold ({@link SidecarResource#estimatedBytes}). */
    long heldBytes() {
        long bytes = 0;
        for (SidecarResource shard : shards.values()) {
            bytes += shard.estimatedBytes();
        }
        return bytes;
    }

    /**
     * Add to {@code out} each shard held that can be dropped: one with no change of this session's waiting to be saved,
     * and whose last write did not fail. Such a shard is a copy of the store's, which a later read gets again, with
     * any other session's writes since; this session's changes are in the shards it keeps.
     */
    void droppable(List<Held> out) {
        shards.forEach((name, shard) -> {
            if (!dirty.contains(name) && !changes.containsKey(name) && !unknown.contains(name)) {
                out.add(new Held(this, name, shard.lastUsed, shard.estimatedBytes()));
            }
        });
    }

    /** Drop shard {@code name} from memory: the next lookup in it reads it again. Only for one {@link #droppable}. */
    void drop(String name) {
        if (shards.remove(name) != null) {
            everything = false; // what is held is no longer every shard
        }
    }
}
