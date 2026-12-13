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
    boolean existedBefore = Files.exists(workingCopyData);
    try (ConfigurableApplicationContext ctx = A11yDemoServer.start("--server.port=0")) {
      Path dataDir = Path.of(ctx.getBean(PortalProperties.class).getDataDir()).toAbsolutePath().normalize();
      assertThat(dataDir).isNotEqualTo(workingCopyData.normalize());
      assertThat(dataDir.toString()).startsWith(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().toString());
      // The demo configuration was written there.
      try (var files = Files.list(dataDir)) {
        assertThat(files.toList()).isNotEmpty();
      }
    }
    if (!existedBefore) assertThat(workingCopyData).doesNotExist();
  }

  @Test
  void aDataDirectoryNamedOnTheCommandLineIsKept() throws Exception {
    String[] args = A11yDemoServer.withDataDir("--server.port=0", "--portal.data-dir=/somewhere");
    assertThat(args).containsExactly("--server.port=0", "--portal.data-dir=/somewhere");
  }
}
