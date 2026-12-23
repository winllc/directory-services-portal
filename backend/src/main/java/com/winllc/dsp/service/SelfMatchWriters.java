package com.winllc.dsp.service;

import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.schema.SelfMatchCheck;
import com.winllc.dsp.store.StoreData;
import org.springframework.stereotype.Component;

/**
 * Who may write what, as {@link SelfMatchCheck} asks it (P2-ENT-02): the stored grants, how this
 * installation compares directory references, and whether it accepts that people with a write
 * grant can change attributes self service matches by (SELF_MATCH_TRUST_WRITERS).
 */
@Component
public class SelfMatchWriters {
  private final PortalProperties props;
  private final Directories directories;

  public SelfMatchWriters(PortalProperties props, Directories directories) {
    this.props = props;
    this.directories = directories;
  }

  public SelfMatchCheck.Writers of(StoreData config) {
    return new SelfMatchCheck.Writers(config.grants, directories::same, props.isSelfMatchTrustWriters());
  }

  /** The same, without the installation's acceptance: what would be refused if it were not given. */
  public SelfMatchCheck.Writers untrusted(StoreData config) {
    return new SelfMatchCheck.Writers(config.grants, directories::same, false);
  }

  public boolean trusted() {
    return props.isSelfMatchTrustWriters();
  }
}
