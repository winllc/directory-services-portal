package com.winllc.dsp.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.winllc.dsp.TestDirs;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.config.PortalProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * ANA-05: with the shared database, a stored analysis result is downloaded when it changed, not
 * with each page of findings or poll; and saving one doesn't download the one it replaces.
 */
@SharedDatabaseTest
class SharedAnalysisResultStoreTest {
  HikariDataSource ds;
  final AtomicInteger contentReads = new AtomicInteger();

  @BeforeEach
  void database() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    Flyway.configure().dataSource(ds).load().migrate();
  }

  @AfterEach
  void close() {
    ds.close();
  }

  /** A replica's store, on its own connection pool user, counting the documents' contents it reads. */
  AnalysisResultStore replica() throws Exception {
    JdbcTemplate jdbc = new JdbcTemplate(ds) {
      @Override
      public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
        if (sql.contains("SELECT content")) contentReads.incrementAndGet();
        return super.query(sql, rowMapper, args);
      }
    };
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    Cluster cluster = new Cluster(provider(JdbcTemplate.class, jdbc), provider(TransactionTemplate.class, tx),
        provider(SharedDocuments.class, new SharedDocuments(jdbc, tx)), provider(net.javacrumbs.shedlock.core.LockProvider.class, null));
    PortalProperties props = new PortalProperties();
    props.setDataDir(TestDirs.dir("dsp-results").toString());
    return new AnalysisResultStore(JsonMapper.builder().build(), props, cluster);
  }

  static <T> ObjectProvider<T> provider(Class<T> type, T value) {
    StaticListableBeanFactory f = new StaticListableBeanFactory();
    if (value != null) f.addBean(type.getSimpleName(), value);
    return f.getBeanProvider(type);
  }

  @Test
  void aResultIsDownloadedWhenItChangedNotWithEachRead() throws Exception {
    AnalysisResultStore a = replica();
    AnalysisResultStore b = replica();
    a.save("an-1", new AnalysisResultStore.Stored("2026-12-01T00:00:00Z", "alice", null));
    // Saving doesn't read the result it replaces.
    a.save("an-1", new AnalysisResultStore.Stored("2026-12-01T00:00:01Z", "alice", null));
    assertThat(contentReads.get()).isZero();

    assertThat(a.load("an-1").analysisUpdatedAt()).isEqualTo("2026-12-01T00:00:01Z");
    assertThat(contentReads.get()).isEqualTo(1);
    // Pages of findings, polls: the version is asked for, the result is not downloaded again.
    for (int i = 0; i < 5; i++) assertThat(a.load("an-1").ranBy()).isEqualTo("alice");
    assertThat(contentReads.get()).isEqualTo(1);

    // Run again on another replica: downloaded once more here, then kept.
    b.save("an-1", new AnalysisResultStore.Stored("2026-12-02T00:00:00Z", "bob", null));
    assertThat(a.load("an-1").ranBy()).isEqualTo("bob");
    assertThat(a.load("an-1").ranBy()).isEqualTo("bob");
    assertThat(contentReads.get()).isEqualTo(2);

    // Deleted on the other replica: gone here too.
    b.delete("an-1");
    assertThat(a.load("an-1")).isNull();
  }

  /** P2-CLU-07: a result saved after its analysis was deleted came back as a document nothing lists or removes. */
  @Test
  void documentsWhoseAnalysisIsGoneAreRemovedAndTheOthersKept() throws Exception {
    AnalysisResultStore a = replica();
    for (String id : List.of("an-kept", "an-gone", "an-new")) {
      a.save(id, new AnalysisResultStore.Stored("2026-12-01T00:00:00Z", "alice", null));
    }
    JdbcTemplate jdbc = new JdbcTemplate(ds);
    jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES ('other/an-gone', 1, '{}')");
    jdbc.update("UPDATE dsp_document SET updated_at = now() - interval '3 hours' WHERE name <> 'analysis-result/an-new'");

    assertThat(a.removeOrphans(() -> java.util.Set.of("an-kept"))).isEqualTo(1);
    assertThat(jdbc.queryForList("SELECT name FROM dsp_document WHERE name LIKE '%an-%' ORDER BY name", String.class))
        .containsExactly("analysis-result/an-kept", "analysis-result/an-new", "other/an-gone");
    assertThat(a.load("an-gone")).isNull();
    assertThat(a.load("an-kept").ranBy()).isEqualTo("alice");
  }
}
