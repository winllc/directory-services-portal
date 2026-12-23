package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Architecture risks A-2 and A-3: three defects of the second audit pass were one mistake made in
 * three places, a filter or a limit that read the request's path or the client's address in its own
 * way (P2-SEC-02, P2-SEC-03, P2-SEC-06). The reading is in one place each now, and this keeps new
 * code from going around it.
 */
class RequestRulesTest {
  private static final Path ROOT = Path.of("src/main/java/com/winllc");

  private static List<String> uses(Pattern call, Set<String> allowed) throws IOException {
    List<String> found = new ArrayList<>();
    try (Stream<Path> files = Files.walk(ROOT)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        if (allowed.contains(p.getFileName().toString())) continue;
        List<String> lines = Files.readAllLines(p);
        for (int i = 0; i < lines.size(); i++) {
          String line = lines.get(i).strip();
          if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) continue;
          if (call.matcher(line).find()) found.add(ROOT.relativize(p) + ":" + (i + 1) + ": " + line);
        }
      }
    }
    return found;
  }

  /** The client's address: {@link RequestClient}. The two filters that establish it read the peer's. */
  @Test
  void theClientsAddressIsReadInOnePlace() throws IOException {
    assertThat(uses(Pattern.compile("\\.getRemoteAddr\\(|\\.getRemoteHost\\(|getHeader\\(\"(?i:x-forwarded-for|x-real-ip|forwarded)\"\\)"),
        Set.of("RequestClient.java", "TrustedForwardedHeaderFilter.java", "ClientCertificateExtractor.java")))
        .as("use RequestClient.address(request), or RequestClient.limitKey(request) to count by client").isEmpty();
  }

  /** The request's path: {@link ApiPaths}, which decides by the decoded path the authorization rules match. */
  @Test
  void theRequestsPathIsReadInOnePlace() throws IOException {
    assertThat(uses(Pattern.compile("\\.getRequestURI\\(|\\.getRequestURL\\(|\\.getServletPath\\(|\\.getPathInfo\\("), Set.of("ApiPaths.java")))
        .as("decide with ApiPaths.matcher(...) or ApiPaths.api(request); record with ApiPaths.asSent(request)").isEmpty();
  }

  /** A per-client limit: {@code SignInLimiter.admit}, which keys by the client's network and requires an audited refusal. */
  @Test
  void requestsAreCountedAgainstAClientInOnePlace() throws IOException {
    assertThat(uses(Pattern.compile("\\.acquireShared\\("), Set.of("SignInLimiter.java", "ApiRateLimiter.java")))
        .as("use SignInLimiter.admit(request, kind, perMinute, refused)").isEmpty();
  }
}
