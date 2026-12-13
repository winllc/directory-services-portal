package com.winllc.dsp.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.store.StoreData;
import com.winllc.dsp.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * During a rolling upgrade, a replica still on the older release and one on the newer release
 * share the database. A change made on the older one keeps what only the newer one knows, and a
 * configuration the newer one stored in a format the older doesn't know is not written over
 * (CLU-02). Before, the older replica's first change dropped those fields for every replica.
 */
class MixedVersionWritesTest {
  /** As the portal's: unknown properties are skipped, not refused. */
  static final JsonMapper MAPPER = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  @TempDir Path dir;

  /** A configuration as a newer release would store it: fields this release doesn't know, at several levels. */
  static final String NEWER = """
      {"version":2,"theme":{"accent":"teal"},"customSchema":{"attributeTypes":[],"objectClasses":[]},
       "forms":[{"id":"f1","name":"People","objectClasses":["inetOrgPerson"],"rdnAttribute":"uid","layout":"two-columns",
                 "fields":[{"id":"cn","attribute":"cn","label":"Name","widget":"text","multiValued":false,"required":false,"readOnly":false,"selfEditable":false,"hint":"as on the badge"}]}],
       "definitions":[],"grants":[],"dashboards":[],"analyses":[]}
      """;

  private ConfigStore config(GatedDocuments docs) {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    DatabaseProperties database = new DatabaseProperties();
    database.setConfigRefresh(Duration.ZERO);
    return new ConfigStore(MAPPER, props, docs.cluster(), database);
  }

  @Test
  void anEditOnAnOlderReplicaKeepsTheNewerReleasesFields() {
    GatedDocuments docs = new GatedDocuments(Duration.ZERO);
    docs.write("portal-config", NEWER, 7);
    ConfigStore store = config(docs);

    store.update(d -> {
      var f = d.forms.getFirst();
      d.forms.set(0, new com.winllc.dsp.model.FormDefinition(f.id(), "Staff", f.description(), f.objectClasses(), f.rdnAttribute(),
          f.fields(), f.createdAt(), f.updatedAt()));
      return null;
    });

    SharedDocuments.Doc written = docs.get("portal-config");
    assertThat(written.version()).isEqualTo(8);
    JsonNode doc = MAPPER.readTree(written.content());
    assertThat(doc.at("/forms/0/name").asString()).isEqualTo("Staff");
    assertThat(doc.at("/theme/accent").asString()).isEqualTo("teal");
    assertThat(doc.at("/forms/0/layout").asString()).isEqualTo("two-columns");
    assertThat(doc.at("/forms/0/fields/0/hint").asString()).isEqualTo("as on the badge");
    assertThat(store.snapshot().forms.getFirst().name()).isEqualTo("Staff");
  }

  @Test
  void aConfigurationInANewerFormatIsReadButNotWrittenOver() {
    GatedDocuments docs = new GatedDocuments(Duration.ZERO);
    String newer = NEWER.replace("\"version\":2", "\"version\":" + (StoreData.CURRENT_VERSION + 1));
    docs.write("portal-config", newer, 3);
    ConfigStore store = config(docs);
    assertThat(store.snapshot().forms).hasSize(1);

    assertThatThrownBy(() -> store.update(d -> { d.forms.clear(); return null; }))
        .isInstanceOfSatisfying(ApiException.class, e -> {
          assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(e.code()).isEqualTo(ConfigStore.NEWER_CODE);
          assertThat(e.getMessage()).contains("newer release");
        });
    assertThat(docs.get("portal-config").content()).isEqualTo(newer);
    assertThat(docs.get("portal-config").version()).isEqualTo(3);
    assertThat(store.snapshot().forms).hasSize(1);
  }

  @Test
  void aConfigurationFileInANewerFormatIsNotWrittenOver() throws Exception {
    // After going back to an older release on one server: its file is read, not changed.
    Path file = dir.resolve("portal-config.json");
    String newer = NEWER.replace("\"version\":2", "\"version\":" + (StoreData.CURRENT_VERSION + 1));
    Files.writeString(file, newer);
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    ConfigStore store = new ConfigStore(MAPPER, props, Cluster.standalone(), new DatabaseProperties());
    assertThat(store.snapshot().forms).hasSize(1);
    assertThatThrownBy(() -> store.update(d -> { d.forms.clear(); return null; }))
        .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
    assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(newer);
  }

  record Hook(String id, String name, boolean enabled) {}

  @Test
  void aSharedListChangeKeepsTheNewerReleasesFields() throws Exception {
    GatedDocuments docs = new GatedDocuments(Duration.ZERO);
    docs.write("hooks", """
        [{"id":"h1","name":"CRM","enabled":true,"retryPolicy":{"attempts":9}},
         {"id":"h2","name":"HR","enabled":true,"retryPolicy":{"attempts":3}}]
        """, 4);
    SharedJsonList<Hook> hooks = new SharedJsonList<>("hooks", dir.resolve("hooks.json"), MAPPER, docs.cluster(),
        new TypeReference<List<Hook>>() {});

    // Disable h2, remove h1, add h3.
    hooks.change(l -> {
      l.replaceAll(h -> h.id().equals("h2") ? new Hook("h2", "HR", false) : h);
      l.removeIf(h -> h.id().equals("h1"));
      l.add(new Hook("h3", "Payroll", true));
    });

    JsonNode doc = MAPPER.readTree(docs.get("hooks").content());
    assertThat(doc).hasSize(2);
    assertThat(doc.at("/0/id").asString()).isEqualTo("h2");
    assertThat(doc.at("/0/enabled").asBoolean()).isFalse();
    assertThat(doc.at("/0/retryPolicy/attempts").asInt()).isEqualTo(3);
    assertThat(doc.at("/1/id").asString()).isEqualTo("h3");
    assertThat(doc.at("/1/retryPolicy").isMissingNode()).isTrue();
    assertThat(hooks.list()).extracting(Hook::id).containsExactly("h2", "h3");
  }
}
