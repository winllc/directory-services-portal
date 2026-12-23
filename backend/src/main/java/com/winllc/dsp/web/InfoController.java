package com.winllc.dsp.web;

import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.DirectoryReachability;
import com.winllc.dsp.model.ServerInfo;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.service.ConsentService;
import com.winllc.dsp.x509.X509AuthService;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InfoController {
  /** The build's version (the release's; "0.0.0-dev" from a build that is not one): the same value every audit event carries. */
  private final String version;

  private final Directories directories;
  private final PortalProperties props;
  private final X509AuthService x509;
  private final ConsentService consent;
  private final com.winllc.dsp.sso.SsoSecurity sso;
  private final DirectoryReachability reachability;

  /**
   * Whether the primary directory answered is reused for this long, counted from when the ping
   * finished: anyone may call /api/info.
   */
  static final java.time.Duration REACH_TTL = java.time.Duration.ofSeconds(10);
  /** The longest /api/info waits for the directory; one that has not answered by then is reported unreachable. */
  static final java.time.Duration REACH_WAIT = java.time.Duration.ofSeconds(2);

  public InfoController(Directories directories, PortalProperties props, X509AuthService x509, ConsentService consent,
      com.winllc.dsp.sso.SsoSecurity sso, DirectoryReachability reachability,
      org.springframework.beans.factory.ObjectProvider<org.springframework.boot.info.BuildProperties> build) {
    org.springframework.boot.info.BuildProperties b = build.getIfAvailable();
    this.version = b != null && b.getVersion() != null ? b.getVersion() : "dev";
    this.sso = sso;
    this.reachability = reachability;
    this.directories = directories;
    this.props = props;
    this.x509 = x509;
    this.consent = consent;
  }

  /**
   * Kept for monitoring set up before the actuator probes: {"ok":true} while the API runs, whatever
   * the directory or the audit log (liveness only). Probes use /actuator/health/liveness and
   * /actuator/health/readiness (or /livez and /readyz).
   */
  @GetMapping("/api/health")
  public Map<String, Boolean> health() {
    return Map.of("ok", true);
  }

  /**
   * What the client needs before and after sign-in. Anonymous callers get the sign-in options,
   * banners and whether the directory answers; the base DN only signed-in users, and the LDAP URL
   * and the directory's error text only administrators.
   */
  @GetMapping("/api/info")
  public ServerInfo info(@AuthenticationPrincipal SessionUser user) {
    boolean admin = user != null && user.isAdmin();
    String mode = props.isMemoryMode() ? "memory" : "ldap";
    // The primary directory's (several: see /api/admin/directories); a user's own directory's base DN.
    Directories.Directory primary = directories.primary();
    String url = props.isMemoryMode() || !admin ? null : primary.ldap().url();
    String baseDn = user == null ? null : directories.find(user.directory()).orElse(primary).config().getBaseDn();
    PortalProperties.Banner b = props.getBanner();
    // Colors are validated at startup; re-check so an invalid value can never reach the page styles.
    ServerInfo.Banner banner = b.enabled() && b.problems().isEmpty()
        ? new ServerInfo.Banner(b.getText().trim(), b.getForeground().trim(), b.getBackground().trim())
        : null;
    String hint = props.getLoginHint() == null || props.getLoginHint().isBlank() ? null : props.getLoginHint();
    ServerInfo.AuthOptions auth = new ServerInfo.AuthOptions(
        // Certificate sign-in is offered only when the license includes it (smart-card-sign-in).
        props.isPasswordLoginEnabled(), x509.available(), x509.available() && props.getX509().isAutoLogin(),
        sso.options().stream().map(o -> new ServerInfo.Sso(o.id(), o.label(), o.url())).toList(),
        directories.several() ? directories.enabled().stream().map(d -> new ServerInfo.DirectoryOption(d.id(), d.name())).toList() : null);
    ServerInfo.Consent notice = consent.enabled() ? new ServerInfo.Consent(consent.title(), consent.text()) : null;
    // Shared with the readiness check: one ping at a time, reused for REACH_TTL after it finishes.
    DirectoryReachability.Result r = reachability.check(primary, REACH_WAIT, REACH_TTL, REACH_TTL);
    return new ServerInfo(mode, url, baseDn, r.up(), admin ? r.error() : null, version, auth, hint, banner, notice);
  }
}
