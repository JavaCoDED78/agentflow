package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.GraphProps;
import com.example.agentflow.config.props.HttpProps;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the typed {@link AgentFlowProperties} (S01-17): container-ready defaults and Bean
 * Validation of the mandatory/range constraints, validated through the real Hibernate Validator.
 */
class AgentFlowPropertiesTest {

  private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

  @Test
  void defaults_are_container_ready() {
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

    assertThat(properties.getHttp().getPort()).isEqualTo(8080);
    assertThat(properties.getHttp().getHost()).isEqualTo("0.0.0.0");
  }

  @Test
  void rejects_missing_app_name() {
    // appName has no Java default, so it stays null and @NotBlank fails validation.
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app").withAppName(null);

    assertThat(validator.validate(properties)).isNotEmpty();
  }

  @Test
  void rejects_out_of_range_port() {
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app")
            .withHttp(HttpProps.defaults().withPort(70000));

    assertThat(validator.validate(properties)).isNotEmpty();
  }

  @Test
  void graph_max_bytes_defaults_to_one_mebibyte() {
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

    assertThat(properties.getGraph().getMaxBytes()).isEqualTo(1_000_000);
  }

  @Test
  void rejects_non_positive_graph_max_bytes() {
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app")
            .withGraph(GraphProps.defaults().withMaxBytes(0));

    assertThat(validator.validate(properties)).isNotEmpty();
  }
}
