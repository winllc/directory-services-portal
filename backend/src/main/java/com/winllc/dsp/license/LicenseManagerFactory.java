package com.winllc.dsp.license;

import com.enssolutions.license.LicenseManager;

/**
 * Makes the portal's {@link LicenseManager}. {@link Licensing} asks for a new one after the
 * recorded clock time is reset (LIC-01): a manager keeps the latest time it read for up to an
 * hour, and the library has no way to make it read again.
 */
@FunctionalInterface
public interface LicenseManagerFactory {
  LicenseManager create();
}
