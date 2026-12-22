// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench.ui;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;

import com.humanfactor.emf.partitioning.workbench.StructureProfiler;

/**
 * What the {@link ProfileView} does, without any user interface code: reads the candidates as typed, loads a model
 * and its metamodel, profiles each candidate, and gives each profile's cells.
 */
public final class ProfileTable {

    /** The table's column headings, in order. */
    public static final List<String> COLUMNS = List.of("Candidate", "Partitions", "Median", "p90", "Max", "Mean",
            "Crossing", "Flags");

    private ProfileTable() {
    }

    /**
     * The candidates as typed, one a line: {@code name=Class.ref,Class.ref}, or {@code Class.ref,...} named by its
     * references. Blank lines and lines starting {@code #} are skipped.
     *
     * @throws IllegalArgumentException if a line names no reference, or two candidates have the same name
     */
    public static Map<String, List<String>> candidates(String text) {
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int equals = line.indexOf('=');
            String name = equals < 0 ? line : line.substring(0, equals).strip();
            String refs = equals < 0 ? line : line.substring(equals + 1);
            List<String> labels = new ArrayList<>();
            for (String label : refs.split(",")) {
                if (!label.isBlank()) {
                    labels.add(label.strip());
                }
            }
            if (name.isEmpty() || labels.isEmpty()) {
                throw new IllegalArgumentException("not a candidate: " + line);
            }
            if (candidates.put(name, labels) != null) {
                throw new IllegalArgumentException("two candidates are named " + name);
            }
        }
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("name at least one candidate, such as branches=Library.branches");
        }
        return candidates;
    }

    /**
     * Loads {@code model} with its metamodel and profiles each candidate on it.
     *
     * @throws IllegalArgumentException if a reference is not in the metamodel or is not a containment reference
     */
    public static List<StructureProfiler.Profile> profile(Path model, Path metamodel,
            Map<String, List<String>> candidates) {
        ResourceSet resources = new ResourceSetImpl();
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap().put("ecore", new EcoreResourceFactoryImpl());
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap()
                .put(Resource.Factory.Registry.DEFAULT_EXTENSION, new XMIResourceFactoryImpl());
        Resource ecore = resources.getResource(URI.createFileURI(metamodel.toAbsolutePath().toString()), true);
        List<EPackage> packages = new ArrayList<>();
        ecore.getAllContents().forEachRemaining(o -> {
            if (o instanceof EPackage p) {
                packages.add(p);
                resources.getPackageRegistry().put(p.getNsURI(), p);
            }
        });
        Resource loaded = resources.getResource(URI.createFileURI(model.toAbsolutePath().toString()), true);
        List<EObject> roots = List.copyOf(loaded.getContents());
        StructureProfiler profiler = new StructureProfiler();
        List<StructureProfiler.Profile> profiles = new ArrayList<>();
        for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
            Set<EReference> references = new LinkedHashSet<>();
            for (String label : candidate.getValue()) {
                references.add(reference(packages, label));
            }
            profiles.add(profiler.profile(candidate.getKey(), roots, references));
        }
        return profiles;
    }

    /** {@code Class.reference} in the packages. */
    static EReference reference(List<EPackage> packages, String label) {
        int dot = label.indexOf('.');
        if (dot <= 0 || dot == label.length() - 1) {
            throw new IllegalArgumentException("write a reference as Class.reference, not " + label);
        }
        for (EPackage p : packages) {
            if (p.getEClassifier(label.substring(0, dot)) instanceof EClass type) {
                EStructuralFeature feature = type.getEStructuralFeature(label.substring(dot + 1));
                if (feature instanceof EReference reference) {
                    if (!reference.isContainment()) {
                        throw new IllegalArgumentException(label + " is not a containment reference");
                    }
                    return reference;
                }
            }
        }
        throw new IllegalArgumentException("no reference " + label + " in the metamodel");
    }

    /** A profile's cells, in {@link #COLUMNS} order. */
    public static List<String> cells(StructureProfiler.Profile profile) {
        return List.of(profile.name(), String.format(Locale.ROOT, "%,d", profile.partitions()),
                Integer.toString(profile.percentile(50)), Integer.toString(profile.percentile(90)),
                Integer.toString(profile.percentile(100)), String.format(Locale.ROOT, "%.1f", profile.mean()),
                profile.references() == 0 ? "-" : String.format(Locale.ROOT, "%.1f%%", 100 * profile.crossingShare()),
                String.join("; ", profile.flags()));
    }
}
