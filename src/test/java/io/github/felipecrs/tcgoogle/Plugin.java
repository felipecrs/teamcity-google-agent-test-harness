package io.github.felipecrs.tcgoogle;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** The plugin zip under test, passed with -Pplugin.zip. */
final class Plugin {
    private Plugin() {}

    static Path serverZip() {
        String p = System.getProperty("plugin.zip", "");
        if (p.isEmpty()) throw new IllegalStateException("Pass the server plugin zip with -Pplugin.zip=/path/to/cloud-google.zip");
        Path zip = Paths.get(p).toAbsolutePath();
        if (!Files.isRegularFile(zip)) throw new IllegalStateException("No such file: " + zip);
        return zip;
    }

    /** Unpacks the agent part, which the server zip carries as agent/cloud-google.zip, into a new directory. */
    static Path unpackedAgentPart() throws IOException {
        Path out = Files.createTempDirectory("cloud-google-agent");
        try (ZipInputStream outer = new ZipInputStream(Files.newInputStream(serverZip()))) {
            for (ZipEntry e; (e = outer.getNextEntry()) != null; ) {
                if (!e.getName().equals("agent/cloud-google.zip")) continue;
                try (ZipInputStream inner = new ZipInputStream(outer)) {
                    for (ZipEntry f; (f = inner.getNextEntry()) != null; ) {
                        Path target = out.resolve(f.getName()).normalize();
                        if (!target.startsWith(out)) throw new IOException("Unsafe entry " + f.getName());
                        if (f.isDirectory()) { Files.createDirectories(target); continue; }
                        Files.createDirectories(target.getParent());
                        Files.copy((InputStream) inner, target);
                    }
                }
                return out;
            }
        }
        throw new IllegalStateException("agent/cloud-google.zip not found in " + serverZip());
    }
}
