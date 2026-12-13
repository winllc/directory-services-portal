package com.winllc.dsp.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A replica on an older release rewrites a shared document whole; the fields only a newer release
 * knows are put back, where the change left their place (CLU-02).
 */
class UnknownFieldsTest {
  /** As the portal's: unknown properties are skipped, not refused. */
  static final JsonMapper MAPPER = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Field(String id, String label, String help) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Form(String id, String name, List<Field> fields) {}

  static class Doc {
    public int version = 2;
    public List<Form> forms = new ArrayList<>();
  }

  record Renamed(String id, @JsonAlias("title") String name) {}

  record Grant(String definitionId, String member, String until) {}

  static final JavaType DOC = MAPPER.constructType(Doc.class);

  /** What an older replica writes after reading {@code stored} and changing it, with the fields kept. */
  private static String change(String stored, UnaryOperator<Doc> change) {
    Doc read = MAPPER.readValue(stored, Doc.class);
    return UnknownFields.keep(MAPPER, DOC, stored, MAPPER.writeValueAsString(change.apply(read)));
  }

  private static JsonNode tree(String json) {
    return MAPPER.readTree(json);
  }

  static final String STORED = """
      {"version":2,"theme":{"accent":"teal"},
       "forms":[
         {"id":"f1","name":"People","layout":"two-columns",
          "fields":[{"id":"a","label":"Name","hint":"as on the badge"},{"id":"b","label":"Mail","mask":"email"}]},
         {"id":"f2","name":"Groups","layout":"one-column","fields":[]}]}
      """;

  @Test
  void aChangeKeepsWhatOnlyTheNewerReleaseKnows() {
    // The older release renames form f1 and edits field b's label.
    String written = change(STORED, d -> {
      Form f = d.forms.get(0);
      d.forms.set(0, new Form(f.id(), "Staff", List.of(f.fields().get(0), new Field("b", "E-mail", null))));
      return d;
    });
    JsonNode doc = tree(written);
    assertThat(doc.at("/theme/accent").asString()).isEqualTo("teal");
    assertThat(doc.at("/forms/0/name").asString()).isEqualTo("Staff");
    assertThat(doc.at("/forms/0/layout").asString()).isEqualTo("two-columns");
    assertThat(doc.at("/forms/0/fields/0/hint").asString()).isEqualTo("as on the badge");
    assertThat(doc.at("/forms/0/fields/1/label").asString()).isEqualTo("E-mail");
    assertThat(doc.at("/forms/0/fields/1/mask").asString()).isEqualTo("email");
    assertThat(doc.at("/forms/1/layout").asString()).isEqualTo("one-column");
  }

  @Test
  void elementsAreMatchedByKeyNotByPosition() {
    // Form f1 removed, a new one put first: f2 keeps its own field, the new one gets none.
    String written = change(STORED, d -> {
      d.forms.removeIf(f -> f.id().equals("f1"));
      d.forms.add(0, new Form("f3", "Devices", List.of()));
      return d;
    });
    JsonNode doc = tree(written);
    assertThat(doc.get("forms")).hasSize(2);
    assertThat(doc.at("/forms/0/id").asString()).isEqualTo("f3");
    assertThat(doc.at("/forms/0/layout").isMissingNode()).isTrue();
    assertThat(doc.at("/forms/1/id").asString()).isEqualTo("f2");
    assertThat(doc.at("/forms/1/layout").asString()).isEqualTo("one-column");
    // Nothing of the removed form comes back.
    assertThat(written).doesNotContain("two-columns", "as on the badge", "f1");
  }

  @Test
  void aKnownFieldTheChangeClearedStaysCleared() {
    String stored = """
        {"version":2,"forms":[{"id":"f1","name":"People","fields":[{"id":"a","label":"Name","help":"Full name"}]}]}
        """;
    String written = change(stored, d -> {
      d.forms.set(0, new Form("f1", "People", List.of(new Field("a", "Name", null))));
      return d;
    });
    assertThat(tree(written).at("/forms/0/fields/0/help").isMissingNode()).isTrue();
  }

  @Test
  void aChangeThatChangesNothingWritesTheStoredDocument() {
    // So the store sees no change and writes nothing (its version is not raised).
    assertThat(change(STORED, d -> d)).isSameAs(STORED);
  }

  @Test
  void aFieldReadUnderAnOlderNameIsNotCopiedBack() {
    // "title" is read as "name": put back after an edit of the name, it would override it when read.
    JavaType type = MAPPER.getTypeFactory().constructType(new TypeReference<List<Renamed>>() {});
    String stored = "[{\"id\":\"r1\",\"title\":\"Old\",\"color\":\"red\"}]";
    String next = MAPPER.writeValueAsString(List.of(new Renamed("r1", "New")));
    String written = UnknownFields.keep(MAPPER, type, stored, next);
    assertThat(tree(written).at("/0/title").isMissingNode()).isTrue();
    assertThat(tree(written).at("/0/color").asString()).isEqualTo("red");
    assertThat(MAPPER.readValue(written, new TypeReference<List<Renamed>>() {}).getFirst().name()).isEqualTo("New");
  }

  @Test
  void elementsWithoutAUniqueKeyAreNotGuessed() {
    JavaType type = MAPPER.getTypeFactory().constructType(new TypeReference<List<Form>>() {});
    String stored = "[{\"id\":\"x\",\"name\":\"A\",\"extra\":1},{\"id\":\"x\",\"name\":\"B\",\"extra\":2}]";
    String next = MAPPER.writeValueAsString(List.of(new Form("x", "A", null), new Form("x", "B2", null)));
    assertThat(UnknownFields.keep(MAPPER, type, stored, next)).doesNotContain("extra");
  }

  @Test
  void elementsCanBeMatchedOnSeveralFields() {
    JavaType type = MAPPER.getTypeFactory().constructType(new TypeReference<List<Grant>>() {});
    String stored = "[{\"definitionId\":\"d\",\"member\":\"alice\",\"until\":\"2027-01-01\",\"reason\":\"project\"},"
        + "{\"definitionId\":\"d\",\"member\":\"bob\",\"until\":\"2027-01-01\",\"reason\":\"audit\"}]";
    String next = MAPPER.writeValueAsString(List.of(new Grant("d", "bob", "2027-06-30"), new Grant("d", "alice", "2027-01-01")));
    String written = UnknownFields.keep(MAPPER, type, List.of(List.of("definitionId", "member")), stored, next);
    assertThat(tree(written).at("/0/member").asString()).isEqualTo("bob");
    assertThat(tree(written).at("/0/until").asString()).isEqualTo("2027-06-30");
    assertThat(tree(written).at("/0/reason").asString()).isEqualTo("audit");
    assertThat(tree(written).at("/1/reason").asString()).isEqualTo("project");
  }

  @Test
  void aNewDocumentIsWrittenAsItIs() {
    String next = "{\"version\":2,\"forms\":[]}";
    assertThat(UnknownFields.keep(MAPPER, DOC, null, next)).isSameAs(next);
  }
}
