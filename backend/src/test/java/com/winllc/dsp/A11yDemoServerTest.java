package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.config.PortalProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * INF-06: the demo portal (the accessibility checks' server) writes into a temporary directory,
 * not into {@code backend/data} of the working copy.
 */
class A11yDemoServerTest {

  @Test
  void theDemoWritesIntoATemporaryDirectory() throws Exception {
    Path workingCopyData = Path.of("data").toAbsolutePath();
    Path demoData = null;
    java.util.List<String> before = listing(workingCopyData);
    try (ConfigurableApplicationContext ctx = A11yDemoServer.start("--server.port=0")) {
      Path dataDir = Path.of(ctx.getBean(PortalProperties.class).getDataDir()).toAbsolutePath().normalize();
      demoData = dataDir;
      assertThat(dataDir).isNotEqualTo(workingCopyData.normalize());
      assertThat(dataDir.toString()).startsWith(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().toString());
      // The demo configuration was written there.
      try (var files = Files.list(dataDir)) {
        assertThat(files.toList()).isNotEmpty();
      }
    }
    // Nothing was added to the working copy, also where an earlier start of the API left a data
    // directory there (then "it does not exist" could not be asked).
    assertThat(listing(workingCopyData)).isEqualTo(before);
    // The demo keeps its directory for as long as it runs; this test's start of it is over.
    if (demoData != null) TestDirs.delete(demoData);
  }

  /** Every file under {@code dir} with its size and time of last change; empty when there is none. */
  private static java.util.List<String> listing(Path dir) throws java.io.IOException {
    if (!Files.exists(dir)) return java.util.List.of();
    try (var files = Files.walk(dir)) {
      return files.filter(Files::isRegularFile).map(f -> {
        try {
          return dir.relativize(f) + " " + Files.size(f) + " " + Files.getLastModifiedTime(f).toMillis();
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }).sorted().toList();
    }
  }

  @Test
  void aDataDirectoryNamedOnTheCommandLineIsKept() throws Exception {
    String[] args = A11yDemoServer.withDataDir("--server.port=0", "--portal.data-dir=/somewhere");
    assertThat(args).containsExactly("--server.port=0", "--portal.data-dir=/somewhere");
  }
}
