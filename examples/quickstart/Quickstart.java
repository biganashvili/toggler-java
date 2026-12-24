import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EventDetails;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvent;
import io.github.biganashvili.toggler.Mode;
import io.github.biganashvili.toggler.TogglerOptions;
import io.github.biganashvili.toggler.TogglerProvider;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Shows the provider at work: it prints a flag's value and every change to it, as it happens, and
 * keeps going while the server is away. See "Quickstart" in the README.
 *
 * <pre>
 * TOGGLER_SDK_KEY=ffs_... ./mvnw -q test-compile exec:exec -Dexec.args="-cp %classpath Quickstart"
 * </pre>
 *
 * <p>TOGGLER_URL (default http://localhost:8080) and TOGGLER_FLAG (a boolean flag; default
 * new-checkout) point it elsewhere.
 */
public final class Quickstart {
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

  public static void main(String[] args) throws InterruptedException {
    String key = System.getenv("TOGGLER_SDK_KEY");
    if (key == null || key.isEmpty()) {
      System.err.println("set TOGGLER_SDK_KEY to an environment's SDK key");
      System.exit(1);
    }
    String url = System.getenv().getOrDefault("TOGGLER_URL", "http://localhost:8080");
    String flag = System.getenv().getOrDefault("TOGGLER_FLAG", "new-checkout");

    TogglerProvider provider = new TogglerProvider(TogglerOptions.builder(url, key)
        .mode(Mode.STREAMING) // changes arrive within seconds
        .build());
    OpenFeatureAPI api = OpenFeatureAPI.getInstance();
    Client client = api.getClient();

    // Print on every provider event: a change, going stale, coming back.
    for (ProviderEvent type : new ProviderEvent[] {ProviderEvent.PROVIDER_READY, ProviderEvent.PROVIDER_CONFIGURATION_CHANGED,
        ProviderEvent.PROVIDER_STALE, ProviderEvent.PROVIDER_ERROR}) {
      api.on(type, (EventDetails d) -> {
        if (!"toggler".equals(d.getProviderName())) return; // the default provider, before ours
        String why = type.name();
        if (d.getFlagsChanged() != null && !d.getFlagsChanged().isEmpty()) why += " " + d.getFlagsChanged();
        show(client, flag, why);
      });
    }

    // Register without waiting: the app starts even if the server is down.
    api.setProvider(provider);
    // Closing OpenFeature sends the last usage report.
    Runtime.getRuntime().addShutdownHook(new Thread(api::shutdown));

    show(client, flag, "start");
    for (;;) {
      Thread.sleep(10_000);
      show(client, flag, "");
    }
  }

  private static void show(Client client, String flag, String why) {
    FlagEvaluationDetails<Boolean> d = client.getBooleanDetails(flag, false);
    String reason = d.getErrorCode() == null ? d.getReason() : d.getReason() + ", " + d.getErrorCode();
    System.out.printf("%s  %s = %s  (%s; provider %s)  %s%n",
        LocalTime.now().format(TIME), flag, d.getValue(), reason, client.getProviderState(), why);
  }
}
