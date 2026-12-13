package org.espressh.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import org.espressh.core.JarEntryPlan;

/** Recognizes the current distribution JAR by file identity and its packaged entry point. */
final class DistributionJar {
    private DistributionJar() {}

    static boolean matches(Path jar, Path bootstrap) {
        try {
            if (!Files.isSameFile(jar, bootstrap)) return false;
            try (var file = new JarFile(jar.toFile())) {
                var manifest = file.getManifest();
                return manifest != null
                        && TruffleShell.class.getName().equals(manifest.getMainAttributes().getValue("Main-Class"))
                        && file.getJarEntry(JavaScriptRuntime.TBOX_RESOURCE) != null;
            }
        } catch (IOException | InvalidPathException unavailable) {
            // Ordinary JAR failures retain their original entry-resolution/cleanup path.
            return false;
        }
    }

    /** Exclude Host-only optional runtime Class-Path entries when launching the distribution JAR in Guest. */
    static JarEntryPlan entryPlan(Path jar) {
        try {
            return new JarEntryPlan(TruffleShell.class.getName(), List.of(jar.toRealPath()), List.of());
        } catch (IOException unavailable) {
            return JarEntryPlan.read(jar);
        }
    }
}
