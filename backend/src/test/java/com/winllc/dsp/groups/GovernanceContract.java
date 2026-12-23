package com.winllc.dsp.groups;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The governance console's API as the portal's client is written against it: the exchanges under
 * {@code src/test/resources/governance/exchanges} (see the README beside them; they are written by
 * hand, not recorded). The contract test runs the client against them, and the stand-in consoles
 * of the other tests answer with their bodies.
 */
public final class GovernanceContract {
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private GovernanceContract() {}

  private static Path directory() {
    try {
      return Path.of(GovernanceContract.class.getResource("/governance/exchanges").toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Every exchange, by its file's name without ".json", in order. */
  public static List<String> names() {
    try (Stream<Path> files = Files.list(directory())) {
      return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json")).map(n -> n.substring(0, n.length() - 5)).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static JsonNode exchange(String name) {
    try {
      return MAPPER.readTree(Files.readString(directory().resolve(name + ".json")));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The body the console answers with in the exchange {@code name}, as it goes over the wire. */
  public static String answer(String name) {
    return MAPPER.writeValueAsString(exchange(name).get("response").get("body"));
  }
}
