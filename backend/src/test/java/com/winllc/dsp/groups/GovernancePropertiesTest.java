package com.winllc.dsp.groups;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** GRP-20: the console's address must be https, and a token file isn't read on every call. */
class GovernancePropertiesTest {
  @TempDir
  Path dir;

  static GovernanceProperties at(String url, boolean allowHttp) {
    GovernanceProperties p = new GovernanceProperties();
    p.setUrl(url);
    p.setAllowHttp(allowHttp);
    return p;
  }

  @Test
  void aSystemServingSeveralDirectoriesIsNamed() {
    GovernanceProperties p = at("https://syncd.example.com", false);
    p.setToken("t");
    p.setSystems("dir-a=sys-1;dir-b=sys-2");
    assertThat(p.sharedSystems(java.util.List.of("dir-a", "dir-b", "dir-c"))).isEmpty();
    p.setSystems("dir-a=sys-1;*=sys-2");
    assertThat(p.sharedSystems(java.util.List.of("dir-a", "dir-b", "dir-c"))).isEqualTo(java.util.Map.of("sys-2", java.util.List.of("dir-b", "dir-c")));
    // One directory: nothing to confuse.
    assertThat(p.sharedSystems(java.util.List.of("dir-b"))).isEmpty();
  }

  @Test
  void theConsoleMustBeHttpsExceptOnLoopbackOrWhenAllowed() {
    assertThat(at("https://syncd.example.com", false).problems()).isEmpty();
    assertThat(at("https://syncd.example.com/", false).secureTransport()).isTrue();
    assertThat(at("", false).problems()).isEmpty();
    assertThat(at(null, false).problems()).isEmpty();
    for (String local : new String[] {"http://localhost:8080", "http://127.0.0.1:9", "http://127.9.8.7", "http://[::1]:8080"}) {
      assertThat(at(local, false).problems()).as(local).isEmpty();
      assertThat(at(local, false).secureTransport()).as(local).isTrue();
      assertThat(at(local, false).plainHttpAllowed()).as(local).isFalse();
    }
    GovernanceProperties plain = at("http://syncd.example.com", false);
    assertThat(plain.secureTransport()).isFalse();
    assertThat(plain.problems()).singleElement().asString().contains("GOVERNANCE_ALLOW_HTTP");
    // http to another host only when explicitly allowed; then warned about.
    GovernanceProperties allowed = at("http://syncd.governance.svc:8080", true);
    assertThat(allowed.problems()).isEmpty();
    assertThat(allowed.secureTransport()).isTrue();
    assertThat(allowed.plainHttpAllowed()).isTrue();
    // Not an http(s) address at all: refused even when http is allowed.
    for (String bad : new String[] {"ftp://syncd.example.com", "syncd.example.com", "https:///no-host", "http://exa mple.com"}) {
      assertThat(at(bad, true).problems()).as(bad).isNotEmpty();
    }
    // Names that only look local are not loopback.
    assertThat(at("http://localhost.example.com", false).problems()).isNotEmpty();
    assertThat(at("http://127.0.0.1.nip.io", false).problems()).isNotEmpty();
  }

  @Test
  void startupIsRefusedForAnHttpConsole() {
    assertThatThrownBy(() -> com.winllc.dsp.config.StartupChecksAccess.checkGovernance(at("http://syncd.example.com", false)))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refusing to start").hasMessageContaining("https");
    com.winllc.dsp.config.StartupChecksAccess.checkGovernance(at("https://syncd.example.com", false));
    com.winllc.dsp.config.StartupChecksAccess.checkGovernance(at("http://syncd.governance.svc", true));
    com.winllc.dsp.config.StartupChecksAccess.checkGovernance(at("", false));
  }

  @Test
  void aTokenFileIsReadAgainOnlyWhenItChanges() throws Exception {
    Path file = dir.resolve("token");
    Files.writeString(file, "sdt_aaaa\n", StandardCharsets.UTF_8);
    FileTime first = FileTime.from(Instant.parse("2026-12-01T10:00:00Z"));
    Files.setLastModifiedTime(file, first);
    GovernanceProperties p = new GovernanceProperties();
    p.setTokenFile(file.toString());
    assertThat(p.token()).isEqualTo("sdt_aaaa");
    // Same size and modification time: the token read before is used, the file is not read again.
    Files.writeString(file, "sdt_bbbb\n", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(file, first);
    assertThat(p.token()).isEqualTo("sdt_aaaa");
    // Changed (a rotated Secret): read again.
    Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-12-01T11:00:00Z")));
    assertThat(p.token()).isEqualTo("sdt_bbbb");
    Files.writeString(file, "sdt_cccccccc\nsecond line\n", StandardCharsets.UTF_8);
    assertThat(p.token()).isEqualTo("sdt_cccccccc");
    // Replaced by another file (a symlink swap, as a mounted Secret does), with the same time and size.
    Path other = dir.resolve("token2");
    Files.writeString(other, "sdt_dddddddd\nsecond line\n", StandardCharsets.UTF_8);
    Files.setLastModifiedTime(other, Files.getLastModifiedTime(file));
    Files.move(other, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    assertThat(p.token()).isEqualTo("sdt_dddddddd");
    // Gone (a Secret is briefly absent while it is replaced): the token read before stays in use (P2-GRP-14).
    Files.delete(file);
    assertThat(p.token()).isEqualTo("sdt_dddddddd");
    assertThat(p.configured()).isTrue();
    // Back with another token: read again.
    Files.writeString(file, "sdt_eeee\n", StandardCharsets.UTF_8);
    assertThat(p.token()).isEqualTo("sdt_eeee");
    // GOVERNANCE_TOKEN wins over the file.
    p.setToken(" sdt_inline ");
    assertThat(p.token()).isEqualTo("sdt_inline");
  }

  /** P2-GRP-14: which directories are governed does not depend on whether the token can be read. */
  @Test
  void anUnreadableTokenFileIsNotTheSameAsNoToken() throws Exception {
    GovernanceProperties p = new GovernanceProperties();
    p.setUrl("https://syncd.example.com");
    p.setSystems("hr=sys-hr");
    p.setTokenFile(dir.resolve("never-there").toString());
    assertThat(p.token()).isNull();
    assertThat(p.configured()).isTrue();
    assertThat(p.enabled()).isTrue();
    assertThat(p.systemFor("hr")).isEqualTo("sys-hr");
    assertThat(p.systemFor("sales")).isNull();

    // An empty file, or no token at all, is governance switched off, as before.
    Path empty = dir.resolve("empty");
    Files.writeString(empty, "\n", StandardCharsets.UTF_8);
    p.setTokenFile(empty.toString());
    assertThat(p.configured()).isFalse();
    assertThat(p.systemFor("hr")).isNull();
    p.setTokenFile(null);
    assertThat(p.enabled()).isFalse();
    assertThat(p.systemFor("hr")).isNull();
  }
}
