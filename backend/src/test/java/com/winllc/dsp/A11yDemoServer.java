package com.winllc.dsp;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The portal as the accessibility checks (web/e2e, CI job "accessibility") see it: the embedded
 * demo directories (two, so the directory picker and selects are checked) and configuration, with a full license signed by the published ENS TEST key (as
 * the tests use; a production build never trusts it). Test code only, never packaged:
 *
 * <pre>./mvnw spring-boot:test-run -Dspring-boot.run.main-class=com.winllc.dsp.A11yDemoServer</pre>
 */
public final class A11yDemoServer {
  private A11yDemoServer() {}

  public static void main(String[] args) throws IOException {
    start(args);
  }

  /** Starts the demo portal; the context is returned for the test that checks where it writes. */
  static ConfigurableApplicationContext start(String... args) throws IOException {
    TestLicensing.use(TestLicenses.full());
    SpringApplication app = new SpringApplication(PortalApplication.class, TestLicensing.Config.class);
    app.setDefaultProperties(Map.of(
        "portal.directory-mode", "memory",
        "portal.seed-demo-config", "true",
        "portal.demo-mode", "true",
        // Two demo directories, so the checks see the directory picker and selects too.
        "portal.demo-directories", "2",
        "server.port", System.getProperty("server.port", "3001")));
    return app.run(withDataDir(args));
  }

  /**
   * The arguments, with a fresh temporary data directory unless DATA_DIR or the argument names one
   * (INF-06). It can't be a default property: those rank below application.yml, whose
   * {@code ${DATA_DIR:./data}} then put the demo's configuration, audit and license files in
   * {@code backend/data} of the working copy. A command-line argument ranks above it.
   */
  static String[] withDataDir(String... args) throws IOException {
    boolean named = System.getenv("DATA_DIR") != null || System.getProperty("DATA_DIR") != null
        || Arrays.stream(args).anyMatch(a -> a.startsWith("--portal.data-dir=") || a.startsWith("--portal.dataDir="));
    if (named) return args;
    String[] out = Arrays.copyOf(args, args.length + 1);
    out[args.length] = "--portal.data-dir=" + Files.createTempDirectory("dsp-a11y");
    return out;
  }
}
