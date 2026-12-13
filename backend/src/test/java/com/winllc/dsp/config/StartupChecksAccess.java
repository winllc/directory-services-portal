package com.winllc.dsp.config;

import com.winllc.dsp.groups.GovernanceProperties;

/** Package-private start-up checks, for tests in other packages. */
public final class StartupChecksAccess {
  private StartupChecksAccess() {}

  public static void checkGovernance(GovernanceProperties g) {
    StartupChecks.checkGovernance(g);
  }
}
