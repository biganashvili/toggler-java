package io.github.biganashvili.toggler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class OptionsTest {
  @Test
  void requiresBaseUrlAndSdkKey() {
    assertThrows(IllegalArgumentException.class, () -> TogglerOptions.builder("", "k"));
    assertThrows(IllegalArgumentException.class, () -> TogglerOptions.builder("http://x", null));
  }

  @Test
  void rejectsNonPositiveDurationsAndBothBootstraps() {
    TogglerOptions.Builder b = TogglerOptions.builder("http://x", "k");
    assertThrows(IllegalArgumentException.class, () -> b.pollInterval(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> b.staleAfter(Duration.ofSeconds(-1)));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> TogglerOptions.builder("http://x", "k").bootstrap("{}").bootstrapFile(Path.of("f.json")).build());
    assertTrue(e.getMessage().contains("not both"));
  }

  @Test
  void hasTheSpecDefaults() {
    TogglerOptions o = TogglerOptions.builder("http://x/", "k").build();
    assertEquals("http://x", o.baseUrl.toString());
    assertEquals(Mode.POLLING, o.mode);
    assertEquals(Duration.ofSeconds(30), o.pollInterval);
    assertEquals(Duration.ofSeconds(10), o.requestTimeout);
    assertEquals(Duration.ofMinutes(5), o.staleAfter);
    assertTrue(o.usageReporting);
  }
}
