package com.winllc.dsp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.winllc.dsp.audit.AuditLifecycle;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.license.Licensing;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/** A license upload reads at most a license's worth of bytes (LIC-05). */
class LicenseUploadLimitTest {
  final Licensing licensing = mock(Licensing.class);
  final AuditLog audit = mock(AuditLog.class, RETURNS_DEEP_STUBS);
  final LicenseController controller = new LicenseController(licensing, audit, mock(AuditLifecycle.class), new EnsProperties());

  @Test
  void aDeclaredLengthOverTheLimitIsRefusedBeforeReading() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentLengthLong()).thenReturn(10L * 1024 * 1024 * 1024);
    ResponseEntity<Map<String, Object>> answer = controller.uploadText(request);
    assertThat(answer.getStatusCode().value()).isEqualTo(413);
    assertThat(answer.getBody()).containsEntry("code", "license_refused");
    verify(request, never()).getInputStream();
    verify(audit).event("license.rejected");
    verify(licensing, never()).manager();
  }

  @Test
  void aBodyWithoutALengthIsReadOnlyOneBytePastTheLimit() throws Exception {
    AtomicLong read = new AtomicLong();
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentLengthLong()).thenReturn(-1L);
    // An endless body (chunked, no length): the old code buffered all of it.
    when(request.getInputStream()).thenReturn(new ServletInputStream() {
      @Override
      public int read() {
        read.incrementAndGet();
        return 'x';
      }

      @Override
      public boolean isFinished() {
        return false;
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener listener) {}
    });
    ResponseEntity<Map<String, Object>> answer = controller.uploadText(request);
    assertThat(answer.getStatusCode().value()).isEqualTo(413);
    assertThat(read.get()).isEqualTo(LicenseController.MAX_LICENSE_BYTES + 1);
    verify(licensing, never()).manager();
  }
}
