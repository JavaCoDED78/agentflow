package com.example.agentflow.toolexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.agentcatalog.domain.ToolRiskClass;
import com.example.agentflow.toolexecution.domain.JsonSchema;
import com.example.agentflow.toolexecution.domain.RetryPolicy;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import com.example.agentflow.toolexecution.domain.ToolExecutionContext;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * DB-free tests for the S16-06 tool span ({@link BoundedToolExecutor}): one {@code
 * BoundedToolExecutor#execute} span per call, with the closed-vocabulary attributes {@code
 * agentflow.tool.name} / {@code agentflow.tool.risk_class} / {@code agentflow.tool.outcome} /
 * {@code correlation_id}, D5 continuity (a child of the enclosing step span when the caller made it
 * current, a root otherwise), and the stable, redacted failure token recorded on the failure paths
 * (never the exception message — invariant 8). The executor harness mirrors {@code
 * BoundedToolExecutorTest} (same descriptor / context helpers); the span fixture is the same
 * in-memory exporter pattern, kept self-contained because the package-cycle gate also analyses test
 * classes.
 */
class BoundedToolExecutorSpanTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();
  private static final Duration GENEROUS_TIMEOUT = Duration.ofSeconds(5);

  private final ExecutorService pool = Executors.newCachedThreadPool();

  @AfterEach
  void stopPool() {
    pool.shutdownNow();
  }

  @Test
  void a_successful_call_emits_a_span_with_the_closed_attributes() {
    try (SpanFixture fixture = SpanFixture.create()) {
      BoundedToolExecutor executor = executor(fixture.provider);

      String result = executor.execute(context(TENANT), descriptor(GENEROUS_TIMEOUT), () -> "ok");

      assertThat(result).isEqualTo("ok");
      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getName()).isEqualTo("BoundedToolExecutor#execute");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.tool.name")))
          .isEqualTo("test-tool");
      // The risk class in its storage representation (the audit record stores the enum name).
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.tool.risk_class")))
          .isEqualTo("READ_ONLY");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.tool.outcome")))
          .isEqualTo("succeeded");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .isEqualTo("corr-1");
      // No enclosing step context: the span is a root.
      assertThat(span.getParentSpanContext().isValid()).isFalse();
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }
  }

  @Test
  void the_tool_span_is_a_child_of_the_enclosing_step_span() {
    try (SpanFixture fixture = SpanFixture.create()) {
      BoundedToolExecutor executor = executor(fixture.provider);
      Tracer tracer = fixture.provider.get("test.step");
      Span outer = tracer.spanBuilder("test.step").startSpan();
      String outerSpanId = outer.getSpanContext().getSpanId();
      try (Scope scope = outer.makeCurrent()) {
        executor.execute(context(TENANT), descriptor(GENEROUS_TIMEOUT), () -> "ok");
      } finally {
        outer.end();
      }
      // The enclosing test span is exported too; assert on the tool span alone.
      List<SpanData> toolSpans =
          fixture.spans().stream()
              .filter(s -> "BoundedToolExecutor#execute".equals(s.getName()))
              .toList();
      assertThat(toolSpans).hasSize(1);
      SpanData span = toolSpans.get(0);
      // D5 continuity: the tool span parents under the enclosing step span (same thread).
      assertThat(span.getParentSpanContext().isValid()).isTrue();
      assertThat(span.getParentSpanContext().getSpanId()).isEqualTo(outerSpanId);
    }
  }

  @Test
  void a_faulted_call_marks_the_span_error_without_the_raw_message() {
    try (SpanFixture fixture = SpanFixture.create()) {
      BoundedToolExecutor executor = executor(fixture.provider);

      assertThatThrownBy(
              () ->
                  executor.execute(
                      context(TENANT),
                      descriptor(GENEROUS_TIMEOUT),
                      () -> {
                        throw new IllegalStateException("secret-token-abc123");
                      }))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("secret-token-abc123");

      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.tool.outcome")))
          .isEqualTo("faulted");
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
      assertThat(span.getEvents()).hasSize(1);
      String recorded =
          span.getEvents().get(0).getAttributes().get(AttributeKey.stringKey("exception.message"));
      // Invariant 8: the recorded token is the stable, redacted summary — never the raw message.
      assertThat(recorded).contains("IllegalStateException").doesNotContain("secret-token-abc123");
    }
  }

  @Test
  void a_timed_out_call_reports_the_ambiguous_outcome_on_the_span() {
    try (SpanFixture fixture = SpanFixture.create()) {
      BoundedToolExecutor executor = executor(fixture.provider);

      assertThatThrownBy(
              () ->
                  executor.execute(
                      context(TENANT),
                      descriptor(Duration.ofMillis(50)),
                      () -> {
                        Thread.sleep(500);
                        return "late";
                      }))
          .isInstanceOf(ToolExecutionThrottleException.class);

      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.tool.outcome")))
          .isEqualTo("timed_out");
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
      assertThat(span.getEvents()).hasSize(1);
      assertThat(
              span.getEvents()
                  .get(0)
                  .getAttributes()
                  .get(AttributeKey.stringKey("exception.message")))
          .contains("tool_timeout");
    }
  }

  @Test
  void an_executor_without_a_tracer_provider_runs_calls_unchanged() {
    // The tracer-absent constructor path (tests + a context without the OTel provider): no span
    // is started and the call behaves exactly as before S16-06.
    BoundedToolExecutor executor = new BoundedToolExecutor(pool, 1, 1);

    String result = executor.execute(context(TENANT), descriptor(GENEROUS_TIMEOUT), () -> "ok");

    assertThat(result).isEqualTo("ok");
  }

  private BoundedToolExecutor executor(SdkTracerProvider tracerProvider) {
    return new BoundedToolExecutor(
        pool, 1, 1, ToolInvocationListener.NONE, System::nanoTime, null, tracerProvider);
  }

  private static ToolDescriptor descriptor(Duration timeout) {
    return ToolDescriptor.of(
        "tool-test-1",
        "test-tool",
        "1",
        "A tool used only by the bounded-executor span tests.",
        JsonSchema.of(schema("object")),
        JsonSchema.of(schema("object")),
        Set.of(),
        ToolRiskClass.READ_ONLY,
        timeout,
        RetryPolicy.ofDefaults(),
        false);
  }

  private static ToolExecutionContext context(UUID tenant) {
    return ToolExecutionContext.of(tenant, "alice", RUN, "step-1", "corr-1", Set.of());
  }

  private static Map<String, Object> schema(String type) {
    return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "type", type);
  }

  /**
   * In-memory span fixture: an {@link SdkTracerProvider} plus the finished spans, in finish order.
   */
  private static final class SpanFixture implements AutoCloseable {
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();
    private final SdkTracerProvider provider =
        SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(new RecordingExporter(spans)))
            .build();

    static SpanFixture create() {
      return new SpanFixture();
    }

    List<SpanData> spans() {
      return List.copyOf(spans);
    }

    @Override
    public void close() {
      provider.close();
    }
  }

  /** The exporter half of {@link SpanFixture}: retains every finished span. */
  private static final class RecordingExporter implements SpanExporter {
    private final List<SpanData> spans;

    RecordingExporter(List<SpanData> spans) {
      this.spans = spans;
    }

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
  }
}
