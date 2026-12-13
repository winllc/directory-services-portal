package com.winllc.dsp;

/** Signed test licenses for tests outside this package (the builder is package-private). */
public final class TestLicenseText {
  /** The key the test licenses are signed with. */
  public static final String PUBLIC_KEY = TestLicenses.TEST_PUBLIC_KEY;

  private TestLicenseText() {}

  /** A subscription with every feature that ends in this many days, with 30 days' grace. */
  public static String endingIn(long days) {
    return TestLicenses.license().days(days).graceDays(30).sign();
  }
}
