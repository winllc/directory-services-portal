package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.analysis.AnalysisDefinition;
import com.winllc.dsp.metrics.Dashboard;
import com.winllc.dsp.metrics.MetricWidget;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.store.StoreData;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** P2-SEC-01: the stored patterns that are no longer run are named at startup. */
class StoredPatternNoticesTest {
  static final JsonMapper MAPPER = JsonMapper.builder().build();

  static FormField field(String attribute, String label, String pattern) {
    return new FormField(attribute, attribute, label, null, "text", false, false, false, false, null, pattern, null, null, null, null, null, null);
  }

  static MetricWidget chart(String title, String pattern) {
    return new MetricWidget("w", title, null, "def", null, "distribution", "mail", "regex", pattern, null, null, null, null, null, null, null, null,
        null, null, "table", null);
  }

  @Test
  void patternsThatAreNotRunAreNamed() {
    String nested = "(?<!(?<!\\zb{0,30})\\zb{0,30})b";
    StoreData data = new StoreData();
    data.forms.add(new FormDefinition("f1", "Staff", null, List.of("inetOrgPerson"), "uid", List.of(
        field("uid", "User id", "[a-z]+"), field("employeeNumber", "Number", nested), field("title", "Title", "(\\w*)+"),
        field("ou", "Unit", "(?<!\\.)[a-z]+"), field("l", "City", "(")), null, null));
    data.dashboards.add(new Dashboard("d1", "Overview", null, true, List.of(chart("Domains", "@(.+)$"), chart("Names", "(?<=\\w+) (\\w+)")), null, null));
    AnalysisDefinition analysis = MAPPER.convertValue(java.util.Map.of("id", "a1", "name", "Quality", "type", "quality",
        "sources", List.of(java.util.Map.of("definitionId", "def")),
        "quality", java.util.Map.of("rules", List.of(
            java.util.Map.of("attribute", "mail", "type", "pattern", "pattern", nested),
            java.util.Map.of("attribute", "cn", "type", "pattern", "pattern", "[A-Z].*"),
            java.util.Map.of("attribute", "sn", "type", "required")))), AnalysisDefinition.class);
    data.analyses.add(analysis);

    List<String> notices = StoredPatternNotices.notices(data);
    assertThat(notices).hasSize(3);
    assertThat(notices.get(0)).contains("Form \"Staff\"", "field \"Number\" (employeeNumber)", "NOT APPLIED", "inside another lookaround");
    assertThat(notices.get(1)).contains("Dashboard \"Overview\"", "chart \"Names\"", "needs a longest length");
    assertThat(notices.get(2)).contains("Analysis \"Quality\"", "rule on mail", "inside another lookaround");
    assertThat(StoredPatternNotices.notices(new StoreData())).isEmpty();
  }

  /**
   * P2-ENT-09: a directory filter that tests a password attribute, stored before such filters were
   * refused, is still used and was named nowhere; the next save of the directory was refused
   * without the administrator having touched the filter.
   */
  @Test
  void storedDirectoryFiltersThatTestPasswordsAreNamed() {
    StoreData data = new StoreData();
    data.definitions.add(MAPPER.convertValue(java.util.Map.of("id", "d1", "name", "Staff", "everyoneCanRead", false, "filter", "(&(objectClass=person)(userPassword=a*))"),
        com.winllc.dsp.model.DirectoryDefinition.class));
    data.definitions.add(MAPPER.convertValue(java.util.Map.of("id", "d2", "name", "Teams", "everyoneCanRead", false, "filter", "(objectClass=groupOfNames)",
        "groups", java.util.Map.of("enabled", true, "requireReason", false, "allowLeave", false, "requestFilter", "( userPassword =x)",
            "openFilter", "(:caseExactMatch:=secret)")),
        com.winllc.dsp.model.DirectoryDefinition.class));
    data.definitions.add(MAPPER.convertValue(java.util.Map.of("id", "d3", "name", "Devices", "everyoneCanRead", false, "filter", "(objectClass=device)"),
        com.winllc.dsp.model.DirectoryDefinition.class));

    List<String> notices = StoredPatternNotices.notices(data);
    assertThat(notices).hasSize(3);
    assertThat(notices.get(0)).contains("Directory \"Staff\"", "its filter", "userPassword", "STILL USED");
    assertThat(notices.get(1)).contains("Directory \"Teams\"", "group request filter", "userPassword");
    assertThat(notices.get(2)).contains("Directory \"Teams\"", "group open-access filter", "every attribute");
  }
}
