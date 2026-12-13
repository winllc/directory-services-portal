package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.analysis.AnalysisDefinition;
import com.winllc.dsp.analysis.AnalysisDefinition.QualityOptions;
import com.winllc.dsp.analysis.AnalysisDefinition.Rule;
import com.winllc.dsp.analysis.AnalysisDefinition.Source;
import com.winllc.dsp.analysis.AnalysisResult;
import com.winllc.dsp.analysis.AnalysisService;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.schema.SchemaService;
import com.winllc.dsp.service.DataSources;
import com.winllc.dsp.service.EntryService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** ANA-10: when findings are capped, the ones kept are the worst, not the first ones scanned. */
class TopFindingsTest extends ApiTestSupport {
  static final SessionUser ADMIN = new SessionUser("admin", "uid=admin,ou=people,dc=example,dc=com", "Ada Admin", null, List.of(), true, "password", null);

  @Autowired DataSources sources;
  @Autowired EntryService entries;
  @Autowired SchemaService schema;
  @Autowired PortalProperties props;

  @Test
  void theFindingsKeptAreTheWorst() {
    int before = props.getMetrics().getMaxIssues();
    AnalysisService service;
    try {
      props.getMetrics().setMaxIssues(2);
      service = new AnalysisService(sources, entries, schema, props);
    } finally {
      props.getMetrics().setMaxIssues(before);
    }
    // Every entry fails the first rule (a warning, checked first for each entry); only carol's
    // fails the second (an error). Kept in scan order, the two findings were the first two warnings.
    Rule everyone = new Rule("no-room", "roomNumber", "required", null, null, null, null, null, null, null, "warning", null);
    Rule carol = new Rule("not-carol", "uid", "pattern", "^[^c].*", null, null, null, null, null, null, "error", null);
    AnalysisDefinition a = new AnalysisDefinition("an-top", "Top findings", null, "quality", List.of(new Source("def-staff", null, null, null)), null,
        new QualityOptions(false, List.of(everyone, carol)), null, null, null);
    AnalysisResult.Quality q = service.run(ADMIN, a).quality();

    assertThat(q.summary().errors() + q.summary().warnings()).isGreaterThan(2);
    assertThat(q.issuesTruncated()).isTrue();
    assertThat(q.issues()).hasSize(2);
    // carol's error is kept, whatever the order the directory returned the entries in.
    assertThat(q.issues()).anySatisfy(i -> {
      assertThat(i.severity()).isEqualTo("error");
      assertThat(i.dn()).startsWith("uid=carol,");
    });
  }
}
