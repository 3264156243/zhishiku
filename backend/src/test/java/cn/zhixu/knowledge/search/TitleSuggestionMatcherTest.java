package cn.zhixu.knowledge.search;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Locale;
import org.junit.jupiter.api.Test;

class TitleSuggestionMatcherTest {
  @Test
  void acceptsSingleReplacementInsertionDeletionAndAdjacentTransposition() {
    assertTrue(TitleSuggestionMatcher.similar("差泼报销", "企业差旅报销制度"));
    assertTrue(TitleSuggestionMatcher.similar("差旅报肖", "差旅报销制度"));
    assertTrue(TitleSuggestionMatcher.similar("onbaording", "Onboarding guide"));
    assertTrue(TitleSuggestionMatcher.similar("onbording", "Onboarding guide"));
    assertTrue(TitleSuggestionMatcher.similar("onboarrding", "Onboarding guide"));
    assertFalse(TitleSuggestionMatcher.similar("差错报肖", "差旅报销制度"));
    assertFalse(TitleSuggestionMatcher.similar("并购方案", "差旅报销制度"));
  }

  @Test
  void twoCharacterProbeRequiresTheSameFirstCharacter() {
    assertTrue(TitleSuggestionMatcher.similar("报肖", "差旅报销制度"));
    assertFalse(TitleSuggestionMatcher.similar("购销", "差旅报销制度"));
    assertFalse(TitleSuggestionMatcher.similar("旅差", "差异制度"));
  }

  @Test
  void codePointsAreNotSplitIntoSurrogates() {
    assertTrue(TitleSuggestionMatcher.similar("甲𠮷报销", "甲𠮷报肖制度"));
    assertTrue(TitleSuggestionMatcher.similar("甲😀报销", "甲😀报肖制度"));
    assertFalse(TitleSuggestionMatcher.similar("😀😁", "😀😂"));
  }

  @Test
  void boundsAndLetterRequirementAreConservative() {
    assertFalse(TitleSuggestionMatcher.similar("差", "差旅报销"));
    assertFalse(TitleSuggestionMatcher.similar("!?", "!x"));
    assertFalse(TitleSuggestionMatcher.similar("a".repeat(33), "a".repeat(33)));
    assertTrue(TitleSuggestionMatcher.similar("alpha", "a".repeat(390) + "alpha"));
    assertFalse(TitleSuggestionMatcher.similar("alpha", "a".repeat(401) + "alpha"));
  }

  @Test
  void matchingDoesNotDependOnProcessLocale() {
    Locale previous = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      assertTrue(TitleSuggestionMatcher.similar("INVOCE", "Invoice policy"));
    } finally {
      Locale.setDefault(previous);
    }
  }
}
