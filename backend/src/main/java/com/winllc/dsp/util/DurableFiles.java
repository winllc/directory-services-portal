package com.winllc.dsp.util;

import java.io.BufferedOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

/**
 * Replaces a file so that a crash leaves either the old content or the new, never an empty or
 * partial file (ENT-12, CLU-07): the content goes to a temporary file in the same directory, which
 * is forced to disk, moved over the target in one step, and then the directory itself is forced so
 * the move survives a power loss. Without the two forces, a file system such as XFS or overlayfs
 * may keep the rename and lose the data, leaving a zero-length file after a crash.
 */
public final class DurableFiles {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DurableFiles.class);
  private static final long FORCE_WARNING_EVERY_NANOS = 60_000_000_000L;
  private static volatile long lastForceWarning;

  private DurableFiles() {}

  /** Writes the new content of a file. It may close the stream; that only flushes it. */
  @FunctionalInterface
  public interface Body {
    void writeTo(OutputStream out) throws IOException;
  }

  /** How the temporary file is made. */
  public enum Option {
    /** Readable and writable by the owner only ({@code rw-------}, where the file system has POSIX permissions). */
    OWNER_ONLY,
    /**
     * A temporary file of its own for each write, for a target that two writers may replace at
     * once (ANA-09); else {@code <name>.tmp}, which the next write reuses, for callers that already
     * write one at a time.
     */
    UNIQUE_TEMP
  }

  public static void write(Path target, byte[] content, Option... options) throws IOException {
    write(target, out -> out.write(content), options);
  }

  public static void write(Path target, Body body, Option... options) throws IOException {
    Set<Option> opts = options.length == 0 ? Set.of() : Set.of(options);
    Path dir = target.toAbsolutePath().getParent();
    Files.createDirectories(dir);
    String name = target.getFileName().toString();
    Path tmp = dir.resolve(opts.contains(Option.UNIQUE_TEMP) ? name + "." + UUID.randomUUID() + ".tmp" : name + ".tmp");
    if (!opts.contains(Option.UNIQUE_TEMP)) Files.deleteIfExists(tmp);
    FileAttribute<?>[] attrs = opts.contains(Option.OWNER_ONLY) && FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
        : new FileAttribute<?>[0];
    try {
      Set<OpenOption> open = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      try (FileChannel ch = FileChannel.open(tmp, open, attrs)) {
        OutputStream out = new BufferedOutputStream(Channels.newOutputStream(ch), 64 * 1024);
        // The body may close what it is given (Jackson does): that must not close the channel yet.
        OutputStream shielded = new FilterOutputStream(out) {
          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
          }

          @Override
          public void close() throws IOException {
            out.flush();
          }
        };
        body.writeTo(shielded);
        out.flush();
        ch.force(true);
      }
      try {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
      }
      forceDirectory(dir);
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // The write failed already; a leftover temporary file is harmless.
      }
      throw e;
    }
  }

  /** Forces a file's content to disk (written by other means), so a following move can be relied on. */
  public static void force(Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
  }

  /**
   * Forces a directory's entries (a file created, moved or deleted in it) to disk. Where the
   * platform can't open a directory (Windows), the move is left to the file system.
   */
  public static void forceDirectory(Path dir) {
    FileChannel opened;
    try {
      opened = FileChannel.open(dir, StandardOpenOption.READ);
    } catch (IOException | UnsupportedOperationException e) {
      return; // Not supported here.
    }
    try (FileChannel ch = opened) {
      ch.force(true);
    } catch (IOException | UnsupportedOperationException e) {
      // The directory opened, so this is the sync itself failing: the write stays as it is (some
      // file systems refuse to sync a directory), but it is no longer silent (P2-CLU-09).
      long now = System.nanoTime();
      long last = lastForceWarning;
      if (last == 0 || now - last > FORCE_WARNING_EVERY_NANOS) {
        lastForceWarning = now == 0 ? 1 : now;
        LOG.warn("Could not sync directory {} ({}): a file just created, moved or removed in it may not survive a power loss",
            dir, e.getMessage());
      }
    }
  }
}
