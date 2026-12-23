package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedAddRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedAddResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedDeleteRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedDeleteResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyDNRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyDNResult;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedModifyResult;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.RDN;
import com.unboundid.ldap.sdk.ResultCode;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P2-ENT-01: a write whose answer is late, or whose connection drops, reaches the directory once.
 * The pool used to send it a second time and report the second's refusal ("already exists", "no
 * such entry", "changed by someone else") for a change that had been made.
 */
class LostAnswerTest {
  static final String BASE = "dc=example,dc=com";
  static final String PEOPLE = "ou=people," + BASE;
  static final int TIMEOUT_MS = 600;

  InMemoryDirectoryServer server;
  /** Write requests the server processed, by kind. */
  final AtomicInteger adds = new AtomicInteger();
  final AtomicInteger modifies = new AtomicInteger();
  final AtomicInteger deletes = new AtomicInteger();
  final AtomicInteger renames = new AtomicInteger();
  /** How long the answer to the next write is held back (the change itself is made at once); 0: not. */
  volatile long holdAnswerMillis;
  /** Close every connection after the next write was made, before it is answered. */
  volatile boolean dropAfterWrite;
  /** Refuse the next write with this result before it is made. */
  volatile ResultCode refuseWith;

  @BeforeEach
  void start() throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setSchema(null);
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
      @Override
      public void processAddRequest(InMemoryInterceptedAddRequest request) throws LDAPException {
        adds.incrementAndGet();
        refuse();
      }

      @Override
      public void processModifyRequest(InMemoryInterceptedModifyRequest request) throws LDAPException {
        modifies.incrementAndGet();
        refuse();
      }

      @Override
      public void processDeleteRequest(InMemoryInterceptedDeleteRequest request) throws LDAPException {
        deletes.incrementAndGet();
        refuse();
      }

      @Override
      public void processModifyDNRequest(InMemoryInterceptedModifyDNRequest request) throws LDAPException {
        renames.incrementAndGet();
        refuse();
      }

      @Override
      public void processAddResult(InMemoryInterceptedAddResult result) {
        late();
      }

      @Override
      public void processModifyResult(InMemoryInterceptedModifyResult result) {
        late();
      }

      @Override
      public void processDeleteResult(InMemoryInterceptedDeleteResult result) {
        late();
      }

      @Override
      public void processModifyDNResult(InMemoryInterceptedModifyDNResult result) {
        late();
      }
    });
    server = new InMemoryDirectoryServer(config);
    server.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    server.add("dn: " + PEOPLE, "objectClass: top", "objectClass: organizationalUnit", "ou: people");
    server.add("dn: cn=g," + PEOPLE, "objectClass: top", "objectClass: groupOfNames", "cn: g", "member: cn=x");
    server.add("dn: cn=p," + PEOPLE, "objectClass: top", "objectClass: person", "cn: p", "sn: old");
    server.startListening();
  }

  @AfterEach
  void stop() {
    server.shutDown(true);
  }

  void refuse() throws LDAPException {
    ResultCode code = refuseWith;
    if (code == null) return;
    refuseWith = null;
    throw new LDAPException(code, "refused by the test");
  }

  /** Holds back the answer once, or drops the connections once: the change is in the directory by now. */
  void late() {
    long hold = holdAnswerMillis;
    holdAnswerMillis = 0;
    if (hold > 0) {
      try {
        Thread.sleep(hold);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (dropAfterWrite) {
      dropAfterWrite = false;
      server.closeAllConnections(false);
    }
  }

  LdapDirectory directory() {
    return new LdapDirectory(new LdapDirectory.Settings("corp", List.of("ldap://127.0.0.1:" + server.getListenPort()), false, "cn=admin", "secret",
        false, true, TIMEOUT_MS, 4));
  }

  @Test
  void anAddWhoseAnswerIsLateIsMadeOnceAndReportedAsMade() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      d.add("cn=new," + PEOPLE, Map.of("objectClass", List.of("top", "person"), "cn", List.of("new"), "sn", List.of("New")));
      assertThat(adds.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=new," + PEOPLE)).isNotNull();
    }
  }

  @Test
  void aMemberAddedWithALateAnswerIsNotSentAgain() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      // A plain add of a value: sent twice, the second was refused with "value already exists".
      d.modify("cn=g," + PEOPLE, List.of(new Modification(ModificationType.ADD, "member", "cn=y")));
      assertThat(modifies.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=g," + PEOPLE).getAttributeValues("member")).containsExactlyInAnyOrder("cn=x", "cn=y");
    }
  }

  @Test
  void aGuardedSaveWithALateAnswerIsNotReportedAsSomeoneElsesChange() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      assertThat(d.supportsAssertions()).isTrue();
      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      // Sent twice, the second no longer matched (sn=old) and the save was reported as "changed by someone else … not saved".
      d.modifyValues("cn=p," + PEOPLE, List.of(new Modification(ModificationType.REPLACE, "sn", "new")), Filter.createEqualityFilter("sn", "old"));
      assertThat(modifies.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=p," + PEOPLE).getAttributeValue("sn")).isEqualTo("new");
    }
  }

  @Test
  void aDeleteAndARenameWithALateAnswerAreMadeOnceAndReportedAsMade() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      assertThat(d.rename("cn=p," + PEOPLE, new RDN("cn", "q"))).isEqualTo("cn=q," + PEOPLE);
      assertThat(renames.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=q," + PEOPLE)).isNotNull();
      assertThat(server.getEntry("cn=p," + PEOPLE)).isNull();

      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      d.delete("cn=q," + PEOPLE);
      assertThat(deletes.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=q," + PEOPLE)).isNull();
    }
  }

  @Test
  void aChangeMadeBeforeTheConnectionDroppedIsReportedAsMadeAndNotSentAgain() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      dropAfterWrite = true;
      d.modify("cn=g," + PEOPLE, List.of(new Modification(ModificationType.ADD, "member", "cn=z")));
      assertThat(modifies.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=g," + PEOPLE).getAttributeValues("member")).contains("cn=z");
    }
  }

  @Test
  void aWriteOnAConnectionTheServerClosedWhileIdleIsSentOnAnother() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      // The server (or a load balancer) closes idle connections without notice: nothing was sent, so it is sent again.
      server.closeAllConnections(false);
      d.add("cn=fresh," + PEOPLE, Map.of("objectClass", List.of("top", "person"), "cn", List.of("fresh"), "sn", List.of("Fresh")));
      assertThat(adds.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=fresh," + PEOPLE)).isNotNull();

      server.closeAllConnections(false);
      d.delete("cn=fresh," + PEOPLE);
      assertThat(deletes.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=fresh," + PEOPLE)).isNull();
    }
  }

  /**
   * Found in review: a rename to another spelling of the same name ("two  words" to "two words":
   * equal as names). Both names find the entry, renamed or not, so the look after a lost answer
   * said "made" for a rename that was never sent, and it was reported as done. (The test server
   * refuses a rename to an equal name, which directories in use accept: that refusal shows the
   * rename was sent.)
   */
  @Test
  void aRenameToAnotherSpellingThatWasNeverSentIsSentNotReportedAsMade() throws Exception {
    server.add("dn: cn=two  words," + PEOPLE, "objectClass: top", "objectClass: person", "cn: two  words", "sn: W");
    try (LdapDirectory d = directory()) {
      d.ping();
      // What the client sees of a connection found dead: nothing was done.
      refuseWith = ResultCode.SERVER_DOWN;
      // Before: returned the new name, with the entry as it was and nothing sent again.
      assertThatThrownBy(() -> d.rename("cn=two  words," + PEOPLE, new RDN("cn", "two words")))
          .isInstanceOfSatisfying(DirectoryException.class, e -> assertThat(e.unconfirmed()).isFalse())
          .hasMessageContaining("same as the current DN");
      assertThat(renames.get()).isEqualTo(2);

      // Already stored in the spelling asked for: that is "made", and nothing is sent again.
      refuseWith = ResultCode.SERVER_DOWN;
      assertThat(d.rename("cn=two  words," + PEOPLE, new RDN("cn", "two  words"))).isEqualTo("cn=two  words," + PEOPLE);
      assertThat(renames.get()).isEqualTo(3);
    }
  }

  @Test
  void aRefusalByTheDirectoryIsStillTheRefusal() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      assertThatThrownBy(() -> d.add("cn=p," + PEOPLE, Map.of("objectClass", List.of("top", "person"), "cn", List.of("p"), "sn", List.of("P"))))
          .isInstanceOfSatisfying(DirectoryException.class, e -> {
            assertThat(e.code()).isEqualTo(DirectoryException.Code.ALREADY_EXISTS);
            assertThat(e.unconfirmed()).isFalse();
          });
      assertThatThrownBy(() -> d.delete("cn=nobody," + PEOPLE))
          .isInstanceOfSatisfying(DirectoryException.class, e -> assertThat(e.code()).isEqualTo(DirectoryException.Code.NO_SUCH_OBJECT));
      refuseWith = ResultCode.INSUFFICIENT_ACCESS_RIGHTS;
      assertThatThrownBy(() -> d.modify("cn=p," + PEOPLE, List.of(new Modification(ModificationType.REPLACE, "sn", "x"))))
          .isInstanceOfSatisfying(DirectoryException.class, e -> assertThat(e.code()).isEqualTo(DirectoryException.Code.INSUFFICIENT_ACCESS));
      assertThat(modifies.get()).isEqualTo(1);
      assertThat(server.getEntry("cn=p," + PEOPLE).getAttributeValue("sn")).isEqualTo("old");
    }
  }

  @Test
  void aChangeThatCannotBeReadBackIsReportedAsUnconfirmedNotAsFailed() throws Exception {
    try (LdapDirectory d = directory()) {
      d.ping();
      holdAnswerMillis = TIMEOUT_MS * 5 / 2;
      // A password is stored hashed by real directories: what was sent cannot be compared with what is there.
      assertThatThrownBy(() -> d.modify("cn=p," + PEOPLE, List.of(new Modification(ModificationType.REPLACE, "userPassword", "s3cret"))))
          .isInstanceOfSatisfying(DirectoryException.class, e -> {
            assertThat(e.unconfirmed()).isTrue();
            assertThat(e.code()).isEqualTo(DirectoryException.Code.UNAVAILABLE);
            assertThat(e.getMessage()).contains("could not find out whether the change was made").doesNotContain("s3cret");
          });
      assertThat(modifies.get()).isEqualTo(1);
    }
  }
}
