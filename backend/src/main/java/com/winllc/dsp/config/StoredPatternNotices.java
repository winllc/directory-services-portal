package com.winllc.dsp.config;

import com.winllc.dsp.analysis.AnalysisDefinition;
import com.winllc.dsp.ldap.Filters;
import com.winllc.dsp.metrics.Dashboard;
import com.winllc.dsp.metrics.MetricWidget;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.store.StoreData;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.util.SafeRegex;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Says at startup which stored patterns the server no longer runs, so that an upgrade doesn't change
 * what a form checks, or what a chart or an analysis shows, without a word (nothing fails to start).
 * And which stored directory filters would be refused if they were entered now.
 *
 * <p>A form field's pattern no time limit could stop is not applied: the field is saved unchecked
 * against it until an administrator changes the pattern. A chart's or an analysis rule's pattern the
 * checks refuse fails that chart or that analysis with a message.
 */
@Component
public class StoredPatternNotices {
  private static final Logger log = LoggerFactory.getLogger(StoredPatternNotices.class);
  /** Most notices logged: the rest are counted. */
  static final int MAX_NOTICES = 50;

  private final ConfigStore store;

  public StoredPatternNotices(ConfigStore store) {
    this.store = store;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void report() {
    List<String> notices;
    try {
      notices = notices(store.snapshot());
    } catch (RuntimeException e) {
      log.warn("The stored patterns could not be checked at startup: {}", LogSafe.of(String.valueOf(e.getMessage())));
      return;
    }
    notices.stream().limit(MAX_NOTICES).forEach(n -> log.warn("{}", LogSafe.of(n)));
    if (notices.size() > MAX_NOTICES) log.warn("... and {} more stored patterns or filters to look at", notices.size() - MAX_NOTICES);
  }

  /** One line for each stored pattern that is not run, or that fails where it is used. */
  static List<String> notices(StoreData data) {
    List<String> out = new ArrayList<>();
    for (FormDefinition form : data.forms) {
      if (form.fields() == null) continue;
      for (FormField f : form.fields()) {
        String problem = f.pattern() == null ? null : SafeRegex.storedProblem(f.pattern());
        if (problem != null) {
          out.add("Form \"" + form.name() + "\", field \"" + f.label() + "\" (" + f.attribute() + "): its validation pattern is NOT APPLIED, values"
              + " are saved without that check. " + problem + ". Change the pattern in the form editor.");
        }
      }
    }
    for (Dashboard d : data.dashboards) {
      if (d.widgets() == null) continue;
      for (MetricWidget w : d.widgets()) {
        String problem = "regex".equals(w.transform()) ? refused(w.transformArg()) : null;
        if (problem != null) {
          out.add("Dashboard \"" + d.name() + "\", chart \"" + w.title() + "\": its pattern is not accepted, the chart shows an error. " + problem);
        }
      }
    }
    for (AnalysisDefinition a : data.analyses) {
      if (a.quality() == null || a.quality().rules() == null) continue;
      for (AnalysisDefinition.Rule r : a.quality().rules()) {
        String problem = "pattern".equals(r.type()) ? refused(r.pattern()) : null;
        if (problem != null) {
          out.add("Analysis \"" + a.name() + "\", rule on " + r.attribute() + ": its pattern is not accepted, the analysis fails. " + problem);
        }
      }
    }
    for (DirectoryDefinition d : data.definitions) {
      storedFilter(out, d, "filter", d.filter());
      if (d.groups() != null) {
        storedFilter(out, d, "group request filter", d.groups().requestFilter());
        storedFilter(out, d, "group open-access filter", d.groups().openFilter());
      }
    }
    return out;
  }

  /**
   * A filter that tests a password attribute is refused when it is entered (P2-ENT-09); one stored
   * before that is still used as it is, and nothing said so. By the attribute's names only: the
   * directory's schema, which knows its aliases and OID, is not read at startup.
   */
  private static void storedFilter(List<String> out, DirectoryDefinition d, String which, String filter) {
    String tested;
    try {
      tested = EntryService.hiddenIn(filter, null);
    } catch (RuntimeException e) {
      return;
    }
    if (tested == null) return;
    out.add("Directory \"" + d.name() + "\": its " + which + " tests "
        + (Filters.EVERY_ATTRIBUTE.equals(tested) ? "every attribute, passwords included" : "the password attribute " + tested)
        + ". It was stored before such filters were refused and is STILL USED as it is; the directory's settings can't be saved again until the"
        + " filter is changed.");
  }

  /** Why a pattern a user would supply now is refused, or null. */
  private static String refused(String pattern) {
    if (pattern == null || pattern.isEmpty()) return null;
    try {
      SafeRegex.compile(pattern, false, false);
      return null;
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }
}
