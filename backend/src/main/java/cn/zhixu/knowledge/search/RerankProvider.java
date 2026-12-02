package cn.zhixu.knowledge.search;

import java.util.List;
import java.util.Set;

/** Adapter boundary. A real adapter must be explicitly configured/approved; none ships enabled. */
public interface RerankProvider {
  String identity();

  Set<Long> approvedLibraries();

  record Request(
      String identity, String candidateFingerprint, String question, List<String> documents) {}

  record Rank(Integer index, Double score) {}

  record Response(String identity, String candidateFingerprint, List<Rank> ranks) {}

  Response score(Request request);
}
