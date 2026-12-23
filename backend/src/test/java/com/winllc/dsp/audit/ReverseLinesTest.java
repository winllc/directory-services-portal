package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The audit files read backwards (P2-AUD-02): the reader that cuts each line out of its block
 * returns what the earlier byte-at-a-time reader returned, far faster, and the file store can
 * start below any seq without reading the newer events.
 */
class ReverseLinesTest {
  @TempDir Path dir;

  @Test
  void theSpecialCases() throws Exception {
    assertThat(backwards("")).isEmpty();
    assertThat(backwards("\n")).isEmpty();
    assertThat(backwards("a")).containsExactly("a");
    assertThat(backwards("a\n")).containsExactly("a");
    assertThat(backwards("a\nb")).as("no final newline").containsExactly("b", "a");
    assertThat(backwards("a\r\nb\r\n")).as("CRLF").containsExactly("b", "a");
    assertThat(backwards("a\n\n\nb\n")).as("empty lines in the middle").containsExactly("b", "", "", "a");
    assertThat(backwards("a\n\n")).as("an empty last line").containsExactly("", "a");
    String big = "é".repeat(100_000); // 200,000 bytes: longer than a block, two-byte characters on every block edge
    assertThat(backwards("x\n" + big + "\ny\n")).containsExactly("y", big, "x");
    String edge = "a".repeat(64 * 1024 - 1) + "€"; // a three-byte character across the block edge
    assertThat(backwards(edge + "\n" + edge + "\n")).containsExactly(edge, edge);
  }

  @Test
  void itReturnsWhatTheEarlierReaderReturned() throws Exception {
    Random random = new Random(42);
    String[] pieces = {"", "", "a", "é", "€", "😀", "\r", "line " + "x".repeat(700), "{\"seq\":12,\"note\":\"" + "y".repeat(3_000) + "\"}"};
    for (int round = 0; round < 300; round++) {
      StringBuilder text = new StringBuilder();
      int lines = random.nextInt(round % 10 == 0 ? 400 : 12);
      for (int i = 0; i < lines; i++) {
        int parts = random.nextInt(4);
        for (int j = 0; j < parts; j++) text.append(pieces[random.nextInt(pieces.length)]);
        if (random.nextInt(50) == 0) text.append("z".repeat(60_000 + random.nextInt(20_000)));
        text.append(random.nextInt(8) == 0 ? "\r\n" : "\n");
      }
      if (random.nextBoolean()) text.append("no newline at the end");
      Path f = dir.resolve("r" + round);
      Files.writeString(f, text.toString(), StandardCharsets.UTF_8);
      assertThat(read(f)).as("round %d", round).isEqualTo(earlier(f));
    }
  }

  @Test
  void itReadsAHundredThousandLinesInWellUnderASecond() throws Exception {
    Path f = dir.resolve("many");
    StringBuilder line = new StringBuilder("{\"schema\":\"ens-audit/1\",\"seq\":1,\"detail\":\"");
    while (line.length() < 880) line.append("abcdefghij");
    line.append("\"}\n");
    byte[] bytes = line.toString().getBytes(StandardCharsets.UTF_8);
    try (var out = Files.newOutputStream(f)) {
      for (int i = 0; i < 100_000; i++) out.write(bytes);
    }
    long best = Long.MAX_VALUE;
    for (int round = 0; round < 3; round++) {
      long started = System.nanoTime();
      int count = 0;
      try (FileAuditStore.ReverseLines r = new FileAuditStore.ReverseLines(f)) {
        while (r.previous() != null) count++;
      }
      best = Math.min(best, System.nanoTime() - started);
      assertThat(count).isEqualTo(100_000);
    }
    // B-17: the earlier reader took 2.4 s for this file on the audit's machine; the target is 300 ms.
    assertThat(TimeUnit.NANOSECONDS.toMillis(best)).as("100,000 lines of 885 bytes, read backwards").isLessThan(1_000);
  }

  @Test
  void aScanCanStartBelowAnySeq() throws Exception {
    FileAuditStore store = new FileAuditStore(dir.resolve("store"));
    List<AuditEvent> events = new ArrayList<>();
    Random random = new Random(7);
    for (int i = 1; i <= 3_000; i++) {
      AuditEvent e = AuditChainTest.event("system.started", "2026-0" + (1 + i / 1_100) + "-01T00:00:00.000Z");
      // Lines of very different lengths, a few longer than the range the bisection stops at.
      e.details().put("note", "n".repeat(i % 500 == 3 ? 300_000 : random.nextInt(900)));
      events.add(e);
    }
    store.appendAll(events);
    Path january = dir.resolve("store").resolve("audit-2026-01.jsonl");
    // Lines that are not events, as an interrupted write or an older release could have left them.
    Files.writeString(january, Files.readString(january).replaceFirst("\n", "\nnot an event\n\n"));

    for (long before : new long[] {1, 2, 3, 4, 5, 500, 503, 504, 1_099, 1_100, 1_101, 1_500, 2_199, 2_200, 2_201, 2_999, 3_000, 3_001, 9_999}) {
      List<Long> seen = new ArrayList<>();
      store.scanNewestFirst(null, before, s -> seen.add(s.seq()));
      List<Long> expected = new ArrayList<>();
      for (long s = Math.min(before - 1, 3_000); s >= 1; s--) expected.add(s);
      assertThat(seen).as("below %d", before).isEqualTo(expected);
    }
    for (int i = 0; i < 200; i++) {
      long before = 1 + random.nextInt(3_002);
      long[] first = {0};
      long[] count = {0};
      store.scanNewestFirst(null, before, s -> {
        if (count[0]++ == 0) first[0] = s.seq();
        return count[0] < 3;
      });
      assertThat(first[0]).as("the first event below %d", before).isEqualTo(Math.min(before - 1, 3_000));
    }

    // The file that holds the seq is entered near it, not read from its end.
    long length = Files.size(january);
    long start = FileAuditStore.startOf(january, 100);
    assertThat(start).isBetween(1L, length / 4);
    assertThat(FileAuditStore.startOf(january, 1)).as("nothing below the first event").isLessThanOrEqualTo("x".length() * 2_000L);
    assertThat(FileAuditStore.startOf(january, 50_000)).as("everything is below").isEqualTo(length);
  }

  private List<String> backwards(String content) throws IOException {
    Path f = dir.resolve("f" + System.nanoTime());
    Files.writeString(f, content, StandardCharsets.UTF_8);
    List<String> now = read(f);
    assertThat(now).as("as the earlier reader").isEqualTo(earlier(f));
    return now;
  }

  private static List<String> read(Path f) throws IOException {
    List<String> lines = new ArrayList<>();
    try (FileAuditStore.ReverseLines r = new FileAuditStore.ReverseLines(f)) {
      String l;
      while ((l = r.previous()) != null) lines.add(l);
    }
    return lines;
  }

  /** The reader as it was before P2-AUD-02, kept here as the reference. */
  private static List<String> earlier(Path f) throws IOException {
    List<String> lines = new ArrayList<>();
    try (RandomAccessFile file = new RandomAccessFile(f.toFile(), "r")) {
      byte[] block = new byte[64 * 1024];
      ByteArrayOutputStream reversed = new ByteArrayOutputStream();
      long position = file.length();
      int index = 0;
      while (true) {
        reversed.reset();
        boolean any = false;
        String line = null;
        boolean end = false;
        while (true) {
          if (index == 0) {
            if (position == 0) {
              if (any) line = line(reversed);
              end = true;
              break;
            }
            int n = (int) Math.min(block.length, position);
            position -= n;
            file.seek(position);
            file.readFully(block, 0, n);
            index = n;
          }
          byte b = block[--index];
          if (b == '\n') {
            if (any || position + index + 1 < file.length()) {
              line = line(reversed);
              break;
            }
            continue;
          }
          reversed.write(b);
          any = true;
        }
        if (line != null) lines.add(line);
        if (end) return lines;
      }
    }
  }

  private static String line(ByteArrayOutputStream reversed) {
    byte[] bytes = reversed.toByteArray();
    for (int i = 0, j = bytes.length - 1; i < j; i++, j--) {
      byte t = bytes[i];
      bytes[i] = bytes[j];
      bytes[j] = t;
    }
    String s = new String(bytes, StandardCharsets.UTF_8);
    return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
  }
}
