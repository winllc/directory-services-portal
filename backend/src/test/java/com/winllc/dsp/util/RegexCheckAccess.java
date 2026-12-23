package com.winllc.dsp.util;

import java.lang.reflect.Method;

/** Parses a pattern as {@link RegexCheck} does, for tests of what it computes from the parsed form. */
final class RegexCheckAccess {
  private RegexCheckAccess() {}

  static RegexCheck.Node parse(String regex) {
    try {
      var constructor = RegexCheck.class.getDeclaredConstructor(String.class);
      constructor.setAccessible(true);
      Method alternation = RegexCheck.class.getDeclaredMethod("alternation");
      alternation.setAccessible(true);
      return (RegexCheck.Node) alternation.invoke(constructor.newInstance(regex));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
