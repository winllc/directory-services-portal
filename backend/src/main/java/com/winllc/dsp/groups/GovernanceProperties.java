package com.winllc.dsp.groups;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Governed mode: group requests go to the ENS identity governance console (syncd's console)
 * instead of the groups' owners. Bound from GOVERNANCE_URL, GOVERNANCE_TOKEN (or
 * GOVERNANCE_TOKEN_FILE), GOVERNANCE_PORTAL_URL, GOVERNANCE_SYSTEMS and GOVERNANCE_ALLOW_HTTP in
 * application.yml. Off while GOVERNANCE_URL or the token is empty.
 *
 * <p>The token goes to the console as a bearer token, so GOVERNANCE_URL must be https; http only to
 * a loopback address, or with GOVERNANCE_ALLOW_HTTP=true where something else encrypts the traffic
 * (GRP-20). A token file is read again only when it changes (its modification time, size or file).
 *
 * <p>{@code systems} maps a directory id to the governance system whose groups it holds:
 * {@code dir-a=<uuid>;dir-b=<uuid>}, or {@code *=<uuid>} for every directory. A directory with no
 * system stays ungoverned.
 */
@ConfigurationProperties("portal.governance")
public class GovernanceProperties {
  /** The console's address, e.g. https://syncd.example.com. */
  private String url;
  /** An API token of the console with the scope governance:delegate. */
  private String token;
  private String tokenFile;
  /** Where people follow their requests in the console (its /my pages); by default {@code url}. */
  private String portalUrl;
  private String systems;
  /** Whether an http GOVERNANCE_URL to a host other than loopback is accepted (GRP-20). */
  private boolean allowHttp;
  /** An open governed request is closed here after this many days; 0: never (P2-GRP-13). */
  private int requestOpenDays = 180;

  /** The token read from {@code tokenFile}, and the file's state when it was read. */
  private static final Logger log = LoggerFactory.getLogger(GovernanceProperties.class);
  private record FileToken(String path, FileTime modified, long size, Object fileKey, String token) {}

  private volatile FileToken fileToken;

  public String getUrl() { return url; }
  public void setUrl(String url) { this.url = url; }
  public String getToken() { return token; }
  public void setToken(String token) { this.token = token; }
  public String getTokenFile() { return tokenFile; }
  public void setTokenFile(String tokenFile) { this.tokenFile = tokenFile; }
  public String getPortalUrl() { return portalUrl; }
  public void setPortalUrl(String portalUrl) { this.portalUrl = portalUrl; }
  public String getSystems() { return systems; }
  public void setSystems(String systems) { this.systems = systems; }
  public int getRequestOpenDays() { return requestOpenDays; }
  public void setRequestOpenDays(int requestOpenDays) { this.requestOpenDays = Math.max(0, requestOpenDays); }
  public boolean isAllowHttp() { return allowHttp; }
  public void setAllowHttp(boolean allowHttp) { this.allowHttp = allowHttp; }

  /** A token, or why there is none: {@code unreadable} when a file is named and can't be read. */
  private record Token(String value, boolean unreadable) {}

  private static final Token NO_TOKEN = new Token(null, false);
  private volatile long unreadableLogged;

  /**
   * The token: GOVERNANCE_TOKEN, else the file's first line; null when neither is set, or when the
   * file can't be read ({@link #configured()} tells the two apart). The file is read again only when
   * its modification time, size or identity changed (a rotated Secret is a new file), not on every
   * call: groups ask for the token on every page (GRP-20). While the file can't be read, the token
   * last read from it stays in use: a Secret is briefly absent while it is replaced (P2-GRP-14).
   */
  public String token() {
    return read().value();
  }

  /**
   * Whether a token is configured: one is set, or a file is named that holds one or can't be read.
   * An unreadable file is not "no governance": the governed directories stay governed, and the
   * console can't be asked until the file is back ({@link GovernanceClient} answers 502).
   */
  public boolean configured() {
    Token t = read();
    return t.value() != null || t.unreadable();
  }

  private Token read() {
    if (token != null && !token.isBlank()) return new Token(token.trim(), false);
    String file = tokenFile;
    if (file == null || file.isBlank()) return NO_TOKEN;
    FileToken known = fileToken;
    try {
      Path path = Path.of(file);
      BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
      if (known != null && known.path().equals(file) && known.modified().equals(a.lastModifiedTime()) && known.size() == a.size()
          && Objects.equals(known.fileKey(), a.fileKey())) {
        return new Token(known.token(), false);
      }
      String t = Files.readString(path).trim();
      String value = t.isEmpty() ? null : t.lines().findFirst().orElse(null);
      fileToken = new FileToken(file, a.lastModifiedTime(), a.size(), a.fileKey(), value);
      return new Token(value, false);
    } catch (IOException | RuntimeException e) {
      boolean kept = known != null && known.path().equals(file) && known.token() != null;
      long now = System.nanoTime();
      if (unreadableLogged == 0 || now - unreadableLogged > 60_000_000_000L) {
        unreadableLogged = now;
        log.error("GOVERNANCE_TOKEN_FILE can't be read ({}): {}", e.getClass().getSimpleName(), kept
            ? "the token read from it before stays in use"
            : "the governance console can't be asked until it can, and governed groups can't be requested");
      }
      return kept ? new Token(known.token(), false) : new Token(null, true);
    }
  }

  /**
   * What is wrong with GOVERNANCE_URL, for the start-up check: it must be an https address, or http
   * to a loopback address, or http with GOVERNANCE_ALLOW_HTTP=true. Empty when it is unset or fine.
   */
  public List<String> problems() {
    List<String> out = new ArrayList<>();
    if (url == null || url.isBlank()) return out;
    URI u;
    try {
      u = URI.create(url.trim());
    } catch (IllegalArgumentException e) {
      out.add("GOVERNANCE_URL is not a valid address");
      return out;
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (u.getHost() == null || !(scheme.equals("https") || scheme.equals("http"))) {
      out.add("GOVERNANCE_URL must be an https address, such as https://syncd.example.com");
    } else if (!secureTransport()) {
      out.add("GOVERNANCE_URL is http, which would send the console's API token unencrypted: use https (http is accepted for"
          + " a loopback address only, or with GOVERNANCE_ALLOW_HTTP=true when something else encrypts the traffic)");
    }
    return out;
  }

  /**
   * Whether the token may be sent to GOVERNANCE_URL: https, http to a loopback address, or http
   * with GOVERNANCE_ALLOW_HTTP=true.
   */
  public boolean secureTransport() {
    try {
      URI u = URI.create(base());
      String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
      if (u.getHost() == null) return false;
      if (scheme.equals("https")) return true;
      return scheme.equals("http") && (allowHttp || loopback(u.getHost()));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** Whether the console is reached over http, which only GOVERNANCE_ALLOW_HTTP permits for a host other than loopback. */
  public boolean plainHttpAllowed() {
    try {
      URI u = URI.create(base());
      return "http".equalsIgnoreCase(u.getScheme()) && u.getHost() != null && !loopback(u.getHost()) && allowHttp;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** A literal loopback address or localhost; no name is looked up. */
  static boolean loopback(String host) {
    String h = host.toLowerCase(Locale.ROOT);
    if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
    if (h.equals("localhost") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) return true;
    return h.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
  }

  public boolean enabled() {
    return url != null && !url.isBlank() && !systemMap().isEmpty() && configured();
  }

  /** The console's address without a trailing slash. */
  public String base() {
    return url == null ? "" : url.trim().replaceAll("/+$", "");
  }

  /** Where a request is followed in the console. */
  public String requestLink(String requestId) {
    String root = portalUrl != null && !portalUrl.isBlank() ? portalUrl.trim().replaceAll("/+$", "") : base();
    return root + "/my/requests/" + requestId;
  }

  Map<String, String> systemMap() {
    Map<String, String> out = new LinkedHashMap<>();
    if (systems == null) return out;
    for (String pair : systems.split("[;,]")) {
      int eq = pair.indexOf('=');
      if (eq <= 0) continue;
      String dir = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT);
      String sys = pair.substring(eq + 1).trim();
      if (!dir.isEmpty() && !sys.isEmpty()) out.put(dir, sys);
    }
    return out;
  }

  /**
   * The governance systems that more than one of these directories map to, each with its
   * directories. Requests go to the console as the user's login ({@code on_behalf_of}), so in such a
   * system two directories' users with the same login are one person to the console (GRP-19).
   */
  public Map<String, List<String>> sharedSystems(Collection<String> directoryIds) {
    Map<String, List<String>> bySystem = new LinkedHashMap<>();
    for (String id : directoryIds) {
      String system = systemFor(id);
      if (system != null) bySystem.computeIfAbsent(system, k -> new ArrayList<>()).add(id);
    }
    bySystem.values().removeIf(dirs -> dirs.size() < 2);
    return bySystem;
  }

  /** The governance system of a directory, or null when it is not governed. */
  public String systemFor(String directoryId) {
    if (url == null || url.isBlank()) return null;
    // The directory first: one that is not governed never needs the token (P2-GRP-14).
    Map<String, String> map = systemMap();
    String key = directoryId == null ? "" : directoryId.toLowerCase(Locale.ROOT);
    String system = map.containsKey(key) ? map.get(key) : map.get("*");
    return system != null && configured() ? system : null;
  }
}
