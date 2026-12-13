package com.winllc.dsp.cluster;

import jakarta.servlet.http.HttpServletRequest;

/** Told, with the shared database, once Spring Session has saved the session of a request. */
public interface SessionSaved {
  void sessionSaved(HttpServletRequest request);
}
