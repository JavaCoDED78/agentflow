package com.example.agentflow.toolexecution.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the {@link SchemaValidator} engine (S08-03).
 *
 * <p>They verify the S08-03 acceptance criterion — an invalid payload is blocked <em>before any
 * tool side effect</em> — by checking the subset of JSON Schema a tool call needs: {@code type}
 * matching for every JSON value type, {@code required} fields, {@code properties} typing, {@code
 * items} typing for arrays, {@code additionalProperties: false} (the strict contract that rejects
 * unknown properties), and the {@code pattern} keyword for strings (including the draft's
 * unanchored-match semantics). They also cover the two protective payload limits (node count and
 * nesting depth), the injectable limits, the stable {@link SchemaValidationException#reason()}
 * code, and — with a recording executor — that a valid input reaches the tool while an invalid one
 * does not. DB-free (no database, Kafka, model or system clock).
 */
class SchemaValidatorTest {

  /**
   * A minimal stand-in for a tool executor, recording whether the call actually ran, so a test can
   * assert that an invalid input is blocked before the side effect.
   */
  private static final class RecordingTool {
    boolean executed = false;
    Object lastArgument;

    void run(SchemaValidator validator, Object argument) {
      validator.validate(argument); // throws on invalid input, blocking the call
      executed = true;
      lastArgument = argument;
    }
  }

  /**
   * Runs {@code validator.validate(argument)} and returns the thrown {@link
   * SchemaValidationException}, or fails the test if the value was accepted. Keeps the assertions
   * on the exception's {@code reason()}/{@code message} readable (an {@code extracting} method
   * reference does not type check against the thrown-assertion's {@code Throwable} actual).
   *
   * @param validator the validator to run
   * @param argument the value to validate
   * @return the thrown validation error
   */
  private static SchemaValidationException invalid(SchemaValidator validator, Object argument) {
    try {
      validator.validate(argument);
    } catch (SchemaValidationException error) {
      return error;
    }
    throw new AssertionError("expected a SchemaValidationException but validation passed");
  }

  // ---- schema builders -------------------------------------------------

  /**
   * Builds an {@code object} schema whose root carries the given {@code key}/{@code value} pairs
   * (for example {@code ("properties", ...)}, {@code ("required", ...)}, {@code
   * ("additionalProperties", false)}).
   */
  private static JsonSchema objectSchema(Object... pairs) {
    java.util.LinkedHashMap<String, Object> root = new java.util.LinkedHashMap<>();
    root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
    root.put("type", "object");
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      root.put((String) pairs[i], pairs[i + 1]);
    }
    return JsonSchema.of(root);
  }

  /** Builds a {@code properties} map of {@code name → {"type": type}} from an alternating array. */
  private static Map<String, Object> props(String... kv) {
    java.util.LinkedHashMap<String, Object> properties = new java.util.LinkedHashMap<>();
    for (int i = 0; i + 1 < kv.length; i += 2) {
      properties.put(kv[i], Map.of("type", kv[i + 1]));
    }
    return properties;
  }

  /**
   * Builds a single-property {@code object} schema: {@code
   * {"type":"object","properties":{name:{type}}}}.
   */
  private static JsonSchema singleProperty(String name, String type) {
    return objectSchema("properties", props(name, type));
  }

  // ---- type checking ---------------------------------------------------

  @Test
  void a_valid_object_with_required_fields_and_correct_types_passes() {
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema(
                "properties",
                props("name", "string", "age", "integer"),
                "required",
                List.of("name", "age")));

    assertThatCode(() -> validator.validate(Map.of("name", "Ada", "age", 36L)))
        .doesNotThrowAnyException();
  }

  @Test
  void a_missing_required_property_is_rejected() {
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema(
                "properties",
                props("name", "string", "age", "integer"),
                "required",
                List.of("name", "age")));

    assertThat(invalid(validator, Map.of("name", "Ada")).reason()).isEqualTo("missing-required");
  }

  @Test
  void a_wrongly_typed_property_is_rejected() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));

    assertThat(invalid(validator, Map.of("name", 42L)).reason()).isEqualTo("type-mismatch");
  }

  @Test
  void a_value_against_a_non_null_type_is_rejected_when_null() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));

    // A LinkedHashMap, since Map.of rejects null values; the key is present with a null value.
    java.util.LinkedHashMap<String, Object> withNull = new java.util.LinkedHashMap<>();
    withNull.put("name", null);

    assertThat(invalid(validator, withNull).reason()).isEqualTo("type-mismatch");
  }

  @Test
  void a_top_level_type_mismatch_is_rejected() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));

    // The schema root is an object, but the value is an array.
    assertThat(invalid(validator, List.of("a", "b")).reason()).isEqualTo("type-mismatch");
  }

  @Test
  void an_integer_schema_accepts_integral_values_but_not_a_fraction_or_a_string() {
    SchemaValidator validator = SchemaValidator.of(JsonSchema.of(Map.of("type", "integer")));

    assertThatCode(() -> validator.validate(42L)).doesNotThrowAnyException();
    assertThatCode(() -> validator.validate(2.0)).doesNotThrowAnyException(); // integral double
    assertThat(invalid(validator, 2.5).reason()).isEqualTo("type-mismatch");
    assertThat(invalid(validator, "5").reason()).isEqualTo("type-mismatch");
  }

  @Test
  void a_number_schema_accepts_integer_and_double_but_not_a_string() {
    SchemaValidator validator = SchemaValidator.of(JsonSchema.of(Map.of("type", "number")));

    assertThatCode(() -> validator.validate(42L)).doesNotThrowAnyException();
    assertThatCode(() -> validator.validate(2.5)).doesNotThrowAnyException();
    assertThat(invalid(validator, "x").reason()).isEqualTo("type-mismatch");
  }

  @Test
  void a_boolean_string_and_array_types_are_checked() {
    SchemaValidator booleanValidator = SchemaValidator.of(JsonSchema.of(Map.of("type", "boolean")));
    SchemaValidator stringValidator = SchemaValidator.of(JsonSchema.of(Map.of("type", "string")));
    SchemaValidator arrayValidator = SchemaValidator.of(JsonSchema.of(Map.of("type", "array")));

    assertThatCode(() -> booleanValidator.validate(true)).doesNotThrowAnyException();
    assertThat(invalid(stringValidator, 1).reason()).isEqualTo("type-mismatch");
    assertThat(invalid(arrayValidator, Map.of("a", 1)).reason()).isEqualTo("type-mismatch");
  }

  // ---- strict objects --------------------------------------------------

  @Test
  void an_unknown_property_is_rejected_in_a_strict_contract() {
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema(
                "properties", props("name", "string"), "additionalProperties", Boolean.FALSE));

    assertThat(invalid(validator, Map.of("name", "Ada", "extra", 1)).reason())
        .isEqualTo("unknown-property");
  }

  @Test
  void an_unknown_property_is_allowed_when_the_contract_is_not_strict() {
    SchemaValidator nonStrict =
        SchemaValidator.of(objectSchema("properties", props("name", "string")));
    SchemaValidator explicitAllow =
        SchemaValidator.of(
            objectSchema(
                "properties", props("name", "string"), "additionalProperties", Boolean.TRUE));

    assertThatCode(() -> nonStrict.validate(Map.of("name", "Ada", "extra", 1)))
        .doesNotThrowAnyException();
    assertThatCode(() -> explicitAllow.validate(Map.of("name", "Ada", "extra", 1)))
        .doesNotThrowAnyException();
  }

  @Test
  void a_strict_contract_still_accepts_all_declared_properties() {
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema(
                "properties",
                props("name", "string", "age", "integer"),
                "additionalProperties",
                Boolean.FALSE));

    assertThatCode(() -> validator.validate(Map.of("name", "Ada", "age", 36L)))
        .doesNotThrowAnyException();
  }

  // ---- arrays and nesting ----------------------------------------------

  @Test
  void array_elements_are_validated_against_the_items_schema() {
    SchemaValidator validator =
        SchemaValidator.of(
            JsonSchema.of(Map.of("type", "array", "items", Map.of("type", "string"))));

    assertThatCode(() -> validator.validate(List.of("a", "b"))).doesNotThrowAnyException();
    assertThat(invalid(validator, List.of("a", 2)).reason()).isEqualTo("type-mismatch");
  }

  @Test
  void a_nested_object_with_valid_children_passes() {
    JsonSchema address =
        JsonSchema.of(Map.of("type", "object", "properties", props("city", "string")));
    // The address subschema is attached to the declared property.
    SchemaValidator validator =
        SchemaValidator.of(objectSchema("properties", Map.of("address", address.root())));

    assertThatCode(() -> validator.validate(Map.of("address", Map.of("city", "London"))))
        .doesNotThrowAnyException();
  }

  @Test
  void a_nested_object_with_an_invalid_child_is_rejected() {
    JsonSchema address =
        JsonSchema.of(Map.of("type", "object", "properties", props("city", "string")));
    SchemaValidator validator =
        SchemaValidator.of(objectSchema("properties", Map.of("address", address.root())));

    // address.city must be a string, but it is an integer.
    assertThat(invalid(validator, Map.of("address", Map.of("city", 5))).reason())
        .isEqualTo("type-mismatch");
  }

  // ---- string patterns -------------------------------------------------

  @Test
  void a_string_pattern_is_enforced_and_reports_pattern_mismatch() {
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema(
                "properties",
                Map.of("ticketId", Map.of("type", "string", "pattern", "^TKT-\\d{4}$"))));

    assertThatCode(() -> validator.validate(Map.of("ticketId", "TKT-1001")))
        .doesNotThrowAnyException();
    assertThat(invalid(validator, Map.of("ticketId", "TKT-12")).reason())
        .isEqualTo("pattern-mismatch");
  }

  @Test
  void a_pattern_is_not_implicitly_anchored_so_a_contract_anchors_itself() {
    // Draft 2020-12 semantics: the regex must match some part of the string, so an unanchored
    // pattern matches anywhere inside it; a contract that needs an exact shape anchors its own
    // pattern (as the shipped ticket-id contract does).
    SchemaValidator unanchored =
        SchemaValidator.of(
            objectSchema("properties", Map.of("code", Map.of("type", "string", "pattern", "TKT"))));

    assertThatCode(() -> unanchored.validate(Map.of("code", "XTKT-1"))).doesNotThrowAnyException();
    assertThat(invalid(unanchored, Map.of("code", "ABC")).reason()).isEqualTo("pattern-mismatch");
  }

  @Test
  void a_pattern_only_constrains_string_values() {
    // The keyword constrains strings; a non-string value is unconstrained by it (the declared
    // type, when present, is what rejects the value).
    SchemaValidator untyped =
        SchemaValidator.of(objectSchema("properties", Map.of("code", Map.of("pattern", "^A$"))));

    assertThatCode(() -> untyped.validate(Map.of("code", 42))).doesNotThrowAnyException();
    assertThat(invalid(untyped, Map.of("code", "B")).reason()).isEqualTo("pattern-mismatch");
  }

  @Test
  void an_invalid_pattern_is_reported_as_an_invalid_schema() {
    // A malformed pattern is a programming error in the schema, not a payload verdict.
    SchemaValidator validator =
        SchemaValidator.of(
            objectSchema("properties", Map.of("code", Map.of("type", "string", "pattern", "["))));

    assertThat(invalid(validator, Map.of("code", "x")).reason()).isEqualTo("invalid-schema");
  }

  // ---- protective payload limits ---------------------------------------

  @Test
  void a_payload_exceeding_the_node_limit_is_rejected() {
    java.util.LinkedHashMap<String, Object> big = new java.util.LinkedHashMap<>();
    for (int i = 0; i < 100; i++) {
      big.put("p" + i, "v");
    }
    SchemaValidator validator =
        SchemaValidator.of(objectSchema(), 50, SchemaValidator.DEFAULT_MAX_DEPTH);

    assertThat(invalid(validator, big).reason()).isEqualTo("payload-too-large");
  }

  @Test
  void a_deeply_nested_payload_is_rejected() {
    Object deep = "leaf";
    for (int i = 0; i < 10; i++) {
      deep = List.of(deep);
    }
    SchemaValidator validator =
        SchemaValidator.of(JsonSchema.of(Map.of("type", "array")), 1_000, 3);

    assertThat(invalid(validator, deep).reason()).isEqualTo("payload-too-deep");
  }

  @Test
  void a_payload_within_default_limits_and_valid_type_passes() {
    SchemaValidator validator =
        SchemaValidator.of(objectSchema("properties", props("name", "string")));
    assertThatCode(() -> validator.validate(Map.of("name", "Ada"))).doesNotThrowAnyException();
  }

  @Test
  void negative_limits_are_rejected_at_construction() {
    assertThatThrownBy(() -> SchemaValidator.of(objectSchema(), -1, 10))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxNodes");
    assertThatThrownBy(() -> SchemaValidator.of(objectSchema(), 10, -1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxDepth");
  }

  // ---- before-side-effect ordering (the acceptance criterion) ----------

  @Test
  void an_invalid_input_is_blocked_before_the_tool_runs() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));
    RecordingTool tool = new RecordingTool();

    assertThatThrownBy(() -> tool.run(validator, Map.of("name", 123)))
        .isInstanceOf(SchemaValidationException.class);
    // The side effect (the tool call) never happened: validation is a before-call gate.
    assertThat(tool.executed).isFalse();
  }

  @Test
  void a_valid_input_reaches_the_tool() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));
    RecordingTool tool = new RecordingTool();

    tool.run(validator, Map.of("name", "Ada"));

    assertThat(tool.executed).isTrue();
    assertThat(tool.lastArgument).isEqualTo(Map.of("name", "Ada"));
  }

  // ---- the exception ---------------------------------------------------

  @Test
  void the_exception_exposes_a_stable_reason_code() {
    SchemaValidator validator = SchemaValidator.of(singleProperty("name", "string"));

    SchemaValidationException error = invalid(validator, Map.of("name", 1));
    assertThat(error.reason()).isEqualTo("type-mismatch");
    assertThat(error.getMessage()).contains("type-mismatch");
  }

  // ---- S08-04: output (result) validation --------------------------------
  //
  // S08-03 proved an invalid <em>input</em> is blocked before any side effect. S08-04 closes the
  // loop the other way: the executor resolves the tool's {@link ToolDescriptor#outputSchema()} and
  // validates the tool's <em>result</em> against it <em>after</em> the tool runs and
  // <em>before</em>
  // the step is marked SUCCEEDED, so an invalid result is never accepted, forwarded to the next
  // step, or checkpointed. The engine is the very same {@link SchemaValidator} (schema-agnostic: it
  // validates any parsed value against any parsed schema), and the acceptance criterion — "an
  // invalid output is not marked as a successful step result" — is what the {@link
  // OutputResultGate} harness below asserts. It also makes the S08-04 distinction explicit: a
  // <b>schema mismatch</b> (a produced result that does not conform to the output schema) is a
  // {@link SchemaValidationException}; a <b>transient execution error</b> (the tool throws before
  // producing a result, e.g. a provider timeout) is a different failure the output gate never sees
  // —
  // it short-circuits on the tool call and is classified separately. DB-free (no database, Kafka,
  // model or system clock).

  /**
   * A minimal stand-in for the TOOL_CALL handler contract (S08-05+): it runs the tool, then
   * validates the tool's parsed <em>result</em> against the output schema <em>before</em> marking
   * the step succeeded. This models S08-04's after-call gate and the acceptance criterion.
   */
  private static final class OutputResultGate {
    boolean markedSucceeded = false;

    /**
     * Runs {@code toolCall}, then validates its parsed result against {@code outputValidator}
     * before marking the step succeeded.
     *
     * @param outputValidator the validator bound to the descriptor's {@code outputSchema}
     * @param toolCall the tool execution, which either returns a parsed result or throws before
     *     producing one (a transient execution error)
     */
    void produce(SchemaValidator outputValidator, java.util.function.Supplier<Object> toolCall) {
      Object result = toolCall.get(); // a transient failure throws here, before validation
      outputValidator.validate(result); // the S08-04 after-call gate; throws on a mismatch
      markedSucceeded = true;
    }
  }

  @Test
  void a_tool_result_matching_its_output_schema_is_marked_succeeded() {
    SchemaValidator output =
        SchemaValidator.of(objectSchema("properties", props("value", "number")));
    OutputResultGate gate = new OutputResultGate();

    gate.produce(output, () -> Map.of("value", 42L));

    assertThat(gate.markedSucceeded).isTrue();
  }

  @Test
  void a_tool_result_that_types_mismatch_its_output_schema_is_not_marked_succeeded() {
    SchemaValidator output =
        SchemaValidator.of(objectSchema("properties", props("value", "number")));
    OutputResultGate gate = new OutputResultGate();

    assertThatThrownBy(() -> gate.produce(output, () -> Map.of("value", "not-a-number")))
        .isInstanceOf(SchemaValidationException.class)
        .extracting("reason")
        .isEqualTo("type-mismatch");
    // The acceptance criterion: a non-conforming result is not marked as a successful step.
    assertThat(gate.markedSucceeded).isFalse();
  }

  @Test
  void a_tool_result_missing_a_required_output_field_is_not_marked_succeeded() {
    SchemaValidator output =
        SchemaValidator.of(
            objectSchema("properties", props("value", "number"), "required", List.of("value")));
    OutputResultGate gate = new OutputResultGate();

    assertThatThrownBy(() -> gate.produce(output, () -> Map.of()))
        .isInstanceOf(SchemaValidationException.class)
        .extracting("reason")
        .isEqualTo("missing-required");
    assertThat(gate.markedSucceeded).isFalse();
  }

  @Test
  void an_unknown_property_is_rejected_in_a_strict_output_contract() {
    SchemaValidator output =
        SchemaValidator.of(
            objectSchema(
                "properties", props("value", "number"), "additionalProperties", Boolean.FALSE));
    OutputResultGate gate = new OutputResultGate();

    assertThatThrownBy(() -> gate.produce(output, () -> Map.of("value", 1L, "extra", 2L)))
        .isInstanceOf(SchemaValidationException.class)
        .extracting("reason")
        .isEqualTo("unknown-property");
    assertThat(gate.markedSucceeded).isFalse();
  }

  @Test
  void an_output_exceeding_the_size_limit_is_not_marked_succeeded() {
    SchemaValidator output =
        SchemaValidator.of(objectSchema(), 50, SchemaValidator.DEFAULT_MAX_DEPTH);
    OutputResultGate gate = new OutputResultGate();
    java.util.LinkedHashMap<String, Object> oversized = new java.util.LinkedHashMap<>();
    for (int i = 0; i < 100; i++) {
      oversized.put("field" + i, "v");
    }

    assertThatThrownBy(() -> gate.produce(output, () -> oversized))
        .isInstanceOf(SchemaValidationException.class)
        .extracting("reason")
        .isEqualTo("payload-too-large");
    assertThat(gate.markedSucceeded).isFalse();
  }

  @Test
  void a_transient_tool_failure_is_reported_as_a_transient_error_not_a_schema_mismatch() {
    SchemaValidator output =
        SchemaValidator.of(objectSchema("properties", props("value", "number")));
    OutputResultGate gate = new OutputResultGate();

    // The tool throws before producing a result (a provider/network timeout): the after-call gate
    // is never reached, so this is a transient execution error, not a SchemaValidationException.
    assertThatThrownBy(
            () ->
                gate.produce(
                    output,
                    () -> {
                      throw new IllegalStateException("provider_timeout");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("provider_timeout");
    assertThat(gate.markedSucceeded).isFalse();
  }
}
