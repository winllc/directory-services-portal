package com.winllc.dsp.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.analysis.AnalysisResult.Issue;
import com.winllc.dsp.analysis.AnalysisService.TopIssues;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ANA-10: the findings kept are the worst, whatever the order they were found in. */
class TopIssuesTest {
  @Test
  void theSameFindingsAreKeptWhateverTheOrder() {
    Issue e1 = new Issue("r", 0, "uid=b,dc=x", "b", "a", List.of(), "", "error");
    Issue e2 = new Issue("r", 0, "uid=a,dc=x", "a", "a", List.of(), "", "error");
    Issue w1 = new Issue("r", 0, "uid=0,dc=x", "0", "a", List.of(), "", "warning");
    Issue w2 = new Issue("r", 1, "uid=a,dc=x", "a", "a", List.of(), "", "warning");
    for (List<Issue> order : List.of(List.of(w1, w2, e1, e2), List.of(e2, e1, w2, w1), List.of(w2, e1, w1, e2))) {
      TopIssues top = new TopIssues(2);
      for (Issue i : order) if (top.wants(i.severity(), i.source(), i.dn())) top.add(i);
      assertThat(top.list()).containsExactlyInAnyOrder(e1, e2);
    }
    TopIssues three = new TopIssues(3);
    for (Issue i : List.of(w2, w1, e1, e2)) three.add(i);
    // Then by source and DN: of the warnings, source 0's.
    assertThat(three.list()).containsExactlyInAnyOrder(e1, e2, w1);
    assertThat(three.wants("warning", 1, "uid=z,dc=x")).isFalse();
    assertThat(three.wants("error", 9, "uid=z,dc=x")).isTrue();
  }
}
