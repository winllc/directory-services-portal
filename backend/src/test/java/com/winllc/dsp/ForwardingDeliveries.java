package com.winllc.dsp;

import com.winllc.dsp.webhooks.Deliveries;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** An outbox that passes everything on to another: tests override what they count or make fail. */
public class ForwardingDeliveries implements Deliveries {
  protected final Deliveries real;

  public ForwardingDeliveries(Deliveries real) {
    this.real = real;
  }

  @Override
  public int enqueue(List<Delivery> deliveries) {
    return real.enqueue(deliveries);
  }

  @Override
  public void flush() {
    real.flush();
  }

  @Override
  public List<Delivery> claim(Instant now, int limit, Duration lease, Set<String> skip) {
    return real.claim(now, limit, lease, skip);
  }

  @Override
  public void hold(String webhookId, Instant until) {
    real.hold(webhookId, until);
  }

  @Override
  public Instant heldUntil(String webhookId) {
    return real.heldUntil(webhookId);
  }

  @Override
  public void release(String webhookId) {
    real.release(webhookId);
  }

  @Override
  public void record(Delivery delivery) {
    real.record(delivery);
  }

  @Override
  public void recordInPlace(Delivery delivery) {
    real.recordInPlace(delivery);
  }

  @Override
  public List<Delivery> recent(String webhookId, int limit) {
    return real.recent(webhookId, limit);
  }

  @Override
  public int cancel(String webhookId, String reason, Instant createdUntil, int limit) {
    return real.cancel(webhookId, reason, createdUntil, limit);
  }

  @Override
  public Map<String, Integer> expire(Instant createdBefore, String reason, int limit, java.time.Duration inFlight) {
    return real.expire(createdBefore, reason, limit, inFlight);
  }

  @Override
  public void purge(Instant before) {
    real.purge(before);
  }

  @Override
  public Backlog largest() {
    return real.largest();
  }
}
