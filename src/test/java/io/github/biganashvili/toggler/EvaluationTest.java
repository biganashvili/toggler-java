package io.github.biganashvili.toggler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Value;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EvaluationTest {
  private static final String BOOTSTRAP = "{\"version\":3,\"flags\":{"
      + "\"new-checkout\":{\"type\":\"boolean\",\"value\":true},"
      + "\"banner\":{\"type\":\"string\",\"value\":\"Welcome\"},"
      + "\"max-upload-mb\":{\"type\":\"number\",\"value\":50},"
      + "\"ratio\":{\"type\":\"number\",\"value\":0.25},"
      + "\"big\":{\"type\":\"number\",\"value\":10000000000},"
      + "\"limits\":{\"type\":\"object\",\"value\":{\"tiers\":[\"free\",\"pro\"],\"max\":3,\"note\":null}}}}";
  private static final ImmutableContext CTX = new ImmutableContext();

  private TogglerProvider p;

  /** A provider serving the bootstrap; nothing listens at its URL. */
  @BeforeEach
  void ready() throws Exception {
    p = new TogglerProvider(TogglerOptions.builder("http://127.0.0.1:1", "ffs_test").bootstrap(BOOTSTRAP).usageReporting(false).build());
    p.initialize(CTX);
  }

  @AfterEach
  void close() {
    p.shutdown();
  }

  private static <T> void assertStatic(T value, ProviderEvaluation<T> d) {
    assertEquals(value, d.getValue());
    assertEquals("STATIC", d.getReason());
    assertNull(d.getErrorCode());
  }

  private static <T> void assertError(T def, ErrorCode code, ProviderEvaluation<T> d) {
    assertEquals(def, d.getValue());
    assertEquals("ERROR", d.getReason());
    assertEquals(code, d.getErrorCode());
  }

  @Test
  void servesEachTypeWithReasonStatic() {
    assertStatic(true, p.getBooleanEvaluation("new-checkout", false, CTX));
    assertStatic("Welcome", p.getStringEvaluation("banner", "", CTX));
    assertStatic(50, p.getIntegerEvaluation("max-upload-mb", 0, CTX));
    assertStatic(50L, p.getLongEvaluation("max-upload-mb", 0L, CTX));
    assertStatic(10_000_000_000L, p.getLongEvaluation("big", 0L, CTX));
    assertStatic(50.0, p.getDoubleEvaluation("max-upload-mb", 0.0, CTX));
    assertStatic(0.25, p.getDoubleEvaluation("ratio", 0.0, CTX));
    Value limits = p.getObjectEvaluation("limits", new Value(), CTX).getValue();
    assertEquals(List.of(new Value("free"), new Value("pro")), limits.asStructure().getValue("tiers").asList());
    assertEquals(3, limits.asStructure().getValue("max").asInteger());
    assertEquals(true, limits.asStructure().getValue("note").isNull());
  }

  @Test
  void returnsAFreshObjectEachTime() {
    Value first = p.getObjectEvaluation("limits", new Value(), CTX).getValue();
    ((dev.openfeature.sdk.MutableStructure) first.asStructure()).add("max", 99);
    assertEquals(3, p.getObjectEvaluation("limits", new Value(), CTX).getValue().asStructure().getValue("max").asInteger());
  }

  @Test
  void returnsTheDefaultWithTypeMismatchForTheWrongType() {
    assertError("x", ErrorCode.TYPE_MISMATCH, p.getStringEvaluation("new-checkout", "x", CTX));
    assertError(7.0, ErrorCode.TYPE_MISMATCH, p.getDoubleEvaluation("banner", 7.0, CTX));
    assertError(false, ErrorCode.TYPE_MISMATCH, p.getBooleanEvaluation("limits", false, CTX));
    Value def = new Value("d");
    assertError(def, ErrorCode.TYPE_MISMATCH, p.getObjectEvaluation("max-upload-mb", def, CTX));
    // Not a whole number, or too big for the type.
    assertError(1, ErrorCode.TYPE_MISMATCH, p.getIntegerEvaluation("ratio", 1, CTX));
    assertError(1, ErrorCode.TYPE_MISMATCH, p.getIntegerEvaluation("big", 1, CTX));
    assertError(1L, ErrorCode.TYPE_MISMATCH, p.getLongEvaluation("ratio", 1L, CTX));
  }

  @Test
  void returnsTheDefaultWithFlagNotFoundForAFlagNotInTheSnapshot() {
    for (String key : new String[] {"missing", "", null}) {
      assertError(true, ErrorCode.FLAG_NOT_FOUND, p.getBooleanEvaluation(key, true, CTX));
    }
  }

  @Test
  void returnsTheDefaultWithProviderNotReadyBeforeAnySnapshot() {
    TogglerProvider cold = new TogglerProvider(TogglerOptions.builder("http://127.0.0.1:1", "ffs_test").build());
    assertError(false, ErrorCode.PROVIDER_NOT_READY, cold.getBooleanEvaluation("new-checkout", false, CTX));
    cold.shutdown();
  }
}
