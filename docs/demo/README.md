# Demo dataset (S16-01)

> Owner: `docs/demo/` (this dataset). Plan task S16-01 — safe demo dataset: sample PDFs with
> expected results, tool fixtures and demo accounts; license/redistribution and the absence of
> PII/secrets verified. Acceptance: the demonstration requires no user-supplied or confidential
> documents. Detailed record: [sprint-16 devlog](../devlog/sprint-16-e2e-documentation-release-candidate.md#s16-01--safe-demo-dataset-three-synthetic-pdfs-with-a-deterministic-generator-expected-results-pinned-tool-fixtures-and-the-demo-account-map-p0).

A self-contained synthetic dataset for demos, manual walkthroughs and the Sprint-16 E2E runs
(S16-02 happy path, S16-03 approval, S16-05 tenant isolation). Everything under `docs/demo/` was
generated from text that lives in this repository — no third-party content, no downloaded
documents, no embedded fonts, no PII, no secrets.

## Contents

| Path | What it is |
|---|---|
| [`documents/`](documents/) | The three synthetic sample PDFs + `generate-demo-pdfs.py`, the deterministic stdlib-only generator |
| [`expected-results.md`](expected-results.md) | Demo questions → expected answers + the evidence page per answer; the internal figure-consistency recomputation |
| [`tool-fixtures.md`](tool-fixtures.md) | The exact assertable values of the registered tools (`calculator`, `report`, `ticket`) and the MCP-lab `ticket_lookup` |
| [`test-accounts.md`](test-accounts.md) | The demo account map over the existing local realm users — accounts owned by [`docs/security/test-users.md`](../security/test-users.md), not restated here |

## The documents (pinned)

| Shorthand | File | Pages | Bytes | SHA-256 |
|---|---|---|---|---|
| q1 | `example-analytics-q1-2026-financial-summary.pdf` | 2 | 2554 | `896830f5f69aa900faa3a3e3c5ba1c7999d24558d848e0d495c4a9e677d824b6` |
| q2 | `example-analytics-q2-2026-financial-summary.pdf` | 2 | 2874 | `c89750a35eb49d81f8dcaefa12b9d07b1c8e2b2b8d6f1a004e901e895123331d` |
| arch | `example-analytics-platform-architecture-overview.pdf` | 2 | 3208 | `4fbf04327109e34fdcd564c981e8228d5855b1d7281aa7194ad203cfd9b74bdb` |

"Example Analytics Inc." is a fictitious company — every page states it. The figures are synthetic
(USD thousands); the fact tables and the demo questions live in
[`expected-results.md`](expected-results.md).

## Provenance, license and redistribution

- **Synthetic by construction.** No real persons, companies, figures or events; every page carries
  the disclaimer. The customer names in the ticket fixtures are synthetic demo identities
  ([`tool-fixtures.md`](tool-fixtures.md)).
- **No third-party content.** The PDFs are hand-built by
  [`documents/generate-demo-pdfs.py`](documents/generate-demo-pdfs.py) (Python stdlib only) from
  text that lives in this repository; base-14 Helvetica, no embedded fonts, no external references,
  no URLs, no scripts, no date fields in the Info dictionary.
- **Redistribution.** The dataset ships as part of the AgentFlow repository under the repository's
  own terms; because it contains no third-party material there are no additional license or
  redistribution constraints.
- **No secrets.** Verified by scan: no credentials, tokens or personal data in any file under
  `docs/demo/`. The accounts doc references only the git-ignored local scaffolding and environment
  variables — never a literal secret.

## Regeneration and determinism

```bash
python3 documents/generate-demo-pdfs.py           # writes into documents/ (the default)
python3 documents/generate-demo-pdfs.py <dir>     # or into any output directory
```

The generator is deterministic by construction — no timestamps, no randomness, no clock access,
fixed Info strings — so repeated runs produce **byte-identical** files and the table above stays
valid. It prints `sha256 <digest> <path> (<bytes> bytes)` per file; compare against the table
after any regeneration. The committed PDFs were verified byte-identical across reruns (2026-12-10).

## Verification summary

- **Determinism:** generator rerun → identical sha256 for all three PDFs.
- **Text extraction:** every drawn line is extractable per page — checked with PDFBox
  `PDFTextStripper` (3.0.5, the ingestion pipeline's extractor family) and with `pdftotext`
  (xpdf 4.06). A PDF that loads but extracts empty would index into empty chunks, so per-page
  extraction of the full text is the gate, not the page count.
- **Figure consistency:** the sums, margins and growth rates in
  [`expected-results.md`](expected-results.md) are recomputed and cross-checked between the two
  quarterly documents.
- **Tool fixtures:** every value in [`tool-fixtures.md`](tool-fixtures.md) is read from the
  implementation and pinned by its unit tests; the fixture test run passed against unchanged code.
- **PII/secret scan:** clean over `docs/demo/` (markdown + the generator).

Full evidence: the [S16-01 devlog record](../devlog/sprint-16-e2e-documentation-release-candidate.md#s16-01--safe-demo-dataset-three-synthetic-pdfs-with-a-deterministic-generator-expected-results-pinned-tool-fixtures-and-the-demo-account-map-p0).

## Using the dataset

1. Bring up the local stack and create the realm users — [`test-accounts.md`](test-accounts.md).
2. Upload the PDFs from [`documents/`](documents/) as the demo operator, wait for `INDEXED`.
3. Ask the demo questions — expected answers and evidence pages in
   [`expected-results.md`](expected-results.md); tool assertions in
   [`tool-fixtures.md`](tool-fixtures.md).

## Related (separate owners, not duplicated)

- [`docs/evaluation/rag/corpus.md`](../evaluation/rag/corpus.md) — the authoritative RAG evaluation
  corpus (S10-20) with its own questions and reference chunks; the demo dataset is not the eval set.
- [`apps/agentflow-mcp-lab`](../../apps/agentflow-mcp-lab) — the isolated MCP demo server
  (S11-08, ADR-019); its `ticket_lookup` fixture is documented in
  [`tool-fixtures.md`](tool-fixtures.md).