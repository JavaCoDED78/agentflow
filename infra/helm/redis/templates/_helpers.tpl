{{/* Expand the chart name. */}}
{{- define "agentflow-redis.name" -}}
{{- default .Chart.Name .Values.nameOverride -}}
{{- end -}}

{{/* Create a default fully qualified app name. */}}
{{- define "agentflow-redis.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "agentflow-redis.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{/* Chart appVersion. */}}
{{- define "agentflow-redis.appversion" -}}
{{- .Chart.AppVersion -}}
{{- end -}}

{{/* Common labels for the chart resources. */}}
{{- define "agentflow-redis.labels" -}}
helm.sh/chart: {{ include "agentflow-redis.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/name: {{ include "agentflow-redis.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Selector labels — the pod/Service identity (stable across chart changes). */}}
{{- define "agentflow-redis.selectorLabels" -}}
app.kubernetes.io/name: {{ include "agentflow-redis.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/* Pod labels: the selector identity plus chart identity, one line each. */}}
{{- define "agentflow-redis.podLabels" -}}
app.kubernetes.io/name: {{ include "agentflow-redis.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
helm.sh/chart: {{ include "agentflow-redis.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Redis Service name. */}}
{{- define "agentflow-redis.serviceName" -}}
{{- include "agentflow-redis.fullname" . -}}
{{- end -}}

{{/* Redis ServiceAccount name (S15-12) — one least-privilege SA for redis. */}}
{{- define "agentflow-redis.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- include "agentflow-redis.fullname" . -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/* NetworkPolicy name — <fullname-truncated>-network-policy (63-char safe). */}}
{{- define "agentflow-redis.networkPolicyName" -}}
{{- $suffix := "-network-policy" -}}
{{- $full := include "agentflow-redis.fullname" . -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}
