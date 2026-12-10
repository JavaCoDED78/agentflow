#!/usr/bin/env python3
"""Deterministic, stdlib-only generator for the AgentFlow demo dataset PDFs.

Plan task S16-01 (safe demo dataset): this script writes three synthetic
PDF documents into the directory given as the first CLI argument (default:
the script's own directory). Existing files are overwritten.

Determinism is a verification gate: the generator uses no timestamps, no
random identifiers and no clock access, so repeated runs over the same
content produce byte-identical files.

The PDFs are hand-built PDF 1.4 files:
  - header ``%PDF-1.4`` followed by a binary comment line,
  - a Catalog object, a Pages object and one Type1 /Helvetica font object
    (``/BaseFont /Helvetica /Encoding /WinAnsiEncoding``),
  - one Page object plus one Contents stream object per page,
  - an Info dictionary with fixed strings (Title, Author, Creator,
    Producer) and no date fields,
  - an xref table with correct byte offsets and a trailer carrying
    ``/Size /Root /Info`` plus ``startxref``.

Text layout (fixed by the demo spec): US Letter MediaBox ``[0 0 612 792]``,
text ``/F1 10 Tf`` at ``x=50``, first baseline ``y=742``, every content
line (blank lines included) consumes one 14pt step, and each drawn line is
positioned with an absolute ``1 0 0 1 x y Tm (escaped line) Tj``.

Usage:
    python3 generate-demo-pdfs.py [output_dir]
"""

import hashlib
import os
import sys

# --- Fixed page geometry and typography (demo spec). ----------------------
PAGE_WIDTH = 612
PAGE_HEIGHT = 792
FONT_SIZE = 10
TEXT_X = 50
FIRST_BASELINE_Y = 742
LINE_HEIGHT = 14

AUTHOR = "AgentFlow demo dataset generator"
TOOL_NAME = "generate-demo-pdfs.py"

# --- Content model: each document is a list of pages; each page is a list
# --- of lines; '' marks a blank line. Verbatim demo content for S16-01. ---

Q1_2026_FINANCIAL_SUMMARY_PAGES = [
    [
        "Example Analytics Inc.",
        "Q1 2026 FINANCIAL SUMMARY",
        "Synthetic demo data - no real persons, companies or figures.",
        "",
        "Reporting period: January 1 - March 31, 2026",
        "All figures in USD thousands unless stated otherwise.",
        "",
        "REVENUE BY SEGMENT",
        "Platform subscriptions: 3,400",
        "Professional services: 800",
        "Total revenue: 4,200",
        "",
        "This document is part of the AgentFlow demo dataset (task S16-01).",
        "Example Analytics Inc. is a fictitious company.",
    ],
    [
        "Q1 2026 FINANCIAL SUMMARY - COSTS AND PROFITABILITY",
        "",
        "OPERATING COSTS",
        "Cloud infrastructure: 980",
        "Personnel: 1,650",
        "Marketing and sales: 320",
        "General and administrative: 150",
        "Total operating costs: 3,100",
        "",
        "PROFITABILITY",
        "Total revenue: 4,200",
        "Operating profit: 1,100",
        "Operating margin: 26.2%",
        "",
        "RESEARCH AND DEVELOPMENT",
        "R&D spend: 850",
        "",
        "HEADCOUNT",
        "Employees at quarter end: 48",
        "",
        "NOTE",
        "All figures are synthetic and created for the AgentFlow demo dataset.",
    ],
]

Q2_2026_FINANCIAL_SUMMARY_PAGES = [
    [
        "Example Analytics Inc.",
        "Q2 2026 FINANCIAL SUMMARY",
        "Synthetic demo data - no real persons, companies or figures.",
        "",
        "Reporting period: April 1 - June 30, 2026",
        "All figures in USD thousands unless stated otherwise.",
        "",
        "REVENUE BY SEGMENT",
        "Platform subscriptions: 3,900",
        "Professional services: 750",
        "Total revenue: 4,650",
        "",
        "QUARTER OVER QUARTER",
        "Q1 2026 total revenue: 4,200",
        "Q2 2026 total revenue: 4,650",
        "Growth: 10.7%",
        "",
        "This document is part of the AgentFlow demo dataset (task S16-01).",
        "Example Analytics Inc. is a fictitious company.",
    ],
    [
        "Q2 2026 FINANCIAL SUMMARY - COSTS AND PROFITABILITY",
        "",
        "OPERATING COSTS",
        "Cloud infrastructure: 1,050",
        "Personnel: 1,780",
        "Marketing and sales: 330",
        "General and administrative: 140",
        "Total operating costs: 3,300",
        "",
        "PROFITABILITY",
        "Total revenue: 4,650",
        "Operating profit: 1,350",
        "Operating margin: 29.0%",
        "Margin change versus Q1 2026: +2.8 percentage points",
        "",
        "RESEARCH AND DEVELOPMENT",
        "R&D spend: 950",
        "",
        "HEADCOUNT",
        "Employees at quarter end: 52",
        "Employees at Q1 2026 quarter end: 48",
        "",
        "NOTE",
        "All figures are synthetic and created for the AgentFlow demo dataset.",
    ],
]

PLATFORM_ARCHITECTURE_OVERVIEW_PAGES = [
    [
        "Example Analytics Inc.",
        "PLATFORM ARCHITECTURE OVERVIEW",
        "Synthetic demo data - no real persons, companies or figures.",
        "",
        "Document version: 2026.2 (synthetic)",
        "Audience: internal engineering readers and the AgentFlow demo scenario.",
        "",
        "SERVICES",
        "analytics-api: REST API, authentication, catalogue and run status.",
        "workflow-worker: durable workflow execution, leases and retries.",
        "ingestion-worker: document extract, chunk, embed and index pipeline.",
        "",
        "DATA AND MESSAGING",
        "PostgreSQL: source of truth for workflow and catalogue state.",
        "Kafka: event transport between the API, workers and consumers.",
        "S3-compatible object storage: document originals and large artifacts.",
        "",
        "NOTE",
        "The platform described here is fictitious. It mirrors the AgentFlow",
        "demo scenario for demonstration purposes only.",
    ],
    [
        "PLATFORM ARCHITECTURE OVERVIEW - RELIABILITY TARGETS",
        "",
        "SERVICE LEVEL TARGETS (synthetic)",
        "API availability: 99.5% per month",
        "API p95 latency: below 300 ms",
        "Workflow completion p95: below 60 s",
        "",
        "INCIDENT RESPONSE",
        "Severity 1: acknowledge within 15 minutes, 24/7",
        "Severity 2: acknowledge within 4 business hours",
        "Severity 3: next business day",
        "",
        "BACKUP AND RECOVERY (synthetic targets)",
        "Database backups: daily full backup, WAL archived continuously",
        "Recovery point objective: 15 minutes",
        "Recovery time objective: 1 hour",
        "",
        "NOTE",
        "All targets are synthetic demo values, not real commitments.",
        "This document is part of the AgentFlow demo dataset (task S16-01).",
    ],
]

DOCUMENTS = [
    (
        "example-analytics-q1-2026-financial-summary.pdf",
        "Example Analytics Inc. Q1 2026 Financial Summary",
        Q1_2026_FINANCIAL_SUMMARY_PAGES,
    ),
    (
        "example-analytics-q2-2026-financial-summary.pdf",
        "Example Analytics Inc. Q2 2026 Financial Summary",
        Q2_2026_FINANCIAL_SUMMARY_PAGES,
    ),
    (
        "example-analytics-platform-architecture-overview.pdf",
        "Example Analytics Inc. Platform Architecture Overview",
        PLATFORM_ARCHITECTURE_OVERVIEW_PAGES,
    ),
]


def escape_pdf_string(text):
    """Escape the PDF literal-string special characters: ( ) and backslash."""
    escaped = []
    for char in text:
        if char in ("(", ")", "\\"):
            escaped.append("\\")
        escaped.append(char)
    return "".join(escaped)


def pdf_literal(value):
    """Render a value as a PDF literal string, e.g. (AgentFlow)."""
    return "(" + escape_pdf_string(value) + ")"


def build_content_stream(lines):
    """Build one page's content stream bytes.

    Every line (blank lines included) consumes one 14pt vertical step;
    non-blank lines are drawn with an absolute text matrix.
    """
    operators = ["BT", "/F1 {} Tf".format(FONT_SIZE)]
    y = FIRST_BASELINE_Y
    for line in lines:
        if line:
            operators.append(
                "1 0 0 1 {} {} Tm ({}) Tj".format(
                    TEXT_X, y, escape_pdf_string(line)
                )
            )
        y -= LINE_HEIGHT
    operators.append("ET")
    return "\n".join(operators).encode("latin-1")


def build_pdf(title, pages):
    """Assemble a deterministic PDF 1.4 file as bytes."""
    page_count = len(pages)
    catalog_num = 1
    pages_num = 2
    font_num = 3
    first_page_num = 4
    info_num = first_page_num + 2 * page_count
    object_count = info_num  # objects 0 .. info_num inclusive

    page_nums = [first_page_num + 2 * index for index in range(page_count)]

    bodies = {}
    bodies[catalog_num] = "<< /Type /Catalog /Pages {} 0 R >>".format(
        pages_num
    ).encode("latin-1")
    kids = " ".join("{} 0 R".format(num) for num in page_nums)
    bodies[pages_num] = "<< /Type /Pages /Kids [{}] /Count {} >>".format(
        kids, page_count
    ).encode("latin-1")
    bodies[font_num] = (
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica "
        "/Encoding /WinAnsiEncoding >>"
    ).encode("latin-1")
    for index, lines in enumerate(pages):
        page_num = page_nums[index]
        content_num = page_num + 1
        bodies[page_num] = (
            "<< /Type /Page /Parent {} 0 R /MediaBox [0 0 {} {}] "
            "/Resources << /Font << /F1 {} 0 R >> >> /Contents {} 0 R >>"
        ).format(
            pages_num, PAGE_WIDTH, PAGE_HEIGHT, font_num, content_num
        ).encode("latin-1")
        stream = build_content_stream(lines)
        bodies[content_num] = (
            b"<< /Length " + str(len(stream)).encode("ascii") + b" >>\nstream\n"
            + stream
            + b"\nendstream"
        )
    bodies[info_num] = (
        "<< /Title {} /Author {} /Creator {} /Producer {} >>"
    ).format(
        pdf_literal(title),
        pdf_literal(AUTHOR),
        pdf_literal(TOOL_NAME),
        pdf_literal(TOOL_NAME),
    ).encode("latin-1")

    out = bytearray()
    out += b"%PDF-1.4\n"
    out += b"%\xe2\xe3\xcf\xd3\n"  # binary comment marker line
    offsets = {}
    for num in sorted(bodies):
        offsets[num] = len(out)
        out += "{} 0 obj\n".format(num).encode("ascii")
        out += bodies[num]
        out += b"\nendobj\n"

    xref_offset = len(out)
    out += "xref\n0 {}\n".format(object_count + 1).encode("ascii")
    out += b"0000000000 65535 f \n"
    for num in range(1, object_count + 1):
        out += "{:010d} 00000 n \n".format(offsets[num]).encode("ascii")
    out += (
        "trailer\n<< /Size {} /Root {} 0 R /Info {} 0 R >>\n"
        "startxref\n{}\n%%EOF\n"
    ).format(object_count + 1, catalog_num, info_num, xref_offset).encode("ascii")
    return bytes(out)


def main(argv):
    if len(argv) > 1:
        output_dir = argv[1]
    else:
        output_dir = os.path.dirname(os.path.abspath(__file__))
    os.makedirs(output_dir, exist_ok=True)
    for filename, title, pages in DOCUMENTS:
        pdf_bytes = build_pdf(title, pages)
        path = os.path.join(output_dir, filename)
        with open(path, "wb") as handle:
            handle.write(pdf_bytes)
        digest = hashlib.sha256(pdf_bytes).hexdigest()
        print("sha256 {} {} ({} bytes)".format(digest, path, len(pdf_bytes)))


if __name__ == "__main__":
    main(sys.argv)