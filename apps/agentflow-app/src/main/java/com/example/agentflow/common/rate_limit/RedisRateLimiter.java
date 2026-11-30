package com.example.agentflow.common.rate_limit;

import com.example.agentflow.common.RateLimitGroup;
import com.example.agentflow.common.RateLimitKey;
import com.example.agentflow.common.RateLimitPolicy;
import com.example.agentflow.common.RateLimiter;
import com.example.agentflow.common.redis.RedisKey;
import com.example.agentflow.common.redis.RedisKeyBuilder;
import com.example.agentflow.common.redis.RedisKeySpec;
import com.example.agentflow.common.redis.RedisPurpose;
import com.example.agentflow.common.redis.RedisTtl;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Redis-backed {@link RateLimiter} ({@code S12-19}), the distributed adapter for the {@link
 * RateLimiter} port resolved in {@code S04-16}.
 *
 * <p>The port is satisfied by one adapter at a time (see {@code RateLimitConfiguration} and {@code
 * RateLimitWebMvcConfiguration}); this class is the Redis one, produced only when {@code
 * agentflow.redis.enabled=true}. It is a plain class (never a {@code @Component}) so that, when
 * Redis is disabled, the app boots with the in-memory adapter and no Redis import leaks into the
 * skeleton.
 *
 * <p>Failure mode ({@code ADR-021}): Redis is a caddy / helper component. A Redis outage or command
 * timeout never rejects every request, so this adapter <b>fails open</b> to a bounded in-memory
 * limiter (the same window the Redis one uses). A permanently down Redis therefore throttles the
 * local JVM like the in-memory adapter, not like a hard 429.
 *
 * <p>Every write has a TTL, so a Redis outage can never pin a counter forever: the {@link #SHARED}
 * script {@code INCR}s the key and, on the first writer of the window, {@code PEXPIRE}s it for
 * {@link #TTL}. The {@link RedisTtl} bound ({@code RedisTtl#MAX_SECONDS}) is enforced at the
 * builder.
 *
 * <p>Observability ({@code S13-22}): the whole command surface is metered with only bounded labels
 * — {@code operation} ({@code rate_limit}) and {@code result} ({@code succeeded} / {@code failed})
 * on the latency timer, {@code operation} on the error counter, and {@code group} (the lowercase
 * enum name) + {@code result} ({@code allowed} / {@code limited} / {@code fallback}) on the
 * decision counter — never a tenant / principal / key (invariant 9 and the S13-19 machine-checked
 * catalogue). Every recorder is wrapped so a metering error is a silent skip, never a business
 * failure.
 *
 * <p>Correctness contract:
 *
 * <ul>
 *   <li>the per-minute budget is derived from the {@link RateLimitPolicy} of the group, exactly
 *       like the in-memory adapter;
 *   <li>the key is {@code
 *       agentflow:{env}:rate-limit:{tenantId}:{group}:{windowSeconds}:{windowIndex}:{hashedPrincipal}}
 *       &mdash; tenant-scoped, deterministic, and bounded by {@link
 *       RedisKeyBuilder#MAX_SEGMENT_LENGTH};
 *   <li>the increment is atomic (the {@link #SHARED} script), so several workers / instances on one
 *       Redis observe the same global limit;
 *   <li>the counter is per window (the window index is part of the key), so it resets on every
 *       window boundary, not on expiry alone.
 * </ul>
 */
public final class RedisRateLimiter implements RateLimiter {

  /**
   * SHA-256 of the principal, hex-encoded (first 96 bits): identifier-like, no whitespace, ≤ 40.
   */
  private static final int HASH_HEX_BYTES = 12;

  /** Fixed 60s sliding window; the window index is part of the key (see the Javadoc). */
  private static final int WINDOW_SECONDS = 60;

  /** The single bounded operation this adapter performs (the only Redis use today). */
  private static final String OPERATION = "rate_limit";

  private static final String COMMAND_LATENCY_METRIC = "agentflow.redis.command.latency.seconds";
  private static final String COMMAND_ERRORS_METRIC = "agentflow.redis.command.errors.total";
  private static final String DECISION_METRIC = "agentflow.redis.rate_limit.decision.total";

  /**
   * The atomic INCR + first-writer PEXPIRE; the write is never TTL-less (invariant: write → TTL).
   */
  private static final String SHARED =
      "local used = redis.call('INCR', KEYS[1])\n"
          + "if used == 1 then\n"
          + "  redis.call('PEXPIRE', KEYS[1], ARGV[1])\n"
          + "end\n"
          + "return used";

  /** The {@link RedisScript} with a {@link Long} output (the script returns the counter). */
  private static final RedisScript<Long> SCRIPT = new DefaultRedisScript<>(SHARED, Long.class);

  /**
   * TTL of the counter key: two windows, comfortably within the {@link RedisTtl#MAX_SECONDS} bound.
   */
  private static final RedisTtl TTL = RedisTtl.of(2 * WINDOW_SECONDS);

  private final RateLimitPolicy policy;
  private final StringRedisTemplate redis;
  private final RateLimiter failover;
  private final Clock clock;
  private final RedisKeyBuilder keyBuilder;
  private final MeterRegistry meterRegistry;
  private final Counter failoverMeter;

  /**
   * Per-window meters, pre-registered once at construction (S14-15): the {@code succeeded} latency
   * timer and one {@code allowed}/{@code limited} decision counter per known group.
   * Pre-registration removes the register-and-find work from every throttled request; the meters
   * are reused for the lifetime of the adapter and are never removed. The failure-path meters
   * ({@code failed} latency, the error counter, the {@code fallback} decision) stay lazy — they are
   * created only when the failure path runs, so a healthy deployment registers only what it records
   * (S13-22).
   */
  private final Timer latencySucceeded;

  private final Map<RateLimitGroup, Counter> decisionAllowed;
  private final Map<RateLimitGroup, Counter> decisionLimited;

  /**
   * @param policy the resolved per-group policy; the value the adapter uses to derive budgets
   * @param redis the template driving the atomic {@link #SCRIPT}
   * @param failover the in-memory limiter to fall back to on Redis unavailability; mandatory, never
   *     {@code null}
   * @param clock the clock driving the window (UTC); {@link Clock#systemUTC()} in production
   * @param meterRegistry the registry for the meters ({@code null} is tolerated, the meters are
   *     then skipped)
   * @param keyBuilder the key builder (per deployment env); the adapter builds the tenant-scoped
   *     key
   * @throws IllegalArgumentException when {@code failover} is {@code null}
   */
  public RedisRateLimiter(
      RateLimitPolicy policy,
      StringRedisTemplate redis,
      RateLimiter failover,
      Clock clock,
      MeterRegistry meterRegistry,
      RedisKeyBuilder keyBuilder) {
    this.policy = policy;
    this.redis = redis;
    if (failover == null) {
      throw new IllegalArgumentException("a Redis rate limiter needs a failover limiter");
    }
    this.failover = failover;
    this.clock = clock;
    this.keyBuilder = keyBuilder;
    this.meterRegistry = meterRegistry;
    this.failoverMeter =
        meterRegistry != null
            ? Counter.builder("agentflow.redis.rate_limit.fallback_open").register(meterRegistry)
            : null;
    this.latencySucceeded =
        meterRegistry != null
            ? Timer.builder(COMMAND_LATENCY_METRIC)
                .tag("operation", OPERATION)
                .tag("result", "succeeded")
                .description(
                    "Redis command latency in seconds (S13-22); bounded operation/result labels")
                .register(meterRegistry)
            : null;
    this.decisionAllowed = new EnumMap<>(RateLimitGroup.class);
    this.decisionLimited = new EnumMap<>(RateLimitGroup.class);
    if (meterRegistry != null) {
      for (RateLimitGroup group : RateLimitGroup.values()) {
        decisionAllowed.put(group, registerDecisionCounter(group, "allowed"));
        decisionLimited.put(group, registerDecisionCounter(group, "limited"));
      }
    }
  }

  private Counter registerDecisionCounter(RateLimitGroup group, String result) {
    try {
      return Counter.builder(DECISION_METRIC)
          .tag("group", group.name().toLowerCase(Locale.ROOT))
          .tag("result", result)
          .description(
              "Rate-limit decisions (S13-22); bounded group/result labels, never a tenant or key")
          .register(meterRegistry);
    } catch (RuntimeException | Error ignored) {
      // Metering must never fail a business call.
      return null;
    }
  }

  @Override
  public Optional<Integer> remaining(RateLimitKey key) {
    if (!policy.isThrottled(key.group())) {
      // Nothing to throttle: fail open to an empty result (the interceptor is the guard).
      return Optional.empty();
    }
    long startNanos = System.nanoTime();
    try {
      long now = clock.millis();
      int budget = policy.maxPerMinute(key.group());
      RedisKey redisKey =
          keyBuilder.build(
              RedisKeySpec.builder(RedisPurpose.RATE_LIMIT)
                  .tenantId(key.tenantId())
                  .suffix(
                      key.group().configKey(),
                      Long.toString(WINDOW_SECONDS),
                      Long.toString(windowIndex(now)),
                      hashedPrincipal(key.principal()))
                  .build());
      long used =
          redis.execute(
              SCRIPT, List.of(redisKey.value()), Long.toString(TTL.duration().toMillis()));
      recordLatency(startNanos, "succeeded");
      int remaining = budget - (int) used;
      recordDecision(key.group(), remaining >= 0 ? "allowed" : "limited");
      return Optional.of(remaining);
    } catch (RuntimeException exception) {
      // Redis unavailable or command failed (connection failure, command timeout, execution error):
      // fail open to the bounded in-memory limiter (ADR-021), never reject every request. The
      // meters (bounded labels, no high-cardinality ids) record the failure.
      recordLatency(startNanos, "failed");
      recordError();
      if (failoverMeter != null) {
        failoverMeter.increment();
      }
      recordDecision(key.group(), "fallback");
      return failover.remaining(key);
    }
  }

  private long windowIndex(long nowMillis) {
    return Math.floorDiv(nowMillis, WINDOW_SECONDS * 1000L);
  }

  /**
   * Register and record one {@code operation}/{@code result} latency sample for the Redis command
   * (bounded labels). Metering is never a failure: a registry error is swallowed, a {@code null}
   * registry skips it.
   */
  private void recordLatency(long startNanos, String result) {
    if (meterRegistry == null) {
      return;
    }
    try {
      long elapsed = Math.max(0L, System.nanoTime() - startNanos);
      if ("succeeded".equals(result) && latencySucceeded != null) {
        latencySucceeded.record(elapsed, TimeUnit.NANOSECONDS);
        return;
      }
      Timer.builder(COMMAND_LATENCY_METRIC)
          .tag("operation", OPERATION)
          .tag("result", result)
          .description("Redis command latency in seconds (S13-22); bounded operation/result labels")
          .register(meterRegistry)
          .record(elapsed, TimeUnit.NANOSECONDS);
    } catch (RuntimeException | Error ignored) {
      // Metering must never fail a business call.
    }
  }

  /** Record one failed Redis command (bounded {@code operation} label). */
  private void recordError() {
    if (meterRegistry == null) {
      return;
    }
    try {
      Counter.builder(COMMAND_ERRORS_METRIC)
          .tag("operation", OPERATION)
          .description("Redis command failures (S13-22); bounded operation label")
          .register(meterRegistry)
          .increment();
    } catch (RuntimeException | Error ignored) {
      // Metering must never fail a business call.
    }
  }

  /**
   * Record one rate-limit decision. The {@code group} label carries the lowercase enum name (never
   * the config key with its {@code /}); the {@code result} is {@code allowed} / {@code limited} /
   * {@code fallback}.
   */
  private void recordDecision(RateLimitGroup group, String result) {
    if (meterRegistry == null) {
      return;
    }
    try {
      Counter counter = null;
      if ("allowed".equals(result)) {
        counter = decisionAllowed.get(group);
      } else if ("limited".equals(result)) {
        counter = decisionLimited.get(group);
      }
      if (counter == null) {
        // The fallback decision (and any failure path) stays lazy-registered: a healthy
        // deployment does not pay for meters it never records (S13-22).
        counter = registerDecisionCounter(group, result);
      }
      if (counter != null) {
        counter.increment();
      }
    } catch (RuntimeException | Error ignored) {
      // Metering must never fail a business call.
    }
  }

  private static String hashedPrincipal(String principal) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(principal.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(HASH_HEX_BYTES * 2);
      for (int i = 0; i < HASH_HEX_BYTES; i++) {
        sb.append(String.format("%02x", digest[i]));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 message digest unavailable", exception);
    }
  }
}
