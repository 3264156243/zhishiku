package cn.zhixu.knowledge.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Configuration identity, not a claim that a provider has pinned model weights. */
public record EmbeddingProfile(String provider, String model, int dimensions) {
  public static final int MIN_DIMENSIONS = 128;
  public static final int MAX_DIMENSIONS = 4096;
  public static final String REPRESENTATION = "float32-be-l2-v1";

  public EmbeddingProfile {
    if (provider == null
        || !provider.matches("[a-z][a-z0-9-]{0,63}")
        || model == null
        || !model.matches("[A-Za-z0-9][A-Za-z0-9._:/@+\\-]{0,119}")
        || dimensions < MIN_DIMENSIONS
        || dimensions > MAX_DIMENSIONS) {
      throw new IllegalArgumentException("Invalid embedding profile");
    }
  }

  public int vectorBytes() {
    return dimensions * Float.BYTES;
  }

  public String identity() {
    String canonical =
        "embedding-profile-v1\n"
            + provider
            + "\n"
            + model
            + "\n"
            + dimensions
            + "\n"
            + REPRESENTATION;
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
