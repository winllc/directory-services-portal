package com.winllc.dsp.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.SharedDatabaseSupport;
import com.winllc.dsp.SharedDatabaseTest;
import com.zaxxer.hikari.HikariDataSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The shared documents under two replicas writing the same one for the first time. */
@SharedDatabaseTest
class SharedDocumentsTest {
  HikariDataSource ds;
  SharedDocuments documents;
  ExecutorService pool;

  @BeforeEach
  void setUp() {
    ds = new HikariDataSource();
    ds.setJdbcUrl(SharedDatabaseSupport.newDatabase());
    ds.setUsername(SharedDatabaseSupport.username());
    ds.setPassword(SharedDatabaseSupport.password());
    ds.setMaximumPoolSize(4);
    Flyway.configure().dataSource(ds).load().migrate();
    documents = new SharedDocuments(new JdbcTemplate(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));
    pool = Executors.newFixedThreadPool(2);
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    ds.close();
  }

  /**
   * A first import on one replica (createIfAbsent) while another makes the document's first change
   * (update): the import waits for the change and finds its document. It took no lock before, so
   * it could create the document between the change's read and its insert, and the change failed
   * once with a duplicate key (P2-CLU-09).
   */
  @Test
  void aFirstImportWaitsForAFirstChangeOfTheSameDocument() throws Exception {
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    Future<SharedDocuments.Doc> change = pool.submit(() -> documents.update("first-doc", current -> {
      reading.countDown();
      try {
        go.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return "changed";
    }));
    assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
    Future<SharedDocuments.Doc> imported = pool.submit(() -> documents.createIfAbsent("first-doc", "imported"));
    // Give the import time to run ahead of the change, if it can.
    Thread.sleep(300);
    go.countDown();

    assertThat(change.get(10, TimeUnit.SECONDS).content()).isEqualTo("changed");
    assertThat(imported.get(10, TimeUnit.SECONDS).content()).isEqualTo("changed");
    assertThat(documents.get("first-doc").content()).isEqualTo("changed");
    assertThat(documents.get("first-doc").version()).isEqualTo(1);

    // And as before: it creates what does not exist, and leaves what does.
    assertThat(documents.createIfAbsent("second-doc", "one").content()).isEqualTo("one");
    assertThat(documents.createIfAbsent("second-doc", "two").content()).isEqualTo("one");
  }
}
