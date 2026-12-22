// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Properties;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.URIConverter;
import org.eclipse.emf.ecore.resource.URIHandler;

import com.humanfactor.emf.partitioning.concurrency.ConflictException;
import com.humanfactor.emf.partitioning.internal.sidecar.SidecarPackage;
import com.humanfactor.emf.partitioning.store.PartitionStoreUriHandler;

/**
 * Where a manager's three sidecars are stored, and in which {@link SidecarFormat} (ADR 0017, step 2): the directory
 * beside the partitions, and the store's <b>marker</b>, {@value #MARKER}, which names the format its shards are written
 * in, and the stored sidecar model's namespace, so that a later version of that model is refused rather than misread.
 *
 * <ul>
 *   <li><b>A store with no marker</b> is a {@code .properties} store, as every store before 2.0 is, or a new one. A
 *       session writes it in the format of its setting ({@link SidecarFormat#fromSwitch}), XMI by default. With the
 *       internal setting {@code properties}, it writes no marker, and nothing in the store changes.</li>
 *   <li><b>A session that writes XMI</b> writes the marker first, before any shard, on condition that there is none
 *       yet. From then on the store is in XMI.</li>
 *   <li><b>A store with a marker</b> is written in the marker's format, whatever a session's setting: two sessions on
 *       one store write one format. Changing a marked store's format is not a side effect of a setting.</li>
 * </ul>
 *
 * <p>A shard is read in the store's format, and if it has no file in that format, from its {@code .properties} file,
 * which the next save of that shard writes in the store's format and then deletes ({@link ShardedSidecar}): a store
 * migrates a shard at a time, as it is used.
 *
 * <p><b>The migration is one way.</b> A Tessera before 2.0 reads only {@code .properties} shards and ignores the
 * marker: it reads a migrated shard as empty, and a shard it writes into a marked store is not read, as the XMI file
 * is read first. A store written by 2.0 is for 2.0 and later (ADR 0017).
 *
 * <p><b>The journal (ADR 0018).</b> From 2.5 a save commits through a journal, which only 2.5 and later recover. So
 * the marker names the format {@value #JOURNALED_XMI}, which 2.0 to 2.3 refuse to open, as they refuse any format
 * they do not know: none of them can miss a journal that a save left pending. A 2.5 session writes it before its
 * first journal is committed, over a marker that names {@code xmi}, or where there is none ({@link #requireJournal}).
 * It is written straight to the store, never through the journal, so it is in place before any journal can be.
 * Like the migration to XMI, it is one way: a store a 2.5 session has saved is for 2.5 and later.
 */
final class SidecarStore {

    /** The marker's file name, beside the shards. */
    static final String MARKER = "sidecar-format.properties";

    /**
     * The format a marker names from 2.5: shards in XMI, saves through a journal (ADR 0018). Not {@code xmi}, so that
     * a version before 2.5 refuses the store rather than open it without recovering its journals.
     */
    static final String JOURNALED_XMI = "xmi+journal";

    private final URIConverter converter;
    private final URI directory;
    private final SidecarFormat setting;

    private boolean read;
    /** The marker's format, or {@code null} if the store has no marker. */
    private SidecarFormat marked;
    /** Whether the marker names {@link #JOURNALED_XMI}: written by 2.5 or later. */
    private boolean journaled;
    /** The clock {@link #tick} reads. */
    private long clock;
    /** Shard files read from the store, and shard lookups served from memory (PartitioningMetrics). */
    private final java.util.concurrent.atomic.LongAdder shardReads = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder shardHits = new java.util.concurrent.atomic.LongAdder();

    /**
     * @param setting the format to write a store in that has no marker yet
     */
    SidecarStore(URIConverter converter, URI directory, SidecarFormat setting) {
        this.converter = converter;
        this.directory = directory;
        this.setting = setting;
    }

    /** As the switch ({@link SidecarFormat#fromSwitch}) sets it. */
    static SidecarStore fromSwitch(URIConverter converter, URI directory) {
        return new SidecarStore(converter, directory, SidecarFormat.fromSwitch());
    }

    /**
     * The next tick of a clock the three sidecars on this store share, which orders their shards by when each was
     * last asked for: the sidecars' memory budget drops the least recently used first (ADR 0017, step 3). Not
     * synchronized: the manager's lock orders the sidecars' calls, and an order a little off costs only a re-read.
     */
    long tick() {
        return ++clock;
    }

    /** A shard file read from the store. */
    void countRead() {
        shardReads.increment();
    }

    /** A shard lookup served from memory. */
    void countHit() {
        shardHits.increment();
    }

    long shardReads() {
        return shardReads.sum();
    }

    long shardHits() {
        return shardHits.sum();
    }

    URIConverter converter() {
        return converter;
    }

    URI directory() {
        return directory;
    }

    /** Whether anything persists at all; an in-memory store has no converter or no directory. */
    boolean persistent() {
        return converter != null && directory != null;
    }

    /** The format the store's marker names, or {@code null} if it has none: read, never written. */
    synchronized SidecarFormat marked() {
        readMarker();
        return marked;
    }

    /**
     * The format the store's shards are read and written in: its marker's, or, with none, this session's setting. Reads
     * the marker the first time it is asked.
     *
     * @throws UncheckedIOException if the marker cannot be read, or names what this version cannot read; asked again,
     *         it reads the marker again
     */
    synchronized SidecarFormat format() {
        readMarker();
        return marked != null ? marked : setting;
    }

    /** Before a shard is written: mark the store, if it is to be written in XMI ({@link #requireJournal}). */
    synchronized void beforeWrite() {
        requireJournal();
    }

    /**
     * Mark the store as one whose saves go through a journal, {@value #JOURNALED_XMI}, unless it is already: before a
     * shard is written, and before a save's journal is committed ({@link SaveJournal#beforeCommit}). Over a marker
     * that names {@code xmi}, or, where there is none, on condition that there is still none; if another session
     * marked the store first, this reads its marker and goes on. A store in {@code .properties}, the internal format
     * of the tests, is not marked.
     *
     * <p>Written straight to the store, not through a save's journal: it is in place before the journal is committed.
     * A save that fails afterwards leaves it, which changes nothing a 2.5 session reads.
     *
     * @throws UncheckedIOException if the marker cannot be read or written
     */
    synchronized void requireJournal() {
        SidecarFormat format = format();
        if (journaled || format == SidecarFormat.PROPERTIES || !persistent()) {
            return;
        }
        URI file = directory.appendSegment(MARKER);
        Properties marker = new Properties();
        marker.setProperty("format", JOURNALED_XMI);
        marker.setProperty("model", SidecarPackage.eNS_URI);
        SaveJournal journal = SaveJournal.recordingOn(converter);
        URIHandler handler = journal != null ? journal.direct(file) : converter.getURIHandler(file);
        Map<String, Object> options = marked == null && handler instanceof PartitionStoreUriHandler
                ? Map.of(PartitionStoreUriHandler.OPTION_EXPECTED_TOKEN, PartitionStoreUriHandler.ABSENT)
                : Map.of();
        try (OutputStream out = journal != null ? handler.createOutputStream(file, options)
                : converter.createOutputStream(file, options)) {
            marker.store(out, "Tessera's sidecar format (ADR 0017) and save journal (ADR 0018)");
        } catch (ConflictException e) {
            read = false; // another session marked the store first: follow its marker
            if (format() == SidecarFormat.XMI && !journaled) {
                requireJournal(); // marked by 2.0 to 2.3: now there is a marker, it is replaced
            }
            return;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to write the sidecar format marker", e);
        }
        marked = format;
        journaled = true;
    }

    private void readMarker() {
        if (read) {
            return;
        }
        if (persistent()) {
            URI file = directory.appendSegment(MARKER);
            if (converter.exists(file, Map.of())) {
                Properties marker = new Properties();
                try (InputStream in = converter.createInputStream(file, Map.of())) {
                    marker.load(in);
                } catch (IOException e) {
                    throw new UncheckedIOException("failed to read the sidecar format marker", e);
                }
                String model = marker.getProperty("model");
                if (!SidecarPackage.eNS_URI.equals(model)) {
                    throw new UncheckedIOException(new IOException("the store's sidecars are of the stored model "
                            + model + ", which this version cannot read: it reads " + SidecarPackage.eNS_URI));
                }
                String id = marker.getProperty("format");
                journaled = JOURNALED_XMI.equals(id);
                marked = journaled ? SidecarFormat.XMI : SidecarFormat.parse(id, MARKER);
            }
        }
        read = true; // only once the marker is known: one whose read failed is read again
    }
}
