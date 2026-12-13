package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.schema.SchemaService;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * ENT-13: a directory whose schema can't be read isn't asked for it again by every request that
 * needs it (each waiting for the directory to fail), but after a minute, or when an administrator
 * refreshes it.
 */
class SchemaReadRetryTest extends ApiTestSupport {
  @Autowired SchemaService schema;

  @Test
  void aSchemaThatCantBeReadIsNotReadAgainWithEveryRequest() throws Exception {
    AtomicInteger reads = new AtomicInteger();
    embedded.intercept(new InMemoryOperationInterceptor() {
      @Override
      public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
        if (request.getRequest().getAttributeList().stream().anyMatch("attributeTypes"::equalsIgnoreCase)) {
          reads.incrementAndGet();
          throw new LDAPException(ResultCode.BUSY, "Busy");
        }
      }
    });
    var field = SchemaService.class.getDeclaredField("clock");
    field.setAccessible(true);
    LongSupplier real = (LongSupplier) field.get(schema);
    AtomicLong now = new AtomicLong(real.getAsLong());
    field.set(schema, (LongSupplier) now::get);
    try {
      schema.mergedIndex();
      int once = reads.get();
      assertThat(once).isPositive();
      // Before: read again (and failed again) for each of these.
      for (int i = 0; i < 20; i++) schema.mergedIndex();
      assertThat(reads.get()).isEqualTo(once);
      // A minute later, tried again.
      now.addAndGet(Duration.ofSeconds(61).toNanos());
      schema.mergedIndex();
      assertThat(reads.get()).isEqualTo(2 * once);
      // An administrator's refresh is tried at once.
      assertThatThrownBy(() -> schema.refresh()).isInstanceOf(RuntimeException.class);
      assertThat(reads.get()).isEqualTo(3 * once);
    } finally {
      embedded.intercept(null);
      field.set(schema, real);
    }
    // Readable again: an administrator's refresh reads it, and requests use it.
    schema.refresh();
    assertThat(schema.mergedIndex().attribute("uid")).isNotNull();
  }
}
