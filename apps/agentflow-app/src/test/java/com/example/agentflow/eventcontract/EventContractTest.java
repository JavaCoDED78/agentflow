package com.example.agentflow.eventcontract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Event envelope contract tests (task S06-13).
 *
 * <p>The committed envelope schema ({@code contracts/events/json-schema/envelope-v1.json}) is the
 * source of truth, and the canonical producer fixture ({@code envelope-v1.example.json}) is
 * validated against it. The suite covers:
 *
 * <ul>
 *   <li>the producer fixture is accepted;
 *   <li>every <b>required</b> field is enforced (a missing one breaks the contract);
 *   <li>an <b>additional</b> (unauthorized) property is rejected ({@code additionalProperties:
 *       false});
 *   <li>the {@code schemaVersion} {@code const} is enforced &mdash; this is the version-bump gate,
 *       so a producer that drifts the envelope version fails CI;
 *   <li>wrong {@code type} / {@code format} (non-object payload, non-UUID tenant) are rejected;
 *   <li>the only <b>optional</b> field ({@code causationId}) is compatible when absent or {@code
 *       null}.
 * </ul>
 *
 * <p>Since S16-10 (decision D1) the suite also covers the <b>per-event payload schemas</b>: the
 * five producer-backed events ({@code workflow.run.requested.v1}, {@code workflow.run.resumed.v1},
 * {@code workflow.run.rejected.v1}, {@code document.ingestion-requested.v1}, {@code
 * document.indexed.v1}) each carry a committed payload JSON Schema plus a payload-only example
 * fixture under {@code contracts/events/json-schema/} &mdash; every example must validate against
 * its schema, every required payload field must be enforced, and an undeclared payload field must
 * be rejected ({@code additionalProperties: false}). The canonical envelope fixture's {@code
 * payload} node must additionally validate against the {@code workflow.run.requested.v1} payload
 * schema, tying the two contract families together. Since S16-30 the three declared-surface events
 * ({@code workflow.step-ready.v1}, {@code workflow.run-cancelled.v1}, {@code
 * workflow.run-finished.v1}) are covered the same way — they still have no code producer (S16-27),
 * so their schemas formalize the catalog instances: every example validates, an undeclared field is
 * rejected, and the required fields are enforced for {@code workflow.step-ready.v1} ({@code
 * stepKey}, {@code nodeType}) and {@code workflow.run-finished.v1} ({@code outcome}). {@code
 * workflow.run-cancelled.v1} contributes no removal probe: its catalog-instance allowlist is empty
 * ({@code required: []}), so the probe is vacuous for it by design.
 *
 * <p>Because the schema is loaded from disk, a breaking schema change (a removed required field, a
 * changed {@code schemaVersion}, an added property, a changed type) fails the relevant assertion
 * and therefore {@code ./gradlew check} &mdash; a breaking change cannot slip through without an
 * explicit, deliberate baseline update (a new {@code schemaVersion} and an updated fixture).
 *
 * <p>The committed schema directory is handed to the test as {@code vent.contract.dir} by the
 * {@code test} task (the same pattern the OpenAPI and workflow-graph contract gates use); the test
 * is skipped when run without it, for example from an IDE without the {@code -D} flag.
 */
class EventContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * The committed schema directory, or {@code null} when the {@code -Dvent.contract.dir} flag is
   * absent.
   */
  private static final String CONTRACT_DIR = System.getProperty("vent.contract.dir");

  /**
   * The event types with a committed per-event payload schema and example: the five producer-backed
   * events (S16-10, decision D1) plus the three declared-surface events (S16-30 — no code producer
   * yet, S16-27 marking; the catalog hyphenated spelling wins and the schemas formalize the catalog
   * instances). The event-type spellings are exactly the catalog literals: dots for the three
   * dot-spelled workflow events, a hyphen inside {@code ingestion-requested} for the document
   * event, hyphens inside the declared-surface workflow event names.
   */
  private static final List<String> PAYLOAD_EVENT_TYPES =
      List.of(
          "workflow.run.requested.v1",
          "workflow.run.resumed.v1",
          "workflow.run.rejected.v1",
          "document.ingestion-requested.v1",
          "document.indexed.v1",
          "workflow.step-ready.v1",
          "workflow.run-cancelled.v1",
          "workflow.run-finished.v1");

  private EnvelopeContractValidator validator;
  private ObjectNode example;

  @BeforeEach
  void setUp() throws Exception {
    Path dir = Path.of(CONTRACT_DIR);
    assertThat(dir).as("the event contract directory must exist").exists().isDirectory();

    Path schema = dir.resolve("envelope-v1.json");
    validator = new EnvelopeContractValidator(schema);
    assertThat(schema).as("the envelope schema must exist").exists().isRegularFile();

    Path fixture = dir.resolve("envelope-v1.example.json");
    assertThat(fixture).as("the producer fixture must exist").exists().isRegularFile();
    example = (ObjectNode) MAPPER.readTree(Files.readAllBytes(fixture));
  }

  @Test
  void the_producer_fixture_validates_against_the_committed_schema() {
    assertThat(validator.validate(toJson(example))).as("canonical fixture must be valid").isEmpty();
  }

  @Test
  void the_committed_schema_is_draft_2020_12() throws IOException {
    JsonNode schema =
        MAPPER.readTree(Files.readAllBytes(Path.of(CONTRACT_DIR).resolve("envelope-v1.json")));
    assertThat(schema.path("$schema").toString())
        .as("the envelope schema declares draft 2020-12")
        .contains("2020-12");
  }

  @ParameterizedTest(name = "removing required '{0}' breaks the contract")
  @MethodSource("requiredFields")
  void every_required_field_is_enforced(String field) {
    ObjectNode modified = (ObjectNode) example.deepCopy();
    modified.remove(field);
    assertThat(validator.validate(toJson(modified)))
        .as("missing '%s' must fail the contract", field)
        .isNotEmpty()
        .anySatisfy(message -> assertThat(message).contains(field));
  }

  @Test
  void an_unauthorized_additional_property_is_rejected() {
    ObjectNode modified = (ObjectNode) example.deepCopy();
    modified.put("unrelatedField", "value");
    assertThat(validator.validate(toJson(modified)))
        .as("an extra envelope property must be rejected (additionalProperties: false)")
        .isNotEmpty();
  }

  @Test
  void a_wrong_schema_version_is_rejected() {
    ObjectNode modified = (ObjectNode) example.deepCopy();
    modified.put("schemaVersion", "2.0.0");
    assertThat(validator.validate(toJson(modified)))
        .as("a schemaVersion other than the const 1.0.0 must be rejected (envelope version gate)")
        .isNotEmpty();
  }

  @Test
  void a_non_object_payload_is_rejected() {
    ObjectNode modified = (ObjectNode) example.deepCopy();
    // A JSON string literal parses to a TextNode, i.e. a non-object payload.
    JsonNode nonObjectPayload = MAPPER.readTree("\"payload-must-be-an-object\"");
    modified.set("payload", nonObjectPayload);
    assertThat(validator.validate(toJson(modified)))
        .as("a non-object payload must be rejected")
        .isNotEmpty();
  }

  @Test
  void a_non_uuid_tenant_id_is_rejected() {
    ObjectNode modified = (ObjectNode) example.deepCopy();
    modified.put("tenantId", "not-a-uuid");
    assertThat(validator.validate(toJson(modified)))
        .as("a non-UUID id must be rejected (format: uuid)")
        .isNotEmpty();
  }

  @Test
  void the_optional_causation_id_is_compatible_when_absent_or_null() {
    // The example carries causationId = null (the first event of a chain); that is valid.
    assertThat(validator.validate(toJson(example))).as("causationId=null must be valid").isEmpty();

    // ...and omitting the optional field entirely is also valid: it is genuinely optional.
    ObjectNode omitted = (ObjectNode) example.deepCopy();
    omitted.remove("causationId");
    assertThat(validator.validate(toJson(omitted)))
        .as("an absent causationId must be valid (the field is optional)")
        .isEmpty();
  }

  @ParameterizedTest(name = "the {0} payload example validates against its payload schema")
  @MethodSource("payloadEventTypes")
  void each_event_payload_example_validates_against_its_payload_schema(String eventType)
      throws IOException {
    Path examplePath = payloadExamplePath(eventType);
    JsonNode payload = MAPPER.readTree(Files.readAllBytes(examplePath));
    assertThat(payloadValidator(eventType).validate(payload))
        .as("the %s payload example must be valid against its schema", eventType)
        .isEmpty();
  }

  @ParameterizedTest(name = "removing required '{1}' from the {0} payload breaks the contract")
  @MethodSource("payloadRequiredFields")
  void removing_a_required_payload_field_breaks_the_contract(String eventType, String field)
      throws IOException {
    Path examplePath = payloadExamplePath(eventType);
    ObjectNode payload = (ObjectNode) MAPPER.readTree(Files.readAllBytes(examplePath));
    payload.remove(field);
    assertThat(payloadValidator(eventType).validate(payload))
        .as("missing '%s' in the %s payload must fail the contract", field, eventType)
        .isNotEmpty();
  }

  @ParameterizedTest(name = "an undeclared field in the {0} payload is rejected")
  @MethodSource("payloadEventTypes")
  void an_undeclared_payload_field_is_rejected(String eventType) throws IOException {
    Path examplePath = payloadExamplePath(eventType);
    ObjectNode payload = (ObjectNode) MAPPER.readTree(Files.readAllBytes(examplePath));
    payload.put("unrelatedField", "value");
    assertThat(payloadValidator(eventType).validate(payload))
        .as(
            "an extra %s payload property must be rejected (additionalProperties: false)",
            eventType)
        .isNotEmpty();
  }

  @Test
  void the_canonical_envelope_fixture_payload_validates_against_the_run_requested_schema()
      throws IOException {
    Path fixture = Path.of(CONTRACT_DIR).resolve("envelope-v1.example.json");
    JsonNode payload = MAPPER.readTree(Files.readAllBytes(fixture)).get("payload");
    // JsonNode is Iterable, so AssertJ resolves to IterableAssert here; assert the node type
    // through its own predicate instead.
    assertThat(payload).as("the canonical fixture must carry a payload object").isNotNull();
    assertThat(payload.isObject())
        .as("the canonical fixture payload must be a JSON object")
        .isTrue();
    assertThat(payloadValidator("workflow.run.requested.v1").validate(payload))
        .as("the canonical envelope fixture payload must be a valid run-requested payload")
        .isEmpty();
  }

  /**
   * @return the required-field names declared in the committed envelope schema.
   */
  private static Stream<String> requiredFields() throws IOException {
    JsonNode schema =
        MAPPER.readTree(Files.readAllBytes(Path.of(CONTRACT_DIR).resolve("envelope-v1.json")));
    JsonNode required = schema.get("required");
    if (required == null) {
      throw new IllegalStateException("the envelope schema must declare a 'required' array");
    }
    String[] names = MAPPER.convertValue(required, String[].class);
    List<String> fields = new ArrayList<>(Arrays.asList(names));
    assertThat(fields).as("the schema must declare a non-empty required set").isNotEmpty();
    return fields.stream();
  }

  /**
   * @return one argument set per event type with a committed payload schema (S16-10; S16-30 adds
   *     the three declared-surface events).
   */
  private static Stream<String> payloadEventTypes() {
    return PAYLOAD_EVENT_TYPES.stream();
  }

  /**
   * @return one (eventType, field) pair per required field declared in each committed per-event
   *     payload schema &mdash; the mutation-probe inputs for the payload contracts.
   */
  private static Stream<Arguments> payloadRequiredFields() throws IOException {
    Path dir = Path.of(CONTRACT_DIR);
    List<Arguments> pairs = new ArrayList<>();
    for (String eventType : PAYLOAD_EVENT_TYPES) {
      JsonNode schema =
          MAPPER.readTree(Files.readAllBytes(dir.resolve(eventType + ".payload.json")));
      JsonNode required = schema.get("required");
      if (required == null) {
        throw new IllegalStateException(
            "the " + eventType + " payload schema must declare a 'required' array");
      }
      for (String field : MAPPER.convertValue(required, String[].class)) {
        pairs.add(Arguments.of(eventType, field));
      }
    }
    assertThat(pairs)
        .as("the payload schemas must declare a non-empty required set across all events")
        .isNotEmpty();
    return pairs.stream();
  }

  private static Path payloadExamplePath(String eventType) {
    Path examplePath = Path.of(CONTRACT_DIR).resolve(eventType + ".payload.example.json");
    assertThat(examplePath)
        .as("the %s payload example must exist", eventType)
        .exists()
        .isRegularFile();
    return examplePath;
  }

  /** Builds a validator for one committed per-event payload schema (S16-10, decision D1). */
  private static EnvelopeContractValidator payloadValidator(String eventType) {
    Path schema = Path.of(CONTRACT_DIR).resolve(eventType + ".payload.json");
    assertThat(schema).as("the %s payload schema must exist", eventType).exists().isRegularFile();
    return new EnvelopeContractValidator(schema);
  }

  private static String toJson(JsonNode node) {
    try {
      return MAPPER.writeValueAsString(node);
    } catch (Exception notSerializable) {
      throw new IllegalStateException(notSerializable);
    }
  }

  /** Skip the whole suite when the contract directory flag is absent (e.g. an IDE run). */
  @EnabledIfSystemProperty(named = "vent.contract.dir", matches = ".+")
  static void contractDirPresent() {}
}
