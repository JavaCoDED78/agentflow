package com.example.agentflow.config;

import java.util.Set;
import org.springframework.boot.actuate.endpoint.SecurityContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.actuate.endpoint.AdditionalHealthEndpointPath;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroupsPostProcessor;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;
import org.springframework.context.annotation.Configuration;

/**
 * Runtime readiness-group extension (S15-30): adds the database reachability contributor to the
 * {@code readiness} health group — only when the database contract is enabled ({@code
 * agentflow.database.enabled=true}).
 *
 * <p>The config-driven {@code readiness} group in the profile files declares only the process-level
 * {@code readinessState} member, because Boot validates every config-declared member against the
 * contributor registry at startup — declaring {@code database} in the yml would fail the boot with
 * a clear error whenever the database is disabled (the default render), which is a legal deployment
 * shape. This postprocessor is active only when the database contract is enabled, which guarantees
 * the {@code database} contributor exists (it is created by {@link DatabaseConfiguration} under the
 * same guard), so the runtime membership it adds is always resolvable — the strict config-level
 * validation above it never sees a member that may be absent.
 *
 * <p>The liveness group is intentionally untouched: a short database outage removes the pod from
 * rotation (readiness) without restarting it (liveness stays process-level), so a brief outage
 * never becomes an infinite restart loop.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class DatabaseReadinessGroupPostProcessor implements HealthEndpointGroupsPostProcessor {

  private static final String READINESS_GROUP = "readiness";
  private static final String DATABASE_MEMBER = "database";

  @Override
  public HealthEndpointGroups postProcessHealthEndpointGroups(HealthEndpointGroups groups) {
    HealthEndpointGroup readiness = groups.get(READINESS_GROUP);
    if (readiness == null) {
      return groups;
    }
    return new WrappedGroups(groups, readiness);
  }

  private static HealthEndpointGroup wrapReadiness(HealthEndpointGroup delegate) {
    return new DelegatingHealthEndpointGroup(delegate) {
      @Override
      public boolean isMember(String name) {
        return delegate.isMember(name) || DATABASE_MEMBER.equals(name);
      }
    };
  }

  /**
   * Adds the {@code database} member to the config-declared {@code readiness} group while
   * delegating every other group and every other property to the delegate.
   */
  private static final class WrappedGroups implements HealthEndpointGroups {

    private final HealthEndpointGroups delegate;
    private final HealthEndpointGroup wrappedReadiness;

    private WrappedGroups(HealthEndpointGroups delegate, HealthEndpointGroup readiness) {
      this.delegate = delegate;
      this.wrappedReadiness = wrapReadiness(readiness);
    }

    @Override
    public HealthEndpointGroup getPrimary() {
      return delegate.getPrimary();
    }

    @Override
    public Set<String> getNames() {
      return delegate.getNames();
    }

    @Override
    public HealthEndpointGroup get(String name) {
      if (READINESS_GROUP.equals(name)) {
        return wrappedReadiness;
      }
      return delegate.get(name);
    }
  }

  /**
   * Delegates the {@link HealthEndpointGroup} contract to a wrapped delegate, allowing the subclass
   * to extend {@link #isMember(String)}.
   */
  private abstract static class DelegatingHealthEndpointGroup implements HealthEndpointGroup {

    protected final HealthEndpointGroup delegate;

    private DelegatingHealthEndpointGroup(HealthEndpointGroup delegate) {
      this.delegate = delegate;
    }

    @Override
    public boolean isMember(String name) {
      return delegate.isMember(name);
    }

    @Override
    public boolean showComponents(SecurityContext context) {
      return delegate.showComponents(context);
    }

    @Override
    public boolean showDetails(SecurityContext context) {
      return delegate.showDetails(context);
    }

    @Override
    public StatusAggregator getStatusAggregator() {
      return delegate.getStatusAggregator();
    }

    @Override
    public HttpCodeStatusMapper getHttpCodeStatusMapper() {
      return delegate.getHttpCodeStatusMapper();
    }

    @Override
    public AdditionalHealthEndpointPath getAdditionalPath() {
      return delegate.getAdditionalPath();
    }
  }
}
