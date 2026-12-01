#!/usr/bin/env bash
#
# Local kind cluster setup/teardown for the AgentFlow Kubernetes target
# (S15-04).
#
# Creates (or reuses) a single-node, digest-pinned kind cluster named
# `agentflow-local` and deletes it again, so the local Kubernetes environment
# is reproducible from the repository:
#
#   bash scripts/kind-cluster.sh up       # create the cluster (or reuse it)
#   bash scripts/kind-cluster.sh down     # delete the cluster (idempotent)
#   bash scripts/kind-cluster.sh status   # print cluster status
#   bash scripts/kind-cluster.sh --help
#
# `up` is idempotent: an already-existing cluster is left untouched and exits 0.
# `down` is idempotent: a missing cluster exits 0. The cluster carries no
# ingress and no data platform — that is a deliberate split (the data platform
# is the Compose `core` stack; the Helm charts in S15-05+ deploy the
# application), so the cluster is intentionally small and fast to create.
#
# The tool is kind (not k3d/minikube): it is the smallest local Kubernetes
# option that runs on the existing Docker with no driver plumbing, and the one
# the Sprint 15 plan names first. kind is not bundled with the repository —
# install it once into a directory on PATH (see README.md).
set -uo pipefail

# ---- Configuration -----------------------------------------------------------
CLUSTER_NAME="agentflow-local"
CONFIG="infra/kind/kind-config.yaml"
KIND="kind"

usage() {
  sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

fail() {
  echo "error: $*" >&2
  exit 1
}

cluster_exists() {
  "$KIND" get clusters 2>/dev/null | grep -qx "$CLUSTER_NAME"
}

require_tools() {
  for tool in docker kind kubectl; do
    command -v "$tool" >/dev/null 2>&1 || fail "required tool '$tool' not found on PATH — install it first (see README.md 'Local Kubernetes cluster')"
  done
  docker info >/dev/null 2>&1 || fail "Docker daemon is not reachable — start Docker Desktop (or the Docker daemon) and retry"
}

cmd_up() {
  require_tools
  [ -f "$CONFIG" ] || fail "kind config not found: $CONFIG (run this script from the repository root)"
  if cluster_exists; then
    echo "kind cluster '$CLUSTER_NAME' already exists — leaving it untouched."
    echo "Recreate it with: bash scripts/kind-cluster.sh down && bash scripts/kind-cluster.sh up"
    return 0
  fi
  echo "Creating kind cluster '$CLUSTER_NAME' from $CONFIG ..."
  "$KIND" create cluster --config "$CONFIG" || fail "kind cluster creation failed — inspect 'kind get clusters' / 'kubectl get nodes' and retry"
  echo "Waiting for the node to become Ready ..."
  kubectl wait --for=condition=Ready node --all --timeout=300s || fail "node did not become Ready within 300s — inspect 'kubectl get nodes' / 'kubectl describe node' and retry"
  echo "Cluster '$CLUSTER_NAME' is ready."
  kubectl get nodes
}

cmd_down() {
  require_tools
  if ! cluster_exists; then
    echo "kind cluster '$CLUSTER_NAME' does not exist — nothing to do."
    return 0
  fi
  echo "Deleting kind cluster '$CLUSTER_NAME' ..."
  "$KIND" delete cluster --name "$CLUSTER_NAME" || fail "kind cluster deletion failed — inspect 'kind get clusters' and retry"
  echo "Cluster '$CLUSTER_NAME' deleted."
}

cmd_status() {
  require_tools
  echo "kind clusters:"
  "$KIND" get clusters 2>&1
  if cluster_exists; then
    echo
    echo "Nodes:"
    kubectl get nodes 2>&1 || echo "(kubectl could not reach the cluster)"
  else
    echo "Cluster '$CLUSTER_NAME' does not exist (run: bash scripts/kind-cluster.sh up)"
  fi
}

case "${1:-}" in
  up)     cmd_up ;;
  down)   cmd_down ;;
  status) cmd_status ;;
  -h|--help|help) usage ;;
  *)      usage ;;
esac
