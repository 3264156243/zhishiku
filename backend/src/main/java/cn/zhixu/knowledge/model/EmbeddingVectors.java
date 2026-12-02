package cn.zhixu.knowledge.model;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Shared wire/storage contract. Never guesses a model from vector length. */
public final class EmbeddingVectors {
  private EmbeddingVectors() {}

  public static float[] normalize(EmbeddingProfile profile, float[] values) {
    double squared = squaredNorm(profile, values);
    if (squared == 0) throw new IllegalArgumentException("Zero embedding vector");
    double norm = Math.sqrt(squared);
    float[] result = new float[values.length];
    for (int i = 0; i < values.length; i++) result[i] = (float) (values[i] / norm);
    requireUnit(profile, result);
    return result;
  }

  public static void requireUnit(EmbeddingProfile profile, float[] values) {
    double squared = squaredNorm(profile, values);
    if (squared < 0.99 || squared > 1.01)
      throw new IllegalArgumentException("Embedding vector is not normalized");
  }

  private static double squaredNorm(EmbeddingProfile profile, float[] values) {
    if (profile == null || values == null || values.length != profile.dimensions())
      throw new IllegalArgumentException("Embedding dimensions do not match profile");
    double squared = 0;
    for (float value : values) {
      if (!Float.isFinite(value)) throw new IllegalArgumentException("Non-finite embedding vector");
      squared += (double) value * value;
    }
    return squared;
  }

  public static byte[] encode(EmbeddingProfile profile, float[] values) {
    requireUnit(profile, values);
    var buffer = ByteBuffer.allocate(profile.vectorBytes()).order(ByteOrder.BIG_ENDIAN);
    for (float value : values) buffer.putFloat(value);
    return buffer.array();
  }

  public static float[] decode(EmbeddingProfile profile, byte[] bytes) {
    if (profile == null || bytes == null || bytes.length != profile.vectorBytes())
      throw new IllegalArgumentException("Embedding byte length does not match profile");
    var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    float[] values = new float[profile.dimensions()];
    for (int i = 0; i < values.length; i++) values[i] = buffer.getFloat();
    requireUnit(profile, values);
    return values;
  }

  public static double similarity(
      EmbeddingProfile queryProfile,
      float[] query,
      EmbeddingProfile candidateProfile,
      byte[] candidate) {
    if (queryProfile == null || !queryProfile.equals(candidateProfile))
      throw new IllegalArgumentException("Incompatible embedding profiles");
    requireUnit(queryProfile, query);
    float[] values = decode(candidateProfile, candidate);
    double score = 0;
    for (int i = 0; i < values.length; i++) score += (double) query[i] * values[i];
    return score;
  }
}
