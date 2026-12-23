package com.winllc.dsp.service;

import jakarta.mail.internet.MimeMessage;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Spring's own mail sender up to the point where it would open a connection: a message is built
 * as it is for a real server (addresses parsed, headers written), then kept here, or refused with
 * the failure {@link #failWith} gives for it. For tests of mail switched on without a mail server.
 */
public class RecordingMailSender extends JavaMailSenderImpl {
  public final List<MimeMessage> sent = new CopyOnWriteArrayList<>();
  private volatile Function<MimeMessage, MailException> failure = m -> null;

  /** The failure the server answers a message with; null for a message it takes. */
  public void failWith(Function<MimeMessage, MailException> failure) {
    this.failure = failure;
  }

  @Override
  protected void doSend(MimeMessage[] messages, Object[] originals) throws MailException {
    for (MimeMessage m : messages) {
      MailException e = failure.apply(m);
      if (e != null) throw e;
      sent.add(m);
    }
  }

  /** A {@link Mailer} with mail switched on, sending through this. */
  public Mailer mailer(String from) {
    DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    beans.registerSingleton("mailSender", this);
    return new Mailer(beans.getBeanProvider(JavaMailSender.class), "smtp.example.test", from);
  }
}
