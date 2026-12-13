package com.winllc.dsp.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Replacing a file so that a failure or crash leaves the old content or the new, never a mix. */
class DurableFilesTest {
  @TempDir Path dir;

  private List<String> leftovers() throws IOException {
    try (var files = Files.list(dir)) {
      return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".tmp")).toList();
    }
  }

  @Test
  void replacesTheFileAndLeavesNoTemporaryFile() throws Exception {
    Path f = dir.resolve("state.json");
    DurableFiles.write(f, "one".getBytes(StandardCharsets.UTF_8));
    DurableFiles.write(f, "two".getBytes(StandardCharsets.UTF_8));
    assertThat(Files.readString(f)).isEqualTo("two");
    assertThat(leftovers()).isEmpty();
  }

  @Test
  void aWriteThatFailsLeavesTheOldContent() throws Exception {
    Path f = dir.resolve("state.json");
    DurableFiles.write(f, "old".getBytes(StandardCharsets.UTF_8));
    assertThatThrownBy(() -> DurableFiles.write(f, out -> {
      out.write("half of the new".getBytes(StandardCharsets.UTF_8));
      throw new IOException("disk full");
    })).hasMessage("disk full");
    assertThat(Files.readString(f)).isEqualTo("old");
    assertThat(leftovers()).isEmpty();
  }

  @Test
  void aStaleTemporaryFileFromACrashDoesNotGetInTheWay() throws Exception {
    Path f = dir.resolve("state.json");
    Files.writeString(dir.resolve("state.json.tmp"), "left by a crash");
    DurableFiles.write(f, "new".getBytes(StandardCharsets.UTF_8));
    assertThat(Files.readString(f)).isEqualTo("new");
    assertThat(leftovers()).isEmpty();
  }

  @Test
  void ownerOnlyFilesAreNotReadableByOthers() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    Path f = dir.resolve("secrets.json");
    DurableFiles.write(f, "{}".getBytes(StandardCharsets.UTF_8), DurableFiles.Option.OWNER_ONLY);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(f))).isEqualTo("rw-------");
  }

  @Test
  void writersOfOneFileAtOnceEachLeaveAWholeFile() throws Exception {
    Path f = dir.resolve("result.json");
    int writers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(writers);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> done = new ArrayList<>();
      for (int w = 0; w < writers; w++) {
        String content = String.valueOf((char) ('a' + w)).repeat(2_000_000);
        done.add(pool.submit(() -> {
          start.await();
          for (int i = 0; i < 5; i++) {
            DurableFiles.write(f, out -> {
              byte[] b = content.getBytes(StandardCharsets.UTF_8);
              for (int off = 0; off < b.length; off += 8192) out.write(b, off, Math.min(8192, b.length - off));
            }, DurableFiles.Option.UNIQUE_TEMP);
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> d : done) d.get();
    } finally {
      pool.shutdownNow();
    }
    String s = Files.readString(f);
    assertThat(s).hasSize(2_000_000);
    assertThat(s.chars().distinct().count()).as("one writer's content, not a mix").isEqualTo(1);
    assertThat(leftovers()).isEmpty();
  }
}
