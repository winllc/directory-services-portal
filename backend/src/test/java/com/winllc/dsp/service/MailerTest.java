package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.mail.Message;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * P2-TEST-11: {@link Mailer} with mail switched on. Every other test runs with mail off, where
 * {@code send} only keeps the message; here the message is built by Spring's sender as for a real
 * server and stops just short of the connection ({@link RecordingMailSender}).
 */
class MailerTest {
  final RecordingMailSender server = new RecordingMailSender();
  final Mailer mailer = server.mailer("portal@example.test");

  static String raw(MimeMessage m) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    m.writeTo(out);
    return out.toString(StandardCharsets.UTF_8);
  }

  static List<String> recipients(MimeMessage m) throws Exception {
    return Arrays.stream(m.getAllRecipients()).map(Object::toString).toList();
  }

  @Test
  void aMessageReachesTheMailServerAsItWasWritten() throws Exception {
    assertThat(mailer.enabled()).isTrue();

    boolean delivered = mailer.send(List.of("carol@example.test", "dave@example.test"), "Temp 3 ends in 2 days", "The entry Temp 3 ends.\n\nExtend it.\n");

    assertThat(delivered).isTrue();
    assertThat(server.sent).hasSize(1);
    MimeMessage m = server.sent.get(0);
    assertThat(m.getFrom()).extracting(Object::toString).containsExactly("portal@example.test");
    assertThat(Arrays.stream(m.getRecipients(Message.RecipientType.TO)).map(Object::toString)).containsExactly("carol@example.test", "dave@example.test");
    assertThat(recipients(m)).as("nobody but the ones named").hasSize(2);
    assertThat(m.getSubject()).isEqualTo("Temp 3 ends in 2 days");
    assertThat(m.getContent()).isEqualTo("The entry Temp 3 ends.\n\nExtend it.\n");
    assertThat(mailer.recent()).singleElement().satisfies(kept -> {
      assertThat(kept.delivered()).isTrue();
      assertThat(kept.to()).containsExactly("carol@example.test", "dave@example.test");
    });
  }

  @Test
  void aMailServerThatFailsIsAnAnswerNotAnException() {
    server.failWith(m -> new MailSendException("Connection reset"));
    assertThat(mailer.send(List.of("carol@example.test"), "Temp 3 ends today", "text")).isFalse();
    server.failWith(m -> new MailAuthenticationException("535 Authentication failed"));
    assertThat(mailer.send(List.of("carol@example.test"), "Temp 4 ends today", "text")).isFalse();

    assertThat(server.sent).isEmpty();
    assertThat(mailer.recent()).extracting(Mailer.Sent::subject, Mailer.Sent::delivered)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("Temp 3 ends today", false), org.assertj.core.groups.Tuple.tuple("Temp 4 ends today", false));

    // The server is back: the next message goes out.
    server.failWith(m -> null);
    assertThat(mailer.send(List.of("carol@example.test"), "Temp 5 ends today", "text")).isTrue();
  }

  /** The sponsor's address comes from the directory, and so does the entry's name in the subject. */
  @Test
  void anAddressTheMailLibraryRefusesIsNotSentAndNothingElseIs() {
    for (String address : List.of("not an address", "carol@example.test\r\nBcc: mallory@example.test", "carol@example.test>\nRCPT TO:<mallory@example.test", "")) {
      assertThat(mailer.send(List.of(address), "Temp 3 ends today", "text")).as(address).isFalse();
    }
    assertThat(server.sent).isEmpty();
    assertThat(mailer.recent()).hasSize(4).allMatch(kept -> !kept.delivered());
  }

  @Test
  void aLineBreakInTheSubjectAddsNoHeaderAndNoRecipient() throws Exception {
    assertThat(mailer.send(List.of("carol@example.test"), "Temp 3\r\nBcc: mallory@example.test\r\n\r\nPay the invoice", "The real text.\n")).isTrue();

    MimeMessage m = server.sent.get(0);
    assertThat(recipients(m)).containsExactly("carol@example.test");
    assertThat(m.getHeader("Bcc")).isNull();
    String raw = raw(m);
    assertThat(raw.lines().filter(l -> l.regionMatches(true, 0, "Bcc:", 0, 4))).as("no line of the message is a Bcc header:\n%s", raw).isEmpty();
    // The headers end where they should: the injected blank line did not start the body early.
    String body = raw.substring(raw.indexOf("\r\n\r\n") + 4);
    assertThat(body.strip()).isEqualTo("The real text.");
  }

  @Test
  void withoutAHostOrASenderTheMessageIsKeptAndNotSent() {
    DefaultListableBeanFactory withSender = new DefaultListableBeanFactory();
    withSender.registerSingleton("mailSender", server);
    Mailer noHost = new Mailer(withSender.getBeanProvider(JavaMailSender.class), "  ", "portal@example.test");
    Mailer noSender = new Mailer(new DefaultListableBeanFactory().getBeanProvider(JavaMailSender.class), "smtp.example.test", "portal@example.test");

    for (Mailer off : List.of(noHost, noSender)) {
      assertThat(off.enabled()).isFalse();
      assertThat(off.send(List.of("carol@example.test"), "Temp 3 ends today", "text")).isFalse();
      assertThat(off.recent()).singleElement().satisfies(kept -> assertThat(kept.delivered()).isFalse());
    }
    assertThat(server.sent).isEmpty();
  }

  @Test
  void theSenderAddressHasADefault() throws Exception {
    Mailer unnamed = server.mailer(" ");
    assertThat(unnamed.send(List.of("carol@example.test"), "Temp 3 ends today", "text")).isTrue();
    assertThat(server.sent.get(0).getFrom()).extracting(Object::toString).containsExactly("directory-portal@localhost");
  }

  @Test
  void onlyTheLastHundredMessagesAreKept() {
    for (int i = 0; i < 130; i++) mailer.send(List.of("carol@example.test"), "Notice " + i, "text");
    assertThat(mailer.recent()).hasSize(100);
    assertThat(mailer.recent().get(0).subject()).isEqualTo("Notice 30");
    mailer.clear();
    assertThat(mailer.recent()).isEmpty();
  }

  /**
   * Only a mail failure is turned into "not delivered". Anything else is the caller's to survive:
   * the expiry run does, one notice at a time (EntryExpiryTest.aNoticeThatFailsDoesNotStopTheOthers).
   */
  @Test
  void anErrorThatIsNotAMailFailureReachesTheCaller() {
    RecordingMailSender broken = new RecordingMailSender() {
      @Override
      protected void doSend(MimeMessage[] messages, Object[] originals) {
        throw new IllegalStateException("not a mail failure");
      }
    };
    assertThatThrownBy(() -> broken.mailer("portal@example.test").send(List.of("carol@example.test"), "Temp 3 ends today", "text"))
        .isInstanceOf(IllegalStateException.class);
  }
}
