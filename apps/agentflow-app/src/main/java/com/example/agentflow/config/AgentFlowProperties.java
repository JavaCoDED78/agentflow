package com.example.agentflow.config;

import com.example.agentflow.config.props.AiProps;
import com.example.agentflow.config.props.CheckpointProps;
import com.example.agentflow.config.props.ChunkingProps;
import com.example.agentflow.config.props.DatabaseProps;
import com.example.agentflow.config.props.ExecutionProps;
import com.example.agentflow.config.props.GraphProps;
import com.example.agentflow.config.props.HttpProps;
import com.example.agentflow.config.props.InboxProps;
import com.example.agentflow.config.props.IngestionProps;
import com.example.agentflow.config.props.KafkaProps;
import com.example.agentflow.config.props.McpProps;
import com.example.agentflow.config.props.OutboxProps;
import com.example.agentflow.config.props.RateLimitProps;
import com.example.agentflow.config.props.RedisProps;
import com.example.agentflow.config.props.RetrievalProps;
import com.example.agentflow.config.props.SecurityProps;
import com.example.agentflow.config.props.StorageProps;
import com.example.agentflow.config.props.ToolsProps;
import com.example.agentflow.config.props.UploadProps;
import com.example.agentflow.config.props.WorkerProps;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Typed configuration for the AgentFlow artifact (S01-17).
 *
 * <p>Bound from the {@code agentflow.*} properties and validated at context startup through {@link
 * Validated} plus Bean Validation. A missing mandatory value (for example {@code
 * agentflow.app-name}) fails boot with a clear message instead of surfacing as a {@code
 * NullPointerException} later. The HTTP bind settings are driven here through a {@link
 * WebServerFactoryCustomizer} so the bind interface and port are configuration, never a hardcoded
 * address; the container default is {@code 0.0.0.0} (all interfaces), never {@code localhost}.
 *
 * <p>The record is immutable by design: a configuration object is bound once by Spring Boot and
 * then read by the application and the tests. Every injected group carries {@code @DefaultValue} so
 * Spring Boot binds the whole tree even when only a subset of the {@code agentflow.*} prefixes is
 * configured — a missing group falls back to its defaults. Required components (no default) are
 * validated at startup and fail boot explicitly.
 */
@ConfigurationProperties(prefix = "agentflow")
@Validated
public record AgentFlowProperties(
    /**
     * Logical application identity. No default is given on purpose: a missing {@code
     * agentflow.app-name} must fail startup explicitly rather than boot with an unknown name.
     */
    @NotBlank(message = "agentflow.app-name is required and must not be blank") String appName,

    /** HTTP bind settings (required). */
    @Valid @DefaultValue HttpProps http,

    /** Workflow-graph settings. */
    @Valid @DefaultValue GraphProps graph,

    /** Step-checkpoint storage settings. */
    @Valid @DefaultValue CheckpointProps checkpoint,

    /** OAuth 2.0 resource server (JWT) settings. */
    @Valid @DefaultValue SecurityProps security,

    /** Outbox publisher tuning. */
    @Valid @DefaultValue OutboxProps outbox,

    /** Inbox retry tuning. */
    @Valid @DefaultValue InboxProps inbox,

    /** Kafka producer settings. */
    @Valid @DefaultValue KafkaProps kafka,

    /** Workflow-worker settings. */
    @Valid @DefaultValue WorkerProps worker,

    /** Per-run hard execution limits. */
    @Valid @DefaultValue ExecutionProps execution,

    /** Tool-executor bounds. */
    @Valid @DefaultValue ToolsProps tools,

    /** AI provider resilience settings. */
    @Valid @DefaultValue AiProps ai,

    /** Document-upload limits. */
    @Valid @DefaultValue UploadProps upload,

    /** Object-storage settings. */
    @Valid @DefaultValue StorageProps storage,

    /** Document-extraction limits. */
    @Valid @DefaultValue IngestionProps ingestion,

    /** Deterministic-chunking parameters. */
    @Valid @DefaultValue ChunkingProps chunking,

    /** Tenant/ACL-filtered retrieval settings. */
    @Valid @DefaultValue RetrievalProps retrieval,

    /** The MCP client allowlist policy. */
    @Valid @DefaultValue McpProps mcp,

    /** API rate-limit policy. */
    @Valid @DefaultValue RateLimitProps rateLimit,

    /** Redis client connection settings. */
    @Valid @DefaultValue RedisProps redis,

    /** Typed PostgreSQL connection and connection-pool settings. */
    @Valid @DefaultValue DatabaseProps database) {

  /**
   * @return a ready-to-bind instance with every default applied; the required {@code appName} and
   *     each group's required components (e.g. {@code security.issuerUri}) are whatever the caller
   *     passes &mdash; see {@link #defaults()}.
   */
  public static AgentFlowProperties defaults(String appName) {
    return new AgentFlowProperties(
        appName,
        HttpProps.defaults(),
        GraphProps.defaults(),
        CheckpointProps.defaults(),
        SecurityProps.defaults(),
        OutboxProps.defaults(),
        InboxProps.defaults(),
        KafkaProps.defaults(),
        WorkerProps.defaults(),
        ExecutionProps.defaults(),
        ToolsProps.defaults(),
        AiProps.defaults(),
        UploadProps.defaults(),
        StorageProps.defaults(),
        IngestionProps.defaults(),
        ChunkingProps.defaults(),
        RetrievalProps.defaults(),
        McpProps.defaults(),
        RateLimitProps.defaults(),
        RedisProps.defaults(),
        DatabaseProps.defaults());
  }

  // ---- JavaBean delegates (the original getters)  --------------------------------------

  /**
   * @return the API rate-limit policy (S04-16): the per-group per-minute budgets and the
   *     kill-switch
   */
  public RateLimitProps getRateLimit() {
    return rateLimit();
  }

  /**
   * @return the validated Redis client connection settings (S12-16, ADR-021)
   */
  public RedisProps getRedis() {
    return redis();
  }

  /**
   * @return the validated PostgreSQL connection and connection-pool settings (S03-18)
   */
  public DatabaseProps getDatabase() {
    return database();
  }

  /**
   * @return the application name
   */
  public String getAppName() {
    return appName();
  }

  /**
   * @return the validated HTTP bind settings
   */
  public HttpProps getHttp() {
    return http();
  }

  /**
   * @return the validated workflow-graph settings
   */
  public GraphProps getGraph() {
    return graph();
  }

  /**
   * @return the validated step-checkpoint storage settings
   */
  public CheckpointProps getCheckpoint() {
    return checkpoint();
  }

  /**
   * @return the validated OAuth 2.0 resource server (JWT) settings (S04-03)
   */
  public SecurityProps getSecurity() {
    return security();
  }

  /**
   * @return the validated outbox publisher settings (S06-07)
   */
  public OutboxProps getOutbox() {
    return outbox();
  }

  /**
   * @return the validated inbox retry settings (S06-10)
   */
  public InboxProps getInbox() {
    return inbox();
  }

  /**
   * @return the validated Kafka producer settings (S06-09)
   */
  public KafkaProps getKafka() {
    return kafka();
  }

  /**
   * @return the validated workflow-worker settings (S07-03…S07-09)
   */
  public WorkerProps getWorker() {
    return worker();
  }

  /**
   * @return the validated per-run hard execution limits (S11-13)
   */
  public ExecutionProps getExecution() {
    return execution();
  }

  /**
   * @return the validated tool-executor bounds (S08-10)
   */
  public ToolsProps getTools() {
    return tools();
  }

  /**
   * @return the validated AI provider resilience settings (S09-09)
   */
  public AiProps getAi() {
    return ai();
  }

  /**
   * @return the validated document-upload limits (S10-03)
   */
  public UploadProps getUpload() {
    return upload();
  }

  /**
   * @return the validated object-storage settings (S07-06A, S10-02)
   */
  public StorageProps getStorage() {
    return storage();
  }

  /**
   * @return the validated document-extraction limits (S10-07)
   */
  public IngestionProps getIngestion() {
    return ingestion();
  }

  /**
   * @return the validated deterministic-chunking parameters (S10-09)
   */
  public ChunkingProps getChunking() {
    return chunking();
  }

  /**
   * @return the validated tenant/ACL-filtered retrieval settings (S10-14)
   */
  public RetrievalProps getRetrieval() {
    return retrieval();
  }

  /**
   * @return the validated MCP client allowlist policy (S11-09, ADR-019)
   */
  public McpProps getMcp() {
    return mcp();
  }

  /**
   * @return a copy of this instance with appName replaced by the given value
   */
  public AgentFlowProperties withAppName(String appName) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with http replaced by the given value
   */
  public AgentFlowProperties withHttp(HttpProps http) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with graph replaced by the given value
   */
  public AgentFlowProperties withGraph(GraphProps graph) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with checkpoint replaced by the given value
   */
  public AgentFlowProperties withCheckpoint(CheckpointProps checkpoint) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with security replaced by the given value
   */
  public AgentFlowProperties withSecurity(SecurityProps security) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with outbox replaced by the given value
   */
  public AgentFlowProperties withOutbox(OutboxProps outbox) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with inbox replaced by the given value
   */
  public AgentFlowProperties withInbox(InboxProps inbox) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with kafka replaced by the given value
   */
  public AgentFlowProperties withKafka(KafkaProps kafka) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with worker replaced by the given value
   */
  public AgentFlowProperties withWorker(WorkerProps worker) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with execution replaced by the given value
   */
  public AgentFlowProperties withExecution(ExecutionProps execution) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with tools replaced by the given value
   */
  public AgentFlowProperties withTools(ToolsProps tools) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with ai replaced by the given value
   */
  public AgentFlowProperties withAi(AiProps ai) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with upload replaced by the given value
   */
  public AgentFlowProperties withUpload(UploadProps upload) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with storage replaced by the given value
   */
  public AgentFlowProperties withStorage(StorageProps storage) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with ingestion replaced by the given value
   */
  public AgentFlowProperties withIngestion(IngestionProps ingestion) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with chunking replaced by the given value
   */
  public AgentFlowProperties withChunking(ChunkingProps chunking) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with retrieval replaced by the given value
   */
  public AgentFlowProperties withRetrieval(RetrievalProps retrieval) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with mcp replaced by the given value
   */
  public AgentFlowProperties withMcp(McpProps mcp) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with rateLimit replaced by the given value
   */
  public AgentFlowProperties withRateLimit(RateLimitProps rateLimit) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with redis replaced by the given value
   */
  public AgentFlowProperties withRedis(RedisProps redis) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }

  /**
   * @return a copy of this instance with database replaced by the given value
   */
  public AgentFlowProperties withDatabase(DatabaseProps database) {
    return new AgentFlowProperties(
        appName,
        http,
        graph,
        checkpoint,
        security,
        outbox,
        inbox,
        kafka,
        worker,
        execution,
        tools,
        ai,
        upload,
        storage,
        ingestion,
        chunking,
        retrieval,
        mcp,
        rateLimit,
        redis,
        database);
  }
}
