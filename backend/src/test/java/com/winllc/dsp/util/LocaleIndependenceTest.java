package com.winllc.dsp.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.AccessLevel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The server's default language must not change what the portal does (ENT-15): under Turkish, for
 * example, {@code "write".toUpperCase()} is {@code "WRİTE"} and {@code "objectGUID".toLowerCase()} is
 * {@code "objectguıd"}. The whole suite also runs under Turkish in CI-like checks with
 * {@code -DargLine="-Duser.language=tr -Duser.country=TR"}.
 */
public class LocaleIndependenceTest {
  public static final Locale TURKISH = Locale.forLanguageTag("tr-TR");

  public interface Body {
    void run() throws Exception;
  }

  public static void underTurkish(Body body) throws Exception {
    Locale before = Locale.getDefault();
    Locale.setDefault(TURKISH);
    try {
      body.run();
    } finally {
      Locale.setDefault(before);
    }
  }

  @Test
  void accessLevelsReadAndWriteTheSameUnderTurkish() throws Exception {
    underTurkish(() -> {
      assertThat(AccessLevel.parse("write")).isEqualTo(AccessLevel.WRITE);
      assertThat(AccessLevel.parse("Read")).isEqualTo(AccessLevel.READ);
      assertThat(AccessLevel.WRITE.json()).isEqualTo("write");
    });
  }

  /** Calls whose result depends on the default locale, unless they're given one. */
  static final Pattern UNSAFE = Pattern.compile(
      "\\.to(Lower|Upper)Case\\(\\)|::to(Lower|Upper)Case\\b|String\\.format\\(\"|\\.formatted\\(|DateTimeFormatter\\.ofPattern\\(\"[^\"]*\"\\)");

  @Test
  void noCodeUsesTheDefaultLocale() throws IOException {
    List<String> found = new ArrayList<>();
    Path root = Path.of("src/main/java/com/winllc");
    try (Stream<Path> files = Files.walk(root)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(p);
        for (int i = 0; i < lines.size(); i++) {
          Matcher m = UNSAFE.matcher(lines.get(i));
          if (m.find()) found.add(root.relativize(p) + ":" + (i + 1) + ": " + lines.get(i).strip());
        }
      }
    }
    assertThat(found).as("give these Locale.ROOT").isEmpty();
  }
}
