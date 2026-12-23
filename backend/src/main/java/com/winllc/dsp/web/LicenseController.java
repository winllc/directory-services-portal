package com.winllc.dsp.web;

import com.enssolutions.license.EnsLicense;
import com.enssolutions.license.LicenseCheck;
import com.enssolutions.license.LicenseException;
import com.enssolutions.license.LicenseManager;
import com.enssolutions.license.LicenseState;
import com.winllc.dsp.audit.AuditLifecycle;
import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.config.EnsProperties;
import com.winllc.dsp.license.LicensedFeature;
import com.winllc.dsp.license.LicenseClock;
import com.winllc.dsp.license.Licensing;
import com.winllc.dsp.model.LicenseStatus;
import com.winllc.dsp.model.SessionUser;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The license: its status for the web client (any signed-in user; details for administrators),
 * and the license screen's upload (administrators). Both work whatever the license's state. The
 * status also carries ENS_LICENSE_MENU_VISIBLE, whether the menu shows the license page.
 */
@RestController
public class LicenseController {
  /** Far larger than any license file. */
  static final int MAX_LICENSE_BYTES = 64 * 1024;

  private final Licensing licensing;
  private final AuditLog audit;
  private final AuditLifecycle lifecycle;
  private final EnsProperties ens;

  public LicenseController(Licensing licensing, AuditLog audit, AuditLifecycle lifecycle, EnsProperties ens) {
    this.licensing = licensing;
    this.audit = audit;
    this.lifecycle = lifecycle;
    this.ens = ens;
  }

  @GetMapping("/api/license")
  public LicenseStatus license(@AuthenticationPrincipal SessionUser user) {
    return status(licensing.current(), user != null && user.isAdmin());
  }

  /**
   * Upload a license file as the request body (text/plain or application/octet-stream). At most
   * {@link #MAX_LICENSE_BYTES} are read (LIC-05): a larger declared length is refused before
   * reading, and a body without one is read only one byte past the limit.
   */
  @PostMapping(path = "/api/admin/license", consumes = {MediaType.TEXT_PLAIN_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
  public ResponseEntity<Map<String, Object>> uploadText(HttpServletRequest request) throws IOException {
    if (request.getContentLengthLong() > MAX_LICENSE_BYTES) return tooLarge();
    byte[] body;
    try (InputStream in = request.getInputStream()) {
      body = in.readNBytes(MAX_LICENSE_BYTES + 1);
    }
    return install(body);
  }

  /** Upload a license file as the multipart field {@code file}. */
  @PostMapping(path = "/api/admin/license", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<Map<String, Object>> uploadFile(@RequestParam("file") MultipartFile file) throws IOException {
    if (file.getSize() > MAX_LICENSE_BYTES) return tooLarge();
    return install(file.getBytes());
  }

  private static final String TOO_LARGE = "That file is too large to be a license.";

  /** 413, audited as {@code license.rejected} ({@code too_large}). */
  private ResponseEntity<Map<String, Object>> tooLarge() {
    rejected("too_large", TOO_LARGE);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", TOO_LARGE);
    body.put("code", "license_refused");
    return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(body);
  }

  /**
   * Audited as {@code license.installed} or {@code license.rejected} (with the reason); never the
   * license text. Refused up front when the audit log can't be written.
   */
  private ResponseEntity<Map<String, Object>> install(byte[] bytes) {
    if (bytes == null || bytes.length == 0) {
      rejected("empty", "The license file is empty.");
      return refused("The license file is empty.", null);
    }
    if (bytes.length > MAX_LICENSE_BYTES) return tooLarge();
    audit.requireWritable();
    String previousMode;
    try {
      previousMode = licensing.current().mode().name();
    } catch (RuntimeException e) {
      // The store can't be read now. The upload goes on: it is audited either way, and a new
      // license is how an administrator gets out of some of these states.
      previousMode = "UNKNOWN";
    }
    LicenseCheck check;
    try {
      check = licensing.manager().install(new String(bytes, StandardCharsets.UTF_8));
    } catch (LicenseException e) {
      String why = "That isn't a valid ENS license: " + e.getMessage() + ".";
      rejected(String.valueOf(e.reason()), why);
      return refused(why, null);
    } catch (IOException e) {
      String why = "The license could not be saved to " + licensing.manager().licenseLocation() + ": " + e.getMessage();
      audit.event("license.installed").target("license", Licensing.PRODUCT, "License").failed(why);
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", why));
    } catch (RuntimeException e) {
      // The library stores the license and then evaluates it, which reads and raises the highest
      // revision seen; when that second step fails (a full disk, the database dropping) it throws
      // unchecked. The license in force may already be the new one, so the failure is audited and
      // answered as such, where it used to be an unexplained 500 with no event (P2-CLU-06).
      String why = "The license was received, but installing it failed part-way (" + e.getMessage() + "). The license stored in "
          + licensing.manager().licenseLocation() + " may already be the new one: check the license shown here and upload it again if it isn't.";
      audit.event("license.installed").target("license", Licensing.PRODUCT, "License").detail("mode.old", previousMode).failed(why);
      // What this replica answers with from now on is what the store holds.
      refreshLicense();
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", why));
    }
    switch (check.state()) {
      case WRONG_PRODUCT, WRONG_INSTALLATION, SUPERSEDED, NOT_IN_EFFECT -> {
        // Not installed: the library refuses these and keeps the current file.
        AuditLog.Draft event = audit.event("license.rejected").target("license", Licensing.PRODUCT, "License")
            .detail("reasonCode", check.state().name());
        check.license().ifPresent(l -> event.detail("licenseId", l.id()).detail("revision", l.revision()));
        event.denied(check.message());
        return refused(check.message(), check.state());
      }
      default -> {
        AuditLog.Draft event = audit.event("license.installed").target("license", Licensing.PRODUCT, "License");
        check.license().ifPresent(l -> event.detail("licenseId", l.id()).detail("revision", l.revision()).detail("edition", l.edition())
            .detail("licensee", l.licensee()).detail("expiresAt", l.expiresAt().map(Object::toString).orElse(null)));
        event.detail("state", check.state()).detail("mode.old", previousMode).detail("mode.new", check.mode().name()).success();
      }
    }
    // In force on this replica from the next request (others within ENS_LICENSE_RECHECK).
    refreshLicense();
    lifecycle.checkLicenseMode();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("installed", true);
    body.put("message", check.message());
    body.put("license", status(check, true));
    return ResponseEntity.ok(body);
  }

  /**
   * Resets the latest time the installation recorded to the clock's own, when it is more than a
   * day ahead of it and licenses are therefore checked as of a later time (LIC-01): after a clock
   * that ran ahead has been put right. With the shared database the time becomes the later of this
   * server's and the database's clock, so it can't be taken back by setting one of them back.
   * Audited as {@code license.clock-reset} with both times; refused (409) when there is nothing to
   * reset. Allowed while the portal is read-only (it is how an administrator gets out of it).
   */
  @PostMapping("/api/admin/license/clock-reset")
  public ResponseEntity<Map<String, Object>> resetClock() {
    audit.requireWritable();
    String previousMode = licensing.current().mode().name();
    LicenseClock.Reset reset;
    try {
      reset = licensing.resetClock();
    } catch (UnsupportedOperationException e) {
      audit.event("license.clock-reset").target("license", Licensing.PRODUCT, "License").denied(e.getMessage());
      return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage(), "code", "license_clock_not_resettable"));
    } catch (IOException | RuntimeException e) {
      String why = "The recorded time could not be reset in " + licensing.manager().licenseLocation() + ": " + e.getMessage();
      audit.event("license.clock-reset").target("license", Licensing.PRODUCT, "License").failed(why);
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", why));
    }
    if (!reset.changed()) {
      String why = reset.recorded() == null
          ? "No time has been recorded yet, so there is nothing to reset."
          : "The recorded time (" + reset.recorded() + ") is not more than a day ahead of the clock (" + reset.now()
              + "), so licenses are already checked as of the clock's time. There is nothing to reset.";
      audit.event("license.clock-reset").target("license", Licensing.PRODUCT, "License")
          .detail("recorded", reset.recorded() == null ? null : reset.recorded().toString()).detail("now", reset.now().toString())
          .denied(why);
      return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", why, "code", "license_clock_not_ahead"));
    }
    LicenseCheck check = licensing.current();
    audit.event("license.clock-reset").target("license", Licensing.PRODUCT, "License")
        .detail("recorded.old", reset.recorded().toString()).detail("recorded.new", reset.now().toString())
        .detail("store", reset.location()).detail("mode.old", previousMode).detail("mode.new", check.mode().name()).success();
    lifecycle.checkLicenseMode();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("reset", true);
    body.put("recorded", reset.recorded());
    body.put("now", reset.now());
    // Other replicas of the shared database follow within Licensing.RECOVERY_CHECK (and ENS_LICENSE_RECHECK).
    body.put("message", licensing.reloads()
        ? "The recorded time is now " + reset.now() + ": licenses are checked against the clock again."
        : "The recorded time is now " + reset.now() + ": licenses are checked against the clock again within the hour.");
    body.put("license", status(check, true));
    return ResponseEntity.ok(body);
  }

  private void rejected(String reasonCode, String why) {
    audit.event("license.rejected").target("license", Licensing.PRODUCT, "License").detail("reasonCode", reasonCode).denied(why);
  }

  private static ResponseEntity<Map<String, Object>> refused(String message, LicenseState state) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", message);
    body.put("code", "license_refused");
    if (state != null) body.put("state", state.name());
    return ResponseEntity.badRequest().body(body);
  }

  private LicenseStatus status(LicenseCheck check, boolean admin) {
    var features = Arrays.stream(LicensedFeature.values())
        .map(f -> new LicenseStatus.Feature(f.id(), f.label(), f.description(), Licensing.allows(check, f)))
        .toList();
    boolean renewal = check.showRenewalWarning();
    return new LicenseStatus(
        Licensing.PRODUCT,
        check.mode().name(),
        check.state().name(),
        check.message(),
        check.showEvaluationBanner(),
        admin && renewal ? Boolean.TRUE : null,
        admin && renewal ? check.daysLeft().orElse(null) : null,
        features,
        admin ? details(check) : null,
        ens.isLicenseMenuVisible());
  }

  private LicenseStatus.Details details(LicenseCheck check) {
    LicenseManager manager = licensing.manager();
    String installationId = null;
    String installationIdError = null;
    try {
      installationId = manager.installationId();
    } catch (IllegalStateException e) {
      installationIdError = e.getMessage();
    }
    LicenseStatus.ClockBehind clock = licensing.clockBehind()
        .map(b -> new LicenseStatus.ClockBehind(b.recorded(), b.checkedAs())).orElse(null);
    // The license file's path, or "the database" with the shared store.
    String file = manager.licenseFile() != null ? manager.licenseFile().toAbsolutePath().toString() : manager.licenseLocation();
    EnsLicense l = check.license().orElse(null);
    if (l == null) {
      return new LicenseStatus.Details(installationId, installationIdError, file,
          null, null, null, null, null, null, null, null, null, null, null, null, null, clock);
    }
    return new LicenseStatus.Details(installationId, installationIdError, file,
        l.id(), l.revision(), l.licensee(), l.licenseeEmail(), l.edition(), l.support(),
        l.issuedAt(), l.notBefore(), l.expiresAt().orElse(null), l.graceDays(), l.maintenanceUntil().orElse(null),
        l.installationId().orElse(null),
        // Display only: counting directory users would mean scanning the whole directory.
        new LicenseStatus.Size(l.limitQuantity(), l.limitUnit(), null, null), clock);
  }

  private void refreshLicense() {
    try {
      licensing.refresh();
    } catch (RuntimeException e) {
      // The check that follows reports it.
    }
  }
}
