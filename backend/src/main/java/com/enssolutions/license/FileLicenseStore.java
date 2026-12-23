// Copied from products-page licensing/java 1.2.0 (the ENS license verifier library) and changed
// in this repository since: see this file's history. One change is the portal's own and is not in
// that release: replace(), which forces each file to disk before it is moved into place (LIC-04).
// Carry it over when this file is next updated from the library.
package com.enssolutions.license;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;

/**
 * License state on a local volume, laid out exactly as every release before 1.2.0 kept it, so
 * existing installations carry on unchanged:
 *
 * <ul>
 *   <li>the license file ({@code ENS_LICENSE_FILE}, default {@code /etc/ens/<product>.lic}),
 *       written whole and moved into place;</li>
 *   <li>{@code <state dir>/installation-id}: the id and a newline;</li>
 *   <li>{@code <state dir>/revisions.properties}: {@code <license id>=<highest revision>}, as
 *       {@link Properties#store} writes it;</li>
 *   <li>added after 1.2.0, {@code <state dir>/latest-time-seen}: an ISO-8601 instant and a newline. Earlier
 *       releases ignore it; without it (or if it can't be read) licenses are checked against the
 *       clock alone, as before.</li>
 * </ul>
 *
 * <p>For one replica (or one process) at a time. Changes to the license file are noticed by its
 * modification time on every check.
 */
public final class FileLicenseStore implements LicenseStore {
    static final String INSTALLATION_ID = "installation-id";
    static final String REVISIONS = "revisions.properties";
    static final String LATEST_TIME_SEEN = "latest-time-seen";

    private final Path licenseFile;
    private final Path stateDir;

    public FileLicenseStore(Path licenseFile, Path stateDir) {
        this.licenseFile = licenseFile;
        this.stateDir = stateDir;
    }

    public Path licenseFile() {
        return licenseFile;
    }

    public Path stateDir() {
        return stateDir;
    }

    @Override
    public String location() {
        return licenseFile.toString();
    }

    /* ---- License --------------------------------------------------------------- */

    @Override
    public Optional<Object> licenseVersion() throws IOException {
        try {
            return Optional.of(Files.getLastModifiedTime(licenseFile));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<StoredLicense> readLicense() throws IOException, LicenseException {
        FileTime modified;
        try {
            modified = Files.getLastModifiedTime(licenseFile);
            // Bytes, not characters: a license is ASCII apart from a name or two in its summary lines.
            if (Files.size(licenseFile) > 4L * LicenseVerifier.MAX_FILE_CHARS) {
                throw new LicenseException(LicenseException.Reason.MALFORMED,
                        "Not an ENS license: larger than " + 4 * LicenseVerifier.MAX_FILE_CHARS + " bytes");
            }
            return Optional.of(new StoredLicense(Files.readString(licenseFile, StandardCharsets.UTF_8), modified));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    @Override
    public void writeLicense(String text) throws IOException {
        Path dir = licenseFile.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "license", ".tmp");
        replace(tmp, licenseFile, true, () -> Files.writeString(tmp, text, StandardCharsets.UTF_8));
    }

    /* ---- Writing a file so that a crash leaves the old content or the new ------ */

    private interface Write {
        void run() throws IOException;
    }

    /**
     * Writes {@code tmp}, forces it to disk, moves it over {@code target} and forces the directory,
     * so a crash or power loss can't leave an empty file in place of the license, the installation
     * id or the anti-rollback state (LIC-04). The temporary file is removed if any step fails.
     */
    private static void replace(Path tmp, Path target, boolean overwrite, Write write) throws IOException {
        try {
            write.run();
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            if (overwrite) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } else {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // the write failed already; a leftover temporary file is harmless
            }
            throw e;
        }
        Path dir = target.toAbsolutePath().getParent();
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // a platform that can't open a directory (Windows) leaves the move to the file system
        }
    }

    /* ---- Installation id ------------------------------------------------------ */

    /** The installation id in the state directory, if one has been made. */
    public Optional<String> storedInstallationId() throws IOException {
        try {
            String id = Files.readString(stateDir.resolve(INSTALLATION_ID), StandardCharsets.UTF_8).trim();
            return id.isEmpty() ? Optional.empty() : Optional.of(id);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    @Override
    public synchronized String installationId(String candidate) throws IOException {
        Optional<String> existing = storedInstallationId();
        if (existing.isPresent()) return existing.get();
        Files.createDirectories(stateDir);
        Path tmp = Files.createTempFile(stateDir, INSTALLATION_ID, ".tmp");
        replace(tmp, stateDir.resolve(INSTALLATION_ID), false, () -> Files.writeString(tmp, candidate + "\n", StandardCharsets.UTF_8));
        return candidate;
    }

    /* ---- Highest revision seen, per license id -------------------------------- */

    private Path revisionsFile() {
        return stateDir.resolve(REVISIONS);
    }

    private Properties loadRevisions() throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(revisionsFile())) {
            p.load(in);
        } catch (NoSuchFileException e) {
            // none yet
        }
        return p;
    }

    /** Every license id in {@code revisions.properties} with its highest revision. */
    public Map<String, Integer> revisions() throws IOException {
        Map<String, Integer> all = new TreeMap<>();
        Properties p = loadRevisions();
        for (String id : p.stringPropertyNames()) {
            try {
                all.put(id, Integer.parseInt(p.getProperty(id).trim()));
            } catch (NumberFormatException e) {
                // an unreadable entry counts as 0, as it always has
            }
        }
        return all;
    }

    @Override
    public int highestRevision(String licenseId) throws IOException {
        try {
            return Integer.parseInt(loadRevisions().getProperty(licenseId, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public synchronized int raiseRevision(String licenseId, int revision) throws IOException {
        Properties p = loadRevisions();
        int current;
        try {
            current = Integer.parseInt(p.getProperty(licenseId, "0"));
        } catch (NumberFormatException e) {
            current = 0;
        }
        if (revision <= current) return current;
        p.setProperty(licenseId, Integer.toString(revision));
        Files.createDirectories(stateDir);
        Path tmp = Files.createTempFile(stateDir, "revisions", ".tmp");
        replace(tmp, revisionsFile(), true, () -> {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "Highest ENS license revision accepted per license id. Do not edit.");
            }
        });
        return revision;
    }

    /* ---- Latest time seen ------------------------------------------------------- */

    @Override
    public synchronized Optional<Instant> raiseLatestTimeSeen(Instant time) throws IOException {
        Path file = stateDir.resolve(LATEST_TIME_SEEN);
        Optional<Instant> stored;
        try {
            stored = Optional.of(Instant.parse(Files.readString(file, StandardCharsets.UTF_8).trim()));
        } catch (NoSuchFileException e) {
            stored = Optional.empty();
        } catch (DateTimeParseException e) {
            stored = Optional.empty(); // unreadable: start again from now
        }
        if (stored.isPresent() && !stored.get().isBefore(time)) return stored;
        Instant t = time.truncatedTo(ChronoUnit.MILLIS);
        Files.createDirectories(stateDir);
        Path tmp = Files.createTempFile(stateDir, LATEST_TIME_SEEN, ".tmp");
        replace(tmp, file, true, () -> Files.writeString(tmp, t + "\n", StandardCharsets.UTF_8));
        return Optional.of(t);
    }

    @Override
    public String toString() {
        return "FileLicenseStore[" + licenseFile + ", " + stateDir + "]";
    }
}
