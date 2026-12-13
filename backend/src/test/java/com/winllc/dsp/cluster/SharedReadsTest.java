package com.winllc.dsp.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.winllc.dsp.cluster.GatedDocuments.Call;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.store.ConfigStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Readers of the shared lists (API tokens, webhooks, access requests) and of the configuration
 * don't wait for a check of the database or a change in progress: before, every read waited in turn
 * on one lock for a query, so one slow query held up every request (CLU-01).
 */
class SharedReadsTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();
  static final Duration QUICK = Duration.ofSeconds(1);

  @TempDir Path dir;
  GatedDocuments docs;

  @AfterEach
  void openAll() {
    if (docs != null) for (Call c : Call.values()) docs.open(c);
  }

  private SharedJsonList<String> list(Duration refresh) {
    docs = new GatedDocuments(refresh);
    docs.write("list", "[\"a\"]", 1);
    return new SharedJsonList<>("list", dir.resolve("list.json"), MAPPER, docs.cluster(), new TypeReference<List<String>>() {});
  }

  @Test
  void aListIsReadWhileAnotherReaderChecksTheDatabase() throws Exception {
    SharedJsonList<String> list = list(Duration.ZERO);
    docs.close(Call.VERSION);
    CompletableFuture<List<String>> checking = CompletableFuture.supplyAsync(list::list);
    docs.awaitStalled(Call.VERSION);

    // The check is stalled: other readers take the copy in hand, and a change goes ahead.
    assertThat(assertTimeoutPreemptively(QUICK, () -> list.list())).containsExactly("a");
    assertTimeoutPreemptively(QUICK, () -> list.change(l -> l.add("b")));
    assertThat(assertTimeoutPreemptively(QUICK, () -> list.list())).containsExactly("a", "b");

    docs.open(Call.VERSION);
    assertThat(checking.get(5, TimeUnit.SECONDS)).isNotNull();
    assertThat(list.list()).containsExactly("a", "b");
  }

  @Test
  void aListIsReadWhileAChangeWaitsForTheDatabase() throws Exception {
    SharedJsonList<String> list = list(Duration.ZERO);
    docs.close(Call.UPDATE);
    CompletableFuture<Void> changing = CompletableFuture.runAsync(() -> {
      try {
        list.change(l -> l.add("b"));
      } catch (java.io.IOException e) {
        throw new IllegalStateException(e);
      }
    });
    docs.awaitStalled(Call.UPDATE);
    assertThat(assertTimeoutPreemptively(QUICK, () -> list.list())).containsExactly("a");
    docs.open(Call.UPDATE);
    changing.get(5, TimeUnit.SECONDS);
    assertThat(list.list()).containsExactly("a", "b");
  }

  @Test
  void aSlowCheckDoesNotUndoAChangeMadeMeanwhile() throws Exception {
    SharedJsonList<String> list = list(Duration.ZERO);
    // Another replica adds "x"; a reader's check reads that version, then its answer is slow.
    docs.write("list", "[\"a\",\"x\"]", 2);
    docs.close(Call.GET);
    CompletableFuture<List<String>> checking = CompletableFuture.supplyAsync(list::list);
    docs.awaitStalled(Call.GET);
    list.change(l -> l.add("b"));
    docs.open(Call.GET);
    checking.get(5, TimeUnit.SECONDS);
    assertThat(list.list()).containsExactly("a", "x", "b");
  }

  @Test
  void readersCheckTheDatabaseAtMostOnceARefreshInterval() throws Exception {
    SharedJsonList<String> list = list(Duration.ofHours(1));
    int before = docs.versions.get();
    for (int i = 0; i < 1000; i++) list.list();
    assertThat(docs.versions.get()).isEqualTo(before);

    // With no interval every read checks, and another replica's change is seen at once.
    SharedJsonList<String> eager = list(Duration.ZERO);
    docs.write("list", "[\"a\",\"x\"]", 2);
    assertThat(eager.list()).containsExactly("a", "x");
  }

  @Test
  void aListRemovedAndWrittenAgainIsReadAgain() throws Exception {
    SharedJsonList<String> list = list(Duration.ZERO);
    list.change(l -> l.add("b"));
    list.change(l -> l.add("c"));
    // Removed and created again (its version starts over, below the one in hand).
    docs.write("list", "[\"z\"]", 1);
    assertThat(list.list()).containsExactly("z");
  }

  private ConfigStore config(Duration refresh) {
    docs = new GatedDocuments(refresh);
    docs.write("portal-config", grants("g1"), 1);
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    DatabaseProperties database = new DatabaseProperties();
    database.setConfigRefresh(refresh);
    return new ConfigStore(MAPPER, props, docs.cluster(), database);
  }

  private static String grants(String... ids) {
    StringBuilder json = new StringBuilder("{\"version\":2,\"forms\":[],\"definitions\":[],\"grants\":[");
    for (int i = 0; i < ids.length; i++) {
      if (i > 0) json.append(',');
      json.append("{\"id\":\"").append(ids[i]).append("\",\"definitionId\":\"d\",\"subjectType\":\"user\",\"subject\":\"alice\",\"access\":\"read\"}");
    }
    return json.append("]}").toString();
  }

  private static List<String> grantIds(ConfigStore store) {
    return store.snapshot().grants.stream().map(g -> g.id()).toList();
  }

  @Test
  void theConfigurationIsReadWhileACheckOrAChangeWaitsForTheDatabase() throws Exception {
    ConfigStore store = config(Duration.ZERO);
    docs.close(Call.VERSION);
    CompletableFuture<List<String>> checking = CompletableFuture.supplyAsync(() -> grantIds(store));
    docs.awaitStalled(Call.VERSION);
    assertThat(assertTimeoutPreemptively(QUICK, () -> grantIds(store))).containsExactly("g1");
    docs.open(Call.VERSION);
    checking.get(5, TimeUnit.SECONDS);

    docs.close(Call.UPDATE);
    CompletableFuture<Void> changing = CompletableFuture.runAsync(() -> store.update(d -> d.grants.removeIf(g -> g.id().equals("g1"))));
    docs.awaitStalled(Call.UPDATE);
    assertThat(assertTimeoutPreemptively(QUICK, () -> grantIds(store))).containsExactly("g1");
    docs.open(Call.UPDATE);
    changing.get(5, TimeUnit.SECONDS);
    assertThat(grantIds(store)).isEmpty();
  }

  @Test
  void aSlowConfigurationCheckDoesNotUndoAChangeMadeMeanwhile() throws Exception {
    ConfigStore store = config(Duration.ZERO);
    docs.write("portal-config", grants("g1", "g2"), 2);
    docs.close(Call.GET);
    CompletableFuture<List<String>> checking = CompletableFuture.supplyAsync(() -> grantIds(store));
    docs.awaitStalled(Call.GET);
    store.update(d -> d.grants.removeIf(g -> g.id().equals("g1")));
    docs.open(Call.GET);
    checking.get(5, TimeUnit.SECONDS);
    assertThat(grantIds(store)).containsExactly("g2");
  }

  @Test
  void aConfigurationRemovedAndWrittenAgainIsReadAgain() {
    ConfigStore store = config(Duration.ZERO);
    store.update(d -> d.grants.removeIf(g -> true));
    store.update(d -> d.grants.addAll(MAPPER.readValue(grants("g2"), com.winllc.dsp.store.StoreData.class).grants));
    docs.write("portal-config", grants("g9"), 1);
    assertThat(grantIds(store)).containsExactly("g9");
  }

  @Test
  void theConfigurationIsCheckedAtMostOnceARefreshInterval() {
    ConfigStore store = config(Duration.ofHours(1));
    int before = docs.versions.get();
    for (int i = 0; i < 1000; i++) store.snapshot();
    assertThat(docs.versions.get()).isEqualTo(before);
  }
}
