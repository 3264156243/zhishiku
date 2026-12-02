package cn.zhixu.knowledge.search;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MySqlFulltextCompatibilityTest {
  @Test
  void knownCrashingReleaseNeverEntersNativeFulltext() {
    assertFalse(FulltextSearchService.supportsNativeFulltext("8.0.17"));
    assertFalse(FulltextSearchService.supportsNativeFulltext("8.0.17-log"));
    assertFalse(FulltextSearchService.supportsNativeFulltext(null));
    assertFalse(FulltextSearchService.supportsNativeFulltext(""));
  }

  @Test
  void otherVersionsKeepExistingEngineSelectionWithoutClaimingAValidation() {
    assertTrue(FulltextSearchService.supportsNativeFulltext("8.0.36"));
    assertTrue(FulltextSearchService.supportsNativeFulltext("8.4.3"));
    assertTrue(FulltextSearchService.supportsNativeFulltext("8.0.170"));
  }
}
