// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.core;

import org.eclipse.emf.common.util.URI;

/**
 * Told each time the application looks an object up across a partition boundary: EMF resolving a proxy as the model
 * is navigated, or a call to {@link DefaultPartitionManager#resolve}. These are what decide a partitioning's cost:
 * each may load a partition. Reads inside a loaded partition are plain field reads that EMF does not report, so they
 * are not told. Registered with {@link DefaultPartitionManager#addAccessListener}; the Tessera Workbench's trace
 * recorder is one.
 *
 * <ul>
 *   <li><b>When:</b> before the lookup, so a lookup that fails is told too.</li>
 *   <li><b>Where:</b> on the thread that navigates, inside the manager's call. A listener must be quick and must not
 *       read or change the model.</li>
 *   <li><b>Cost:</b> none without a listener. With one, each lookup also checks its caller's stack to tell
 *       navigation from Tessera's own lookups.</li>
 * </ul>
 *
 * @since 2.7.0
 */
@FunctionalInterface
public interface PartitionAccessListener {

    /**
     * An object was looked up.
     *
     * @param uri where the object is now: its partition's URI, and its ID as the fragment
     */
    void accessed(URI uri);
}
