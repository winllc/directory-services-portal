package com.winllc.dsp.audit;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The audit store of a single portal instance: append-only JSONL files, one per month ({@code audit-YYYY-MM.jsonl}), each line
 * one {@code ens-audit/1} event with its hash. The files are the source of truth.
 *
 * <p><b>Writers are serialized</b> by one synchronized writer per store (this object): it assigns
 * {@code seq} and {@code prevHash} from the chain head held in memory and appends the line to the
 * month's file, which stays open. This is correct for a single portal instance per data directory;
 * two instances sharing the directory would fork the chain (see README).
 *
 * <p><b>Syncs are shared</b> (group commit, AUD-09): an append returns once its line is synced to
 * disk, but the sync is not made under the writer's lock, once per event. Whichever waiting writer
 * finds no sync under way syncs the file for every line written so far, while the others go on
 * writing for the next sync. Only synced events count: {@link #headSeq()}, reads, the outputs
 * ({@code afterCommit}, in seq order) and {@link #awaitAfter} see an event once it is synced. A
 * failed sync removes every line written since the last one and fails their appends, so the file
 * never holds an event nobody was told was stored, nor a chain with a gap.
 *
 * <p>Events go to the month of their time, but never to a file older than the head's, so the
 * files sorted by name are in seq order. Nothing here updates or deletes a line except
 * {@link #prune retention pruning}, which takes the exclusive lock.
 */
public class FileAuditStore extends AuditStore {
  private static final Logger log = LoggerFactory.getLogger(FileAuditStore.class);
  static final Pattern FILE = Pattern.compile("audit-(\\d{4})-(\\d{2})\\.jsonl");
  /** Where retention records how far it pruned ({@link #prunedThrough}): {@code seq:hash}. */
  static final String PRUNED_FILE = "audit-pruned";
  /** Recent lines kept in memory so forwarders and the pull API rarely read files. */
  static final int TAIL_CAPACITY = 20_000;
  /** Every event whose seq is a multiple of this has its byte offset remembered, so older reads seek. */
  static final int INDEX_EVERY = 1_000;

  private final Path dir;
  /**
   * Shared by reads; exclusive only for the last, short step of pruning, which deletes and replaces
   * files (AUD-01). Appends don't take it: the store's monitor keeps them apart from that step.
   */
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  /** One prune at a time. */
  private final Object pruning = new Object();
  /** How long pruning waits for reads to pause before it queues for the exclusive lock. */
  static final java.time.Duration SWAP_WAIT = java.time.Duration.ofMinutes(5);
  private final Deque<Stored> tail = new ArrayDeque<>();
  /** Per file, seq to the byte offset of its line, filled in as files are read; cleared when files are rewritten. */
  private final Map<Path, TreeMap<Long, Long>> offsets = new HashMap<>();
  /** The chain head as written: what the next event chains onto (it may not be synced yet). */
  private long headSeq;
  private String headHash = AuditJson.GENESIS;
  private YearMonth headMonth;
  /** The last event synced to disk: the head readers and outputs see. */
  private long durableSeq;
  private String durableHash = AuditJson.GENESIS;
  private YearMonth durableMonth;
  /** The open month file (AUD-09): appends no longer open, sync and close it for every event. */
  private FileChannel channel;
  private Path channelFile;
  /** The file opened last: where the lines that still wait for their sync were written, also once the channel is gone. */
  private Path writtenFile;
  /** The open file's identity, to notice a file deleted or replaced behind the store's back. */
  private Object channelKey;
  /** The open file's size up to its last synced line, where a failed sync cuts it back to. */
  private long durableSize;
  /** Events written but not yet synced, oldest first. */
  private final Deque<Pending> pending = new ArrayDeque<>();
  /** True while a writer syncs the file for the others. */
  private boolean syncing;
  /** How many syncs failed: the appends written before one fails get its error. */
  private long failedSyncs;
  private IOException syncFailure;
  private volatile Instant lastWriteFailure;

  /** A written event waiting for its sync, and what runs once it is synced. */
  private record Pending(Stored stored, String hash, YearMonth month, long end, Consumer<Stored> afterCommit) {}

  public FileAuditStore(Path dir) {
    this.dir = dir.toAbsolutePath();
    try {
      Files.createDirectories(this.dir);
    } catch (IOException e) {
      log.error("Could not create the audit directory {}: {}", this.dir, e.getMessage());
    }
    reopen();
  }

  @Override
  public Path dir() {
    return dir;
  }

  /** The last event synced to disk. */
  @Override
  public synchronized long headSeq() {
    return durableSeq;
  }

  @Override
  public synchronized String headHash() {
    return durableHash;
  }

  /** Whether the last append failed (cleared by the next successful one). */
  @Override
  public Instant lastWriteFailure() {
    return lastWriteFailure;
  }

  /**
   * True when an append is expected to work: the directory exists, is writable and its file system
   * has at least {@link #MIN_FREE_BYTES} free.
   */
  @Override
  public boolean writable() {
    if (!Files.isDirectory(dir) || !Files.isWritable(dir)) return false;
    // The directory's own file system (statvfs): Files.getFileStore read the mount table on every
    // check and could hang on a stale network mount (AUD-21).
    return enoughSpace(dir.toFile().getUsableSpace());
  }

  // ---------------------------------------------------------------------------
  // Opening
  // ---------------------------------------------------------------------------

  /** Re-reads the chain head and the in-memory tail from the files. */
  final synchronized void reopen() {
    try {
      settle();
    } catch (IOException e) {
      log.warn("Could not sync the audit file before reading the store again: {}", e.getMessage());
    }
    try {
      removeUncut();
    } catch (IOException e) {
      // The files are read as they are, as after a restart: what could not be cut counts as stored from here on.
      log.error("{} They are read as stored events from now on.", e.getMessage());
      uncut = null;
    }
    headSeq = 0;
    headHash = AuditJson.GENESIS;
    headMonth = null;
    tail.clear();
    synchronized (offsets) {
      offsets.clear();
    }
    List<Path> files = storeFiles();
    for (int i = files.size() - 1; i >= 0; i--) {
      Path f = files.get(i);
      Deque<Stored> stored = new ArrayDeque<>();
      forEachLine(f, 0, (l, offset) -> {
        Stored s = parse(l);
        if (s != null) {
          stored.addLast(s);
          if (stored.size() > TAIL_CAPACITY) stored.removeFirst();
        }
        return true;
      });
      repairTrailingNewline(f);
      if (stored.isEmpty()) continue;
      Stored last = stored.peekLast();
      headSeq = last.seq();
      headHash = AuditJson.hashOf(last.line());
      headMonth = monthOf(f);
      tail.addAll(stored);
      break;
    }
    durableSeq = headSeq;
    durableHash = headHash;
    durableMonth = headMonth;
  }

  /** Syncs what was written and closes the open file (shutdown); the next append opens it again. */
  public synchronized void close() {
    try {
      settle();
    } catch (IOException e) {
      log.error("Could not sync the audit file {} on closing it: {}", dir, e.getMessage());
    }
  }

  /** A crash mid-append can leave a partial last line: end it so the next event starts a new line. */
  private void repairTrailingNewline(Path f) {
    try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "rw")) {
      long len = raf.length();
      if (len == 0) return;
      raf.seek(len - 1);
      if (raf.read() != '\n') {
        raf.seek(len);
        raf.write('\n');
        log.warn("Audit file {} ended in a partial line (interrupted write); it is ignored", f);
      }
    } catch (IOException e) {
      log.warn("Could not check {}: {}", f, e.getMessage());
    }
  }

  // ---------------------------------------------------------------------------
  // Appending
  // ---------------------------------------------------------------------------

  /**
   * Chains and appends one event, synced to disk before returning. {@code afterCommit} runs once
   * the event is synced, in seq order (perhaps on another appender's thread: it must be quick).
   *
   * @throws IOException when the line could not be written or synced; the event is not stored
   */
  @Override
  public Stored append(AuditEvent event, Runnable alongside, Consumer<Stored> afterCommit) throws IOException {
    Stored stored = write(event, afterCommit);
    // Outside the store's locks: what goes with the event (queuing webhooks) doesn't hold up other events.
    runAlongside(alongside);
    return stored;
  }

  /**
   * P2-AUD-07: file channel calls made on a thread whose interrupt flag is set close the channel.
   * The open file is kept across appends, so one append on an interrupted thread (a delivery or
   * webhook thread being stopped, a request the web server is ending) left a closed channel behind
   * that failed every later append until a restart, with readiness still up. The flag is taken off
   * for the write and put back after it: the event is stored, and other writers' events, which the
   * same sync covers, do not fail with it.
   */
  private Stored write(AuditEvent event, Consumer<Stored> afterCommit) throws IOException {
    boolean interrupted = Thread.interrupted();
    try {
      return writeNow(event, afterCommit);
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  private Stored writeNow(AuditEvent event, Consumer<Stored> afterCommit) throws IOException {
    Stored stored;
    long failuresBefore;
    synchronized (this) {
      // The month's file, open. Opening another one first syncs and closes the open one, which may
      // wait for a sync under way and so let other appends in: the month is worked out again.
      YearMonth month;
      Path file;
      for (;;) {
        month = monthFor(event.time());
        file = fileFor(month);
        if (isOpen(file)) break;
        open(file);
      }
      long seq = headSeq + 1;
      AuditEvent chained = event.chained(seq, headHash);
      String body = AuditJson.body(chained);
      String hash = AuditJson.hash(headHash, body);
      String line = AuditJson.line(body, hash);
      long before = -1;
      long end;
      try {
        // A failed append may have left part of its line in the file: end it before writing on.
        if (lastWriteFailure != null) repairTrailingNewline(file);
        before = channel.size();
        writeLine(file, line + "\n");
        end = channel.size();
      } catch (IOException | RuntimeException e) {
        lastWriteFailure = Instant.now();
        IOException io = e instanceof IOException x ? x : new IOException(e.getMessage(), e);
        if (channel != null && !channel.isOpen() && !pending.isEmpty()) {
          // An interrupt that arrived during the write closed the channel while other writers'
          // lines, written through it, still waited for their sync. That sync can no longer
          // happen: they fail as after a failed sync and are cut from the file with this line.
          // (Only closing the channel here left their lines in the file while their appends
          // failed, and the next event then took the sequence number one of them has.)
          syncFailed(new IOException("The audit file was closed by an interrupt before it was synced", io));
          notifyAll();
        } else {
          // Closed by an interrupt with nothing else waiting: the next append opens the file again.
          if (channel != null && !channel.isOpen()) closeChannel();
          if (before >= 0) truncate(file, before);
        }
        throw io;
      }
      headSeq = seq;
      headHash = hash;
      headMonth = month;
      stored = new Stored(seq, line);
      pending.addLast(new Pending(stored, hash, month, end, afterCommit));
      failuresBefore = failedSyncs;
    }
    awaitSynced(stored.seq(), failuresBefore);
    return stored;
  }

  /** Appends one line to the open file (not synced: {@link #sync} is). */
  void writeLine(Path file, String line) throws IOException {
    ByteBuffer bytes = ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8));
    while (bytes.hasRemaining()) channel.write(bytes);
  }

  /** Syncs the open file's data to disk. */
  void sync(FileChannel ch) throws IOException {
    ch.force(false);
  }

  /** Whether {@code file} is the open file, still the one in the directory. */
  private boolean isOpen(Path file) {
    if (channel == null || !channel.isOpen() || !file.equals(channelFile)) return false;
    try {
      return Objects.equals(Files.readAttributes(file, BasicFileAttributes.class).fileKey(), channelKey);
    } catch (IOException e) {
      return false;
    }
  }

  /** Opens {@code file} for appending, after syncing and closing the file open before. Holds the monitor. */
  private void open(Path file) throws IOException {
    settle();
    removeUncut();
    try {
      Files.createDirectories(dir);
      boolean created = !Files.exists(file);
      channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
      // A new month's file: its name is in the directory, which the sync of the file itself does
      // not cover everywhere (P2-AUD-12).
      if (created) com.winllc.dsp.util.DurableFiles.forceDirectory(dir);
      channelFile = file;
      writtenFile = file;
      channelKey = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
      durableSize = channel.size();
    } catch (IOException | RuntimeException e) {
      lastWriteFailure = Instant.now();
      closeChannel();
      throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
    }
  }

  /**
   * Waits until event {@code seq} is synced, syncing the file itself when no other writer is: one
   * sync covers every line written before it starts.
   *
   * @throws IOException when a sync failed before the event was synced (the event was removed)
   */
  private void awaitSynced(long seq, long failuresBefore) throws IOException {
    boolean interrupted = false;
    try {
      for (;;) {
        FileChannel ch;
        long upTo;
        synchronized (this) {
          for (;;) {
            if (durableSeq >= seq) return;
            if (failedSyncs != failuresBefore) {
              throw new IOException("The audit event could not be synced to disk: " + syncFailure.getMessage(), syncFailure);
            }
            if (!syncing) break;
            try {
              wait();
            } catch (InterruptedException e) {
              // The event is written: whether it is stored is known only once it is synced.
              interrupted = true;
            }
          }
          syncing = true;
          ch = channel;
          upTo = headSeq;
        }
        IOException failed = null;
        try {
          if (ch == null) throw new IOException("The audit file was closed before it was synced");
          syncUninterrupted(ch);
        } catch (IOException e) {
          failed = e;
        } catch (RuntimeException e) {
          failed = new IOException(e.getMessage(), e);
        }
        synchronized (this) {
          syncing = false;
          if (failed == null) synced(upTo);
          else syncFailed(failed);
          notifyAll();
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** The events up to {@code upTo} are on disk: they count from now on, in seq order. Holds the monitor. */
  private void synced(long upTo) {
    while (!pending.isEmpty() && pending.peekFirst().stored().seq() <= upTo) {
      Pending p = pending.removeFirst();
      durableSeq = p.stored().seq();
      durableHash = p.hash();
      durableMonth = p.month();
      durableSize = p.end();
      tail.addLast(p.stored());
      while (tail.size() > TAIL_CAPACITY) tail.removeFirst();
      if (p.afterCommit() != null) {
        try {
          p.afterCommit().accept(p.stored());
        } catch (RuntimeException e) {
          log.error("Failed after storing audit event {}: {}", p.stored().seq(), com.winllc.dsp.util.LogSafe.of(e.getMessage()));
        }
      }
    }
    lastWriteFailure = null;
  }

  /**
   * A sync failed: the lines written since the last one may or may not be on disk. They are cut
   * from the file and their appends fail; the chain goes on from the last synced event. Holds the
   * monitor.
   */
  private void syncFailed(IOException e) {
    failedSyncs++;
    syncFailure = e;
    lastWriteFailure = Instant.now();
    // The file the unsynced lines are in: the open one, or the one opened last when the channel
    // is gone already (nothing rewrites a file while lines wait for their sync).
    Path file = channelFile != null ? channelFile : pending.isEmpty() ? null : writtenFile;
    // Nothing open and nothing waiting: a sync that was under way when the channel was lost, whose lines are cut already.
    if (file == null) return;
    log.error("Could not sync audit file {}: {}; the {} events written since its last sync are not stored and are cut from the file",
        file, e.getMessage(), pending.size());
    pending.clear();
    headSeq = durableSeq;
    headHash = durableHash;
    headMonth = durableMonth;
    closeChannel();
    if (file != null && !truncate(file, durableSize)) {
      // P2-AUD-10: the cut failing as well was only logged. The file was then opened again as it
      // was, its length taken for what is stored, and the next event written after the lines that
      // were never stored, with the sequence number one of them has: a chain broken for good.
      uncut = new Uncut(file, durableSize);
      log.error("Audit file {} still holds events that are not stored and could not be cut from it: no event is stored until they can be",
          file);
    }
  }

  /** What a failed sync left in a file that could not be cut from it: nothing is appended until it is. */
  private record Uncut(Path file, long size) {}

  private Uncut uncut;

  /** Cuts what {@link #syncFailed} could not; holds the monitor. */
  private void removeUncut() throws IOException {
    if (uncut == null) return;
    if (!truncate(uncut.file(), uncut.size())) {
      lastWriteFailure = Instant.now();
      throw new IOException("The audit file " + uncut.file().getFileName()
          + " holds events that were not stored and cannot be removed from it; no event is stored until they can be");
    }
    log.info("Audit file {}: the events that were not stored are removed", uncut.file());
    uncut = null;
  }

  /**
   * Syncs with the thread's interrupt flag taken off (and put back after): a sync covers other
   * writers' events too, and an interrupted thread's sync closes the channel and fails them all.
   */
  private void syncUninterrupted(FileChannel ch) throws IOException {
    boolean interrupted = Thread.interrupted();
    try {
      sync(ch);
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /**
   * Syncs what was written and closes the open file, so files can be read whole, replaced or
   * opened anew. Holds the monitor; waits for a sync under way.
   */
  private void settle() throws IOException {
    boolean interrupted = false;
    while (syncing) {
      try {
        wait();
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
    if (channel == null) {
      // Nothing closes the file while events wait for their sync; if something did, they fail and are cut here.
      if (!pending.isEmpty()) {
        syncFailed(new IOException("The audit file was closed before its last events were synced"));
        notifyAll();
      }
      return;
    }
    if (!pending.isEmpty()) {
      try {
        syncUninterrupted(channel);
      } catch (IOException | RuntimeException e) {
        IOException io = e instanceof IOException x ? x : new IOException(e.getMessage(), e);
        syncFailed(io);
        notifyAll();
        throw io;
      }
      synced(headSeq);
      notifyAll();
    }
    closeChannel();
  }

  private void closeChannel() {
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException e) {
        log.warn("Could not close audit file {}: {}", channelFile, e.getMessage());
      }
    }
    channel = null;
    channelFile = null;
    channelKey = null;
  }

  /**
   * Cuts what a failed append left (part of a line, the disk being full) so the next event does not
   * share its line; when that fails too, the next append ends the partial line first. Returns
   * whether the file is now no longer than {@code size}.
   */
  boolean truncate(Path file, long size) {
    // On the caller's thread, which may be one that is being interrupted: see write().
    boolean interrupted = Thread.interrupted();
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      if (ch.size() > size) {
        ch.truncate(size);
        ch.force(true);
      }
      return true;
    } catch (IOException | RuntimeException e) {
      log.warn("Could not remove what a failed append left in {}: {}", file, e.getMessage());
      return false;
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** The event is written already: whatever goes with it can't undo that. */
  private static void runAlongside(Runnable alongside) {
    if (alongside == null) return;
    try {
      alongside.run();
    } catch (RuntimeException e) {
      org.slf4j.LoggerFactory.getLogger(FileAuditStore.class).error("Failed after storing an audit event: {}",
          com.winllc.dsp.util.LogSafe.of(e.getMessage()));
    }
  }

  /**
   * Appends many events at once (history migration): written per month file and synced once at
   * the end, then the head is re-read.
   */
  synchronized void appendAll(List<AuditEvent> events) throws IOException {
    settle();
    Map<YearMonth, BufferedWriter> writers = new TreeMap<>();
    try {
      for (AuditEvent event : events) {
        long seq = headSeq + 1;
        AuditEvent chained = event.chained(seq, headHash);
        String body = AuditJson.body(chained);
        String hash = AuditJson.hash(headHash, body);
        YearMonth month = monthFor(event.time());
        BufferedWriter w = writers.get(month);
        if (w == null) {
          w = Files.newBufferedWriter(fileFor(month), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
          writers.put(month, w);
        }
        w.write(AuditJson.line(body, hash));
        w.write('\n');
        headSeq = seq;
        headHash = hash;
        headMonth = month;
      }
    } finally {
      for (BufferedWriter w : writers.values()) w.close();
    }
    for (YearMonth m : writers.keySet()) {
      try (FileChannel ch = FileChannel.open(fileFor(m), StandardOpenOption.WRITE)) {
        ch.force(true);
      }
    }
    reopen();
  }

  /** Blocks until the head passes {@code seq} or the timeout elapses (forwarders idling). */
  @Override
  public synchronized void awaitAfter(long seq, long timeoutMillis) throws InterruptedException {
    if (durableSeq <= seq && timeoutMillis > 0) wait(timeoutMillis);
  }

  private YearMonth monthFor(String time) {
    YearMonth now = YearMonth.now(ZoneOffset.UTC);
    YearMonth m;
    try {
      m = YearMonth.from(Instant.parse(time).atZone(ZoneOffset.UTC));
    } catch (RuntimeException e) {
      m = now;
    }
    // Never past next month (AUD-11): an event stamped far ahead (a clock set years forward) used
    // to open that month's file, and as files never go back a month, every later event went into
    // it until real time caught up, so retention could only ever copy it, never delete it. Such an
    // event is filed under next month, which searches from a later month don't read.
    if (m.isAfter(now.plusMonths(1))) m = now.plusMonths(1);
    return headMonth != null && m.isBefore(headMonth) ? headMonth : m;
  }

  private Path fileFor(YearMonth month) {
    return dir.resolve(String.format(Locale.ROOT, "audit-%04d-%02d.jsonl", month.getYear(), month.getMonthValue()));
  }

  static YearMonth monthOf(Path file) {
    Matcher m = FILE.matcher(file.getFileName().toString());
    return m.matches() ? YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))) : null;
  }

  // ---------------------------------------------------------------------------
  // Reading
  // ---------------------------------------------------------------------------

  /** Up to {@code limit} events with seq above {@code afterSeq}, ascending. */
  @Override
  public List<Stored> readAfter(long afterSeq, int limit) {
    lock.readLock().lock();
    try {
      long head;
      synchronized (this) {
        head = durableSeq;
        if (afterSeq >= head) return List.of();
        if (!tail.isEmpty() && tail.peekFirst().seq() <= afterSeq + 1) {
          List<Stored> out = new ArrayList<>();
          for (Stored s : tail) {
            if (s.seq() <= afterSeq) continue;
            out.add(s);
            if (out.size() >= limit) break;
          }
          return out;
        }
      }
      List<Stored> out = new ArrayList<>();
      List<Path> files = storeFiles();
      // Start at the last file that begins at or before the cursor.
      int start = 0;
      for (int i = files.size() - 1; i >= 0; i--) {
        Stored first = firstOf(files.get(i));
        if (first != null && first.seq() <= afterSeq + 1) {
          start = i;
          break;
        }
      }
      for (int i = start; i < files.size() && out.size() < limit; i++) {
        Path f = files.get(i);
        forEachLine(f, offsetBefore(f, afterSeq + 1), (l, offset) -> {
          Stored s = parse(l);
          if (s == null) return true;
          if (s.seq() % INDEX_EVERY == 0) remember(f, s.seq(), offset);
          if (s.seq() <= afterSeq) return true;
          if (s.seq() > head) return false; // written, not synced yet
          out.add(s);
          return out.size() < limit;
        });
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Visits stored events newest first, file by file. {@code monthFilter} skips whole files (by
   * their month) that cannot match; files that start at or after {@code beforeSeq} are skipped
   * too, and the file that holds it is read backwards from that event (found by bisection, so
   * continuing deep in a long history does not re-read the newer events).
   */
  @Override
  public void scanNewestFirst(Predicate<YearMonth> monthFilter, long beforeSeq, Visitor visitor) {
    lock.readLock().lock();
    try {
      List<Path> files = storeFiles();
      boolean bounded = beforeSeq != Long.MAX_VALUE;
      // As readAfter: a line written and not yet synced is no event yet. Its sync can still fail
      // and the line be cut from the file, and a search had shown it (P2-AUD-12).
      long synced = headSeq();
      for (int i = files.size() - 1; i >= 0; i--) {
        Path f = files.get(i);
        if (monthFilter != null && !monthFilter.test(monthOf(f))) continue;
        try {
          long end = -1;
          if (bounded) {
            Stored first = firstOf(f);
            if (first == null || first.seq() >= beforeSeq) continue;
            end = startOf(f, beforeSeq);
            bounded = false; // older files lie wholly below it
          }
          try (ReverseLines lines = end < 0 ? new ReverseLines(f) : new ReverseLines(f, end)) {
            String l;
            while ((l = lines.previous()) != null) {
              Stored s = parse(l);
              if (s == null || s.seq() >= beforeSeq || s.seq() > synced) continue;
              if (!visitor.visit(s)) return;
            }
          }
        } catch (IOException e) {
          log.warn("Could not read audit file {}: {}", f, e.getMessage());
        }
      }
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Where to stop reading {@code f} backwards for the events below {@code seq}: a line start (or
   * the file's length) with every event before it below {@code seq} and every event from it on at
   * or above. Found by bisection, as a file's events are in seq order; lines that are not events
   * are passed over.
   */
  static long startOf(Path f, long seq) throws IOException {
    long lo = 0;
    long hi;
    try (RandomAccessFile file = new RandomAccessFile(f.toFile(), "r")) {
      hi = file.length();
      // Every event that starts before lo is below seq; every event that starts at hi or later is not.
      while (hi - lo > BISECT_BELOW) {
        long mid = lo + (hi - lo) / 2;
        long start = lineStartAfter(file, mid, hi);
        Stored event = null;
        long at = start;
        long next = start;
        while (at < hi) {
          RawLine l = lineAt(file, at);
          next = at + l.bytes() + 1;
          event = parse(l.text());
          if (event != null) break;
          at = next;
        }
        if (event == null) {
          hi = mid; // no event starts in [mid, hi)
        } else if (event.seq() >= seq) {
          hi = start;
        } else {
          lo = next;
        }
      }
    }
    if (lo >= hi) return lo;
    long end = hi;
    long[] found = {-1};
    readLines(f, lo, (l, offset) -> {
      Stored s = offset >= end ? null : parse(l);
      if (offset < end && (s == null || s.seq() < seq)) return true;
      found[0] = offset;
      return false;
    });
    return found[0] >= 0 ? found[0] : Files.size(f);
  }

  /** A range this small is read line by line instead of bisected further. */
  private static final int BISECT_BELOW = 256 * 1024;

  /** A line as read from a file offset: its text without the line break, and its bytes without the newline. */
  private record RawLine(String text, long bytes) {}

  /** The offset of the first line that starts at or after {@code from} and before {@code limit}, else {@code limit}. */
  private static long lineStartAfter(RandomAccessFile file, long from, long limit) throws IOException {
    if (from == 0) return 0;
    byte[] buf = new byte[8 * 1024];
    long at = from - 1; // a newline right before `from` makes `from` itself a line start
    while (at < limit - 1) {
      file.seek(at);
      int n = file.read(buf, 0, (int) Math.min(buf.length, limit - 1 - at));
      if (n <= 0) break;
      for (int i = 0; i < n; i++) if (buf[i] == '\n') return at + i + 1;
      at += n;
    }
    return limit;
  }

  /** The whole line that starts at {@code start}. */
  private static RawLine lineAt(RandomAccessFile file, long start) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
    byte[] buf = new byte[8 * 1024];
    long at = start;
    file.seek(at);
    int n;
    read:
    while ((n = file.read(buf, 0, buf.length)) > 0) {
      for (int i = 0; i < n; i++) {
        if (buf[i] == '\n') {
          line.write(buf, 0, i);
          break read;
        }
      }
      line.write(buf, 0, n);
    }
    long bytes = line.size();
    return new RawLine(text(line), bytes);
  }

  /** Visits every stored line oldest first; unreadable lines are passed with seq -1. */
  @Override
  public void scanOldestFirst(Visitor visitor) {
    lock.readLock().lock();
    try {
      for (Path f : storeFiles()) {
        boolean[] more = {true};
        forEachLine(f, 0, (l, offset) -> {
          if (l.isBlank()) return true;
          Stored s = parse(l);
          more[0] = visitor.visit(s != null ? s : new Stored(-1, l));
          return more[0];
        });
        if (!more[0]) return;
      }
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The oldest retained event, or null when the store is empty. */
  @Override
  public Stored first() {
    lock.readLock().lock();
    try {
      for (Path f : storeFiles()) {
        Stored s = firstOf(f);
        if (s != null) return s;
      }
      return null;
    } finally {
      lock.readLock().unlock();
    }
  }

  private Stored firstOf(Path f) {
    try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
      String l;
      while ((l = r.readLine()) != null) {
        Stored s = parse(l);
        if (s != null) return s;
      }
    } catch (IOException e) {
      log.warn("Could not read audit file {}: {}", f, e.getMessage());
    }
    return null;
  }

  /** The store's monthly files, oldest first. */
  List<Path> storeFiles() {
    if (!Files.isDirectory(dir)) return List.of();
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(p -> FILE.matcher(p.getFileName().toString()).matches()).sorted().toList();
    } catch (IOException e) {
      log.warn("Could not list audit directory {}: {}", dir, e.getMessage());
      return List.of();
    }
  }

  static List<String> readLines(Path f) {
    try {
      return Files.readAllLines(f, StandardCharsets.UTF_8);
    } catch (IOException e) {
      log.warn("Could not read audit file {}: {}", f, e.getMessage());
      return List.of();
    }
  }

  /** Called for each line read and the byte offset it starts at; return false to stop. */
  @FunctionalInterface
  interface LineVisitor {
    boolean visit(String line, long offset);
  }

  /** Streams a file's lines from a byte offset (a line start), logging a file it cannot read. */
  static void forEachLine(Path f, long from, LineVisitor visitor) {
    try {
      readLines(f, from, visitor);
    } catch (IOException e) {
      log.warn("Could not read audit file {}: {}", f, e.getMessage());
    }
  }

  /** Streams a file's lines from a byte offset (a line start), never holding more than one. */
  static void readLines(Path f, long from, LineVisitor visitor) throws IOException {
    try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ)) {
      ch.position(from);
      InputStream in = Channels.newInputStream(ch);
      byte[] buf = new byte[64 * 1024];
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      long offset = from;
      long start = from;
      int n;
      while ((n = in.read(buf)) > 0) {
        int s = 0;
        for (int i = 0; i < n; i++) {
          if (buf[i] != '\n') continue;
          line.write(buf, s, i - s);
          if (!visitor.visit(text(line), start)) return;
          line.reset();
          s = i + 1;
          start = offset + s;
        }
        line.write(buf, s, n - s);
        offset += n;
      }
      if (line.size() > 0) visitor.visit(text(line), start);
    }
  }

  private static String text(ByteArrayOutputStream line) {
    String s = line.toString(StandardCharsets.UTF_8);
    return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
  }

  /** Where in {@code f} to start reading for {@code seq}: the remembered line at or before it, else the start. */
  long offsetBefore(Path f, long seq) {
    synchronized (offsets) {
      TreeMap<Long, Long> known = offsets.get(f);
      Map.Entry<Long, Long> at = known == null ? null : known.floorEntry(seq);
      return at == null ? 0 : at.getValue();
    }
  }

  private void remember(Path f, long seq, long offset) {
    synchronized (offsets) {
      offsets.computeIfAbsent(f, k -> new TreeMap<>()).put(seq, offset);
    }
  }

  /**
   * A file's lines from the last to the first, read backwards in blocks. Each line is cut out of
   * the block it lies in and decoded once (P2-AUD-02: the lines were built a byte at a time through
   * a synchronized stream and then reversed, 24 µs a line, which was four fifths of a deep search).
   * The file's final newline is not a line; an empty line in the middle is.
   */
  static final class ReverseLines implements Closeable {
    private static final int BLOCK = 64 * 1024;
    private final RandomAccessFile file;
    private byte[] block = new byte[BLOCK];
    /** The file offset of {@code block[0]}. */
    private long position;
    /** The bytes of the block not yet returned: {@code block[0, end)}. */
    private int end;
    private boolean first = true;

    ReverseLines(Path f) throws IOException {
      file = new RandomAccessFile(f.toFile(), "r");
      position = file.length();
    }

    /** Reads the lines that end before {@code endOffset} (a line start, or the file's length). */
    ReverseLines(Path f, long endOffset) throws IOException {
      file = new RandomAccessFile(f.toFile(), "r");
      position = Math.min(Math.max(endOffset, 0), file.length());
    }

    /** The line before the last one returned, or null at the start of the file. */
    String previous() throws IOException {
      while (true) {
        int newline = -1;
        for (int i = end - 1; i >= 0; i--) {
          if (block[i] == '\n') {
            newline = i;
            break;
          }
        }
        if (newline >= 0) {
          int from = newline + 1;
          int length = end - from;
          end = newline;
          boolean last = first;
          first = false;
          if (length == 0 && last) continue; // the newline that ends the last line
          return line(from, length);
        }
        if (position == 0) {
          if (end == 0) return null;
          int length = end;
          end = 0;
          first = false;
          return line(0, length);
        }
        // No newline in what is left: read the block before it in front of the partial line.
        int n = (int) Math.min(BLOCK, position);
        if (end + n > block.length) block = java.util.Arrays.copyOf(block, Math.max(block.length * 2, end + n));
        System.arraycopy(block, 0, block, n, end);
        position -= n;
        file.seek(position);
        file.readFully(block, 0, n);
        end += n;
      }
    }

    private String line(int from, int length) {
      if (length > 0 && block[from + length - 1] == '\r') length--;
      return new String(block, from, length, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
      file.close();
    }
  }

  // ---------------------------------------------------------------------------
  // Retention
  // ---------------------------------------------------------------------------

  /**
   * Deletes the oldest events while {@code prunable} holds, never the newest (the chain head).
   * The only path that removes events.
   *
   * <p>Appends and searches go on while it works (AUD-01): it finds what to delete and copies what
   * a partly expired file keeps under the shared lock, then takes the exclusive lock (waiting for
   * reads to pause rather than queueing ahead of them) only to delete the expired files, add to the
   * copy what was appended meanwhile and put it in place.
   */
  @Override
  public Pruned prune(Predicate<Stored> prunable) throws IOException {
    synchronized (pruning) {
      long head = headSeq();
      // Only the first and last events to prune and how many: never the whole range in memory.
      boolean[] unreadable = {false};
      PruneRange range = prunableRange(prunable, head, unreadable);
      if (range == null) return new Pruned(0, null, null, null, null);
      long upTo = range.last().seq();
      // Recorded first: an interrupted prune leaves events retention chose to delete, never a gap
      // verification cannot account for.
      recordPrunedThrough(new PrunedThrough(upTo, AuditJson.hashOf(range.last().line())));

      // What to change. Only pruning deletes or replaces files and appends go to the newest file
      // only, so this needs no lock. Seqs grow from file to file: a file is wholly pruned when the
      // next one starts at or before upTo + 1. A file with unreadable lines is copied, not deleted,
      // so they are kept as before.
      List<Swap> swaps = new ArrayList<>();
      try {
        List<Path> files = storeFiles();
        for (int i = 0; i < files.size(); i++) {
          Path f = files.get(i);
          Stored firstInFile = firstOf(f);
          if (firstInFile == null) continue;
          if (firstInFile.seq() > upTo) break; // this file and the newer ones keep everything
          Stored next = i + 1 < files.size() ? firstOf(files.get(i + 1)) : null;
          if (!unreadable[0] && next != null && next.seq() <= upTo + 1) {
            swaps.add(new Swap(f, null, 0, 0));
          } else {
            swaps.add(copyKept(f, upTo));
          }
        }
        swap(swaps, upTo);
      } finally {
        for (Swap w : swaps) {
          if (w.copy() != null) Files.deleteIfExists(w.copy());
        }
      }
      return new Pruned(range.count(), range.first().seq(), upTo, range.first().time(), range.last().time());
    }
  }

  /** A file to delete ({@code copy} null) or to replace by its copy of the first {@code copied} bytes. */
  private record Swap(Path file, Path copy, long copied, long kept) {}

  /**
   * Copies the events of {@code f} after {@code upTo} (and lines that can't be read) as it is now;
   * what is appended to it meanwhile is added when the copy is put in place.
   */
  private Swap copyKept(Path f, long upTo) throws IOException {
    long size;
    synchronized (this) { // between appends, everything synced: the file ends with a whole line
      settle();
      removeUncut();
      size = Files.exists(f) ? Files.size(f) : 0;
    }
    Path tmp = f.resolveSibling(f.getFileName() + ".prune.tmp");
    long[] kept = {0};
    try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
      readLines(f, 0, (l, offset) -> {
        if (offset >= size) return false;
        Stored s = parse(l);
        if ((s == null || s.seq() > upTo) && !l.isBlank()) {
          try {
            w.write(l);
            w.write('\n');
          } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
          }
          kept[0]++;
        }
        return true;
      });
    } catch (IOException | java.io.UncheckedIOException e) {
      Files.deleteIfExists(tmp);
      throw e instanceof java.io.UncheckedIOException u ? u.getCause() : (IOException) e;
    }
    return new Swap(f, tmp, size, kept[0]);
  }

  /**
   * The exclusive step: deletes the wholly pruned files, oldest first, and puts each copy in place
   * with what was appended to its file since it was copied. Appends wait only for this step.
   */
  private void swap(List<Swap> swaps, long upTo) throws IOException {
    lockExclusively();
    try {
      synchronized (this) {
        settle(); // the open file is about to be replaced
        removeUncut();
        synchronized (offsets) {
          offsets.clear();
        }
        for (Swap w : swaps) {
          if (w.copy() == null) {
            Files.deleteIfExists(w.file());
            continue;
          }
          long size = Files.exists(w.file()) ? Files.size(w.file()) : 0;
          if (size > w.copied()) {
            try (FileChannel from = FileChannel.open(w.file(), StandardOpenOption.READ);
                FileChannel to = FileChannel.open(w.copy(), StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
              long at = w.copied();
              while (at < size) at += from.transferTo(at, size - at, to);
            }
          }
          if (w.kept() == 0 && size <= w.copied()) {
            Files.delete(w.copy());
            Files.deleteIfExists(w.file());
          } else {
            try (FileChannel ch = FileChannel.open(w.copy(), StandardOpenOption.WRITE)) {
              ch.force(true);
            }
            Files.move(w.copy(), w.file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
          }
        }
        // The renames and removals above, as a whole (P2-AUD-12).
        com.winllc.dsp.util.DurableFiles.forceDirectory(dir);
        tail.removeIf(s -> s.seq() <= upTo);
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Takes the exclusive lock when no read holds the shared one. It doesn't queue for it at first:
   * a queued writer would hold up every new read behind a long search. After {@link #SWAP_WAIT}
   * it queues.
   */
  private void lockExclusively() throws IOException {
    long until = System.nanoTime() + SWAP_WAIT.toNanos();
    while (!lock.writeLock().tryLock()) {
      if (System.nanoTime() > until) {
        lock.writeLock().lock();
        return;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new java.io.InterruptedIOException("Interrupted while waiting to prune the audit files");
      }
    }
  }

  @Override
  public PrunedThrough prunedThrough() {
    Path f = dir.resolve(PRUNED_FILE);
    if (!Files.exists(f)) return null;
    try {
      return PrunedThrough.parse(Files.readString(f, StandardCharsets.UTF_8));
    } catch (IOException e) {
      log.warn("Could not read {}: {}", f, e.getMessage());
      return null;
    }
  }

  private void recordPrunedThrough(PrunedThrough pruned) throws IOException {
    PrunedThrough before = prunedThrough();
    if (before != null && before.seq() >= pruned.seq()) return;
    Path f = dir.resolve(PRUNED_FILE);
    Path tmp = f.resolveSibling(PRUNED_FILE + ".tmp");
    Files.writeString(tmp, pruned.text() + "\n", StandardCharsets.UTF_8);
    try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    com.winllc.dsp.util.DurableFiles.forceDirectory(dir);
  }

  /** Every legacy (pre ens-audit/1) file in the store directory. */
  List<Path> legacyFiles() {
    List<Path> out = new ArrayList<>();
    for (Path f : storeFiles()) {
      forEachLine(f, 0, (l, offset) -> {
        if (l.isBlank()) return true;
        if (!l.startsWith(ENS_PREFIX)) out.add(f);
        return false;
      });
    }
    return Collections.unmodifiableList(out);
  }
}
