package cn.zhixu.knowledge.model;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EmbeddingVectorsTest {
  private static EmbeddingProfile profile(int dimensions) {
    return new EmbeddingProfile("fixture", "example/model", dimensions);
  }

  @ParameterizedTest
  @ValueSource(ints = {128, 768, 1024, 1536, 4096})
  void roundTripsExplicitDimensionsWithLegacyBigEndianBytes(int dimensions) {
    var profile = profile(dimensions);
    float[] input = new float[dimensions];
    Arrays.fill(input, -3.5f);
    input[0] = 8;
    float[] normalized = EmbeddingVectors.normalize(profile, input);
    assertEquals(8, input[0]);
    byte[] encoded = EmbeddingVectors.encode(profile, normalized);
    var oldFormat = ByteBuffer.allocate(dimensions * 4);
    for (float value : normalized) oldFormat.putFloat(value);
    assertArrayEquals(oldFormat.array(), encoded);
    assertArrayEquals(normalized, EmbeddingVectors.decode(profile, encoded));
    assertEquals(1, EmbeddingVectors.similarity(profile, normalized, profile, encoded), 0.000001);
    normalized[0] = 0;
    assertNotEquals(0, EmbeddingVectors.decode(profile, encoded)[0]);
  }

  @Test
  void profileIdentityIsStableAndSeparatesProvidersModelsAndDimensions() {
    var first = profile(1024);
    assertEquals(first.identity(), profile(1024).identity());
    assertTrue(first.identity().matches("[a-f0-9]{64}"));
    assertNotEquals(first.identity(), profile(768).identity());
    assertNotEquals(
        first.identity(), new EmbeddingProfile("other", first.model(), 1024).identity());
    assertNotEquals(
        first.identity(), new EmbeddingProfile("fixture", "example/Model", 1024).identity());
  }

  @Test
  void rejectsMalformedProfilesWithoutEmbeddingInputInError() {
    for (String name : new String[] {"", "a\nb", " model", "a".repeat(121), "密钥"})
      assertThrows(
          IllegalArgumentException.class, () -> new EmbeddingProfile("fixture", name, 1024));
    assertThrows(
        IllegalArgumentException.class, () -> new EmbeddingProfile("HTTPS://host", "model", 1024));
    assertThrows(
        IllegalArgumentException.class, () -> new EmbeddingProfile("fixture", "model", 127));
    assertThrows(
        IllegalArgumentException.class, () -> new EmbeddingProfile("fixture", "model", 4097));
  }

  @Test
  void rejectsSameDimensionVectorsFromDifferentModelOrProvider() {
    var profile = profile(1024);
    float[] vector = new float[1024];
    vector[0] = 1;
    byte[] bytes = EmbeddingVectors.encode(profile, vector);
    for (var other :
        new EmbeddingProfile[] {
          new EmbeddingProfile("fixture", "other/model", 1024),
          new EmbeddingProfile("other", profile.model(), 1024),
          profile(768)
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> EmbeddingVectors.similarity(profile, vector, other, bytes));
    }
  }

  @Test
  void rejectsTruncatedExtraAndWrongDimensionStorage() {
    var profile = profile(1024);
    for (int bytes : new int[] {0, 4095, 4097, 3072})
      assertThrows(
          IllegalArgumentException.class, () -> EmbeddingVectors.decode(profile, new byte[bytes]));
    assertThrows(IllegalArgumentException.class, () -> EmbeddingVectors.decode(profile, null));
    assertThrows(
        IllegalArgumentException.class, () -> EmbeddingVectors.normalize(profile, new float[768]));
  }

  @Test
  void rejectsNonFiniteZeroAndUnnormalizedVectors() {
    var profile = profile(128);
    for (float invalid :
        new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0, 2}) {
      float[] vector = new float[128];
      vector[0] = invalid;
      assertThrows(IllegalArgumentException.class, () -> EmbeddingVectors.encode(profile, vector));
      var bytes = ByteBuffer.allocate(512).putFloat(invalid).array();
      assertThrows(IllegalArgumentException.class, () -> EmbeddingVectors.decode(profile, bytes));
    }
    assertThrows(
        IllegalArgumentException.class, () -> EmbeddingVectors.normalize(profile, new float[128]));
    assertThrows(IllegalArgumentException.class, () -> EmbeddingVectors.requireUnit(profile, null));
  }

  @Test
  void normalizesExtremeFiniteValuesWithoutOverflowOrUnderflow() {
    for (float value : new float[] {Float.MAX_VALUE, Float.MIN_VALUE, -Float.MAX_VALUE}) {
      float[] vector = new float[128];
      vector[0] = value;
      float[] result = EmbeddingVectors.normalize(profile(128), vector);
      assertEquals(value > 0 ? 1 : -1, result[0]);
      EmbeddingVectors.requireUnit(profile(128), result);
    }
  }

  @Test
  void preservesNegativeAndOrthogonalSimilarity() {
    var profile = profile(128);
    float[] query = new float[128];
    query[0] = 1;
    float[] opposite = new float[128];
    opposite[0] = -1;
    float[] orthogonal = new float[128];
    orthogonal[1] = 1;
    assertEquals(
        -1,
        EmbeddingVectors.similarity(
            profile, query, profile, EmbeddingVectors.encode(profile, opposite)));
    assertEquals(
        0,
        EmbeddingVectors.similarity(
            profile, query, profile, EmbeddingVectors.encode(profile, orthogonal)));
  }
}
