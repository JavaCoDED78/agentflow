# Demo tool fixtures (S16-01)

> Owner: the `toolexecution` module (built-in tools) and `apps/agentflow-mcp-lab` (MCP surface).
> Authoring guide: [`docs/tools/README.md`](../tools/README.md).
> Implementation: [`BuiltInTools.java`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/application/BuiltInTools.java),
> [`Calculator.java`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/domain/Calculator.java),
> [`ReportFormatter.java`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/domain/ReportFormatter.java),
> [`TicketLookup.java`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/domain/TicketLookup.java),
> [`LabTicketLookupService.java`](../../apps/agentflow-mcp-lab/src/main/java/com/example/agentflow/mcplab/ticket/LabTicketLookupService.java).

This file pins the exact values a demo or E2E run can assert against the registered tools. Every
value below is read from the implementation and its tests — nothing here is aspirational. The
customer names in the ticket fixtures are synthetic demo identities, not personal data.

## Built-in tool registry (seeded descriptors)

The registry seeds these read-only descriptors at startup (S08-02); execution capability is
registered by name (S08-08): the built-in name → capability seam
[`BuiltInToolInvocations`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/application/BuiltInToolInvocations.java)
(S16-02) maps these descriptors to domain-tool invocations, and the `TOOL_CALL` step handler
[`ToolCallStepHandler`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/application/ToolCallStepHandler.java)
executes them through the real tool pipeline. None has side-effect scopes or an approval requirement.

| Tool name | Risk class | Timeout | What it does |
|---|---|---|---|
| `calculator` | `READ_ONLY` | 5 s | Expression evaluator (`+ - * /`, parentheses) |
| `report` | `READ_ONLY` | 10 s | Markdown/JSON report formatter over facts and citations |
| `ticket` | `READ_ONLY` | 5 s | Deterministic demo ticket lookup (S08-07) |

## `calculator` fixture

Pure and deterministic — no clock, no randomness (unlike `ticket`, every call with the same
argument yields the same result).

- Grammar: `+`, `-`, `*`, `/` and parentheses; BigDecimal arithmetic.
- Worked examples (from the class javadoc and
  [`CalculatorTest.java`](../../apps/agentflow-app/src/test/java/com/example/agentflow/toolexecution/domain/CalculatorTest.java)):
  - `2 + 3 * 4` → `14` (precedence, not left-to-right)
  - `(1 + 2) * 4` → `12`
  - `1 / 3` → the exact quotient at the calculator's bounded scale 34, `HALF_UP`
- Magnitude bound: a result exceeding `1E1000` (`OVERFLOW_BOUND`) throws `overflow` instead of
  doing unbounded work.
- Error reasons (`CalculationException#reason()`): `invalid-token` (unknown character, stray or
  repeated operator), `empty-expression` (null/blank input), `division-by-zero` (direct or via
  `(2 - 2)`), `overflow` (bound exceeded).

## `report` fixture

A pure value that reads neither time nor randomness; bounded and well-formed for every input.

- Formats: `MARKDOWN` (the default — a `null` format selects it) and `JSON`.
- Bounded result: capped at `MAX_RESULT_CHARS` = 4000 characters. Facts are included **whole or
  dropped** (never a half-line), and truncation is reported via the `truncated` flag; the cap
  leaves room for the Markdown header / JSON metadata so the output stays well-formed.
- HTML escaping: fact text and citation source/url are escaped (`<script>` → `&lt;script&gt;`).
- Empty inputs (pinned by
  [`ReportFormatterTest.java`](../../apps/agentflow-app/src/test/java/com/example/agentflow/toolexecution/domain/ReportFormatterTest.java)):
  - Markdown with no facts: `# Report` / `No facts to report.`
  - JSON with no facts: `{"truncated":false,"factCount":0,"facts":[]}`
- Fact line shape (Markdown): `- <fact> (<source>)` when a citation source exists, `- <fact>`
  without one; multiple facts render as consecutive lines.

## `ticket` fixture (in-process, S08-07)

The fixed demo dataset in [`TicketLookup.java`](../../apps/agentflow-app/src/main/java/com/example/agentflow/toolexecution/domain/TicketLookup.java)
(`FIXTURE`, an immutable `Map.of`):

| Ticket | Customer | Status | Amount |
|---|---|---|---|
| `TKT-1001` | Alice Nguyen | `OPEN` | 49.99 |
| `TKT-1002` | Bob Petrov | `ON_HOLD` | 120.00 |
| `TKT-1003` | Carol Diaz | `CLOSED` | 15.50 |

Outcomes and the flapping model (deliberate demo behavior, not a defect):

- Unknown id → `NOT_FOUND` (no attempts consumed).
- Known id → the demo backend **flaps with probability 0.5 per attempt** (`FLAP_PROBABILITY`);
  the production entry point makes up to `DEFAULT_MAX_ATTEMPTS` = 3 attempts (matching
  `RetryPolicy.ofDefaults()`, S08-10). A non-flapping attempt returns the ticket (`SUCCESS`);
  if all attempts flap, the terminal outcome is `TRANSIENT_FAILURE`.
- Consequently a demo run may legitimately observe `TRANSIENT_FAILURE` for a known ticket
  (all three attempts flapping, p = 0.125). Deterministic success assertions belong to tests,
  which inject the draw through the test seam; [`TicketLookupTest.java`](../../apps/agentflow-app/src/test/java/com/example/agentflow/toolexecution/domain/TicketLookupTest.java)
  pins e.g. `TKT-1001` → Alice Nguyen / 49.99.

## `ticket_lookup` fixture (MCP lab, S11-08 / ADR-019)

A separate Spring Boot artifact ([`apps/agentflow-mcp-lab`](../../apps/agentflow-mcp-lab)) serving
one read-only fixture tool over Streamable-HTTP (port 8081). It has no JDBC, Flyway or driver —
no path to the business database. The MCP tool name is `ticket_lookup` (the MCP specification
restricts tool names to letters, digits, underscores and hyphens, so the in-process dot name
cannot cross the wire).

The fixed dataset in [`LabTicketLookupService.java`](../../apps/agentflow-mcp-lab/src/main/java/com/example/agentflow/mcplab/ticket/LabTicketLookupService.java)
(currency `USD`):

| Ticket | Status | Amount |
|---|---|---|
| `TKT-1001` | `OPEN` | 49.99 |
| `TKT-1002` | `ON_HOLD` | 129.00 |
| `TKT-1003` | `CLOSED` | 42.50 |

An unknown id returns the `notFound` view (exact, case-sensitive match).

> **NOTE — amounts differ between the two surfaces.** The ids and statuses match, but the lab
> fixture carries different amounts for `TKT-1002` (129.00 vs 120.00 in-process) and `TKT-1003`
> (42.50 vs 15.50). Both are fixed fixtures pinned by their own tests; this file records each
> surface as-is. Aligning them is a code change outside S16-01's scope — tracked as a follow-up
> observation, not silently "fixed" here.

## What a demo run can assert

Deterministic assertions (safe in any demo/E2E run):

- `calculator` with `2 + 3 * 4` → `14`; with `1 / 3` → the scale-34 HALF_UP quotient; with a
  blank expression → `empty-expression`.
- `report` with no facts → `# Report` / `No facts to report.` (Markdown) or
  `{"truncated":false,"factCount":0,"facts":[]}` (JSON).
- `ticket` with an unknown id → `NOT_FOUND`; MCP `ticket_lookup` with `TKT-1002` → `ON_HOLD`,
  129.00 USD.

Flap-sensitive (assert the outcome class, not the specific branch):

- `ticket` with a known id → the ticket record on a successful attempt, or terminal
  `TRANSIENT_FAILURE` after the bounded attempts — both are correct demo behavior.