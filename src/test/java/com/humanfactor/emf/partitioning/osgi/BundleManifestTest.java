// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.osgi;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Manifest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The OSGi manifest bnd writes for the jar: Tessera's bundle exports the helpers for EMF.Edit applications, and
 * resolves where EMF.Edit and JFace are not installed, since it imports their packages optionally.
 */
class BundleManifestTest {

    private static Map<String, String> exports;
    private static Map<String, String> imports;

    @BeforeAll
    static void read() throws IOException {
        Path file = Path.of("target", "classes", "META-INF", "MANIFEST.MF");
        assertTrue(Files.exists(file), "bnd writes the manifest before the tests run: " + file.toAbsolutePath());
        Manifest manifest;
        try (InputStream in = Files.newInputStream(file)) {
            manifest = new Manifest(in);
        }
        exports = clauses(manifest.getMainAttributes().getValue("Export-Package"));
        imports = clauses(manifest.getMainAttributes().getValue("Import-Package"));
    }

    @Test
    void theHelpersAreExported() {
        for (String helper : List.of("edit", "jface", "testkit")) {
            String name = "com.humanfactor.emf.partitioning." + helper;
            assertTrue(exports.containsKey(name), name + " in " + exports.keySet());
        }
        assertTrue(exports.containsKey("com.humanfactor.emf.partitioning.core"));
        assertTrue(exports.containsKey("com.humanfactor.emf.partitioning.workbench"), "for the Workbench's views");
        assertFalse(exports.keySet().stream().anyMatch(p -> p.contains(".internal")), "internal stays private");
    }

    @Test
    void emfEditAndJfaceAreOptionalImports() {
        List<String> optional = new ArrayList<>();
        for (Map.Entry<String, String> entry : imports.entrySet()) {
            String name = entry.getKey();
            if (name.startsWith("org.eclipse.emf.edit") || name.startsWith("org.eclipse.jface")) {
                assertTrue(entry.getValue().contains("resolution:=optional"), name + ": " + entry.getValue());
                optional.add(name);
            }
        }
        assertTrue(optional.stream().anyMatch(n -> n.startsWith("org.eclipse.emf.edit")), "EMF.Edit is imported");
        assertTrue(optional.stream().anyMatch(n -> n.startsWith("org.eclipse.jface")), "JFace is imported");
        assertFalse(imports.get("org.eclipse.emf.ecore").contains("optional"), "EMF itself stays required");
        for (String jmx : List.of("java.lang.management", "javax.management")) {
            assertTrue(imports.get(jmx).contains("resolution:=optional"), "JMX is optional (JmxMetrics): " + jmx);
        }
    }

    /** A manifest header's clauses by package name, splitting at commas outside quotes. */
    private static Map<String, String> clauses(String header) {
        Map<String, String> clauses = new LinkedHashMap<>();
        StringBuilder clause = new StringBuilder();
        boolean quoted = false;
        for (char c : (header + ",").toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            }
            if (c == ',' && !quoted) {
                String text = clause.toString().trim();
                if (!text.isEmpty()) {
                    int semicolon = text.indexOf(';');
                    clauses.put(semicolon < 0 ? text : text.substring(0, semicolon), text);
                }
                clause.setLength(0);
            } else {
                clause.append(c);
            }
        }
        return clauses;
    }
}
