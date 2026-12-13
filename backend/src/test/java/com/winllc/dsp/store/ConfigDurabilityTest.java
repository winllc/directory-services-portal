package com.winllc.dsp.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.DatabaseProperties;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.FormDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * The configuration file after a crash (ENT-12): each save keeps the configuration it replaces as
 * {@code portal-config.json.bak}, and a file left empty or partly written is replaced by that
 * backup at the next start instead of keeping the portal from starting.
 */
class ConfigDurabilityTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  @TempDir Path dir;

  private ConfigStore open() {
    PortalProperties props = new PortalProperties();
    props.setDataDir(dir.toString());
    return new ConfigStore(MAPPER, props, Cluster.standalone(), new DatabaseProperties());
  }

  private static FormDefinition form(String id) {
    return MAPPER.readValue("{\"id\":\"" + id + "\",\"name\":\"" + id + "\",\"objectClasses\":[\"inetOrgPerson\"],"
        + "\"rdnAttribute\":\"uid\",\"fields\":[]}", FormDefinition.class);
  }

  private Path file() {
    return dir.resolve("portal-config.json");
  }

  /** Two saves: the file holds forms a and b, its backup form a only. */
  private void saveTwice() {
    ConfigStore store = open();
    store.update(d -> d.forms.add(form("form-a")));
    store.update(d -> d.forms.add(form("form-b")));
  }

  @Test
  void eachSaveKeepsTheConfigurationItReplaces() throws Exception {
    saveTwice();
    assertThat(open().snapshot().forms).extracting(FormDefinition::id).containsExactly("form-a", "form-b");
    StoreData backup = MAPPER.readValue(dir.resolve("portal-config.json.bak").toFile(), StoreData.class);
    assertThat(backup.forms).extracting(FormDefinition::id).containsExactly("form-a");
    try (var files = Files.list(dir)) {
      assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));
    }
  }

  @Test
  void aFileACrashLeftEmptyIsReplacedByTheBackup() throws Exception {
    saveTwice();
    Files.write(file(), new byte[0]); // what a crash between the rename and the data reaching the disk left

    ConfigStore store = open();
    assertThat(store.snapshot().forms).extracting(FormDefinition::id).containsExactly("form-a");
    // The empty file is kept aside, and the file is whole again for the next start.
    assertThat(dir.resolve("portal-config.json.unreadable")).exists().isEmptyFile();
    assertThat(open().snapshot().forms).extracting(FormDefinition::id).containsExactly("form-a");
    // The next save works as usual.
    store.update(d -> d.forms.add(form("form-c")));
    assertThat(open().snapshot().forms).extracting(FormDefinition::id).containsExactly("form-a", "form-c");
  }

  @Test
  void aPartlyWrittenFileIsReplacedByTheBackup() throws Exception {
    saveTwice();
    String whole = Files.readString(file());
    Files.writeString(file(), whole.substring(0, whole.length() / 2));

    assertThat(open().snapshot().forms).extracting(FormDefinition::id).containsExactly("form-a");
  }

  @Test
  void withoutABackupAnUnreadableFileStillStopsTheStart() throws Exception {
    Files.writeString(file(), "{\"version\": 2, \"forms\": [");
    assertThatThrownBy(this::open).isInstanceOf(IllegalStateException.class).hasMessageContaining("Could not read");
  }

  @Test
  void whenTheBackupIsUnreadableTooTheStartStopsNamingBoth() throws Exception {
    saveTwice();
    Files.write(file(), new byte[0]);
    Files.writeString(dir.resolve("portal-config.json.bak"), "not json");
    assertThatThrownBy(this::open).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("portal-config.json").hasMessageContaining("portal-config.json.bak");
  }
}
