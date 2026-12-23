package com.winllc.dsp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Where the tests put their files: one directory for this JVM under {@code java.io.tmpdir},
 * removed when the JVM ends. Before, every data directory, key file and certificate a test made
 * stayed in the temporary directory of the machine for good.
 *
 * <p>For a directory that should go when one test ends, JUnit's {@code @TempDir} is the better
 * choice; this is for what lives as long as a Spring context or a class does.
 */
public final class TestDirs {
  private static final Path BASE = base();

  private TestDirs() {}

  private static Path base() {
    try {
      Path dir = Files.createTempDirectory("dsp-tests-");
      Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        delete(dir);
        // The application contexts close in a hook of their own at the same time and may still
        // write: look once more when they have had a moment.
        try {
          Thread.sleep(500);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        delete(dir);
      }, "test-dirs-cleanup"));
      return dir;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A new directory, as {@link Files#createTempDirectory(String, java.nio.file.attribute.FileAttribute...)} makes one. */
  public static Path dir(String prefix) throws IOException {
    return Files.createTempDirectory(BASE, prefix);
  }

  /** A new empty file, as {@link Files#createTempFile(String, String, java.nio.file.attribute.FileAttribute...)} makes one. */
  public static Path file(String prefix, String suffix) throws IOException {
    return Files.createTempFile(BASE, prefix, suffix);
  }

  /** Removes {@code dir} and what is in it, as far as that works; a failure is not the caller's problem. */
  public static void delete(Path dir) {
    if (!Files.exists(dir)) return;
    List<Path> all;
    try (Stream<Path> files = Files.walk(dir)) {
      all = files.sorted(Comparator.reverseOrder()).toList();
    } catch (IOException | java.io.UncheckedIOException e) {
      return;
    }
    for (Path p : all) {
      try {
        Files.deleteIfExists(p);
      } catch (IOException e) {
        // In use, or filled again meanwhile: left.
      }
    }
  }
}
