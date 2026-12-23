package com.winllc.dsp.sso;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Sign-in through an identity provider ({@code SSO_*}): OpenID Connect and SAML 2.0, each off
 * until configured. The identity the provider asserts (a claim or attribute) is mapped to exactly
 * one directory entry with a filter; groups and administrator status then come from the directory
 * as for password sign-in. A provider's groups grant administrator rights only when listed in
 * {@code admin-groups}.
 */
@ConfigurationProperties("portal.sso")
public class SsoProperties {
  private final Oidc oidc = new Oidc();
  private final Saml saml = new Saml();
  /**
   * The address users open the portal at (https://portal.example.com), used for the redirect URI,
   * the SAML entity id and assertion consumer service instead of the request's host. Required for
   * SAML unless an entity id is given, so a forged Host or Forwarded header can't change them.
   */
  private String publicUrl = "";
  /**
   * How long a session may last when the provider's groups (not the directory) made the user an
   * administrator: the provider is only asked again at sign-in, so a removal there takes effect
   * when this ends (or the absolute timeout, if shorter).
   */
  private java.time.Duration idpAdminLifetime = java.time.Duration.ofHours(1);
  /**
   * Sign-ons a client address may start per minute (across replicas with the shared database);
   * more are sent back to the login page. Each start keeps a sign-in request for 5 minutes. The
   * address may return from the provider as often, counted apart. High
   * enough for everyone behind one proxy whose address the web tier cannot see past
   * (WEB_TRUSTED_PROXIES unset) to sign in at a morning peak.
   */
  private int startLimitPerMinute = 600;
  /**
   * Sign-in requests in flight kept at most (in memory, or in the shared database). When full, the
   * oldest request of the client holding the most goes; no new sign-on is refused for room.
   */
  private int maxPendingRequests = 10_000;

  public int getStartLimitPerMinute() { return startLimitPerMinute; }
  public void setStartLimitPerMinute(int startLimitPerMinute) { this.startLimitPerMinute = startLimitPerMinute; }
  public int getMaxPendingRequests() { return maxPendingRequests; }
  public void setMaxPendingRequests(int maxPendingRequests) { this.maxPendingRequests = maxPendingRequests; }

  public java.time.Duration getIdpAdminLifetime() { return idpAdminLifetime; }
  public void setIdpAdminLifetime(java.time.Duration idpAdminLifetime) { this.idpAdminLifetime = idpAdminLifetime; }

  public String getPublicUrl() { return publicUrl; }
  public void setPublicUrl(String publicUrl) { this.publicUrl = publicUrl == null ? "" : publicUrl.trim().replaceAll("/+$", ""); }

  /** The base for provider-facing URLs: the public URL, else Spring's {baseUrl} (from the request). */
  public String base() {
    return publicUrl.isBlank() ? "{baseUrl}" : publicUrl;
  }

  public Oidc getOidc() { return oidc; }
  public Saml getSaml() { return saml; }

  /** True when any provider is configured. */
  public boolean enabled() {
    return oidc.enabled() || saml.enabled();
  }

  /** Settings shared by both protocols: mapping the asserted identity to a directory entry. */
  public abstract static class Provider {
    /** {@code {{value}}} is the asserted identity, filter-escaped. */
    private String userFilter = "(&(objectClass=inetOrgPerson)(uid={{value}}))";
    /** Group values from the provider that make a user an administrator (";"-separated). */
    private String adminGroups = "";
    private String label = "";

    public String getUserFilter() { return userFilter; }
    public void setUserFilter(String userFilter) { this.userFilter = userFilter; }
    public String getAdminGroups() { return adminGroups; }
    public void setAdminGroups(String adminGroups) { this.adminGroups = adminGroups; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public List<String> adminGroupList() {
      return split(adminGroups);
    }

    public abstract boolean enabled();
  }

  /** OpenID Connect: authorization code flow with PKCE, against the provider's discovery document. */
  public static class Oidc extends Provider {
    /** The issuer; its {@code /.well-known/openid-configuration} must name the same issuer. */
    private String issuerUri = "";
    private String clientId = "";
    private String clientSecret = "";
    /** A file holding the client secret, read instead of {@link #clientSecret} when set (preferred). */
    private String clientSecretFile = "";
    private String scopes = "openid profile email";
    /** The ID token (or UserInfo) claim that identifies the user. */
    private String usernameClaim = "preferred_username";
    /** The claim listing the user's groups (for {@code admin-groups}). */
    private String groupsClaim = "groups";
    /**
     * Signing out of the portal after an OIDC sign-in also signs out at the provider (RP-initiated
     * logout at its {@code end_session_endpoint}, with {@code client_id} and, with the public URL,
     * {@code post_logout_redirect_uri} {@code <public url>/login?signed_out}). Off by default, so an
     * upgrade signs out as before.
     */
    private boolean providerLogout = false;

    @Override
    public boolean enabled() {
      return !issuerUri.isBlank() && !clientId.isBlank();
    }

    public String resolvedClientSecret() {
      if (clientSecretFile != null && !clientSecretFile.isBlank()) {
        try {
          return Files.readString(Path.of(clientSecretFile.trim())).replaceFirst("\\r?\\n$", "");
        } catch (IOException e) {
          throw new UncheckedIOException("Cannot read SSO_OIDC_CLIENT_SECRET_FILE " + clientSecretFile + ": " + e.getMessage(), e);
        }
      }
      return clientSecret;
    }

    public List<String> scopeList() {
      return Arrays.stream(scopes.split("[\\s,]+")).filter(s -> !s.isBlank()).toList();
    }

    public String getIssuerUri() { return issuerUri; }
    public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri == null ? "" : issuerUri.trim(); }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId == null ? "" : clientId.trim(); }
    public String getClientSecret() { return clientSecret; }
    public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
    public String getClientSecretFile() { return clientSecretFile; }
    public void setClientSecretFile(String clientSecretFile) { this.clientSecretFile = clientSecretFile; }
    public String getScopes() { return scopes; }
    public void setScopes(String scopes) { this.scopes = scopes; }
    public String getUsernameClaim() { return usernameClaim; }
    public void setUsernameClaim(String usernameClaim) { this.usernameClaim = usernameClaim; }
    public String getGroupsClaim() { return groupsClaim; }
    public void setGroupsClaim(String groupsClaim) { this.groupsClaim = groupsClaim; }
    public boolean isProviderLogout() { return providerLogout; }
    public void setProviderLogout(boolean providerLogout) { this.providerLogout = providerLogout; }
  }

  /** SAML 2.0 Web SSO: the portal is the service provider; the IdP is read from its metadata. */
  public static class Saml extends Provider {
    /** The IdP's metadata: an https:// URL or a file (file:/path or a plain path). */
    private String metadataLocation = "";
    /** This service provider's entity id; blank: the metadata URL, {baseUrl}/api/auth/sso/saml/metadata. */
    private String entityId = "";
    /** The attribute that identifies the user; blank: the NameID. */
    private String usernameAttribute = "";
    /** The attribute listing the user's groups (for {@code admin-groups}). */
    private String groupsAttribute = "";
    /** PEM private key and certificate for signing AuthnRequests (when the IdP requires it). */
    private String signingKeyFile = "";
    private String signingCertificateFile = "";
    /** Clock skew tolerated when checking an assertion's NotBefore and NotOnOrAfter. */
    private Duration clockSkew = Duration.ofMinutes(2);
    /**
     * How long the IdP's metadata is used before it is read again (its signing certificates and
     * endpoints change, e.g. when the IdP rolls its certificate); 0 reads it once. A failed read
     * keeps the last good copy.
     */
    private Duration metadataRefresh = Duration.ofHours(1);
    /**
     * SAML single logout, SP-initiated: signing out of the portal after a SAML sign-in sends a
     * signed LogoutRequest (HTTP-Redirect) to the IdP. Only with the signing key and certificate,
     * and when the IdP's metadata offers a SingleLogoutService by HTTP-Redirect; this SP's metadata
     * then lists its own ({@code /api/auth/sso/saml/logout}). Off by default.
     */
    private boolean singleLogout = false;

    @Override
    public boolean enabled() {
      return !metadataLocation.isBlank();
    }

    /** The metadata as a Spring resource location (file paths get the file: prefix). */
    public String resourceLocation() {
      String l = metadataLocation.trim();
      String lower = l.toLowerCase(Locale.ROOT);
      if (lower.startsWith("https:") || lower.startsWith("http:") || lower.startsWith("file:") || lower.startsWith("classpath:")) return l;
      return "file:" + l;
    }

    public boolean signing() {
      return !signingKeyFile.isBlank() && !signingCertificateFile.isBlank();
    }

    public String getMetadataLocation() { return metadataLocation; }
    public void setMetadataLocation(String metadataLocation) { this.metadataLocation = metadataLocation == null ? "" : metadataLocation.trim(); }
    public String getEntityId() { return entityId; }
    public void setEntityId(String entityId) { this.entityId = entityId == null ? "" : entityId.trim(); }
    public String getUsernameAttribute() { return usernameAttribute; }
    public void setUsernameAttribute(String usernameAttribute) { this.usernameAttribute = usernameAttribute; }
    public String getGroupsAttribute() { return groupsAttribute; }
    public void setGroupsAttribute(String groupsAttribute) { this.groupsAttribute = groupsAttribute; }
    public String getSigningKeyFile() { return signingKeyFile; }
    public void setSigningKeyFile(String signingKeyFile) { this.signingKeyFile = signingKeyFile; }
    public String getSigningCertificateFile() { return signingCertificateFile; }
    public void setSigningCertificateFile(String signingCertificateFile) { this.signingCertificateFile = signingCertificateFile; }
    public Duration getClockSkew() { return clockSkew; }
    public void setClockSkew(Duration clockSkew) { this.clockSkew = clockSkew; }
    public Duration getMetadataRefresh() { return metadataRefresh; }
    public void setMetadataRefresh(Duration metadataRefresh) { this.metadataRefresh = metadataRefresh; }
    public boolean isSingleLogout() { return singleLogout; }
    public void setSingleLogout(boolean singleLogout) { this.singleLogout = singleLogout; }

    /** Whether single logout is configured (on, with the signing credential). */
    public boolean singleLogoutConfigured() {
      return enabled() && singleLogout && signing();
    }
  }

  /**
   * What is wrong with the configuration (empty when nothing): checked at startup, which refuses
   * to run with an unsafe provider setting.
   */
  public List<String> problems() {
    List<String> out = new java.util.ArrayList<>();
    if (idpAdminLifetime == null || idpAdminLifetime.isNegative() || idpAdminLifetime.isZero()) {
      out.add("SSO_IDP_ADMIN_SESSION_LIFETIME must be a positive duration");
    }
    if (!publicUrl.isBlank() && !secureUrl(publicUrl)) out.add("PORTAL_PUBLIC_URL must be an https:// URL (http:// only for localhost)");
    if (oidc.enabled()) {
      if (!secureUrl(oidc.getIssuerUri())) out.add("SSO_OIDC_ISSUER_URI must be an https:// URL (http:// only for localhost)");
      if (!oidc.getUserFilter().contains("{{value}}")) out.add("SSO_OIDC_USER_FILTER must contain {{value}}");
      if (oidc.getUsernameClaim().isBlank()) out.add("SSO_OIDC_USERNAME_CLAIM must name a claim");
    } else if (!oidc.getIssuerUri().isBlank() || !oidc.getClientId().isBlank()) {
      out.add("OpenID Connect needs both SSO_OIDC_ISSUER_URI and SSO_OIDC_CLIENT_ID");
    }
    if (saml.enabled()) {
      String l = saml.resourceLocation().toLowerCase(Locale.ROOT);
      if (l.startsWith("http:") && !secureUrl(saml.getMetadataLocation())) {
        out.add("SSO_SAML_METADATA must be an https:// URL or a file (http:// only for localhost)");
      }
      if (!saml.getUserFilter().contains("{{value}}")) out.add("SSO_SAML_USER_FILTER must contain {{value}}");
      if (publicUrl.isBlank() && saml.getEntityId().isBlank()) {
        out.add("SAML needs PORTAL_PUBLIC_URL (or SSO_SAML_ENTITY_ID): the entity id must not come from the request's Host");
      }
      if (saml.getSigningKeyFile().isBlank() != saml.getSigningCertificateFile().isBlank()) {
        out.add("SSO_SAML_SIGNING_KEY_FILE and SSO_SAML_SIGNING_CERT_FILE go together");
      }
      if (saml.getClockSkew() == null || saml.getClockSkew().isNegative() || saml.getClockSkew().compareTo(Duration.ofMinutes(10)) > 0) {
        out.add("SSO_SAML_CLOCK_SKEW must be between 0 and 10 minutes");
      }
      if (saml.getMetadataRefresh() == null || saml.getMetadataRefresh().isNegative()) {
        out.add("SSO_SAML_METADATA_REFRESH must be 0 (read once) or a duration such as 1h");
      }
    }
    return out;
  }

  static boolean secureUrl(String url) {
    try {
      URI u = URI.create(url.trim());
      if ("https".equalsIgnoreCase(u.getScheme())) return u.getHost() != null;
      return "http".equalsIgnoreCase(u.getScheme()) && ("localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()));
    } catch (RuntimeException e) {
      return false;
    }
  }

  static List<String> split(String value) {
    if (value == null || value.isBlank()) return List.of();
    return Arrays.stream(value.split(";")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }
}
