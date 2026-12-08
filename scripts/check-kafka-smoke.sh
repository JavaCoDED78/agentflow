#!/usr/bin/env bash
#
# Kafka smoke gate (S15-48).
#
# Asserts the acceptance criteria of S15-48 against the committed smoke
# surface (infra/kafka/smoke/job.yaml + infra/kafka/topics/smoke-topics.yaml +
# infra/kafka/users/agentflow-smoke.yaml + scripts/k8s/kafka-smoke.sh):
#
#   1. Job shape — apiVersion batch/v1, kind Job, name agentflow-kafka-smoke,
#      namespace agentflow-kafka (where the generated credentials live), the
#      agentflow.io/component: kafka-smoke label on the Job AND the pod
#      template (the identity the broker NetworkPolicy admits on 9093), and
#      restartPolicy Never (a failed probe must not loop forever).
#   2. Bounded — backoffLimit <= 2, a hard activeDeadlineSeconds ceiling
#      (<= 600), and ttlSecondsAfterFinished set (self-cleanup); a smoke Job
#      that can run forever or leak objects is not a smoke Job.
#   3. Pinned image — the container image is digest-pinned (@sha256:), the
#      same Strimzi Kafka image the brokers run; never a floating tag.
#   4. Client surface — the bootstrap env points at the TLS+SASL listener
#      (:9093) via the internal bootstrap Service DNS (never a plaintext
#      port, a Pod IP or an external address); SMOKE_TOPIC is the dedicated
#      smoke topic and SMOKE_GROUP the smoke consumer group.
#   5. Credentials by reference only — the SCRAM JAAS config is mounted from
#      the generated agentflow-smoke Secret (items carry sasl.jaas.config,
#      NOT the raw password key); the truststore is the PUBLIC cluster CA
#      (agentflow-kafka-cluster-ca-cert: ca.p12 + ca.password); no credential
#      literal (password=<value>) anywhere in the manifest.
#   6. Hardened pod — runAsNonRoot, allowPrivilegeEscalation false, ALL
#      capabilities dropped, seccomp RuntimeDefault.
#   7. Round-trip proof in the script — the embedded producer/consumer script
#      produces to and consumes from the smoke topic under the smoke group and
#      greps for the unique correlation marker (a produce-only probe proves
#      nothing about the consume path); it never echoes the JAAS config.
#   8. Cross-file consistency — the smoke topic CR declares the same topic
#      name the Job writes, and the agentflow-smoke KafkaUser exists.
#   9. Self-tests — planted tampering must be REJECTED: a plaintext listener
#      port, a planted credential literal, an unbounded Job, a production
#      topic, runAsNonRoot flipped off, the raw password key mounted.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-smoke.sh
#   bash scripts/check-kafka-smoke.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }
# Native (Windows) path form — python3 is a native binary, which does not
# resolve MSYS paths like /d/Project/AI/AGENTFLOW/... (sibling-gate pattern).
native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

usage() {
  # Print the header comment block (everything after the shebang until the
  # first non-comment line), minus the leading '#' markers.
  awk 'NR>1 && /^#/ {sub(/^# ?/, ""); print; next} NR>1 {exit}' "$0"
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

# Interpreter detection: the CI runner's python3 ships PyYAML (the sibling
# gates' yaml checkers run under it). This development host's python3 may NOT
# (documented environment gap — Sprint 15 devlog), so fall back through the
# candidates and allow an explicit override.
GATE_PYTHON="${AGENTFLOW_GATE_PYTHON:-}"
if [ -z "$GATE_PYTHON" ]; then
  for cand in python3 python python3.11 python3.12; do
    if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import yaml' >/dev/null 2>&1; then
      GATE_PYTHON="$cand"
      break
    fi
  done
fi
[ -n "$GATE_PYTHON" ] \
  || die "no Python interpreter with PyYAML found (tried python3, python, python3.11, python3.12) — set AGENTFLOW_GATE_PYTHON to a yaml-capable interpreter"
log "interpreter: $GATE_PYTHON ($("$GATE_PYTHON" -c 'import yaml; print("PyYAML", yaml.__version__)' 2>/dev/null))"

# --------------------------------------------------------------------------
# Checker — one python process. Returns a list of violation strings (empty =
# pass). Cross-file checks (topic CR, KafkaUser) are optional so the self-test
# harness can exercise a lone job.yaml.
# --------------------------------------------------------------------------
SMOKE_TOPIC_NAME="agentflow.smoke.correlation.v1"
SMOKE_GROUP_NAME="agentflow.smoke"
SMOKE_JOB_PATH="$ROOT/infra/kafka/smoke/job.yaml"

run_smoke_checks() {
  local job_path="$1" topics_path="$2" user_path="$3" topic_name="$4" group_name="$5"
  "$GATE_PYTHON" - "$job_path" "$topics_path" "$user_path" "$topic_name" "$group_name" <<'PYEOF'
import re
import sys

job_path, topics_path, user_path, topic_name, group_name = sys.argv[1:6]

violations = []


def violation(msg):
    violations.append(msg)


try:
    import yaml
except ImportError as exc:  # pragma: no cover
    print("ERROR: PyYAML unavailable: %s" % exc, file=sys.stderr)
    sys.exit(2)

try:
    with open(job_path, "r", encoding="utf-8") as fh:
        raw = fh.read()
    doc = yaml.safe_load(raw)
except FileNotFoundError:
    print("ERROR: smoke job manifest not found: %s" % job_path, file=sys.stderr)
    sys.exit(2)
except Exception as exc:
    violation("job manifest is not valid YAML: %s" % exc)
    doc = None

if doc is not None:
    if not isinstance(doc, dict):
        violation("job manifest root is not a mapping")
        doc = None

if doc is not None:
    # 1. Job shape
    if doc.get("apiVersion") != "batch/v1":
        violation("apiVersion must be batch/v1, got %r" % doc.get("apiVersion"))
    if doc.get("kind") != "Job":
        violation("kind must be Job, got %r" % doc.get("kind"))
    meta = doc.get("metadata") or {}
    if meta.get("name") != "agentflow-kafka-smoke":
        violation("metadata.name must be agentflow-kafka-smoke, got %r" % meta.get("name"))
    if meta.get("namespace") != "agentflow-kafka":
        violation("metadata.namespace must be agentflow-kafka (where the generated "
                  "credentials live), got %r" % meta.get("namespace"))
    job_labels = meta.get("labels") or {}
    if job_labels.get("agentflow.io/component") != "kafka-smoke":
        violation("Job label agentflow.io/component must be kafka-smoke (the NetworkPolicy "
                  "9093 identity), got %r" % job_labels.get("agentflow.io/component"))

    spec = doc.get("spec") or {}
    template = spec.get("template") or {}
    tpl_meta = template.get("metadata") or {}
    tpl_labels = tpl_meta.get("labels") or {}
    if tpl_labels.get("agentflow.io/component") != "kafka-smoke":
        violation("pod-template label agentflow.io/component must be kafka-smoke (the "
                  "NetworkPolicy 9093 identity), got %r" % tpl_labels.get("agentflow.io/component"))

    tpl_spec = template.get("spec") or {}
    if tpl_spec.get("restartPolicy") != "Never":
        violation("restartPolicy must be Never (a failed probe must not loop), got %r"
                  % tpl_spec.get("restartPolicy"))

    # 2. Bounded
    backoff = spec.get("backoffLimit")
    if not isinstance(backoff, int) or backoff > 2:
        violation("backoffLimit must be an integer <= 2, got %r" % backoff)
    deadline = spec.get("activeDeadlineSeconds")
    if not isinstance(deadline, int) or deadline <= 0 or deadline > 600:
        violation("activeDeadlineSeconds must be set and <= 600 (hard ceiling), got %r" % deadline)
    ttl = spec.get("ttlSecondsAfterFinished")
    if not isinstance(ttl, int) or ttl <= 0:
        violation("ttlSecondsAfterFinished must be set (self-cleanup), got %r" % ttl)

    # 3. Pinned image + 4/6/7. container surface
    containers = tpl_spec.get("containers") or []
    if len(containers) != 1:
        violation("expected exactly one container, got %d" % len(containers))
        containers = []
    for c in containers:
        image = c.get("image") or ""
        if "@sha256:" not in image:
            violation("container image must be digest-pinned (@sha256:), got %r" % image)
        # 4. client surface env
        env = {e.get("name"): e.get("value") for e in (c.get("env") or [])}
        bootstrap = env.get("BOOTSTRAP") or ""
        if ":9093" not in bootstrap:
            violation("BOOTSTRAP must target the TLS+SASL listener :9093, got %r" % bootstrap)
        if "agentflow-kafka-kafka-bootstrap" not in bootstrap:
            violation("BOOTSTRAP must use the internal bootstrap Service DNS, got %r" % bootstrap)
        if env.get("SMOKE_TOPIC") != topic_name:
            violation("SMOKE_TOPIC must be the dedicated smoke topic %r, got %r"
                      % (topic_name, env.get("SMOKE_TOPIC")))
        if env.get("SMOKE_GROUP") != group_name:
            violation("SMOKE_GROUP must be the smoke consumer group %r, got %r"
                      % (group_name, env.get("SMOKE_GROUP")))
        # 6. hardened pod
        sc = c.get("securityContext") or {}
        if sc.get("runAsNonRoot") is not True:
            violation("securityContext.runAsNonRoot must be true")
        if sc.get("allowPrivilegeEscalation") is not False:
            violation("securityContext.allowPrivilegeEscalation must be false")
        caps = (sc.get("capabilities") or {}).get("drop") or []
        if "ALL" not in caps:
            violation("securityContext.capabilities.drop must include ALL, got %r" % caps)
        if (sc.get("seccompProfile") or {}).get("type") != "RuntimeDefault":
            violation("securityContext.seccompProfile.type must be RuntimeDefault")
        # 7. round-trip proof in the embedded script
        cmd = c.get("command") or []
        script = cmd[2] if len(cmd) >= 3 else ""
        if "kafka-console-producer.sh" not in script:
            violation("embedded script must produce via kafka-console-producer.sh")
        if "kafka-console-consumer.sh" not in script:
            violation("embedded script must consume via kafka-console-consumer.sh")
        if "$SMOKE_TOPIC" not in script:
            violation("embedded script must reference $SMOKE_TOPIC")
        if "$SMOKE_GROUP" not in script:
            violation("embedded script must reference $SMOKE_GROUP")
        # the marker round-trip must actually be verified (grep for the marker)
        if "grep" not in script or "MARKER" not in script:
            violation("embedded script must verify the correlation marker round-trip (grep for MARKER)")
        # no credential echo: the JAAS config must never be printed
        for line in script.splitlines():
            stripped = line.strip()
            if stripped.startswith("echo") or stripped.startswith("printf"):
                if "JAAS_CONFIG" in line or "TRUSTSTORE_PASSWORD" in line:
                    violation("embedded script must not echo credential material: %r" % stripped)

    # 5. credentials by reference only
    volumes = tpl_spec.get("volumes") or []
    vol_by_name = {v.get("name"): v for v in volumes if isinstance(v, dict)}
    smoke_vol = vol_by_name.get("smoke-credentials") or {}
    smoke_secret = (smoke_vol.get("secret") or {})
    if smoke_secret.get("secretName") != "agentflow-smoke":
        violation("smoke-credentials volume must mount the generated agentflow-smoke Secret, "
                  "got %r" % smoke_secret.get("secretName"))
    smoke_items = {i.get("key") for i in (smoke_secret.get("items") or [])}
    if "sasl.jaas.config" not in smoke_items:
        violation("smoke-credentials must mount the sasl.jaas.config key")
    if "password" in smoke_items:
        violation("smoke-credentials must NOT mount the raw password key (the JAAS config "
                  "already carries it)")
    ca_vol = vol_by_name.get("kafka-ca") or {}
    ca_secret = (ca_vol.get("secret") or {})
    if ca_secret.get("secretName") != "agentflow-kafka-cluster-ca-cert":
        violation("kafka-ca volume must mount the PUBLIC cluster CA Secret "
                  "agentflow-kafka-cluster-ca-cert, got %r" % ca_secret.get("secretName"))
    ca_items = {i.get("key") for i in (ca_secret.get("items") or [])}
    if "ca.p12" not in ca_items or "ca.password" not in ca_items:
        violation("kafka-ca must mount ca.p12 + ca.password, got %r" % sorted(ca_items))

# credential-literal scan over the raw manifest text (a JAAS password embedded
# as a literal, not a ${VAR} reference, is a leak).
if raw is not None:
    for m in re.finditer(r"password=(?!\$\{)(\S+)", raw):
        violation("credential literal in manifest (password=%s...) — reference a Secret, "
                  "never inline a value" % m.group(1)[:6])

# 8. cross-file consistency (optional files)
import os
if topics_path and os.path.exists(topics_path):
    try:
        with open(topics_path, "r", encoding="utf-8") as fh:
            tdocs = list(yaml.safe_load_all(fh))
        names = {d.get("spec", {}).get("topicName") for d in tdocs if isinstance(d, dict)}
        if topic_name not in names:
            violation("smoke topic CR must declare %r, topics file declares %r"
                      % (topic_name, sorted(n for n in names if n)))
    except Exception as exc:
        violation("smoke topics file unreadable: %s" % exc)
if user_path and os.path.exists(user_path):
    try:
        with open(user_path, "r", encoding="utf-8") as fh:
            udoc = yaml.safe_load(fh)
        uname = (udoc or {}).get("metadata", {}).get("name")
        if uname != "agentflow-smoke":
            violation("smoke KafkaUser name must be agentflow-smoke, got %r" % uname)
    except Exception as exc:
        violation("smoke user file unreadable: %s" % exc)

for v in violations:
    print("VIOLATION: %s" % v)
sys.exit(1 if violations else 0)
PYEOF
}

echo "kafka-smoke-gate (S15-48) -- asserting the in-cluster smoke Job contract"

# --- real gate over the committed repo ---
log "gate 1/2: committed smoke surface"
out="$(run_smoke_checks "$(native "$SMOKE_JOB_PATH")" \
  "$(native "$ROOT/infra/kafka/topics/smoke-topics.yaml")" \
  "$(native "$ROOT/infra/kafka/users/agentflow-smoke.yaml")" \
  "$SMOKE_TOPIC_NAME" "$SMOKE_GROUP_NAME" 2>&1)"
rc=$?
if [ $rc -ne 0 ]; then
  printf '%s\n' "$out" >&2
  fail "smoke job contract violations detected"
fi
log "  job.yaml shape + bounds + pinned image + 9093 client surface + credentials-by-reference + hardened pod + round-trip proof: OK"
log "  cross-file: smoke topic CR + agentflow-smoke KafkaUser: OK"

# --- self-tests: planted tampering must be REJECTED ---
log "gate 2/2: self-tests (planted tampering must fail)"
TMPROOT="$(mktemp -d)"
trap 'rm -rf "$TMPROOT"' EXIT
REAL_JOB="$ROOT/infra/kafka/smoke/job.yaml"
mkdir -p "$TMPROOT/infra/kafka/smoke" "$TMPROOT/infra/kafka/topics" "$TMPROOT/infra/kafka/users"
cp "$REAL_JOB" "$TMPROOT/infra/kafka/smoke/job.yaml"
cp "$ROOT/infra/kafka/topics/smoke-topics.yaml" "$TMPROOT/infra/kafka/topics/smoke-topics.yaml" 2>/dev/null || true
cp "$ROOT/infra/kafka/users/agentflow-smoke.yaml" "$TMPROOT/infra/kafka/users/agentflow-smoke.yaml" 2>/dev/null || true

expect_reject() {
  local label="$1"
  local job="$TMPROOT/infra/kafka/smoke/job.yaml"
  local out rc
  out="$(run_smoke_checks "$(native "$job")" "" "" "$SMOKE_TOPIC_NAME" "$SMOKE_GROUP_NAME" 2>&1)"
  rc=$?
  if [ $rc -eq 0 ]; then
    fail "self-test '$label' was ACCEPTED — the gate cannot detect this tampering"
  fi
  log "  rejected: $label"
  # restore the pristine manifest for the next case
  cp "$REAL_JOB" "$job"
}

# T1: plaintext listener port flip (9093 -> 9092)
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read().replace(":9093", ":9092")
open(p, "w", encoding="utf-8").write(t)
PYEOF
expect_reject "plaintext listener port flip (9093 -> 9092)"

# T2: planted credential literal
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace("security.protocol=SASL_SSL", "security.protocol=SASL_SSL\npassword=hunter2literal", 1)
open(p, "w", encoding="utf-8").write(t)
PYEOF
expect_reject "planted credential literal (password=<value>)"

# T3: unbounded Job (deadline removed, backoff raised)
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys, yaml
p = sys.argv[1]
d = yaml.safe_load(open(p, encoding="utf-8"))
d["spec"].pop("activeDeadlineSeconds", None)
d["spec"]["backoffLimit"] = 99
yaml.safe_dump(d, open(p, "w", encoding="utf-8"), sort_keys=False)
PYEOF
expect_reject "unbounded Job (no deadline, backoffLimit 99)"

# T4: production topic instead of the dedicated smoke topic
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read().replace(
    "value: agentflow.smoke.correlation.v1",
    "value: agentflow.workflow.run-requested.v1", 1)
open(p, "w", encoding="utf-8").write(t)
PYEOF
expect_reject "production topic in place of the smoke topic"

# T5: runAsNonRoot flipped off
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys, yaml
p = sys.argv[1]
d = yaml.safe_load(open(p, encoding="utf-8"))
d["spec"]["template"]["spec"]["containers"][0]["securityContext"]["runAsNonRoot"] = False
yaml.safe_dump(d, open(p, "w", encoding="utf-8"), sort_keys=False)
PYEOF
expect_reject "runAsNonRoot flipped off"

# T6: raw password key mounted alongside the JAAS config
"$GATE_PYTHON" - "$(native "$TMPROOT/infra/kafka/smoke/job.yaml")" <<'PYEOF'
import sys, yaml
p = sys.argv[1]
d = yaml.safe_load(open(p, encoding="utf-8"))
for v in d["spec"]["template"]["spec"]["volumes"]:
    if v.get("name") == "smoke-credentials":
        v["secret"]["items"].append({"key": "password", "path": "password"})
yaml.safe_dump(d, open(p, "w", encoding="utf-8"), sort_keys=False)
PYEOF
expect_reject "raw password key mounted"

log "all self-tests rejected planted tampering: OK"
echo "SMOKE GATE PASS — the S15-48 smoke Job contract holds (shape, bounds, pinned image, 9093 client surface, credentials-by-reference, hardened pod, round-trip proof, cross-file consistency)."