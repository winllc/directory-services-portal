package com.winllc.dsp.ldap;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Whether directories answer (a root DSE read through each one's pool), for callers that must
 * answer quickly whatever the directories do: the readiness probe and {@code /api/info}.
 *
 * <ul>
 *   <li>Directories are pinged in parallel, and a caller waits at most {@code wait} for them: a
 *       directory that has not answered by then is reported as not answering, and its ping carries
 *       on in the background (it ends within the LDAP timeout).
 *   <li>At most one ping per directory is in flight; concurrent callers share it, and a caller does
 *       not wait again for a ping that has already been running for {@code wait}.
 *   <li>A finished result is reused for {@code reuseUp} or {@code reuseDown}, so repeated calls
 *       during an outage neither block nor open new connections.
 * </ul>
 */
@Component
public class DirectoryReachability {
  /** Whether a directory answered: {@code error} is null when it did. */
  public record Result(boolean up, String error) {}

  private record Ping(long startedNanos, CompletableFuture<Result> future) {}

  private record Last(long atNanos, Result result) {}

  private final ExecutorService pool;
  private final Map<String, Ping> inFlight = new ConcurrentHashMap<>();
  private final Map<String, Last> last = new ConcurrentHashMap<>();

  public DirectoryReachability() {
    AtomicInteger n = new AtomicInteger();
    this.pool = Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r, "directory-ping-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    });
  }

  /**
   * Each directory's result, in the order given. Returns within {@code wait} (plus scheduling),
   * whatever the directories do.
   */
  public Map<Directories.Directory, Result> check(List<Directories.Directory> directories, Duration wait, Duration reuseUp,
      Duration reuseDown) {
    long now = System.nanoTime();
    long waitNanos = wait.toNanos();
    Map<Directories.Directory, Result> out = new LinkedHashMap<>();
    Map<Directories.Directory, Ping> pending = new LinkedHashMap<>();
    long until = now;
    for (Directories.Directory d : directories) {
      Last l = last.get(d.id());
      if (l != null && now - l.atNanos() < (l.result().up() ? reuseUp : reuseDown).toNanos()) {
        out.put(d, l.result());
        continue;
      }
      Ping p = inFlight.compute(d.id(), (id, running) -> running != null && !running.future().isDone() ? running : start(d));
      pending.put(d, p);
      out.put(d, null);
      until = Math.max(until, p.startedNanos() + waitNanos);
    }
    until = Math.min(until, now + waitNanos);
    for (Map.Entry<Directories.Directory, Ping> e : pending.entrySet()) {
      Result r = await(e.getValue().future(), until);
      out.put(e.getKey(), r != null ? r : new Result(false, "No answer within " + wait.toMillis() + " ms"));
    }
    return out;
  }

  /** One directory's result (see {@link #check}). */
  public Result check(Directories.Directory directory, Duration wait, Duration reuseUp, Duration reuseDown) {
    return check(List.of(directory), wait, reuseUp, reuseDown).get(directory);
  }

  /** Forgets finished results, so the next call pings again (tests, and after a configuration change). */
  public void forget() {
    last.clear();
  }

  private Ping start(Directories.Directory d) {
    // The result is kept before the future completes, so a caller that saw it finish also sees it kept.
    CompletableFuture<Result> f = CompletableFuture.supplyAsync(() -> {
      Result r = ping(d);
      last.put(d.id(), new Last(System.nanoTime(), r));
      return r;
    }, pool);
    return new Ping(System.nanoTime(), f);
  }

  private static Result ping(Directories.Directory d) {
    try {
      d.ldap().ping();
      return new Result(true, null);
    } catch (RuntimeException e) {
      return new Result(false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
    }
  }

  /** The result if it is there by {@code untilNanos}, else null. */
  private static Result await(CompletableFuture<Result> f, long untilNanos) {
    long left = untilNanos - System.nanoTime();
    try {
      return left <= 0 ? f.getNow(null) : f.get(left, TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception e) {
      // Timed out (or the ping itself failed unexpectedly): not answering.
      return null;
    }
  }

  @PreDestroy
  void stop() {
    pool.shutdownNow();
  }
}
