package com.example.agentflow.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationProperties;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * S16-23 guard: the framework's scheduled-task observation is suppressed by the shipped {@code
 * management.observations.enable} property, and the suppression is exact — it removes only the
 * {@code tasks.scheduled.execution} observation, never any other.
 *
 * <p>Spring Framework's built-in {@code @Scheduled} observation emits one ROOT span per tick (name
 * {@code task <bean>.<method>}) for all four schedulers; in the S16-06 spike window these were 72%
 * of all traces. Boot's lever is {@link ObservationProperties} bound from {@code
 * management.observations.*}: {@code PropertiesObservationFilterPredicate} consults the bound
 * {@code enable} map, and a false entry makes {@code Observation.createNotStarted} return a no-op
 * observation — no span exported, no timer meter recorded. One observation name covers all four
 * schedulers.
 *
 * <p>Three DB-free unit checks:
 *
 * <ol>
 *   <li><b>Binding</b> — the REAL {@code application.yml} (not a synthetic copy) flattens to the
 *       flat dotted key and binds it through the real {@link ObservationProperties} consumer type
 *       (plan OQ-2: a silently-unbound key would make the fix a no-op).
 *   <li><b>Suppression</b> — with the shipped property applied through Boot's real predicate class,
 *       the {@code tasks.scheduled.execution} observation is a no-op and exports no span to the
 *       in-memory OTel SDK, while the tick body still runs.
 *   <li><b>No collateral</b> — a differently-named observation is still reported (span exported),
 *       proving the exact key does not over-suppress.
 * </ol>
 */
class ScheduledObservationSuppressionTest {

  private static final String OBSERVATION_NAME = "tasks.scheduled.execution";

  // --- 1. The shipped YAML really binds (plan OQ-2) --------------------------------

  @Test
  void the_shipped_yml_binds_the_scheduled_task_observation_off() {
    StandardEnvironment environment = shippedEnvironment();
    // OQ-2: the shipped YAML form must flatten to the flat dotted property key — a
    // silently-unbound key would make the whole suppression a no-op.
    assertThat(environment.getProperty("management.observations.enable." + OBSERVATION_NAME))
        .as("the shipped YAML must produce the flat dotted property key")
        .isEqualTo("false");
    // The real consumer path: Boot binds @ConfigurationProperties("management.observations")
    // onto ObservationProperties and hands it to the filter predicate.
    ObservationProperties properties =
        Binder.get(environment)
            .bind("management.observations", ObservationProperties.class)
            .orElseThrow(() -> new AssertionError("management.observations did not bind at all"));
    assertThat(properties.getEnable())
        .as("the shipped form must bind the exact observation key to false")
        .containsEntry(OBSERVATION_NAME, false);
  }

  // --- 2. The scheduled-task observation is suppressed --------------------------------

  @Test
  void the_scheduled_task_observation_is_suppressed_and_exports_no_span() {
    try (SpanFixture fixture = new SpanFixture()) {
      ObservationRegistry registry = registryWithShippedSuppression(fixture);
      // The exact creation call per tick: ScheduledMethodRunnable wraps every execution in the
      // tasks.scheduled.execution observation on the Boot-managed registry.
      Observation observation = Observation.createNotStarted(OBSERVATION_NAME, registry);
      assertThat(observation.isNoop())
          .as("with the shipped property the observation must be a no-op — no handler runs")
          .isTrue();
      AtomicBoolean tickBodyRan = new AtomicBoolean();
      observation.observe(() -> tickBodyRan.set(true));
      assertThat(tickBodyRan)
          .as("suppression removes telemetry, never the scheduled work itself")
          .isTrue();
      assertThat(fixture.spans()).as("a suppressed observation must export no span").isEmpty();
    }
  }

  // --- 3. The exact key does not over-suppress ---------------------------------------

  @Test
  void a_differently_named_observation_is_still_reported() {
    try (SpanFixture fixture = new SpanFixture()) {
      ObservationRegistry registry = registryWithShippedSuppression(fixture);
      // The same tasks.* family but a different exact key: the shipped entry is the exact
      // observation name, so a sibling name must pass through untouched.
      Observation observation = Observation.createNotStarted("tasks.other.execution", registry);
      assertThat(observation.isNoop())
          .as("a differently-named observation must not be suppressed by the exact key")
          .isFalse();
      observation.observe(() -> {});
      List<SpanData> spans = fixture.spans();
      assertThat(spans).as("an unsuppressed observation must still export its span").hasSize(1);
      assertThat(spans.get(0).getName())
          .as("the exported span must carry the observation's own name")
          .isEqualTo("tasks.other.execution");
    }
  }

  // --- Fixtures and helpers ----------------------------------------------------------

  /**
   * The real base {@code application.yml} loaded through the same {@link YamlPropertySourceLoader}
   * Boot uses at startup. The working directory of the test task is the module directory; walk up
   * to be robust (same pattern as TelemetryPrivacyTest).
   */
  private static Path applicationYml() {
    Path start = new java.io.File(".").getAbsoluteFile().toPath();
    for (int hop = 0; hop < 8; hop++) {
      Path candidate = start.resolve("src/main/resources/application.yml");
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
      Path parent = start.getParent();
      if (parent == null) {
        break;
      }
      start = parent;
    }
    fail(
        "unable to locate src/main/resources/application.yml from the working directory "
            + new java.io.File(".").getAbsolutePath()
            + " — the binding check cannot run");
    return null; // unreachable
  }

  private static StandardEnvironment shippedEnvironment() {
    Path yml = applicationYml();
    List<PropertySource<?>> sources;
    try {
      sources = new YamlPropertySourceLoader().load("application.yml", new FileSystemResource(yml));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + yml, e);
    }
    StandardEnvironment environment = new StandardEnvironment();
    sources.forEach(source -> environment.getPropertySources().addFirst(source));
    return environment;
  }

  private static ObservationProperties boundShippedObservationProperties() {
    return Binder.get(shippedEnvironment())
        .bind("management.observations", ObservationProperties.class)
        .orElseThrow(() -> new AssertionError("management.observations did not bind at all"));
  }

  /**
   * Boot's real filter predicate over the properties bound from the shipped YAML. The class is
   * package-private in Boot 4.1.3 (jar-verified): Boot itself instantiates it inside {@code
   * ObservationAutoConfiguration}, so reflection is the only way to exercise the REAL class from a
   * test package — the suppression logic under test is Boot's, never a re-implementation.
   */
  private static ObservationPredicate propertiesObservationFilterPredicate(
      ObservationProperties properties) {
    try {
      Class<?> type =
          Class.forName(
              "org.springframework.boot.micrometer.observation.autoconfigure"
                  + ".PropertiesObservationFilterPredicate");
      Constructor<?> constructor = type.getDeclaredConstructor(ObservationProperties.class);
      constructor.setAccessible(true);
      return (ObservationPredicate) constructor.newInstance(properties);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(
          "cannot instantiate Boot's PropertiesObservationFilterPredicate", e);
    }
  }

  /**
   * An observation registry wired like the app's: Boot's properties predicate plus a tracing-style
   * handler over an in-memory OTel SDK, so "no span exported" is a fact about the SDK export path,
   * not about a mocked handler.
   */
  private static ObservationRegistry registryWithShippedSuppression(SpanFixture fixture) {
    ObservationRegistry registry = ObservationRegistry.create();
    registry
        .observationConfig()
        .observationPredicate(
            propertiesObservationFilterPredicate(boundShippedObservationProperties()));
    registry
        .observationConfig()
        .observationHandler(new SpanRecordingHandler(fixture.provider.get("test")));
    return registry;
  }

  /**
   * Tracing-style observation handler: starts a real OTel span on {@code onStart} and ends it on
   * {@code onStop}, so finished spans land in the in-memory exporter — the same shape as the app's
   * tracing export path. A suppressed observation never reaches this handler, so no span can exist.
   */
  private static final class SpanRecordingHandler
      implements ObservationHandler<Observation.Context> {
    private final Tracer tracer;
    private final Map<Observation.Context, Span> spans = new IdentityHashMap<>();

    private SpanRecordingHandler(Tracer tracer) {
      this.tracer = tracer;
    }

    @Override
    public void onStart(Observation.Context context) {
      spans.put(context, tracer.spanBuilder(context.getName()).startSpan());
    }

    @Override
    public void onStop(Observation.Context context) {
      Span span = spans.remove(context);
      if (span != null) {
        span.end();
      }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
      return true;
    }
  }

  /**
   * In-memory span fixture: an {@link SdkTracerProvider} plus the finished spans, in finish order.
   */
  private static final class SpanFixture implements AutoCloseable {
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();
    private final SdkTracerProvider provider;

    private SpanFixture() {
      SpanExporter exporter =
          new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> batch) {
              spans.addAll(batch);
              return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
              return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
              return CompletableResultCode.ofSuccess();
            }
          };
      provider =
          SdkTracerProvider.builder()
              .addSpanProcessor(SimpleSpanProcessor.create(exporter))
              .build();
    }

    List<SpanData> spans() {
      return List.copyOf(spans);
    }

    @Override
    public void close() {
      provider.close();
    }
  }
}
