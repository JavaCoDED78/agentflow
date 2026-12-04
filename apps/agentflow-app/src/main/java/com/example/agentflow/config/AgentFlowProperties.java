package com.example.agentflow.config;

import com.example.agentflow.common.RateLimitGroup;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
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
 */
@ConfigurationProperties(prefix = "agentflow")
@Validated
public class AgentFlowProperties {

  /**
   * Logical application identity. No default is given on purpose: a missing {@code
   * agentflow.app-name} must fail startup explicitly rather than boot with an unknown name.
   */
  @NotBlank(message = "agentflow.app-name is required and must not be blank")
  private String appName;

  @Valid private final Http http = new Http();
  @Valid private final Graph graph = new Graph();
  @Valid private final Checkpoint checkpoint = new Checkpoint();
  @Valid private final Security security = new Security();
  @Valid private final Outbox outbox = new Outbox();
  @Valid private final Inbox inbox = new Inbox();
  @Valid private final Kafka kafka = new Kafka();
  @Valid private final Worker worker = new Worker();
  @Valid private final Execution execution = new Execution();
  @Valid private final Tools tools = new Tools();
  @Valid private final Ai ai = new Ai();
  @Valid private final Upload upload = new Upload();
  @Valid private final Storage storage = new Storage();
  private final Ingestion ingestion = new Ingestion();
  private final Chunking chunking = new Chunking();
  @Valid private final Retrieval retrieval = new Retrieval();
  @Valid private final Mcp mcp = new Mcp();
  @Valid private final RateLimit rateLimit = new RateLimit();
  @Valid private final Redis redis = new Redis();
  @Valid private final Database database = new Database();

  /**
   * @return the API rate-limit policy (S04-16): the per-group per-minute budgets and the
   *     kill-switch
   */
  public RateLimit getRateLimit() {
    return rateLimit;
  }

  /**
   * @return the validated Redis client connection settings (S12-16, ADR-021)
   */
  public Redis getRedis() {
    return redis;
  }

  /**
   * @return the validated PostgreSQL connection and connection-pool settings (S03-18)
   */
  public Database getDatabase() {
    return database;
  }

  /**
   * @return the logical application name, used in logs and identity
   */
  public String getAppName() {
    return appName;
  }

  /**
   * @param appName the logical application name
   */
  public void setAppName(String appName) {
    this.appName = appName;
  }

  /**
   * @return the validated HTTP bind settings
   */
  public Http getHttp() {
    return http;
  }

  /**
   * @return the validated workflow-graph settings
   */
  public Graph getGraph() {
    return graph;
  }

  /**
   * @return the validated checkpoint settings
   */
  public Checkpoint getCheckpoint() {
    return checkpoint;
  }

  /**
   * @return the validated OAuth 2.0 resource server (JWT) settings
   */
  public Security getSecurity() {
    return security;
  }

  /** HTTP server bind settings for this role. */
  public static class Http {

    /**
     * Bind port. {@code 0} selects an ephemeral port (used by the test profile); production values
     * are in {@code application-*.yml}. Validated against the IPv4 range.
     */
    @Min(value = 0, message = "agentflow.http.port must be between 0 and 65535 (0 = ephemeral)")
    @Max(value = 65535, message = "agentflow.http.port must be between 0 and 65535 (0 = ephemeral)")
    private Integer port = 8080;

    /**
     * Bind interface. {@code 0.0.0.0} (all interfaces) is the container default so the service is
     * reachable through the Kubernetes Service; never hardcode {@code localhost} here or in code.
     */
    @NotBlank(message = "agentflow.http.host is required and must not be blank")
    private String host = "0.0.0.0";

    /**
     * @param port the bind port (default {@code 8080}, or ephemeral when {@code 0})
     */
    public void setPort(Integer port) {
      this.port = port;
    }

    /**
     * @param host the bind interface (default {@code 0.0.0.0})
     */
    public void setHost(String host) {
      this.host = host;
    }

    /**
     * @return the bind port (default {@code 8080})
     */
    public Integer getPort() {
      return port;
    }

    /**
     * @return the bind interface (default {@code 0.0.0.0})
     */
    public String getHost() {
      return host;
    }
  }

  /** Workflow-graph settings. */
  public static class Graph {

    /**
     * Maximum serialized size, in bytes, of a workflow graph ({@code graph_json} payload) before
     * the persistence layer rejects it. Defaults to 1 MiB; a value below 1 fails startup. Set from
     * the environment (never hardcoded) so a runaway graph can never fill the database.
     */
    @Min(value = 1, message = "agentflow.workflow.graph.max-bytes must be at least 1")
    private int maxBytes = 1_000_000;

    /**
     * @return the maximum serialized graph size in bytes (default {@code 1000000}, 1 MiB)
     */
    public int getMaxBytes() {
      return maxBytes;
    }
  }

  /**
   * Step-checkpoint storage settings (S07-07). Bound from {@code agentflow.checkpoint.*}. The
   * checkpoint is the persisted per-step result that lets recovery skip a completed pure step
   * instead of re-executing it (S07-07 acceptance).
   */
  public static class Checkpoint {

    /**
     * Maximum size, in characters, of a step output stored inline in the {@code
     * workflow_step_runs.output_inline} column. Outputs up to this bound are persisted in the row
     * (the small, hot path for pure steps such as a calculator result); a larger output is written
     * to object storage and only its reference is kept in {@code workflow_step_runs.output_ref}
     * (the large-payload path, S07-07). Default 256 KiB; a value below 1 fails startup.
     */
    @Min(value = 1, message = "agentflow.checkpoint.max-inline-bytes must be at least 1")
    private int maxInlineBytes = 262_144;

    /**
     * @return the maximum inline checkpoint output size in characters (default {@code 262144}, 256
     *     KiB)
     */
    public int getMaxInlineBytes() {
      return maxInlineBytes;
    }

    /**
     * @param maxInlineBytes the maximum inline checkpoint output size in characters (at least 1)
     */
    public void setMaxInlineBytes(int maxInlineBytes) {
      this.maxInlineBytes = maxInlineBytes;
    }
  }

  /**
   * OAuth 2.0 resource server (JWT) settings (S04-03). Bound from {@code agentflow.security.*}. The
   * issuer is the trusted Keycloak realm that issues and signs the access tokens; the audience is
   * the {@code aud} the API expects (the {@code agentflow-api} OIDC client). Both are required: a
   * missing value fails boot explicitly. They are supplied per profile (see {@code
   * application-*.yml}) and come from the environment in the local and Kubernetes profiles.
   */
  public static class Security {

    /**
     * The trusted issuer (Keycloak realm URL) that signs the tokens. No default: must be supplied.
     */
    @NotBlank(message = "agentflow.security.issuer-uri is required and must not be blank")
    private String issuerUri;

    /** The expected audience ({@code aud}) claim of the tokens. No default: must be supplied. */
    @NotBlank(message = "agentflow.security.audience is required and must not be blank")
    private String audience;

    /**
     * How long the resolved JWK set is served from the in-memory cache before it is re-fetched from
     * the issuer (S14-19). Bounded by the validator's {@code @Min(1)} constraint so a misconfigured
     * zero/negative value fails boot explicitly rather than producing a no-cache decoder. Default:
     * 300 seconds (5 minutes). Within the TTL the decoder never touches the issuer, so a Keycloak
     * outage never turns a valid token into a 5xx; expiry forces one synchronous refresh (a
     * kid-miss forces the same refresh immediately), and a failed refresh fails closed (401) rather
     * than serving a stale or revoked key.
     */
    @Min(value = 1, message = "agentflow.security.jwks-cache-ttl-seconds must be >= 1")
    private int jwksCacheTtlSeconds = 300;

    /**
     * @param issuerUri the trusted issuer (Keycloak realm URL) that signs the tokens
     */
    public void setIssuerUri(String issuerUri) {
      this.issuerUri = issuerUri;
    }

    /**
     * @return the trusted issuer (Keycloak realm URL)
     */
    public String getIssuerUri() {
      return issuerUri;
    }

    /**
     * @param audience the expected audience ({@code aud}) claim
     */
    public void setAudience(String audience) {
      this.audience = audience;
    }

    /**
     * @return the expected audience ({@code aud}) claim
     */
    public String getAudience() {
      return audience;
    }

    /**
     * @param jwksCacheTtlSeconds the JWK set cache TTL in seconds (minimum 1)
     */
    public void setJwksCacheTtlSeconds(int jwksCacheTtlSeconds) {
      this.jwksCacheTtlSeconds = jwksCacheTtlSeconds;
    }

    /**
     * @return the JWK set cache TTL in seconds (default 300)
     */
    public int getJwksCacheTtlSeconds() {
      return jwksCacheTtlSeconds;
    }
  }

  /**
   * @return the validated outbox publisher settings
   */
  public Outbox getOutbox() {
    return outbox;
  }

  /**
   * @return the validated Kafka producer settings (S06-09)
   */
  public Kafka getKafka() {
    return kafka;
  }

  /**
   * @return the validated workflow-worker (lease / heartbeat / recovery) settings
   */
  public Worker getWorker() {
    return worker;
  }

  /**
   * @return the validated per-run execution hard limits (S11-13)
   */
  public Execution getExecution() {
    return execution;
  }

  /**
   * @return the validated tool-executor (timeout/concurrency bounds) settings (S08-10)
   */
  public Tools getTools() {
    return tools;
  }

  /**
   * @return the validated AI provider resilience settings (S09-09: connect/read/overall timeout,
   *     bounded retry with jitter, parallel-call cap)
   */
  public Ai getAi() {
    return ai;
  }

  /**
   * @return the validated object-storage (Garage) settings (S10-02)
   */
  public Storage getStorage() {
    return storage;
  }

  /**
   * @return the validated document-upload limits (S10-03)
   */
  public Upload getUpload() {
    return upload;
  }

  /**
   * @return the validated document-extraction limits (S10-07)
   */
  public Ingestion getIngestion() {
    return ingestion;
  }

  /**
   * The deterministic-chunking parameters (S10-09). Bound from {@code
   * agentflow.ingestion.chunking.*}.
   *
   * @return the chunking configuration group
   */
  public Chunking getChunking() {
    return chunking;
  }

  /**
   * @return the validated tenant/ACL-filtered retrieval settings (S10-14: top-k bounds and the
   *     relevance threshold)
   */
  public Retrieval getRetrieval() {
    return retrieval;
  }

  /**
   * @return the validated MCP client allowlist policy (S11-09: allowlisted servers/tools, the
   *     per-server timeout and the response-size bound)
   */
  public Mcp getMcp() {
    return mcp;
  }

  /**
   * Outbox publisher tuning (S06-07). Bound from {@code agentflow.outbox.*}; retry and batch limits
   * live in configuration, not in code (apps/agentflow-app AGENTS.md).
   */
  public static class Outbox {
    private final Publisher publisher = new Publisher();

    /**
     * @return the validated outbox publisher settings
     */
    public Publisher getPublisher() {
      return publisher;
    }

    /** Bounded-batch poll + bounded-retry backoff for the outbox publisher (S06-07). */
    public static class Publisher {
      /**
       * Maximum rows claimed per poll. Bounded so one poll publishes a limited batch and never
       * locks a burst of work onto a single publisher instance. Default 50.
       */
      @Min(value = 1, message = "agentflow.outbox.publisher.batch-size must be at least 1")
      private int batchSize = 50;

      /**
       * Maximum publish attempts before a row is held terminal for the DLQ ({@code S06-11}) instead
       * of retrying forever. Default 5.
       */
      @Min(value = 1, message = "agentflow.outbox.publisher.max-attempts must be at least 1")
      private int maxAttempts = 5;

      /** Base retry delay in seconds; the backoff grows exponentially from it (0 allowed). */
      @Min(
          value = 0,
          message = "agentflow.outbox.publisher.base-delay-seconds must be non-negative")
      private long baseDelaySeconds = 1;

      /** Maximum retry delay in seconds; the exponential backoff is capped at this value. */
      @Min(value = 1, message = "agentflow.outbox.publisher.max-delay-seconds must be at least 1")
      private long maxDelaySeconds = 60;

      /**
       * How long a {@code CLAIMED} row may remain un-acked before the poll treats it as a <b>stale
       * claim</b> — its publisher crashed after claiming but before recording the broker outcome
       * (the S06-08 crash window) — and re-publishes it. A live, slow publisher legitimately holds
       * a claim longer, so the bound is generous (default 300s). Re-publishing a row the broker
       * already delivered is a duplicate, not a loss (at-least-once, ADR-003 / S06-08).
       */
      @Min(
          value = 1,
          message = "agentflow.outbox.publisher.claim-timeout-seconds must be at least 1")
      private long claimTimeoutSeconds = 300;

      /**
       * @return the batch size bound (default {@code 50})
       */
      public int getBatchSize() {
        return batchSize;
      }

      /**
       * @return the maximum publish attempts before a permanent hold (default {@code 5})
       */
      public int getMaxAttempts() {
        return maxAttempts;
      }

      /**
       * @return the base retry delay in seconds (default {@code 1})
       */
      public long getBaseDelaySeconds() {
        return baseDelaySeconds;
      }

      /**
       * @return the capped maximum retry delay in seconds (default {@code 60})
       */
      public long getMaxDelaySeconds() {
        return maxDelaySeconds;
      }

      /**
       * @return the stale-claim timeout in seconds before a {@code CLAIMED} row is re-published
       *     (default {@code 300})
       */
      public long getClaimTimeoutSeconds() {
        return claimTimeoutSeconds;
      }
    }
  }

  /**
   * Kafka producer settings (S06-09). Bound from {@code agentflow.kafka.*}.
   *
   * <p>These configure the outbound producer that forwards a claimed {@code outbox_events} envelope
   * to the broker ({@link com.example.agentflow.messaging.worker.KafkaMessageDeliverer}). They are
   * the standard Kafka producer client settings, documented by Spring Kafka, tuned for
   * <b>reliability</b> rather than throughput:
   *
   * <ul>
   *   <li><b>acks=all</b> &mdash; the broker only confirms once every in-sync replica has the
   *       record, so a delivered envelope is durable before the publisher marks it {@code SENT}.
   *   <li><b>delivery-timeout</b> &mdash; the total time a send waits for the broker to confirm
   *       before the outcome is treated as <b>ambiguous</b> (the broker may or may not hold it) and
   *       the row is re-published at a bounded-backoff instant &mdash; a duplicate, never a loss
   *       (at-least-once, ADR-003).
   *   <li><b>retries + retry-backoff</b> &mdash; the producer retries a request-failed fault
   *       internally; the publisher applies its own <i>bounded</i> retry on top, so a stuck broker
   *       drains slowly instead of forever (S06-07).
   *   <li><b>batching</b> ({@code batch-size}, {@code linger-ms}, {@code buffer-memory}) &mdash;
   *       records are grouped for efficiency; the values are generous but bounded so a poll never
   *       buffers unbounded work.
   * </ul>
   *
   * <p><b>Not a substitute for the overall PostgreSQL/Kafka transaction (invariant 3).</b> Kafka
   * transactions or {@code enable.idempotence} are <b>not</b> used as the end-to-end safety net:
   * delivery is at-least-once, and correctness comes from the transactional outbox (ADR-004) plus
   * the consumer-side inbox dedup (S06-10), never from exactly-once Kafka processing.
   *
   * <p>The producer is disabled by default (the skeleton boots without Kafka, S01-02); enable it
   * with {@code agentflow.kafka.producer.enabled=true} and a reachable {@code bootstrap-servers} in
   * a profile (local / kubernetes). The bootstrap servers carry a local placeholder default only
   * for development; it must be overridden from the environment for any real deployment.
   */
  public static class Inbox {

    /**
     * The maximum number of <b>local attempts</b> a transient {@code InboxConsumerAction} failure
     * is retried within {@link com.example.agentflow.messaging.application.InboxDedupService}
     * before the row is marked {@code FAILED}. The first attempt counts as one; the default of 3
     * keeps a transient fault from failing immediately while staying bounded. The bounded retry
     * uses a single savepoint re-rolled before each attempt, so it needs at most one savepoint
     * regardless of this value.
     */
    private int maxAttempts = 3;

    /**
     * @return the maximum local attempts on a transient {@code InboxConsumerAction} failure (at
     *     least 1)
     */
    public int getMaxAttempts() {
      return maxAttempts;
    }

    /**
     * @param maxAttempts the maximum local attempts on a transient failure
     */
    public void setMaxAttempts(int maxAttempts) {
      this.maxAttempts = maxAttempts;
    }
  }

  public static class Kafka {

    private final Producer producer = new Producer();

    /**
     * @return the validated Kafka producer settings
     */
    public Producer getProducer() {
      return producer;
    }

    /**
     * Producer client reliability tuning (S06-09). All values have safe defaults so a profile only
     * needs to set {@code enabled} and {@code bootstrap-servers} to start forwarding events.
     */
    public static class Producer {

      /**
       * Whether the outbound producer adapter is active. {@code false} by default so the skeleton
       * boots without Kafka (S01-02); set {@code true} in a profile once a reachable {@code
       * bootstrap-servers} is supplied (local / kubernetes). When false the outbox publisher's
       * {@link com.example.agentflow.messaging.application.MessageDeliverer} stays un-wired and
       * rows stay {@code PENDING}, never lost.
       */
      private boolean enabled = false;

      /**
       * The broker contact point, bound from {@code agentflow.kafka.producer.bootstrap-servers}
       * (typically {@code ${AGENTFLOW_KAFKA_BOOTSTRAP:...}} from the environment). The value here
       * is only a local development placeholder and must be overridden for any real deployment; it
       * is only read when {@link #enabled} is {@code true}.
       */
      private String bootstrapServers = "localhost:9092";

      /**
       * Number of replicas that must acknowledge a write before it is considered successful (Kafka
       * {@code acks}). {@code all} is the safest: the broker confirms only once every in-sync
       * replica holds the record, so a delivered envelope is durable before the publisher marks it
       * {@code SENT}.
       */
      private String acks = "all";

      /**
       * Maximum time, in seconds, the producer waits for a send to complete before the outcome is
       * treated as <b>ambiguous</b> (Kafka {@code delivery.timeout.ms}, converted to milliseconds).
       * An ambiguous outcome is never marked delivered: the row is re-published at a
       * bounded-backoff instant (S06-08 / S06-11). The value must be at least {@code linger.ms +
       * request.timeout.ms} (Kafka rejects a smaller {@code delivery.timeout.ms}); 60 s leaves
       * comfortable margin over the Kafka defaults (linger 5 ms + request.timeout 30 s).
       */
      @Min(
          value = 1,
          message = "agentflow.kafka.producer.delivery-timeout-seconds must be at least 1")
      private long deliveryTimeoutSeconds = 60;

      /**
       * Number of times a request-failed fault is retried internally by the producer (Kafka {@code
       * retries}). Combined with the publisher's own bounded retry (S06-07); not a promise of
       * exactly-once delivery.
       */
      @Min(value = 0, message = "agentflow.kafka.producer.retries must be non-negative")
      private int retries = 3;

      /** Pause, in milliseconds, between internal retries (Kafka {@code retry.backoff.ms}). */
      @Min(value = 0, message = "agentflow.kafka.producer.retry-backoff-ms must be non-negative")
      private long retryBackoffMs = 100;

      /**
       * Size, in bytes, of the batch of records sent in one request (Kafka {@code batch.size}).
       * Small batches keep poll latency low; larger batches improve throughput.
       */
      @Min(value = 1, message = "agentflow.kafka.producer.batch-size must be at least 1")
      private int batchSize = 16_384;

      /**
       * Time, in milliseconds, the producer waits before sending a batch (Kafka {@code linger.ms}).
       * A small value keeps envelopes on the move; a larger value batches more per request.
       */
      @Min(value = 0, message = "agentflow.kafka.producer.linger-ms must be non-negative")
      private long lingerMs = 5;

      /**
       * Total bytes the producer buffers for in-flight requests (Kafka {@code buffer.memory}).
       * Bounded so a slow broker cannot grow the buffer without limit.
       */
      @Min(value = 1, message = "agentflow.kafka.producer.buffer-memory must be at least 1")
      private int bufferMemory = 33_554_432;

      /**
       * Compression codec for produced records (Kafka {@code compression.type}). {@code none} by
       * default; enable {@code gzip}/{@code snappy}/{@code lz4} to reduce network volume.
       */
      private String compressionType = "none";

      public boolean isEnabled() {
        return enabled;
      }

      public void setEnabled(boolean enabled) {
        this.enabled = enabled;
      }

      public String getBootstrapServers() {
        return bootstrapServers;
      }

      public void setBootstrapServers(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
      }

      public String getAcks() {
        return acks;
      }

      public void setAcks(String acks) {
        this.acks = acks;
      }

      public long getDeliveryTimeoutSeconds() {
        return deliveryTimeoutSeconds;
      }

      public void setDeliveryTimeoutSeconds(long deliveryTimeoutSeconds) {
        this.deliveryTimeoutSeconds = deliveryTimeoutSeconds;
      }

      public int getRetries() {
        return retries;
      }

      public void setRetries(int retries) {
        this.retries = retries;
      }

      public long getRetryBackoffMs() {
        return retryBackoffMs;
      }

      public void setRetryBackoffMs(long retryBackoffMs) {
        this.retryBackoffMs = retryBackoffMs;
      }

      public int getBatchSize() {
        return batchSize;
      }

      public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
      }

      public long getLingerMs() {
        return lingerMs;
      }

      public void setLingerMs(long lingerMs) {
        this.lingerMs = lingerMs;
      }

      public int getBufferMemory() {
        return bufferMemory;
      }

      public void setBufferMemory(int bufferMemory) {
        this.bufferMemory = bufferMemory;
      }

      public String getCompressionType() {
        return compressionType;
      }

      public void setCompressionType(String compressionType) {
        this.compressionType = compressionType;
      }
    }
  }

  /**
   * Workflow-worker settings (S07-03…S07-09). Bound from {@code agentflow.worker.*}. The lease
   * tuning lives here, not in code (apps/agentflow-app AGENTS.md): the atomic claim uses {@link
   * Lease#getDurationSeconds()} to compute {@code lease_until}, and {@link #getInstanceId()}
   * identifies this worker instance on {@code lease_owner}.
   */
  public static class Worker {

    private final Lease lease = new Lease();
    @Valid private final Retry retry = new Retry();

    /**
     * This worker instance id, bound from {@code agentflow.worker.instance-id}, recorded on {@code
     * workflow_runs.lease_owner} so exactly one live worker is recognised as the run owner.
     * Nullable on purpose: when unset a UUID is generated at construction and logged, so the
     * identity is always present for the recovery scan even in a profile that does not name one.
     */
    private String instanceId = null;

    /**
     * Whether the worker will call protected APIs or external services through the
     * machine-to-machine {@code agentflow-service} client (S04-02, S07-18). {@code false} by
     * default: the worker performs no outbound call today (the deterministic handler is side-effect
     * free), so it issues no token and holds none — the service identity it runs under is the
     * stable {@code agentflow-worker} subject, never a user token. When {@code true}, the worker
     * validates the M2M client secret at construction (read from the {@code
     * AGENTFLOW_SERVICE_CLIENT_SECRET} environment variable, never from configuration or source)
     * and refuses to start on a missing or blank secret. Bound from {@code
     * agentflow.worker.service-client-enabled}.
     */
    private boolean serviceClientEnabled = false;

    /**
     * Whether the stale-run recovery scheduler (S07-09) runs in this process. {@code false} by
     * default so the skeleton (and the API role) does not reclaim runs; the {@code workflow-worker}
     * role enables it, so the lease recovery lives only where a live worker can drive a re-claimed
     * run to progress. Enabled explicitly, not "everywhere by default" (apps/agentflow-app
     * AGENTS.md). Bound from {@code agentflow.worker.recovery-enabled}.
     */
    private boolean recoveryEnabled = false;

    /**
     * Maximum number of expired-lease runs the recovery scheduler re-claims in one pass (S07-09).
     * Bounded so one recovery scan takes ownership of a limited batch rather than table-scanning
     * and re-claiming every stale run at once. The worker processes runs serially, so this also
     * bounds how many runs a single recovery pass takes ownership of. Default 8; a value below 1
     * fails startup. Bound from {@code agentflow.worker.max-concurrent-runs}.
     */
    @Min(value = 1, message = "agentflow.worker.max-concurrent-runs must be at least 1")
    private int maxConcurrentRuns = 8;

    /**
     * Recovery-scheduler poll cadence, in milliseconds (S07-09). Drives the {@code @Scheduled} scan
     * so it runs at {@code recovery-interval-seconds} (the lease default is 5 s, hence 5000 ms). At
     * least 1 s; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.recovery-fixed-rate-ms}.
     */
    @Min(value = 1, message = "agentflow.worker.recovery-fixed-rate-ms must be at least 1")
    private long recoveryFixedRateMs = 5_000L;

    /**
     * Whether the approval-expiry sweep (S11-05) runs in this process. {@code false} by default so
     * the skeleton (and the API role) does not expire approvals; the {@code workflow-worker} role
     * enables it, so the sweep that fails a run past its approval deadline lives only where a live
     * worker can drive the failed run's aftermath. Enabled explicitly, not "everywhere by default"
     * (apps/agentflow-app AGENTS.md). Bound from {@code agentflow.worker.approval-expiry-enabled}.
     */
    private boolean approvalExpiryEnabled = false;

    /**
     * Approval-expiry sweep poll cadence, in milliseconds (S11-05). Drives the {@code @Scheduled}
     * scan for {@code PENDING} approvals whose {@code expiry} has passed. At least 1; a value below
     * 1 fails startup. Bound from {@code agentflow.worker.approval-expiry-fixed-rate-ms}.
     */
    @Min(value = 1, message = "agentflow.worker.approval-expiry-fixed-rate-ms must be at least 1")
    private long approvalExpiryFixedRateMs = 5_000L;

    /**
     * Maximum number of overdue approvals the expiry sweep fails in one pass (S11-05). Bounded so
     * one sweep takes ownership of a limited batch rather than table-scanning every approval at
     * once. Default 16; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.approval-expiry-batch-size}.
     */
    @Min(value = 1, message = "agentflow.worker.approval-expiry-batch-size must be at least 1")
    private int approvalExpiryBatchSize = 16;

    /**
     * Whether the document-cleanup sweep (S10-02E) runs in this process. {@code false} by default
     * so the skeleton (and the API role) does not reclaim deleted documents; the {@code
     * ingestion-worker} role enables it, so the automatic reclamation of a document whose object
     * delete failed transiently lives only where a live worker can complete it. Enabled explicitly,
     * not "everywhere by default" (apps/agentflow-app AGENTS.md). Bound from {@code
     * agentflow.worker.cleanup-sweep-enabled}.
     */
    private boolean cleanupSweepEnabled = false;

    /**
     * Document-cleanup sweep poll cadence, in milliseconds (S10-02E). Drives the {@code @Scheduled}
     * scan of {@code DELETE_REQUESTED} documents whose object delete failed transiently. At least
     * 1; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.cleanup-sweep-fixed-rate-ms}.
     */
    @Min(value = 1, message = "agentflow.worker.cleanup-sweep-fixed-rate-ms must be at least 1")
    private long cleanupSweepFixedRateMs = 5_000L;

    /**
     * Maximum number of pending {@code DELETE_REQUESTED} documents the cleanup sweep re-drives in
     * one pass (S10-02E). Bounded so one sweep takes ownership of a limited batch rather than
     * table-scanning every pending deletion at once. Default 16; a value below 1 fails startup.
     * Bound from {@code agentflow.worker.cleanup-sweep-batch-size}.
     */
    @Min(value = 1, message = "agentflow.worker.cleanup-sweep-batch-size must be at least 1")
    private int cleanupSweepBatchSize = 16;

    /**
     * Whether the orphan-sweep ({@code S10-02F}) runs in this process. {@code false} by default so
     * the skeleton (and the API role) does not reconcile document-originals objects; the {@code
     * ingestion-worker} role enables it, so the bounded reconciliation of orphan uploads lives only
     * where a live worker can complete it. Enabled explicitly, not "everywhere by default"
     * (apps/agentflow-app AGENTS.md). Bound from {@code agentflow.worker.orphan-sweep-enabled}.
     */
    private boolean orphanSweepEnabled = false;

    /**
     * Orphan-sweep poll cadence, in milliseconds ({@code S10-02F}). Drives the {@code @Scheduled}
     * reconciliation scan of the document-originals prefix. At least 1; a value below 1 fails
     * startup. Bound from {@code agentflow.worker.orphan-sweep-fixed-rate-ms}.
     */
    @Min(value = 1, message = "agentflow.worker.orphan-sweep-fixed-rate-ms must be at least 1")
    private long orphanSweepFixedRateMs = 60_000L;

    /**
     * Grace period, in milliseconds ({@code S10-02F}): an object younger than this is never deleted
     * by the orphan-sweep, so an in-flight upload (object written, row not yet committed) is always
     * preserved. At least 1; a value below 1 fails startup. Default 1 hour. Bound from {@code
     * agentflow.worker.orphan-sweep-grace-period-ms}.
     */
    @Min(value = 1, message = "agentflow.worker.orphan-sweep-grace-period-ms must be at least 1")
    private long orphanSweepGracePeriodMs = 3_600_000L;

    /**
     * Whether the orphan-sweep deletes objects ({@code false} = live) or only reports them ({@code
     * true} = dry-run, the safe default). In the dry-run pass no object is deleted and no audit row
     * is written — the operator flips this to {@code false} deliberately, after reviewing a bounded
     * pass. Bound from {@code agentflow.worker.orphan-sweep-dry-run}.
     */
    private boolean orphanSweepDryRun = true;

    /**
     * Maximum number of objects the orphan-sweep examines in one pass ({@code S10-02F}). Bounded so
     * a single pass owns a limited window rather than scanning the whole bucket at once. Default
     * 32; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.orphan-sweep-max-objects-per-pass}.
     */
    @Min(
        value = 1,
        message = "agentflow.worker.orphan-sweep-max-objects-per-pass must be at least 1")
    private int orphanSweepMaxObjectsPerPass = 32;

    /**
     * List page size for the orphan-sweep object-side scan ({@code S10-02F}) — the storage
     * contract's bound is 1–100, so this knob is bounded the same way. Default 50. Bound from
     * {@code agentflow.worker.orphan-sweep-list-page-size}.
     */
    @Min(value = 1, message = "agentflow.worker.orphan-sweep-list-page-size must be at least 1")
    @Max(value = 100, message = "agentflow.worker.orphan-sweep-list-page-size must be at most 100")
    private int orphanSweepListPageSize = 50;

    /**
     * Maximum number of documents-bearing tenants the orphan-sweep row-side scan covers in one pass
     * ({@code S10-02F}). Bounded so one pass owns a limited tenant window. Default 4; a value below
     * 1 fails startup. Bound from {@code agentflow.worker.orphan-sweep-max-tenants-per-pass}.
     */
    @Min(
        value = 1,
        message = "agentflow.worker.orphan-sweep-max-tenants-per-pass must be at least 1")
    private int orphanSweepMaxTenantsPerPass = 4;

    /**
     * Maximum number of rows the orphan-sweep row-side scan reads per tenant in one pass ({@code
     * S10-02F}) — the bound for the stale-{@code FAILED} read and the most-recent-rows read.
     * Default 16; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.orphan-sweep-max-rows-per-tenant}.
     */
    @Min(
        value = 1,
        message = "agentflow.worker.orphan-sweep-max-rows-per-tenant must be at least 1")
    private int orphanSweepMaxRowsPerTenant = 16;

    /**
     * Whether the worker poll loop (S07-13, the graceful-shutdown lifecycle) drives the {@link
     * WorkflowWorker} in this process. {@code false} by default: the {@code api} role and the
     * DB-less skeleton never start a loop without a live worker; the {@code workflow-worker} role
     * enables it explicitly. Enabled explicitly, not "everywhere by default" (apps/agentflow-app
     * AGENTS.md). Bound from {@code agentflow.worker.loop-enabled}.
     */
    private boolean loopEnabled = false;

    /**
     * Whether the ingestion indexing worker (S10-13 — the Kafka consumer of {@code
     * agentflow.document.ingestion-requested.v1} driving extract → chunk → embed → index) runs in
     * this process. {@code false} by default: the {@code api} role and the DB-less skeleton never
     * start a Kafka consumer; the {@code ingestion-worker} role enables it explicitly, not
     * "everywhere by default" (apps/agentflow-app AGENTS.md). Bound from {@code
     * agentflow.worker.ingestion-loop-enabled}.
     */
    private boolean ingestionLoopEnabled = false;

    /**
     * The Kafka consumer long-poll timeout of the ingestion indexing worker, in milliseconds
     * (S10-13): how long one {@code poll} waits for records before the loop re-checks the shutdown
     * flag. Bounds the graceful-stop latency (a wakeup interrupts the wait anyway). At least 100
     * ms; a value below 100 fails startup. Bound from {@code
     * agentflow.worker.ingestion-poll-timeout-ms}.
     */
    @Min(value = 100, message = "agentflow.worker.ingestion-poll-timeout-ms must be at least 100")
    private long ingestionPollTimeoutMs = 1_000L;

    /**
     * The bounded immediate retry of the ingestion indexing business change (S10-13, the {@code
     * InboxDedupService} attempt budget): how many times a transiently failing indexing pass is
     * re-run inside the inbox transaction before the event is held (RETRY / DLQ, S06-11). At least
     * 1; a value below 1 fails startup. Bound from {@code agentflow.worker.ingestion-max-attempts}.
     */
    @Min(value = 1, message = "agentflow.worker.ingestion-max-attempts must be at least 1")
    private int ingestionMaxAttempts = 3;

    /**
     * The tenants the worker poll loop serves. The loop calls {@code WorkflowWorker#pollOnce} for
     * each of these on every cadence; an empty list serves nothing until a tenant source is wired.
     * This is the local-skeleton placeholder for the eventual per-tenant Kafka-consumer driver: the
     * production driver discovers tenants from the trusted identity layer, never from a body/query
     * header (invariant 1), so this list is an operator-set start-up set, never a trust anchor.
     * Defaults to empty. Bound from {@code agentflow.worker.tenants}.
     */
    private List<UUID> tenants = List.of();

    /**
     * Maximum time in seconds the worker lifecycle waits for the in-flight step to finish before it
     * abandons the drain on shutdown (S07-13). The bounded drain gives a step a fair chance to
     * complete cleanly; when the timeout elapses the loop thread is left to run (its run-level
     * lease then expires and the stale-run recovery scheduler re-claims the run, so termination
     * never leaves a {@code RUNNING} run without recovery). At least 1 s; a value below 1 fails
     * startup. Bound from {@code agentflow.worker.shutdown.timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.worker.shutdown.timeout-seconds must be at least 1")
    private long shutdownTimeoutSeconds = 30L;

    /**
     * @return whether the worker poll loop runs in this process (see {@link #loopEnabled})
     */
    public boolean isLoopEnabled() {
      return loopEnabled;
    }

    /**
     * @param loopEnabled whether the worker poll loop runs in this process (default {@code false})
     */
    public void setLoopEnabled(boolean loopEnabled) {
      this.loopEnabled = loopEnabled;
    }

    /**
     * @return whether the ingestion indexing worker runs in this process (default {@code false})
     */
    public boolean isIngestionLoopEnabled() {
      return ingestionLoopEnabled;
    }

    /**
     * @param ingestionLoopEnabled whether the ingestion indexing worker runs in this process
     *     (default {@code false}; the {@code ingestion-worker} role enables it)
     */
    public void setIngestionLoopEnabled(boolean ingestionLoopEnabled) {
      this.ingestionLoopEnabled = ingestionLoopEnabled;
    }

    /**
     * @return the Kafka consumer long-poll timeout of the ingestion indexing worker, in
     *     milliseconds (default {@code 1000})
     */
    public long getIngestionPollTimeoutMs() {
      return ingestionPollTimeoutMs;
    }

    /**
     * @param ingestionPollTimeoutMs the Kafka consumer long-poll timeout in milliseconds (at least
     *     100)
     */
    public void setIngestionPollTimeoutMs(long ingestionPollTimeoutMs) {
      this.ingestionPollTimeoutMs = ingestionPollTimeoutMs;
    }

    /**
     * @return the bounded immediate retry of the ingestion indexing business change (default {@code
     *     3})
     */
    public int getIngestionMaxAttempts() {
      return ingestionMaxAttempts;
    }

    /**
     * @param ingestionMaxAttempts the bounded immediate retry of the ingestion indexing business
     *     change (at least 1)
     */
    public void setIngestionMaxAttempts(int ingestionMaxAttempts) {
      this.ingestionMaxAttempts = ingestionMaxAttempts;
    }

    /**
     * @return the tenants the worker poll loop serves (empty by default)
     */
    public List<UUID> getTenants() {
      return tenants;
    }

    /**
     * @param tenants the tenants the worker poll loop serves (an empty list serves nothing)
     */
    public void setTenants(List<UUID> tenants) {
      this.tenants = tenants == null ? List.of() : tenants;
    }

    /**
     * @return the bounded-drain ceiling on shutdown, in seconds (default {@code 30})
     */
    public long getShutdownTimeoutSeconds() {
      return shutdownTimeoutSeconds;
    }

    /**
     * @param shutdownTimeoutSeconds the bounded-drain ceiling on shutdown in seconds (at least 1)
     */
    public void setShutdownTimeoutSeconds(long shutdownTimeoutSeconds) {
      this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
    }

    /**
     * The worker poll loop cadence, in milliseconds (S07-13). The {@link WorkerLifecycle} sleeps
     * this long between {@code WorkflowWorker#pollOnce} passes over the configured tenants. At
     * least 100 ms; a value below 100 fails startup (a sub-second poll loop is not a loop, it is a
     * spin). Bound from {@code agentflow.worker.poll-interval-ms}.
     */
    @Min(value = 100, message = "agentflow.worker.poll-interval-ms must be at least 100")
    private long pollIntervalMs = 5_000L;

    /**
     * @return the worker poll loop cadence in milliseconds (default {@code 5000})
     */
    public long getPollIntervalMs() {
      return pollIntervalMs;
    }

    /**
     * @param pollIntervalMs the worker poll loop cadence in milliseconds (at least 100)
     */
    public void setPollIntervalMs(long pollIntervalMs) {
      this.pollIntervalMs = pollIntervalMs;
    }

    /**
     * @return the lease tuning group
     */
    public Lease getLease() {
      return lease;
    }

    /**
     * @return the retry-tuning group (S07-10)
     */
    public Retry getRetry() {
      return retry;
    }

    /**
     * @return this worker instance id, or {@code null} when the profile left it unset (a UUID is
     *     generated by {@link RunLeaseService} so {@code lease_owner} is never blank)
     */
    public String getInstanceId() {
      return instanceId;
    }

    /**
     * @param instanceId the worker instance id to record on {@code lease_owner} (nullable)
     */
    public void setInstanceId(String instanceId) {
      this.instanceId = instanceId;
    }

    /**
     * @return whether the worker will call protected APIs or external services through the
     *     machine-to-machine client (default {@code false})
     */
    public boolean isServiceClientEnabled() {
      return serviceClientEnabled;
    }

    /**
     * @param serviceClientEnabled whether the worker will call protected APIs or external services
     *     through the machine-to-machine client (default {@code false})
     */
    public void setServiceClientEnabled(boolean serviceClientEnabled) {
      this.serviceClientEnabled = serviceClientEnabled;
    }

    /**
     * @return whether the stale-run recovery scheduler (S07-09) runs in this process (default
     *     {@code false}, enabled by the {@code workflow-worker} role)
     */
    public boolean isRecoveryEnabled() {
      return recoveryEnabled;
    }

    /**
     * @param recoveryEnabled whether the recovery scheduler runs in this process (default {@code
     *     false})
     */
    public void setRecoveryEnabled(boolean recoveryEnabled) {
      this.recoveryEnabled = recoveryEnabled;
    }

    /**
     * @return the maximum number of expired-lease runs the recovery scheduler re-claims per pass
     *     (default {@code 8})
     */
    public int getMaxConcurrentRuns() {
      return maxConcurrentRuns;
    }

    /**
     * @param maxConcurrentRuns the per-pass re-claim bound (at least 1)
     */
    public void setMaxConcurrentRuns(int maxConcurrentRuns) {
      this.maxConcurrentRuns = maxConcurrentRuns;
    }

    /**
     * @return the recovery-scheduler poll cadence in milliseconds (default {@code 5000})
     */
    public long getRecoveryFixedRateMs() {
      return recoveryFixedRateMs;
    }

    /**
     * @param recoveryFixedRateMs the recovery-scheduler poll cadence in milliseconds (at least 1)
     */
    public void setRecoveryFixedRateMs(long recoveryFixedRateMs) {
      this.recoveryFixedRateMs = recoveryFixedRateMs;
    }

    /**
     * @return whether the approval-expiry sweep (S11-05) runs in this process (default {@code
     *     false}, enabled by the {@code workflow-worker} role)
     */
    public boolean isApprovalExpiryEnabled() {
      return approvalExpiryEnabled;
    }

    /**
     * @param approvalExpiryEnabled whether the approval-expiry sweep runs in this process (default
     *     {@code false})
     */
    public void setApprovalExpiryEnabled(boolean approvalExpiryEnabled) {
      this.approvalExpiryEnabled = approvalExpiryEnabled;
    }

    /**
     * @return the approval-expiry sweep poll cadence in milliseconds (default {@code 5000})
     */
    public long getApprovalExpiryFixedRateMs() {
      return approvalExpiryFixedRateMs;
    }

    /**
     * @param approvalExpiryFixedRateMs the approval-expiry sweep poll cadence in milliseconds (at
     *     least 1)
     */
    public void setApprovalExpiryFixedRateMs(long approvalExpiryFixedRateMs) {
      this.approvalExpiryFixedRateMs = approvalExpiryFixedRateMs;
    }

    /**
     * @return the maximum number of overdue approvals the expiry sweep fails per pass (default
     *     {@code 16})
     */
    public int getApprovalExpiryBatchSize() {
      return approvalExpiryBatchSize;
    }

    /**
     * @param approvalExpiryBatchSize the per-pass expiry bound (at least 1)
     */
    public void setApprovalExpiryBatchSize(int approvalExpiryBatchSize) {
      this.approvalExpiryBatchSize = approvalExpiryBatchSize;
    }

    /**
     * @return whether the document-cleanup sweep (S10-02E) runs in this process (default {@code
     *     false}, enabled by the {@code ingestion-worker} role)
     */
    public boolean isCleanupSweepEnabled() {
      return cleanupSweepEnabled;
    }

    /**
     * @param cleanupSweepEnabled whether the document-cleanup sweep runs in this process (default
     *     {@code false})
     */
    public void setCleanupSweepEnabled(boolean cleanupSweepEnabled) {
      this.cleanupSweepEnabled = cleanupSweepEnabled;
    }

    /**
     * @return the document-cleanup sweep poll cadence in milliseconds (default {@code 5000})
     */
    public long getCleanupSweepFixedRateMs() {
      return cleanupSweepFixedRateMs;
    }

    /**
     * @param cleanupSweepFixedRateMs the document-cleanup sweep poll cadence in milliseconds (at
     *     least 1)
     */
    public void setCleanupSweepFixedRateMs(long cleanupSweepFixedRateMs) {
      this.cleanupSweepFixedRateMs = cleanupSweepFixedRateMs;
    }

    /**
     * @return the maximum number of pending deletions the cleanup sweep re-drives per pass (default
     *     {@code 16})
     */
    public int getCleanupSweepBatchSize() {
      return cleanupSweepBatchSize;
    }

    /**
     * @param cleanupSweepBatchSize the per-pass cleanup bound (at least 1)
     */
    public void setCleanupSweepBatchSize(int cleanupSweepBatchSize) {
      this.cleanupSweepBatchSize = cleanupSweepBatchSize;
    }

    /**
     * @return whether the orphan-sweep (S10-02F) runs in this process (default {@code false},
     *     enabled by the {@code ingestion-worker} role)
     */
    public boolean isOrphanSweepEnabled() {
      return orphanSweepEnabled;
    }

    /**
     * @param orphanSweepEnabled whether the orphan-sweep runs in this process (default {@code
     *     false})
     */
    public void setOrphanSweepEnabled(boolean orphanSweepEnabled) {
      this.orphanSweepEnabled = orphanSweepEnabled;
    }

    /**
     * @return the orphan-sweep poll cadence in milliseconds (default {@code 60000})
     */
    public long getOrphanSweepFixedRateMs() {
      return orphanSweepFixedRateMs;
    }

    /**
     * @param orphanSweepFixedRateMs the orphan-sweep poll cadence in milliseconds (at least 1)
     */
    public void setOrphanSweepFixedRateMs(long orphanSweepFixedRateMs) {
      this.orphanSweepFixedRateMs = orphanSweepFixedRateMs;
    }

    /**
     * @return the orphan-sweep grace period in milliseconds (default {@code 3600000}, one hour)
     */
    public long getOrphanSweepGracePeriodMs() {
      return orphanSweepGracePeriodMs;
    }

    /**
     * @param orphanSweepGracePeriodMs the grace period in milliseconds (at least 1)
     */
    public void setOrphanSweepGracePeriodMs(long orphanSweepGracePeriodMs) {
      this.orphanSweepGracePeriodMs = orphanSweepGracePeriodMs;
    }

    /**
     * @return whether the orphan-sweep is in dry-run (report-only) mode (default {@code true})
     */
    public boolean isOrphanSweepDryRun() {
      return orphanSweepDryRun;
    }

    /**
     * @param orphanSweepDryRun whether the orphan-sweep reports without deleting (default {@code
     *     true})
     */
    public void setOrphanSweepDryRun(boolean orphanSweepDryRun) {
      this.orphanSweepDryRun = orphanSweepDryRun;
    }

    /**
     * @return the maximum number of objects the orphan-sweep examines per pass (default {@code 32})
     */
    public int getOrphanSweepMaxObjectsPerPass() {
      return orphanSweepMaxObjectsPerPass;
    }

    /**
     * @param orphanSweepMaxObjectsPerPass the per-pass object-side bound (at least 1)
     */
    public void setOrphanSweepMaxObjectsPerPass(int orphanSweepMaxObjectsPerPass) {
      this.orphanSweepMaxObjectsPerPass = orphanSweepMaxObjectsPerPass;
    }

    /**
     * @return the orphan-sweep list page size (default {@code 50}, bounds 1–100)
     */
    public int getOrphanSweepListPageSize() {
      return orphanSweepListPageSize;
    }

    /**
     * @param orphanSweepListPageSize the list page size (1–100)
     */
    public void setOrphanSweepListPageSize(int orphanSweepListPageSize) {
      this.orphanSweepListPageSize = orphanSweepListPageSize;
    }

    /**
     * @return the maximum number of tenants the orphan-sweep row-side scan covers per pass (default
     *     {@code 4})
     */
    public int getOrphanSweepMaxTenantsPerPass() {
      return orphanSweepMaxTenantsPerPass;
    }

    /**
     * @param orphanSweepMaxTenantsPerPass the per-pass row-side tenant window (at least 1)
     */
    public void setOrphanSweepMaxTenantsPerPass(int orphanSweepMaxTenantsPerPass) {
      this.orphanSweepMaxTenantsPerPass = orphanSweepMaxTenantsPerPass;
    }

    /**
     * @return the maximum number of rows the orphan-sweep row-side scan reads per tenant per pass
     *     (default {@code 16})
     */
    public int getOrphanSweepMaxRowsPerTenant() {
      return orphanSweepMaxRowsPerTenant;
    }

    /**
     * @param orphanSweepMaxRowsPerTenant the per-tenant row-side bound (at least 1)
     */
    public void setOrphanSweepMaxRowsPerTenant(int orphanSweepMaxRowsPerTenant) {
      this.orphanSweepMaxRowsPerTenant = orphanSweepMaxRowsPerTenant;
    }

    /**
     * Lease lifetime and cadence (ADR-011). The three intervals keep the relationships that make
     * reclamation correct and fast: a live worker heartbeats (S07-04) at least three times within
     * one {@code duration-seconds} TTL, and the recovery scheduler (S07-09) scans at least every
     * {@code recovery-interval-seconds}, so a dead owner is noticed within {@code duration +
     * recovery-interval}. These defaults match the test config that bounds the S07-15 resume time.
     */
    public static class Lease {

      /**
       * Lease lifetime, in seconds, without a heartbeat. Computed as {@code lease_until = now +
       * duration-seconds} on claim. Default 30: well above a normal step, below the crash-detection
       * horizon.
       */
      @Min(value = 1, message = "agentflow.worker.lease.duration-seconds must be at least 1")
      private int durationSeconds = 30;

      /**
       * Heartbeat cadence, in seconds. A live worker extends the lease this often, so a single lost
       * heartbeat (or GC pause) never expires a healthy lease; rule {@code interval <= duration /
       * 3}. Default 10.
       */
      @Min(
          value = 1,
          message = "agentflow.worker.lease.heartbeat-interval-seconds must be at least 1")
      private int heartbeatIntervalSeconds = 10;

      /**
       * How often the recovery scheduler (S07-09) scans for expired leases, in seconds. Bounded so
       * {@code duration + recovery-interval <= 60} in the test config (the S07-15 criterion).
       * Default 5.
       */
      @Min(
          value = 1,
          message = "agentflow.worker.lease.recovery-interval-seconds must be at least 1")
      private int recoveryIntervalSeconds = 5;

      /**
       * @return the lease lifetime in seconds (default {@code 30})
       */
      public int getDurationSeconds() {
        return durationSeconds;
      }

      /**
       * @param durationSeconds the lease lifetime in seconds (at least 1)
       */
      public void setDurationSeconds(int durationSeconds) {
        this.durationSeconds = durationSeconds;
      }

      /**
       * @return the heartbeat cadence in seconds (default {@code 10})
       */
      public int getHeartbeatIntervalSeconds() {
        return heartbeatIntervalSeconds;
      }

      /**
       * @param heartbeatIntervalSeconds the heartbeat cadence in seconds (at least 1)
       */
      public void setHeartbeatIntervalSeconds(int heartbeatIntervalSeconds) {
        this.heartbeatIntervalSeconds = heartbeatIntervalSeconds;
      }

      /**
       * @return the recovery scan interval in seconds (default {@code 5})
       */
      public int getRecoveryIntervalSeconds() {
        return recoveryIntervalSeconds;
      }

      /**
       * @param recoveryIntervalSeconds the recovery scan interval in seconds (at least 1)
       */
      public void setRecoveryIntervalSeconds(int recoveryIntervalSeconds) {
        this.recoveryIntervalSeconds = recoveryIntervalSeconds;
      }
    }

    /**
     * Retry policy for a failed step (S07-10). Bound from {@code agentflow.worker.retry.*}. The
     * values back a {@link com.example.agentflow.workflowexecution.domain.RetryPolicy} value
     * object; they are configuration, not magic numbers (apps/agentflow-app AGENTS.md: retry lives
     * in configuration). The {@code multiplier} and the {@code maxDelay >= baseDelay} relationship
     * are not Jakarta-validated here — {@link
     * com.example.agentflow.workflowexecution.domain.RetryPolicy#of} rejects an invalid combination
     * at bean creation, so a misconfiguration still fails boot.
     */
    public static class Retry {

      /**
       * Maximum number of attempts (the initial attempt plus retries) before a step fails
       * permanently. Default 3.
       */
      @Min(value = 1, message = "agentflow.worker.retry.max-attempts must be at least 1")
      private int maxAttempts = 3;

      /**
       * Base delay, in seconds, before the first retry ({@code multiplier^0}). Grows exponentially
       * from it. Default 1; 0 is allowed (no delay on the first retry).
       */
      @Min(value = 0, message = "agentflow.worker.retry.base-delay-seconds must be non-negative")
      private long baseDelaySeconds = 1;

      /**
       * Exponential growth factor applied per attempt. {@code 1.0} keeps the delay constant; a
       * value above 1 grows it. Must be at least 1.0 (validated in {@link
       * com.example.agentflow.workflowexecution.domain.RetryPolicy#of}). Default 2.0.
       */
      private double multiplier = 2.0;

      /**
       * Maximum delay, in seconds, every backoff is capped to. Must be at least {@code
       * baseDelay-seconds} (validated in {@link
       * com.example.agentflow.workflowexecution.domain.RetryPolicy#of}). Default 60.
       */
      @Min(value = 1, message = "agentflow.worker.retry.max-delay-seconds must be at least 1")
      private long maxDelaySeconds = 60;

      /**
       * Whether full jitter is applied to the computed backoff (reduces a thundering herd while
       * keeping the maximum wait bounded by {@code max-delay-seconds}). Default true.
       */
      private boolean jitter = true;

      /**
       * @return the maximum number of attempts before a step fails permanently (default {@code 3})
       */
      public int getMaxAttempts() {
        return maxAttempts;
      }

      /**
       * @param maxAttempts the maximum number of attempts before a step fails permanently (at least
       *     1)
       */
      public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
      }

      /**
       * @return the base retry delay in seconds (default {@code 1})
       */
      public long getBaseDelaySeconds() {
        return baseDelaySeconds;
      }

      /**
       * @param baseDelaySeconds the base retry delay in seconds (non-negative)
       */
      public void setBaseDelaySeconds(long baseDelaySeconds) {
        this.baseDelaySeconds = baseDelaySeconds;
      }

      /**
       * @return the exponential growth factor (at least 1.0)
       */
      public double getMultiplier() {
        return multiplier;
      }

      /**
       * @param multiplier the exponential growth factor (at least 1.0)
       */
      public void setMultiplier(double multiplier) {
        this.multiplier = multiplier;
      }

      /**
       * @return the capped maximum retry delay in seconds (default {@code 60})
       */
      public long getMaxDelaySeconds() {
        return maxDelaySeconds;
      }

      /**
       * @param maxDelaySeconds the capped maximum retry delay in seconds (at least 1)
       */
      public void setMaxDelaySeconds(long maxDelaySeconds) {
        this.maxDelaySeconds = maxDelaySeconds;
      }

      /**
       * @return whether full jitter is applied to the backoff (default {@code true})
       */
      public boolean isJitter() {
        return jitter;
      }

      /**
       * @param jitter whether full jitter is applied to the backoff
       */
      public void setJitter(boolean jitter) {
        this.jitter = jitter;
      }
    }
  }

  /**
   * Per-run hard execution limits (S11-13). Bound from {@code agentflow.execution.*}. The worker
   * ({@link com.example.agentflow.workflowexecution.application.WorkflowWorker}) reads these once
   * per run and stops the run in a documented, controlled state the moment a limit is reached. A
   * limit of {@code 0} disables the bound. See {@code docs/architecture/run-state-machine.md} and
   * {@code docs/architecture/step-state-machine.md} for the resulting {@code FAILED} transition and
   * {@code docs/architecture/error-taxonomy.md} for the {@code limit_exceeded} error class.
   */
  public static class Execution {

    /** Maximum number of steps the engine executes on a single run before stopping it. */
    @Min(0L)
    private long maxSteps = 1000L;

    /** Maximum number of tool calls a run may make before stopping it. */
    @Min(0L)
    private long maxToolCalls = 100L;

    /** Maximum number of retries the engine may spend on a single run. */
    @Min(0L)
    private long maxRetries = 10L;

    /** Maximum wall-clock duration a single run may take, in seconds. */
    @Min(0L)
    private long maxWallClockSeconds = 3600L;

    /**
     * Maximum size, in bytes, of the output of a single step. Exceeding it rejects the step and
     * stops the run (independent of the storage-only {@link Checkpoint#getMaxInlineBytes()}).
     */
    @Min(0L)
    private long maxOutputBytes = 10_000_000L;

    /** Maximum number of calls a single step's handler may run concurrently. */
    @Min(0L)
    private long maxParallelCalls = 4L;

    /**
     * @return the maximum number of steps executed per run
     */
    public long getMaxSteps() {
      return maxSteps;
    }

    /**
     * @param maxSteps the maximum number of steps executed per run
     */
    public void setMaxSteps(long maxSteps) {
      this.maxSteps = maxSteps;
    }

    /**
     * @return the maximum number of tool calls per run
     */
    public long getMaxToolCalls() {
      return maxToolCalls;
    }

    /**
     * @param maxToolCalls the maximum number of tool calls per run
     */
    public void setMaxToolCalls(long maxToolCalls) {
      this.maxToolCalls = maxToolCalls;
    }

    /**
     * @return the maximum number of retries per run
     */
    public long getMaxRetries() {
      return maxRetries;
    }

    /**
     * @param maxRetries the maximum number of retries per run
     */
    public void setMaxRetries(long maxRetries) {
      this.maxRetries = maxRetries;
    }

    /**
     * @return the maximum wall-clock duration of a run in seconds
     */
    public long getMaxWallClockSeconds() {
      return maxWallClockSeconds;
    }

    /**
     * @param maxWallClockSeconds the maximum wall-clock duration of a run in seconds
     */
    public void setMaxWallClockSeconds(long maxWallClockSeconds) {
      this.maxWallClockSeconds = maxWallClockSeconds;
    }

    /**
     * @return the maximum step-output size in bytes
     */
    public long getMaxOutputBytes() {
      return maxOutputBytes;
    }

    /**
     * @param maxOutputBytes the maximum step-output size in bytes
     */
    public void setMaxOutputBytes(long maxOutputBytes) {
      this.maxOutputBytes = maxOutputBytes;
    }

    /**
     * @return the maximum number of concurrent calls per step's handler
     */
    public long getMaxParallelCalls() {
      return maxParallelCalls;
    }

    /**
     * @param maxParallelCalls the maximum number of concurrent calls per step's handler
     */
    public void setMaxParallelCalls(long maxParallelCalls) {
      this.maxParallelCalls = maxParallelCalls;
    }
  }

  /**
   * Tool-executor bounds (S08-10). Bound from {@code agentflow.tools.executor.*}. The limits live
   * here, not in code (apps/agentflow-app AGENTS.md: budgets and limits are configuration). They
   * back the {@link com.example.agentflow.toolexecution.application.BoundedToolExecutor} bean: the
   * per-tool timeout itself is not configured here — it is part of every {@code ToolDescriptor}
   * (S08-01) — these are the pool and the concurrency caps around the calls.
   */
  public static class Tools {

    @Valid private final Executor executor = new Executor();

    /**
     * @return the validated tool-executor pool/concurrency settings
     */
    public Executor getExecutor() {
      return executor;
    }

    /** Pool and concurrency caps for the bounded tool executor (S08-10). */
    public static class Executor {

      /**
       * Size of the fixed thread pool the tool calls run on. Bounded so a burst of slow calls
       * cannot spawn unbounded threads; the pool threads are shared by every tenant. Default 8. At
       * least 1; a value below 1 fails startup.
       */
      @Min(value = 1, message = "agentflow.tools.executor.pool-size must be at least 1")
      private int poolSize = 8;

      /**
       * Maximum number of tool calls the whole process runs at once (the global cap). Calls beyond
       * it are rejected immediately with a {@code concurrency_limited} outcome, never queued.
       * Default 32. At least 1; a value below 1 fails startup.
       */
      @Min(
          value = 1,
          message = "agentflow.tools.executor.global-max-concurrency must be at least 1")
      private int globalMaxConcurrency = 32;

      /**
       * Maximum number of tool calls a single tenant may occupy at once (the per-tenant cap), so
       * one noisy tenant cannot starve the rest. Default 8. At least 1; a value below 1 fails
       * startup.
       */
      @Min(
          value = 1,
          message = "agentflow.tools.executor.per-tenant-max-concurrency must be at least 1")
      private int perTenantMaxConcurrency = 8;

      /**
       * @return the tool-call pool size (default {@code 8})
       */
      public int getPoolSize() {
        return poolSize;
      }

      /**
       * @param poolSize the tool-call pool size (at least 1)
       */
      public void setPoolSize(int poolSize) {
        this.poolSize = poolSize;
      }

      /**
       * @return the global concurrency cap (default {@code 32})
       */
      public int getGlobalMaxConcurrency() {
        return globalMaxConcurrency;
      }

      /**
       * @param globalMaxConcurrency the global concurrency cap (at least 1)
       */
      public void setGlobalMaxConcurrency(int globalMaxConcurrency) {
        this.globalMaxConcurrency = globalMaxConcurrency;
      }

      /**
       * @return the per-tenant concurrency cap (default {@code 8})
       */
      public int getPerTenantMaxConcurrency() {
        return perTenantMaxConcurrency;
      }

      /**
       * @param perTenantMaxConcurrency the per-tenant concurrency cap (at least 1)
       */
      public void setPerTenantMaxConcurrency(int perTenantMaxConcurrency) {
        this.perTenantMaxConcurrency = perTenantMaxConcurrency;
      }
    }
  }

  /**
   * AI provider resilience settings (S09-09). Bound from {@code agentflow.ai.*}; these keep the
   * provider timeouts, bounded retry-backoff and the parallel-call cap in configuration rather than
   * hard-coded in the adapter. The connect/read timeouts are applied to the underlying HTTP client;
   * the overall timeout, the bounded retry with jitter and the concurrency cap are enforced by the
   * resilient wrapper ({@code ai.provider.ResilientChatModel}).
   */
  public static class Ai {

    @Valid private final Timeout timeout = new Timeout();
    @Valid private final Retry retry = new Retry();

    /** Maximum number of concurrent chat calls to the provider (default 4, at least 1). */
    @Min(value = 1, message = "agentflow.ai.max-parallel-calls must be at least 1")
    private int maxParallelCalls = 4;

    /**
     * @return the maximum number of concurrent chat calls (default {@code 4})
     */
    public int getMaxParallelCalls() {
      return maxParallelCalls;
    }

    /**
     * @param maxParallelCalls the maximum number of concurrent chat calls (at least 1)
     */
    public void setMaxParallelCalls(int maxParallelCalls) {
      this.maxParallelCalls = maxParallelCalls;
    }

    /**
     * @return the validated timeout settings (connect/read/overall)
     */
    public Timeout getTimeout() {
      return timeout;
    }

    /**
     * @return the validated retry settings (bounded backoff with jitter)
     */
    public Retry getRetry() {
      return retry;
    }

    /** Connect/read/overall timeouts (seconds). */
    public static class Timeout {

      /** Connect timeout, in seconds, before a connection is established (default 10). */
      @Min(value = 1, message = "agentflow.ai.timeout.connect-seconds must be at least 1")
      private long connectSeconds = 10;

      /** Read timeout, in seconds, for the server to produce a response (default 120). */
      @Min(value = 1, message = "agentflow.ai.timeout.read-seconds must be at least 1")
      private long readSeconds = 120;

      /**
       * Overall timeout, in seconds, for the whole chat call measured from the wall clock; the
       * resilient wrapper aborts the call and fails it once it is exceeded (default 150).
       */
      @Min(value = 1, message = "agentflow.ai.timeout.overall-seconds must be at least 1")
      private long overallSeconds = 150;

      /**
       * @return the connect timeout in seconds (default {@code 10})
       */
      public long getConnectSeconds() {
        return connectSeconds;
      }

      /**
       * @param connectSeconds the connect timeout in seconds (at least 1)
       */
      public void setConnectSeconds(long connectSeconds) {
        this.connectSeconds = connectSeconds;
      }

      /**
       * @return the read timeout in seconds (default {@code 120})
       */
      public long getReadSeconds() {
        return readSeconds;
      }

      /**
       * @param readSeconds the read timeout in seconds (at least 1)
       */
      public void setReadSeconds(long readSeconds) {
        this.readSeconds = readSeconds;
      }

      /**
       * @return the overall timeout in seconds (default {@code 150})
       */
      public long getOverallSeconds() {
        return overallSeconds;
      }

      /**
       * @param overallSeconds the overall timeout in seconds (at least 1)
       */
      public void setOverallSeconds(long overallSeconds) {
        this.overallSeconds = overallSeconds;
      }
    }

    /**
     * Bounded retry with full jitter (S09-09). Mirrors the {@code workflowexecution}/{@code
     * toolexecution} retry policy shape (same parameters, different module) but is the {@code ai}
     * module's own copy: the architecture gate forbids importing the other modules' {@code
     * domain.RetryPolicy}, so each module owns its retry descriptor.
     */
    public static class Retry {

      /**
       * Maximum number of attempts (the initial attempt plus retries) before the call fails
       * permanently. Default 3.
       */
      @Min(value = 1, message = "agentflow.ai.retry.max-attempts must be at least 1")
      private int maxAttempts = 3;

      /**
       * Base delay, in seconds, before the first retry ({@code multiplier^0}). Grows exponentially
       * from it. Default 1; 0 is allowed (no delay on the first retry).
       */
      @Min(value = 0, message = "agentflow.ai.retry.base-delay-seconds must be non-negative")
      private long baseDelaySeconds = 1;

      /**
       * Exponential growth factor applied per attempt. {@code 1.0} keeps the delay constant; a
       * value above 1 grows it. Must be at least 1.0 (validated in the {@code
       * ai.application.ProviderResiliencePolicy} value object). Default 2.0.
       */
      private double multiplier = 2.0;

      /**
       * Maximum delay, in seconds, every backoff is capped to. Must be at least {@code
       * baseDelay-seconds} (validated in {@code ProviderResiliencePolicy}). Default 60.
       */
      @Min(value = 1, message = "agentflow.ai.retry.max-delay-seconds must be at least 1")
      private long maxDelaySeconds = 60;

      /**
       * Whether full jitter is applied to the computed backoff (reduces a thundering herd while
       * keeping the maximum wait bounded by {@code max-delay-seconds}). Default true.
       */
      private boolean jitter = true;

      /**
       * @return the maximum number of attempts before the call fails permanently (default {@code
       *     3})
       */
      public int getMaxAttempts() {
        return maxAttempts;
      }

      /**
       * @param maxAttempts the maximum number of attempts before the call fails permanently (at
       *     least 1)
       */
      public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
      }

      /**
       * @return the base retry delay in seconds (default {@code 1})
       */
      public long getBaseDelaySeconds() {
        return baseDelaySeconds;
      }

      /**
       * @param baseDelaySeconds the base retry delay in seconds (non-negative)
       */
      public void setBaseDelaySeconds(long baseDelaySeconds) {
        this.baseDelaySeconds = baseDelaySeconds;
      }

      /**
       * @return the exponential growth factor (at least 1.0)
       */
      public double getMultiplier() {
        return multiplier;
      }

      /**
       * @param multiplier the exponential growth factor (at least 1.0)
       */
      public void setMultiplier(double multiplier) {
        this.multiplier = multiplier;
      }

      /**
       * @return the capped maximum retry delay in seconds (default {@code 60})
       */
      public long getMaxDelaySeconds() {
        return maxDelaySeconds;
      }

      /**
       * @param maxDelaySeconds the capped maximum retry delay in seconds (at least 1)
       */
      public void setMaxDelaySeconds(long maxDelaySeconds) {
        this.maxDelaySeconds = maxDelaySeconds;
      }

      /**
       * @return whether full jitter is applied (default {@code true})
       */
      public boolean isJitter() {
        return jitter;
      }

      /**
       * @param jitter whether full jitter is applied
       */
      public void setJitter(boolean jitter) {
        this.jitter = jitter;
      }
    }
  }

  /**
   * Object-storage (Garage) connection and access settings (S07-06A, S10-02). Bound from {@code
   * agentflow.storage.*}. This group describes <b>which</b> bucket the document payloads live in,
   * <b>where</b> the S3-compatible API is, the <b>access policy</b>, and the bounded client
   * transport settings consumed by the S3 client (built in {@code S10-03}); payloads are read and
   * written through the app only, never through a public or anonymous URL (see the {@code S10-02}
   * acceptance). The credentials themselves come from the environment ({@code
   * AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY} / {@code AGENTFLOW_OBJECT_STORAGE_SECRET_KEY}), never from
   * configuration or source (invariant 8) — this class has no credential field.
   *
   * <p>The client is <b>opt-in</b>: {@link Storage#isEnabled()} defaults to {@code false}, so the
   * app boots and passes readiness with no endpoint and no credentials; a profile or storage
   * consumer sets it to {@code true} and the {@code agentflow.storage.*} typed config above is the
   * only thing it can bind. The bucket is <b>private</b>: there is no public-access knob in this
   * config — public / anonymous access is not configurable and is never permitted (invariant 8;
   * ADR-024 rule 4). Objects are read and written only through the app, which owns the credentials
   * and re-checks the tenant (invariant 1) on every access; the object-key convention that
   * namespaces every key by {@code tenantId} ({@link
   * com.example.agentflow.knowledgebase.domain.DocumentObjectKey}) is a defence-in-depth on top of
   * that app-layer decision.
   */
  public static class Storage {

    /**
     * Whether the S3 client is wired (default {@code false}). When {@code false} no S3 client bean
     * exists and the app boots and passes readiness with no object-storage endpoint and no
     * credentials — the same opt-in shape as Redis (S12-16). A profile or a storage-role consumer
     * sets it to {@code true}; the {@code agentflow.storage.*} typed config below is the only thing
     * it can bind, and the credentials it needs stay in the environment, never here.
     */
    private boolean enabled = false;

    /**
     * Whether the S3 client uses path-style addressing (default {@code true}). Garage serves
     * path-style SigV4 on {@code :3900}; virtual-hosted style is not the default and can be opted
     * in explicitly. Never hardcoded here beyond the safe default.
     */
    private boolean pathStyleAddressing = true;

    /**
     * The S3 endpoint (Garage, path-style SigV4). No default in the base profile: the endpoint is
     * environment-specific and is supplied by the local / kubernetes profiles (and the local {@code
     * .env}, via {@code AGENTFLOW_OBJECT_STORAGE_ENDPOINT}). The S3 client requires it when the
     * storage profile/role is enabled; a {@code null} endpoint fails clearly when the client is
     * built, never silently.
     */
    private String endpoint = null;

    /**
     * Connection timeout, in seconds, before a connection is established. Bounded below so the
     * client cannot hang a thread indefinitely waiting for the storage endpoint; a value below 1
     * fails startup. Bound from {@code agentflow.storage.connection-timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.storage.connection-timeout-seconds must be at least 1")
    private long connectionTimeoutSeconds = 5;

    /**
     * Request timeout, in seconds, for a single object request. Bounded below so a request cannot
     * hang a thread indefinitely; a value below 1 fails startup. Bound from {@code
     * agentflow.storage.request-timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.storage.request-timeout-seconds must be at least 1")
    private long requestTimeoutSeconds = 30;

    /**
     * Maximum number of retry attempts the SDK makes for a single request (default {@code 3}).
     * Bounded below at 0 (a fully disabled retry policy) so a negative value fails startup. Bound
     * from {@code agentflow.storage.max-retry-attempts}.
     */
    @Min(value = 0, message = "agentflow.storage.max-retry-attempts must be at least 0")
    private long maxRetryAttempts = 3;

    /** The bucket object payloads live in. Default {@code agentflow} (S01-15 / ADR-013). */
    private String bucket = "agentflow";

    /**
     * The S3 region. Garage serves on region {@code garage}; kept configurable for the S3 contract.
     */
    private String region = "garage";

    /**
     * @return the S3 endpoint (nullable; supplied by a profile, required by the S3 client)
     */
    public String getEndpoint() {
      return endpoint;
    }

    /**
     * @param endpoint the S3 endpoint
     */
    public void setEndpoint(String endpoint) {
      this.endpoint = endpoint;
    }

    /**
     * @return whether the S3 client is wired (default {@code false})
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * @param enabled whether the S3 client is wired (default {@code false})
     */
    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * @return whether the S3 client uses path-style addressing (default {@code true})
     */
    public boolean isPathStyleAddressing() {
      return pathStyleAddressing;
    }

    /**
     * @param pathStyleAddressing whether to use path-style addressing (default {@code true})
     */
    public void setPathStyleAddressing(boolean pathStyleAddressing) {
      this.pathStyleAddressing = pathStyleAddressing;
    }

    /**
     * @return the connection timeout in seconds (default {@code 5})
     */
    public long getConnectionTimeoutSeconds() {
      return connectionTimeoutSeconds;
    }

    /**
     * @param connectionTimeoutSeconds the connection timeout in seconds (default {@code 5})
     */
    public void setConnectionTimeoutSeconds(long connectionTimeoutSeconds) {
      this.connectionTimeoutSeconds = connectionTimeoutSeconds;
    }

    /**
     * @return the request timeout in seconds (default {@code 30})
     */
    public long getRequestTimeoutSeconds() {
      return requestTimeoutSeconds;
    }

    /**
     * @param requestTimeoutSeconds the request timeout in seconds (default {@code 30})
     */
    public void setRequestTimeoutSeconds(long requestTimeoutSeconds) {
      this.requestTimeoutSeconds = requestTimeoutSeconds;
    }

    /**
     * @return the maximum number of retry attempts (default {@code 3})
     */
    public long getMaxRetryAttempts() {
      return maxRetryAttempts;
    }

    /**
     * @param maxRetryAttempts the maximum number of retry attempts (default {@code 3})
     */
    public void setMaxRetryAttempts(long maxRetryAttempts) {
      this.maxRetryAttempts = maxRetryAttempts;
    }

    /**
     * @return the bucket name (default {@code agentflow})
     */
    public String getBucket() {
      return bucket;
    }

    /**
     * @param bucket the bucket name
     */
    public void setBucket(String bucket) {
      this.bucket = bucket;
    }

    /**
     * @return the S3 region (default {@code garage})
     */
    public String getRegion() {
      return region;
    }

    /**
     * @param region the S3 region
     */
    public void setRegion(String region) {
      this.region = region;
    }
  }

  /**
   * Document-upload limits (S10-03). Bound from {@code agentflow.upload.*}. These are the
   * accept/bound checks that run <b>before</b> a single byte is written to object storage and
   * before a single metadata row is committed (the {@code S10-03} acceptance: an oversized or
   * unsupported file is rejected without leaving a dangling metadata row or object). They live in
   * configuration, not in code, following the rule that budgets and limits are configured, and they
   * are validated at startup so a nonsensical limit fails boot rather than silently accepting
   * everything.
   *
   * <p>Three independent bounds:
   *
   * <ul>
   *   <li><b>max-bytes</b> &mdash; the maximum upload payload size; a larger payload is rejected.
   *   <li><b>max-filename-length</b> &mdash; the maximum length of the sanitised client filename
   *       that is stored on the {@code documents} row; the filename is server-sanitised (no path,
   *       no traversal) so it can never become an object path (invariant 1 / {@code S10-04}).
   *   <li><b>max-media-duration-seconds</b> &mdash; the maximum decoded duration, in seconds, of a
   *       media upload (currently {@code audio/wav}); longer media is rejected. Non-media types are
   *       never duration-checked.
   * </ul>
   */
  /**
   * API rate-limit policy (S04-16). Storage-agnostic: it defines only the per-group per-minute
   * budgets; the adapter that enforces them is the {@link com.example.agentflow.common.RateLimiter}
   * port in {@code common}, produced later in the sprint ({@code S04-17} in-memory, {@code S12-19}
   * Redis). It does not depend on Redis: the app boots and throttles with the in-memory adapter
   * until the Redis adapter is added.
   *
   * <p>Every limit is validated at startup so a nonsensical value fails boot rather than silently
   * accepting everything (S01-17). {@code enabled} is a single kill-switch; the fail-open decision
   * on a Redis outage is handled by the adapter, not here (invariant 2). The budgets match {@code
   * docs/architecture/api-conventions.md}.
   */
  public static class RateLimit {

    /**
     * Kill-switch. When {@code false} the {@code (tenant, principal)} throttle is disabled and the
     * limiter port fails open. Default {@code true}.
     */
    private boolean enabled = true;

    /**
     * Per-group per-minute budgets, keyed by {@link com.example.agentflow.common.RateLimitGroup}. A
     * group absent from the map is unthrottled; a budget of {@code 0} disables the group. The
     * nested {@link Limits} is {@link Valid}-validated so {@code @Min} fires on a nonsensical value
     * at startup.
     */
    @Valid private Limits limits = new Limits();

    /**
     * @return whether the {@code (tenant, principal)} throttle is enabled (default {@code true})
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * @param enabled the kill-switch (default {@code true})
     */
    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * @return the per-group per-minute budgets (default {@code Limits})
     */
    public Limits getLimits() {
      return limits;
    }

    /**
     * @param limits the per-group per-minute budgets
     */
    public void setLimits(Limits limits) {
      this.limits = limits;
    }

    /**
     * The per-group per-minute budgets (S04-16). The app keys them by {@link
     * com.example.agentflow.common.RateLimitGroup}; {@code @Min(1)} rejects a nonsensical budget at
     * startup. Defaults match {@code docs/architecture/api-conventions.md}.
     */
    public static class Limits {

      /**
       * {@code create-run} budget. Bounded from {@code
       * agentflow.ratelimit.limits.create-run.max-per-minute} (default {@code 60}).
       */
      @Valid private CreateRun createRun = new CreateRun();

      /**
       * {@code upload} budget. Bounded from {@code
       * agentflow.ratelimit.limits.upload.max-per-minute} (default {@code 30}).
       */
      @Valid private Upload upload = new Upload();

      /**
       * {@code search/debug} budget. Bounded from {@code
       * agentflow.ratelimit.limits.search-debug.max-per-minute} (default {@code 120}).
       */
      @Valid private SearchDebug searchDebug = new SearchDebug();

      /**
       * {@code ops} budget. Bounded from {@code agentflow.ratelimit.limits.ops.max-per-minute}
       * (default {@code 300}).
       */
      @Valid private Ops ops = new Ops();

      public CreateRun getCreateRun() {
        return createRun;
      }

      public void setCreateRun(CreateRun createRun) {
        this.createRun = createRun;
      }

      public Upload getUpload() {
        return upload;
      }

      public void setUpload(Upload upload) {
        this.upload = upload;
      }

      public SearchDebug getSearchDebug() {
        return searchDebug;
      }

      public void setSearchDebug(SearchDebug searchDebug) {
        this.searchDebug = searchDebug;
      }

      public Ops getOps() {
        return ops;
      }

      public void setOps(Ops ops) {
        this.ops = ops;
      }

      /**
       * @param group the group
       * @return the per-minute budget for the group
       */
      public int maxPerMinute(RateLimitGroup group) {
        return switch (group) {
          case CREATE_RUN -> createRun.getMaxPerMinute();
          case UPLOAD -> upload.getMaxPerMinute();
          case SEARCH_DEBUG -> searchDebug.getMaxPerMinute();
          case OPS -> ops.getMaxPerMinute();
        };
      }

      /** Per-minute budget for {@code create-run}. Default {@code 60}. */
      public static class CreateRun {
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.create-run.max-per-minute must be at least 1")
        private int maxPerMinute = 60;

        public int getMaxPerMinute() {
          return maxPerMinute;
        }

        public void setMaxPerMinute(int maxPerMinute) {
          this.maxPerMinute = maxPerMinute;
        }
      }

      /** Per-minute budget for {@code upload}. Default {@code 30}. */
      public static class Upload {
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.upload.max-per-minute must be at least 1")
        private int maxPerMinute = 30;

        public int getMaxPerMinute() {
          return maxPerMinute;
        }

        public void setMaxPerMinute(int maxPerMinute) {
          this.maxPerMinute = maxPerMinute;
        }
      }

      /** Per-minute budget for {@code search/debug}. Default {@code 120}. */
      public static class SearchDebug {
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.search-debug.max-per-minute must be at least 1")
        private int maxPerMinute = 120;

        public int getMaxPerMinute() {
          return maxPerMinute;
        }

        public void setMaxPerMinute(int maxPerMinute) {
          this.maxPerMinute = maxPerMinute;
        }
      }

      /** Per-minute budget for {@code ops}. Default {@code 300}. */
      public static class Ops {
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.ops.max-per-minute must be at least 1")
        private int maxPerMinute = 300;

        public int getMaxPerMinute() {
          return maxPerMinute;
        }

        public void setMaxPerMinute(int maxPerMinute) {
          this.maxPerMinute = maxPerMinute;
        }
      }
    }
  }

  public static class Upload {

    /** Maximum upload payload size in bytes. Default 10 MiB; at least 1, a value below 1 fails. */
    @Min(value = 1, message = "agentflow.upload.max-bytes must be at least 1")
    private int maxBytes = 10 * 1024 * 1024;

    /** Maximum length of the sanitised filename stored on the document row. Default 255. */
    @Min(value = 1, message = "agentflow.upload.max-filename-length must be at least 1")
    private int maxFileNameLength = 255;

    /**
     * Maximum decoded duration, in seconds, of a media upload before it is rejected. Default 300 (5
     * minutes); at least 1, a value below 1 fails. Only applies to content types flagged as media
     * (currently {@code audio/wav}); static document types are never duration-checked.
     */
    @Min(value = 1, message = "agentflow.upload.max-media-duration-seconds must be at least 1")
    private int maxMediaDurationSeconds = 300;

    /**
     * @return the maximum upload payload size in bytes (default {@code 10485760}, 10 MiB)
     */
    public int getMaxBytes() {
      return maxBytes;
    }

    /**
     * @param maxBytes the maximum upload payload size in bytes (at least 1)
     */
    public void setMaxBytes(int maxBytes) {
      this.maxBytes = maxBytes;
    }

    /**
     * @return the maximum sanitised filename length (default {@code 255})
     */
    public int getMaxFileNameLength() {
      return maxFileNameLength;
    }

    /**
     * @param maxFileNameLength the maximum sanitised filename length (at least 1)
     */
    public void setMaxFileNameLength(int maxFileNameLength) {
      this.maxFileNameLength = maxFileNameLength;
    }

    /**
     * @return the maximum media upload duration in seconds (default {@code 300}, 5 minutes)
     */
    public int getMaxMediaDurationSeconds() {
      return maxMediaDurationSeconds;
    }

    /**
     * @param maxMediaDurationSeconds the maximum media upload duration in seconds (at least 1)
     */
    public void setMaxMediaDurationSeconds(int maxMediaDurationSeconds) {
      this.maxMediaDurationSeconds = maxMediaDurationSeconds;
    }
  }

  /**
   * Document-extraction limits (S10-07; the wall-clock bound S14-10). Bound from {@code
   * agentflow.ingestion.*}; these bound the {@code DocumentParser} the ingestion worker runs on an
   * already-uploaded document (extraction happens in the worker, never in the upload use case
   * &mdash; S10-06). The limits live in configuration, not in code: the number of pages read from a
   * PDF, the number of characters retained from the extracted text and the wall-clock time one
   * extraction may take are capped here so a very large or pathological document cannot exhaust a
   * worker. They are validated at startup so a nonsensical limit fails boot rather than silently
   * accepting everything, mirroring the {@link Upload} limits.
   *
   * <p>Three independent bounds:
   *
   * <ul>
   *   <li><b>max-pages</b> &mdash; the maximum number of pages read from a PDF (default 100). Pages
   *       beyond this cap are not read; {@code ExtractionResult#truncated()} is {@code true} when
   *       the document has more pages than this.
   *   <li><b>max-chars</b> &mdash; the maximum number of characters retained from the extracted
   *       text (default 500000, ~500 KiB). Text beyond this cap is dropped; {@code
   *       ExtractionResult#truncated()} is {@code true} when it was.
   *   <li><b>max-extraction-seconds</b> &mdash; the maximum wall-clock time one extraction may take
   *       (default 60). A document that would exceed this bound is abandoned: the extraction
   *       returns a {@code TIMEOUT} failure (the document never becomes INDEXED).
   * </ul>
   */
  public static class Ingestion {

    /** Maximum number of pages read from a PDF. Default 100; at least 1, a value below 1 fails. */
    @Min(value = 1, message = "agentflow.ingestion.max-pages must be at least 1")
    private int maxPages = 100;

    /**
     * Maximum number of characters retained from the extracted text. Default 500000 (~500 KiB); at
     * least 1, a value below 1 fails.
     */
    @Min(value = 1, message = "agentflow.ingestion.max-chars must be at least 1")
    private int maxChars = 500 * 1000;

    /**
     * Maximum number of seconds one extraction may take (the wall-clock bound of the bounded
     * parser). Default 60; at least 1, a value below 1 fails. A document that would exceed this
     * bound is abandoned as a {@code TIMEOUT} failure — the document never becomes INDEXED.
     */
    @Min(value = 1, message = "agentflow.ingestion.max-extraction-seconds must be at least 1")
    private int maxExtractionSeconds = 60;

    /**
     * Chunk-embedding batching parameters (S10-12), bound from {@code
     * agentflow.ingestion.embedding.*}.
     */
    @Valid private final Embedding embedding = new Embedding();

    /**
     * Indexing idempotency parameters (S10-13), bound from {@code agentflow.ingestion.indexing.*}.
     */
    @Valid private final Indexing indexing = new Indexing();

    /**
     * @return the maximum number of pages read from a PDF (default {@code 100})
     */
    public int getMaxPages() {
      return maxPages;
    }

    /**
     * @param maxPages the maximum number of pages read from a PDF (at least 1)
     */
    public void setMaxPages(int maxPages) {
      this.maxPages = maxPages;
    }

    /**
     * @return the maximum number of characters retained from the extracted text (default {@code
     *     500000})
     */
    public int getMaxChars() {
      return maxChars;
    }

    /**
     * @param maxChars the maximum characters retained from the extracted text (at least 1)
     */
    public void setMaxChars(int maxChars) {
      this.maxChars = maxChars;
    }

    /**
     * @return the maximum number of seconds one extraction may take (default {@code 60})
     */
    public int getMaxExtractionSeconds() {
      return maxExtractionSeconds;
    }

    /**
     * @param maxExtractionSeconds the wall-clock bound for one extraction in seconds (at least 1)
     */
    public void setMaxExtractionSeconds(int maxExtractionSeconds) {
      this.maxExtractionSeconds = maxExtractionSeconds;
    }

    /**
     * @return the chunk-embedding batching parameters (S10-12)
     */
    public Embedding getEmbedding() {
      return embedding;
    }

    /**
     * @return the indexing idempotency parameters (S10-13)
     */
    public Indexing getIndexing() {
      return indexing;
    }

    /**
     * Chunk-embedding batching parameters (S10-12), bound from {@code
     * agentflow.ingestion.embedding.*}. These back the {@code EmbeddingGenerationService} the
     * ingestion worker runs on a chunk set. As with the extraction limits, the value lives in
     * configuration, not code: the per-call batch size sent to the embedding provider is tuned
     * here, and a nonsensical value fails validation at startup. Provider-side rate limiting and
     * retries are the {@code ai} module's resilience layer ({@code ProviderResiliencePolicy},
     * {@code agentflow.ai.retry.*}), not this group.
     */
    public static class Embedding {

      /** Maximum chunk texts per embedding call. Default 32; at least 1, a value below 1 fails. */
      @Min(value = 1, message = "agentflow.ingestion.embedding.batch-size must be at least 1")
      private int batchSize = 32;

      /**
       * @return the maximum chunk texts per embedding call (default {@code 32})
       */
      public int getBatchSize() {
        return batchSize;
      }

      /**
       * @param batchSize the maximum number of texts per {@link EmbeddingPort} call (at least 1)
       */
      public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
      }
    }

    /**
     * Indexing idempotency parameters (S10-13), bound from {@code agentflow.ingestion.indexing.*}.
     * These back the {@code IngestionService} indexing pass. The redelivery policy decides what a
     * redelivered {@code ingestion-requested} event does with an already-indexed document: {@code
     * skip} (the default) leaves the existing index untouched and the pass is a no-op; {@code
     * update} re-embeds and overwrites the chunk rows in place. The value lives in configuration,
     * not code, and an unknown value fails the wiring at startup.
     */
    public static class Indexing {

      /**
       * The redelivery policy name (see {@code ingestion.domain.RedeliveryPolicy}). Held as a
       * string so the global {@code config} package does not import the {@code ingestion.domain}
       * enum; the {@code IngestionConfiguration} bean maps it to the domain policy.
       */
      private String redeliveryPolicy = "skip";

      /**
       * @return the redelivery policy name (default {@code "skip"})
       */
      public String getRedeliveryPolicy() {
        return redeliveryPolicy;
      }

      /**
       * @param redeliveryPolicy the redelivery policy name ({@code "skip"} or {@code "update"})
       */
      public void setRedeliveryPolicy(String redeliveryPolicy) {
        this.redeliveryPolicy = redeliveryPolicy;
      }
    }
  }

  /**
   * Deterministic-chunking parameters (S10-09), bound from {@code agentflow.ingestion.chunking.*}.
   * These back the {@code Chunker} the ingestion worker runs on extracted text. As with the
   * extraction limits, the values live in configuration, not code: the per-chunk character budget
   * and the context overlap are tuned here, and the {@code ChunkingConfig} constructor rejects a
   * nonsensical combination at bean creation (startup), mirroring the {@link Ingestion} group. The
   * strategy is held as a plain string on purpose &mdash; the global {@code config} package must
   * not import the {@code ingestion.domain} enum (that edge would cycle back through {@code
   * ingestion}), so the {@code DocumentChunkingConfiguration} bean maps it to {@code
   * Strategy.CHARACTER_BOUNDARY}.
   *
   * <p>Two independent bounds:
   *
   * <ul>
   *   <li><b>max-chunk-chars</b> &mdash; the maximum characters retained per chunk (default 500).
   *       Chunks are packed word-boundary-aware up to this budget; a single word longer than it is
   *       kept whole as its own chunk.
   *   <li><b>overlap-chars</b> &mdash; the characters carried forward from the end of one chunk
   *       into the next (default 50), so context is not lost at the boundary. Must be &lt; {@code
   *       max-chunk-chars}.
   * </ul>
   */
  public static class Chunking {

    /** Maximum characters retained per chunk. Default 500; at least 1, a value below 1 fails. */
    @Min(value = 1, message = "agentflow.ingestion.chunking.max-chunk-chars must be at least 1")
    private int maxChunkChars = 500;

    /**
     * Characters carried forward from the end of one chunk into the next. Default 50; at least 0
     * and strictly less than {@code max-chunk-chars}.
     */
    @Min(value = 0, message = "agentflow.ingestion.chunking.overlap-chars must be at least 0")
    private int overlapChars = 50;

    /**
     * The chunking strategy name (see {@code Strategy}). Held as a string so the global config
     * package does not import the {@code ingestion.domain} enum; the {@code
     * DocumentChunkingConfiguration} bean maps it to the domain strategy.
     */
    private String strategy = "character-boundary";

    /**
     * @return the maximum characters retained per chunk (default {@code 500})
     */
    public int getMaxChunkChars() {
      return maxChunkChars;
    }

    /**
     * @param maxChunkChars the maximum characters retained per chunk (at least 1)
     */
    public void setMaxChunkChars(int maxChunkChars) {
      this.maxChunkChars = maxChunkChars;
    }

    /**
     * @return the characters carried forward from one chunk into the next (default {@code 50})
     */
    public int getOverlapChars() {
      return overlapChars;
    }

    /**
     * @param overlapChars the characters carried forward from one chunk into the next (at least 0)
     */
    public void setOverlapChars(int overlapChars) {
      this.overlapChars = overlapChars;
    }

    /**
     * @return the chunking strategy name (default {@code "character-boundary"})
     */
    public String getStrategy() {
      return strategy;
    }

    /**
     * @param strategy the chunking strategy name
     */
    public void setStrategy(String strategy) {
      this.strategy = strategy;
    }
  }

  /**
   * Tenant/ACL-filtered retrieval settings (S10-14). Bound from {@code agentflow.retrieval.*}.
   * These back the {@code knowledgebase.application.RetrievalService} vector search: the caller's
   * {@code topK} is clamped to {@link #maxTopK}, a missing {@code topK} falls back to {@link
   * #defaultTopK}, and a nearest-neighbour candidate whose cosine distance exceeds {@link
   * #threshold} is dropped from the result. The values live in configuration, not in code
   * (apps/agentflow-app AGENTS.md), and are validated at startup so a nonsensical bound fails boot
   * rather than silently retrieving everything or nothing.
   */
  public static class Retrieval {

    /**
     * The number of chunks a search returns when the caller does not name a {@code topK}. Default
     * 10; at least 1, a value below 1 fails startup. Must not exceed {@link #maxTopK} (validated in
     * {@link com.example.agentflow.knowledgebase.application.RetrievalService} at bean creation).
     */
    @Min(value = 1, message = "agentflow.retrieval.default-top-k must be at least 1")
    private int defaultTopK = 10;

    /**
     * The hard ceiling a caller-supplied {@code topK} is clamped to, so one request can never pull
     * an unbounded fragment set out of the index. Default 50; at least 1, a value below 1 fails
     * startup. Must be at least {@link #defaultTopK} (validated in the retrieval service at bean
     * creation).
     */
    @Min(value = 1, message = "agentflow.retrieval.max-top-k must be at least 1")
    private int maxTopK = 50;

    /**
     * The maximum cosine distance (the pgvector {@code <=>} operator's unit: {@code 0} = identical,
     * {@code 2} = diametrically opposite) a nearest-neighbour candidate may have to stay in the
     * result. Default 0.5; the cosine distance is bounded to {@code [0, 2]} and so is this
     * threshold.
     */
    @DecimalMin(
        value = "0.0",
        message = "agentflow.retrieval.threshold must be at least 0.0 (cosine distance)")
    @DecimalMax(
        value = "2.0",
        message = "agentflow.retrieval.threshold must be at most 2.0 (cosine distance)")
    private double threshold = 0.5;

    /**
     * @return the fallback result size when the caller names no {@code topK} (default {@code 10})
     */
    public int getDefaultTopK() {
      return defaultTopK;
    }

    /**
     * @param defaultTopK the fallback result size (at least 1, at most {@link #maxTopK})
     */
    public void setDefaultTopK(int defaultTopK) {
      this.defaultTopK = defaultTopK;
    }

    /**
     * @return the hard ceiling a caller-supplied {@code topK} is clamped to (default {@code 50})
     */
    public int getMaxTopK() {
      return maxTopK;
    }

    /**
     * @param maxTopK the hard {@code topK} ceiling (at least 1, at least {@link #defaultTopK})
     */
    public void setMaxTopK(int maxTopK) {
      this.maxTopK = maxTopK;
    }

    /**
     * @return the maximum cosine distance a candidate may have to stay in the result (default
     *     {@code 0.5})
     */
    public double getThreshold() {
      return threshold;
    }

    /**
     * @param threshold the maximum cosine distance, bounded to {@code [0.0, 2.0]}
     */
    public void setThreshold(double threshold) {
      this.threshold = threshold;
    }
  }

  /**
   * The MCP client allowlist policy (S11-09, ADR-019). Bound from {@code agentflow.mcp.*}.
   *
   * <p>This group is <b>authorization policy</b>, not transport: it names exactly which MCP servers
   * — and which tools on each server — the platform may call, plus the per-server call timeout and
   * response-size bound. The transport URLs live in the Spring AI connection map ({@code
   * spring.ai.mcp.client.streamable-http.connections.<name>.url}); both must name a server for it
   * to be reachable. A server named here but not connected, or connected but not named here, is
   * refused (the adapter fails closed), and a server entry with an empty tool list fails startup.
   * The map defaults to empty: an unconfigured app has no MCP surface at all (S01-02 — the skeleton
   * boots unchanged).
   */
  public static class Mcp {

    /**
     * The allowlisted servers, keyed by the Spring AI connection name. Each entry names the only
     * tools on that server the platform may call, with the per-server timeout and response bound.
     * Empty by default.
     */
    @Valid private Map<String, Server> servers = new LinkedHashMap<>();

    /**
     * @return the allowlisted servers (empty by default)
     */
    public Map<String, Server> getServers() {
      return servers;
    }

    /**
     * @param servers the allowlisted servers, keyed by connection name
     */
    public void setServers(Map<String, Server> servers) {
      this.servers = servers == null ? new LinkedHashMap<>() : servers;
    }

    /** One allowlisted MCP server (S11-09). */
    public static class Server {

      /**
       * The exact tool names on this server the platform may call. The list is the allowlist: a
       * tool the server advertises but the operator did not name here is never invoked, and an
       * entry without any tool fails startup (an allowlist that allows nothing is a
       * misconfiguration, not a policy).
       */
      @NotEmpty(message = "agentflow.mcp.servers.<name>.tools must name at least one tool")
      private List<@NotBlank String> tools = List.of();

      /**
       * Per-call timeout for this server, in seconds. Bounds how long one MCP call may occupy a
       * worker thread before the outcome is treated as ambiguous and the thread is released ({@code
       * ToolCallTimeout}, S08-10 semantics). Default 10; at least 1.
       */
      @Min(value = 1, message = "agentflow.mcp.servers.<name>.timeout-seconds must be at least 1")
      private long timeoutSeconds = 10;

      /**
       * Maximum size, in bytes, of one MCP tool result the platform accepts. A larger answer is
       * refused before it reaches the workflow state — an MCP server is untrusted input, so its
       * response is bounded exactly like an upload or a provider completion. Default 64 KiB; at
       * least 1.
       */
      @Min(
          value = 1,
          message = "agentflow.mcp.servers.<name>.max-response-bytes must be at least 1")
      private int maxResponseBytes = 65_536;

      /**
       * @return the allowlisted tool names (never {@code null})
       */
      public List<String> getTools() {
        return tools;
      }

      /**
       * @param tools the exact tool names the platform may call on this server
       */
      public void setTools(List<String> tools) {
        this.tools = tools == null ? List.of() : tools;
      }

      /**
       * @return the per-call timeout in seconds (default {@code 10})
       */
      public long getTimeoutSeconds() {
        return timeoutSeconds;
      }

      /**
       * @param timeoutSeconds the per-call timeout in seconds (at least 1)
       */
      public void setTimeoutSeconds(long timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
      }

      /**
       * @return the maximum accepted result size in bytes (default {@code 65536}, 64 KiB)
       */
      public int getMaxResponseBytes() {
        return maxResponseBytes;
      }

      /**
       * @param maxResponseBytes the maximum accepted result size in bytes (at least 1)
       */
      public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
      }
    }
  }

  /**
   * Redis client connection settings (S12-16, ADR-021). Bound from {@code agentflow.redis.*}. The
   * client is opt-in: {@link #enabled} is {@code false} by default, so the skeleton boots without
   * Redis and no connection bean is created (the in-memory implementations stand in — the {@code
   * common} rate limiter, S04-17). When {@code enabled} is {@code true} the {@code
   * RedisConnectionConfiguration} bean builds the connection from these values, and a missing
   * {@link #host} — the environment-specific connection target, never a hardcoded localhost
   * (invariant 1) — fails startup with a clear message.
   *
   * <p>Credentials never live here: the Redis password is read from the environment ({@code
   * spring.redis.password}, set from {@code AGENTFLOW_REDIS_PASSWORD} in the local / kubernetes
   * profiles) by the connection builder, so the typed object carries no secret and cannot leak it
   * into the {@code configprops} Actuator or its {@code toString} (S12-16 acceptance).
   */
  public static class Redis {

    /**
     * Whether the Redis client is wired (default {@code false}). When {@code false} no connection
     * bean exists and the app boots and passes readiness without Redis.
     */
    private boolean enabled = false;

    /**
     * The Redis host. Nullable on purpose: it is required only when {@link #enabled} is {@code
     * true} (validated in {@code RedisConnectionConfiguration}), so a disabled profile keeps its
     * safe defaults. A missing host when enabled fails startup with a clear message; it is the
     * environment-specific connection point and is never a hardcoded default.
     */
    private String host = null;

    /**
     * The Redis port. The Redis default {@code 6379} is used when unset; a profile overrides it.
     */
    private Integer port = 6379;

    /** Whether the connection uses TLS. Default {@code false}. */
    private boolean tls = false;

    /**
     * Connect timeout, in seconds, before a connection is established. Bounded below so the client
     * cannot hang a thread indefinitely waiting for the broker; a value below 1 fails startup.
     * Bound from {@code agentflow.redis.connect-timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.redis.connect-timeout-seconds must be at least 1")
    private long connectTimeoutSeconds = 5;

    /**
     * Command timeout, in seconds, for a Redis command. Bounded below so a command cannot hang a
     * thread indefinitely; a value below 1 fails startup. Bound from {@code
     * agentflow.redis.command-timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.redis.command-timeout-seconds must be at least 1")
    private long commandTimeoutSeconds = 5;

    /**
     * @return whether the Redis client is wired (default {@code false})
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * @param enabled whether the Redis client is wired (default {@code false})
     */
    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * @return the Redis host (nullable; required when enabled)
     */
    public String getHost() {
      return host;
    }

    /**
     * @param host the Redis host (required when enabled)
     */
    public void setHost(String host) {
      this.host = host;
    }

    /**
     * @return the Redis port (default {@code 6379})
     */
    public Integer getPort() {
      return port;
    }

    /**
     * @param port the Redis port (default {@code 6379})
     */
    public void setPort(Integer port) {
      this.port = port;
    }

    /**
     * @return whether the connection uses TLS (default {@code false})
     */
    public boolean isTls() {
      return tls;
    }

    /**
     * @param tls whether the connection uses TLS (default {@code false})
     */
    public void setTls(boolean tls) {
      this.tls = tls;
    }

    /**
     * @return the connect timeout in seconds (default {@code 5}, at least 1)
     */
    public long getConnectTimeoutSeconds() {
      return connectTimeoutSeconds;
    }

    /**
     * @param connectTimeoutSeconds the connect timeout in seconds (at least 1)
     */
    public void setConnectTimeoutSeconds(long connectTimeoutSeconds) {
      this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    /**
     * @return the command timeout in seconds (default {@code 5}, at least 1)
     */
    public long getCommandTimeoutSeconds() {
      return commandTimeoutSeconds;
    }

    /**
     * @param commandTimeoutSeconds the command timeout in seconds (at least 1)
     */
    public void setCommandTimeoutSeconds(long commandTimeoutSeconds) {
      this.commandTimeoutSeconds = commandTimeoutSeconds;
    }
  }

  /**
   * Typed PostgreSQL connection and connection-pool settings (S03-18).
   *
   * <p>Bound from {@code agentflow.database.*} and validated at context startup through the {@link
   * jakarta.validation.Validated} parent plus Bean Validation. The password is deliberately NOT a
   * field here: it is read from {@code spring.datasource.password} (the standard Spring Boot key,
   * bound per profile from the environment) so no credential ever travels in typed config, in the
   * {@code configprops} endpoint, in the logs or in any toString. A missing host, database name or
   * username when {@link #enabled} is {@code true} fails startup in {@code DatabaseConfiguration}
   * with a message naming the missing key — it is never defaulted silently.
   */
  public static class Database {

    /**
     * Whether the PostgreSQL DataSource is wired (default {@code false}). When {@code false} no
     * connection bean exists and the app boots and passes readiness without a database.
     */
    private boolean enabled = false;

    /**
     * The PostgreSQL host. Nullable on purpose: it is required only when {@link #enabled} is {@code
     * true} (validated in {@code DatabaseConfiguration}), so a disabled profile keeps a safe
     * default. A missing host when enabled fails startup with a clear message.
     */
    private String host = null;

    /**
     * The PostgreSQL port (default {@code 5432}). A profile may override it; the value is bounded
     * to the TCP port range.
     */
    @Min(value = 1, message = "agentflow.database.port must be at least 1")
    @Max(value = 65535, message = "agentflow.database.port must not exceed 65535")
    private Integer port = 5432;

    /**
     * The database (schema) name. Nullable on purpose: required only when {@link #enabled} is
     * {@code true}.
     */
    private String name = null;

    /**
     * The database user. Nullable on purpose: required only when {@link #enabled} is {@code true}.
     */
    private String username = null;

    /**
     * JDBC-driver connect timeout, in seconds, before a connection is established (passed to the
     * PostgreSQL driver as {@code connectTimeout}). Bounded below so the client cannot hang a
     * thread indefinitely waiting for the server. Bound from {@code
     * agentflow.database.connect-timeout-seconds}.
     */
    @Min(value = 1, message = "agentflow.database.connect-timeout-seconds must be at least 1")
    private long connectTimeoutSeconds = 10;

    /**
     * The connection-pool knobs (S03-18). Defaults are the safe starting values — see {@link Pool}.
     */
    @Valid private final Pool pool = new Pool();

    /**
     * The TLS contract (S15-30). Defaults are disabled — the Compose/local profile is plain HTTP;
     * the kubernetes profile enables it against the CloudNativePG operator-generated self-signed CA
     * (ADR-028). See {@link Tls}.
     */
    @Valid private final Tls tls = new Tls();

    /**
     * @return whether the PostgreSQL DataSource is wired (default {@code false})
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * @param enabled whether the PostgreSQL DataSource is wired (default {@code false})
     */
    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * @return the PostgreSQL host (nullable; required when enabled)
     */
    public String getHost() {
      return host;
    }

    /**
     * @param host the PostgreSQL host (required when enabled)
     */
    public void setHost(String host) {
      this.host = host;
    }

    /**
     * @return the PostgreSQL port (default {@code 5432})
     */
    public Integer getPort() {
      return port;
    }

    /**
     * @param port the PostgreSQL port (default {@code 5432})
     */
    public void setPort(Integer port) {
      this.port = port;
    }

    /**
     * @return the database (schema) name (nullable; required when enabled)
     */
    public String getName() {
      return name;
    }

    /**
     * @param name the database (schema) name (required when enabled)
     */
    public void setName(String name) {
      this.name = name;
    }

    /**
     * @return the database user (nullable; required when enabled)
     */
    public String getUsername() {
      return username;
    }

    /**
     * @param username the database user (required when enabled)
     */
    public void setUsername(String username) {
      this.username = username;
    }

    /**
     * @return the JDBC-driver connect timeout in seconds (default {@code 10}, at least 1)
     */
    public long getConnectTimeoutSeconds() {
      return connectTimeoutSeconds;
    }

    /**
     * @param connectTimeoutSeconds the JDBC-driver connect timeout in seconds (at least 1)
     */
    public void setConnectTimeoutSeconds(long connectTimeoutSeconds) {
      this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    /**
     * @return the connection-pool settings
     */
    public Pool getPool() {
      return pool;
    }

    /**
     * @return the TLS contract (defaults: disabled)
     */
    public Tls getTls() {
      return tls;
    }

    /** The connection-pool knobs (S03-18). Defaults are the safe starting values. */
    public static class Pool {

      /**
       * Maximum connections the pool may create. The default (10) is the Boot/Hikari default; the
       * deployment doc records how to size it against the instance budget. Bound from {@code
       * agentflow.database.pool.max-size}.
       */
      @Min(value = 1, message = "agentflow.database.pool.max-size must be at least 1")
      private Integer maxSize = 10;

      /**
       * Minimum connections the pool keeps open (idle). The default (2) is deliberate: the
       * Boot/Hikari default (max-size) would keep the whole pool warm at all times; 2 keeps a small
       * warm set while the rest idles out. Must not exceed {@link #maxSize} (validated in {@code
       * DatabaseConfiguration}). Bound from {@code agentflow.database.pool.min-idle}.
       */
      @Min(value = 0, message = "agentflow.database.pool.min-idle must not be negative")
      private Integer minIdle = 2;

      /**
       * Maximum lifetime, in seconds, of a connection before the pool replaces it. The default
       * (1800) matches the Boot/Hikari 30-minute default. Must exceed the validation timeout. Bound
       * from {@code agentflow.database.pool.max-lifetime-seconds}.
       */
      @Min(value = 1, message = "agentflow.database.pool.max-lifetime-seconds must be at least 1")
      private long maxLifetimeSeconds = 1800;

      /**
       * Millisecond-to-second borrow timeout: the time a thread waits to acquire a connection from
       * the pool before failing. The default (30 s) matches the Boot/Hikari 30-000 default. Bound
       * from {@code agentflow.database.pool.connection-timeout-seconds}.
       */
      @Min(
          value = 1,
          message = "agentflow.database.pool.connection-timeout-seconds must be at least 1")
      private long connectionTimeoutSeconds = 30;

      /**
       * Validation timeout, in seconds, for the pool's connection-validation query. The default (5
       * s) matches the Boot/Hikari 5-000 default. Must be smaller than the maximum lifetime. Bound
       * from {@code agentflow.database.pool.validation-timeout-seconds}.
       */
      @Min(
          value = 1,
          message = "agentflow.database.pool.validation-timeout-seconds must be at least 1")
      private long validationTimeoutSeconds = 5;

      /**
       * @return the maximum pool size (default {@code 10})
       */
      public Integer getMaxSize() {
        return maxSize;
      }

      /**
       * @param maxSize the maximum pool size (at least 1)
       */
      public void setMaxSize(Integer maxSize) {
        this.maxSize = maxSize;
      }

      /**
       * @return the minimum idle connections (default {@code 2})
       */
      public Integer getMinIdle() {
        return minIdle;
      }

      /**
       * @param minIdle the minimum idle connections (at least 0)
       */
      public void setMinIdle(Integer minIdle) {
        this.minIdle = minIdle;
      }

      /**
       * @return the maximum connection lifetime in seconds (default {@code 1800})
       */
      public long getMaxLifetimeSeconds() {
        return maxLifetimeSeconds;
      }

      /**
       * @param maxLifetimeSeconds the maximum connection lifetime in seconds (at least 1)
       */
      public void setMaxLifetimeSeconds(long maxLifetimeSeconds) {
        this.maxLifetimeSeconds = maxLifetimeSeconds;
      }

      /**
       * @return the borrow timeout in seconds (default {@code 30})
       */
      public long getConnectionTimeoutSeconds() {
        return connectionTimeoutSeconds;
      }

      /**
       * @param connectionTimeoutSeconds the borrow timeout in seconds (at least 1)
       */
      public void setConnectionTimeoutSeconds(long connectionTimeoutSeconds) {
        this.connectionTimeoutSeconds = connectionTimeoutSeconds;
      }

      /**
       * @return the validation timeout in seconds (default {@code 5})
       */
      public long getValidationTimeoutSeconds() {
        return validationTimeoutSeconds;
      }

      /**
       * @param validationTimeoutSeconds the validation timeout in seconds (at least 1)
       */
      public void setValidationTimeoutSeconds(long validationTimeoutSeconds) {
        this.validationTimeoutSeconds = validationTimeoutSeconds;
      }
    }

    /**
     * The TLS contract for the PostgreSQL connection (S15-30). Defaults are disabled — the
     * Compose/local profile is plain HTTP and the typed contract stays credential-free.
     *
     * <p>When {@code enabled} is {@code true}, {@code caCertPath} is required (validated in {@code
     * DatabaseConfiguration}): the PostgreSQL driver is given {@code sslmode=verify-full}, which
     * both verifies the server certificate against the CA root in {@code caCertPath} and verifies
     * the server hostname against the certificate SAN — the app never accepts an unverifiable or
     * impostor endpoint. The CA is the operator-generated self-signed CA of the CloudNativePG
     * cluster (ADR-028): the local kubernetes profile mounts the cluster's `ca.crt` into the
     * workload and points this contract at it. A missing or blank {@code caCertPath} with {@code
     * enabled=true} fails startup with a clear message.
     */
    public static class Tls {

      /**
       * Whether the connection is encrypted and verified with TLS (default {@code false}). Bound
       * from {@code agentflow.database.tls.enabled}.
       */
      private boolean enabled = false;

      /**
       * Path to the CA certificate (PEM) the server certificate is verified against. Required when
       * {@link #enabled} is {@code true} (validated in {@code DatabaseConfiguration}); the path is
       * a plain filesystem location inside the workload, never a credential. Bound from {@code
       * agentflow.database.tls.ca-cert-path}.
       */
      private String caCertPath = "";

      /**
       * @return whether the connection is encrypted and verified with TLS (default {@code false})
       */
      public boolean isEnabled() {
        return enabled;
      }

      /**
       * @param enabled whether the connection is encrypted and verified with TLS
       */
      public void setEnabled(boolean enabled) {
        this.enabled = enabled;
      }

      /**
       * @return the path to the CA certificate (required when {@link #isEnabled()} is {@code true})
       */
      public String getCaCertPath() {
        return caCertPath;
      }

      /**
       * @param caCertPath the path to the CA certificate (PEM file)
       */
      public void setCaCertPath(String caCertPath) {
        this.caCertPath = caCertPath;
      }
    }
  }
}
