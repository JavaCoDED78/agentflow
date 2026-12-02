{{/*
Expand the chart name.
*/}}
{{- define "agentflow.name" -}}
{{- default .Chart.Name .Values.nameOverride -}}
{{- end -}}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "agentflow.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "agentflow.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{/*
Common labels for the chart resources.
*/}}
{{- define "agentflow.labels" -}}
helm.sh/chart: {{ include "agentflow.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/name: {{ include "agentflow.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/*
Selector labels (stable identity across chart changes).
*/}}
{{- define "agentflow.selectorLabels" -}}
app.kubernetes.io/name: {{ include "agentflow.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/*
Pod labels: the selector identity plus chart identity, one line each, no duplicates.
*/}}
{{- define "agentflow.podLabels" -}}
app.kubernetes.io/name: {{ include "agentflow.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
helm.sh/chart: {{ include "agentflow.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/*
Per-role service account name: <fullname>-<role> (S15-12). One SA per role — the
migration Job carries the "migrations" role. The fullname is truncated to fit the
63-char ServiceAccount name limit while preserving the role suffix.
*/}}
{{- define "agentflow.roleServiceAccountName" -}}
{{- $root := .root -}}
{{- $role := .role -}}
{{- $suffix := printf "-%s" $role -}}
{{- $full := include "agentflow.fullname" $root -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}

{{/*
Per-role NetworkPolicy name: <fullname-truncated>-<role>-network-policy (S15-13).
The fullname is truncated to 63 chars with the role suffix preserved — the same
truncating contract as the per-role ServiceAccount name.
*/}}
{{- define "agentflow.networkPolicyName" -}}
{{- $root := .root -}}
{{- $role := .role -}}
{{- $suffix := printf "-%s-network-policy" $role -}}
{{- $full := include "agentflow.fullname" $root -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}
