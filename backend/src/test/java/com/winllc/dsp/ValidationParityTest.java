package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.FormField;
import com.winllc.dsp.service.FormValidator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The server's half of the validation parity check (FE-04, FE-12, ENT-22): every value in
 * {@code shared/fixtures/validation-parity.json} is judged by {@link FormValidator} as listed there.
 * {@code web/src/__tests__/validation-parity.test.ts} checks the browser's verdicts against the same
 * file, so the two agree on every value it lists.
 */
class ValidationParityTest {
  static final Path FIXTURE = Path.of("..", "shared", "fixtures", "validation-parity.json");

  static JsonNode fixture() throws Exception {
    return JsonMapper.builder().build().readTree(Files.readString(FIXTURE));
  }

  static FormField field(String format, String pattern) {
    return new FormField("f", "description", "Value", null, "text", false, false, false, false, format, pattern, null, null, null,
        null, null, null);
  }

  /** The values judged otherwise than the fixture says, as "value -> verdict". */
  static List<String> wrong(FormField field, JsonNode accept, JsonNode reject) {
    List<String> wrong = new ArrayList<>();
    for (JsonNode v : accept) {
      String error = FormValidator.validateField(field, List.of(v.asString()), null);
      if (error != null) wrong.add("accept " + printable(v.asString()) + " -> " + error);
    }
    for (JsonNode v : reject) {
      if (FormValidator.validateField(field, List.of(v.asString()), null) == null) wrong.add("reject " + printable(v.asString()) + " -> accepted");
    }
    return wrong;
  }

  static String printable(String s) {
    StringBuilder b = new StringBuilder("\"");
    s.codePoints().forEach(c -> b.append(c < 0x20 || c == 0x85 || c == 0xA0 || c == 0x2028 ? String.format(Locale.ROOT, "\\u%04X", c) : Character.toString(c)));
    return b.append('"').toString();
  }

  @Test
  void patternsAreJudgedAsTheFixtureSays() throws Exception {
    Map<String, List<String>> wrong = new java.util.LinkedHashMap<>();
    for (JsonNode c : fixture().get("patterns")) {
      List<String> w = wrong(field("plain", c.get("pattern").asString()), c.get("accept"), c.get("reject"));
      if (!w.isEmpty()) wrong.put(c.get("pattern").asString(), w);
    }
    assertThat(wrong).isEmpty();
  }

  /**
   * The patterns neither side runs: refused when a form is saved, and a stored one is not run (the
   * value is accepted and the pattern reported, StoredPatternNotices).
   */
  @Test
  void refusedPatternsAreRefused() throws Exception {
    List<String> accepted = new ArrayList<>();
    for (JsonNode c : fixture().get("refused")) {
      String p = c.get("pattern").asString();
      try {
        com.winllc.dsp.util.SafeRegex.compile(p, true, false);
        accepted.add(p);
      } catch (IllegalArgumentException expected) {
        // refused
      }
    }
    assertThat(accepted).isEmpty();
    assertThat(fixture().get("refused")).hasSizeGreaterThanOrEqualTo(8);
  }

  @Test
  void formatsAreJudgedAsTheFixtureSays() throws Exception {
    Map<String, List<String>> wrong = new java.util.LinkedHashMap<>();
    fixture().get("formats").properties().forEach(e -> {
      List<String> w = wrong(field(e.getKey(), null), e.getValue().get("accept"), e.getValue().get("reject"));
      if (!w.isEmpty()) wrong.put(e.getKey(), w);
    });
    assertThat(wrong).isEmpty();
  }

  @Test
  void theFixtureCoversEveryFormatAndBothKindsOfPattern() throws Exception {
    JsonNode f = fixture();
    List<String> formats = new ArrayList<>();
    f.get("formats").properties().forEach(e -> formats.add(e.getKey()));
    assertThat(formats).containsExactlyInAnyOrder("email", "phone", "number", "url", "dn", "date");
    List<String> kinds = new ArrayList<>();
    f.get("patterns").forEach(c -> kinds.add(c.get("browser").asString()));
    assertThat(kinds).contains("checks", "skips").allMatch(k -> k.equals("checks") || k.equals("skips"));
  }
}
