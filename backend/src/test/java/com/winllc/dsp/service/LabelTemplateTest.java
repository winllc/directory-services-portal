package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.ldap.SchemaMapper;
import com.winllc.dsp.model.DirectoryEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * P2-ENT-04 and P2-ENT-05: two fixed expressions that took time quadratic and cubic in the length
 * of a run of white space, on a request thread: a drop-down's label built from a directory value,
 * and the start of a definition in pasted schema text.
 */
class LabelTemplateTest {
  static DirectoryEntry entry(String cn, String mail) {
    return new DirectoryEntry("uid=a,dc=x", Map.of("cn", List.of(cn), "mail", List.of(mail)));
  }

  /** The clean-up as it was before, to compare with. */
  static String before(String s) {
    return s.replaceAll("\\(\\s*\\)|\\[\\s*]|<\\s*>", "")
        .replaceAll("\\s+([,;:])", "$1")
        .replaceAll("([,;:\\-–—|/])\\s*$", "")
        .replaceAll("^\\s*([,;:\\-–—|/])", "")
        .replaceAll("\\s{2,}", " ")
        .trim();
  }

  @Test
  void aLongRunOfWhiteSpaceInAValueCostsNoMoreThanAShortOne() {
    assertThat(DirectoryOptions.applyTemplate("{cn} ({mail})", entry("a" + " ".repeat(400) + "b", "m@example.com"))).isEqualTo("a b (m@example.com)");
    // Warm up, then one label from a value that took about a minute and a half before.
    for (int i = 0; i < 200; i++) DirectoryOptions.applyTemplate("{cn} ({mail})", entry("a  b", "m@example.com"));
    long start = System.nanoTime();
    String label = DirectoryOptions.applyTemplate("{cn} ({mail})", entry("a" + " ".repeat(100_000) + "b", "m@example.com"));
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(100);
    // Cut to what a label shows: the value's first characters, then the sign that there is more.
    assertThat(label).isEqualTo("a … (m@example.com)");
  }

  @Test
  void aValueIsCutAtWhatALabelShowsAndNeverInsideACharacter() {
    String exact = "x".repeat(DirectoryOptions.MAX_LABEL_VALUE);
    assertThat(DirectoryOptions.applyTemplate("{cn}", entry(exact, "m"))).isEqualTo(exact);
    assertThat(DirectoryOptions.applyTemplate("{cn}", entry(exact + "y", "m"))).isEqualTo(exact + "…");
    // A character of two units across the cut is left out whole.
    String astral = "x".repeat(DirectoryOptions.MAX_LABEL_VALUE - 1) + "😀" + "tail";
    assertThat(DirectoryOptions.applyTemplate("{cn}", entry(astral, "m"))).isEqualTo("x".repeat(DirectoryOptions.MAX_LABEL_VALUE - 1) + "…");
  }

  @Test
  void labelsAreWhatTheyWere() {
    Random random = new Random(20261222);
    String[] pieces = {"a", "b", "Ada", " ", "  ", "\t", "\n", " \t ", ",", ";", ":", "-", "–", "—", "|", "/", "(", ")", "[", "]", "<", ">", "()", "( )",
        "[ ]", "<  >", " ,", " ;", " :", ", ", "- ", " -", "  ,  ", "( ) ( )", " ()", "() "};
    String[] templates = {"{cn} ({mail})", "{cn}, {mail}", "{mail}: {cn}", "{cn} <{mail}>", "[{mail}] {cn} - {mail}", "{cn} | {mail} /", "- {cn}{mail}",
        " {cn}  {mail} ", "{cn}"};
    List<String> differ = new ArrayList<>();
    for (int i = 0; i < 200_000; i++) {
      StringBuilder cn = new StringBuilder();
      StringBuilder mail = new StringBuilder();
      for (int k = random.nextInt(8); k > 0; k--) cn.append(pieces[random.nextInt(pieces.length)]);
      for (int k = random.nextInt(4); k > 0; k--) mail.append(pieces[random.nextInt(pieces.length)]);
      String template = templates[random.nextInt(templates.length)];
      String was = before(template.replace("{cn}", cn).replace("{mail}", mail));
      String is = DirectoryOptions.applyTemplate(template, entry(cn.toString(), mail.toString()));
      if (!was.equals(is) && differ.size() < 5) differ.add("\"" + template + "\" cn=\"" + cn + "\" mail=\"" + mail + "\": was \"" + was + "\", is \"" + is + "\"");
    }
    assertThat(differ).isEmpty();
  }

  @Test
  void schemaTextWithAKeywordAndALongRunOfSpacesIsReadAtOnce() {
    SchemaMapper.parseText("objectclass ( 1.2.3 NAME 'warm' SUP top )", "custom");
    long start = System.nanoTime();
    // 2,000 spaces took 20 s before; the request's limit is 2,000,000 characters.
    SchemaMapper.ParsedText none = SchemaMapper.parseText("objectclass" + " ".repeat(200_000) + "x", "custom");
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1_000);
    assertThat(none.attributeTypes()).isEmpty();
    assertThat(none.objectClasses()).isEmpty();
    // The forms it reads are read as before: with and without a colon, an index, and spaces between.
    for (String text : List.of("objectclass ( 1.2.3 NAME 'a' SUP top )", "objectClasses: ( 1.2.3 NAME 'a' SUP top )",
        "olcObjectClasses: {4}( 1.2.3 NAME 'a' SUP top )", "objectclass  :  {12}  ( 1.2.3 NAME 'a' SUP top )", "OBJECTCLASS( 1.2.3 NAME 'a' SUP top )")) {
      assertThat(SchemaMapper.parseText(text, "custom").objectClasses()).as(text).hasSize(1);
    }
    assertThat(SchemaMapper.parseText("attributetype ( 1.2.4 NAME 'b' SYNTAX 1.3.6.1.4.1.1466.115.121.1.15 )", "custom").attributeTypes()).hasSize(1);
  }
}
