{{/* Expand the chart name. */}}
{{- define "agentflow-keycloak.name" -}}
{{- default .Chart.Name .Values.nameOverride -}}
{{- end -}}

{{/* Create a default fully qualified app name. */}}
{{- define "agentflow-keycloak.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "agentflow-keycloak.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{/* Chart appVersion. */}}
{{- define "agentflow-keycloak.appversion" -}}
{{- .Chart.AppVersion -}}
{{- end -}}

{{/* Common labels for the chart resources. */}}
{{- define "agentflow-keycloak.labels" -}}
helm.sh/chart: {{ include "agentflow-keycloak.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/name: {{ include "agentflow-keycloak.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Selector labels — the pod/Service identity (stable across chart changes). */}}
{{- define "agentflow-keycloak.selectorLabels" -}}
app.kubernetes.io/name: {{ include "agentflow-keycloak.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/* Pod labels: the selector identity plus chart identity, one line each. */}}
{{- define "agentflow-keycloak.podLabels" -}}
app.kubernetes.io/name: {{ include "agentflow-keycloak.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
helm.sh/chart: {{ include "agentflow-keycloak.name" . }}-{{ .Chart.Version }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Keycloak Service name. */}}
{{- define "agentflow-keycloak.serviceName" -}}
{{- include "agentflow-keycloak.fullname" . -}}
{{- end -}}

{{/* Keycloak ServiceAccount name — one least-privilege SA. */}}
{{- define "agentflow-keycloak.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- include "agentflow-keycloak.fullname" . -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/* Keycloak realm ConfigMap name — <fullname>-realm (63-char safe). */}}
{{- define "agentflow-keycloak.realmConfigMapName" -}}
{{- $suffix := "-realm" -}}
{{- $full := include "agentflow-keycloak.fullname" . -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}

{{/* Keycloak NetworkPolicy name — <fullname-truncated>-network-policy (63-char safe). */}}
{{- define "agentflow-keycloak.networkPolicyName" -}}
{{- $suffix := "-network-policy" -}}
{{- $full := include "agentflow-keycloak.fullname" . -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}

{{/* Keycloak Ingress name — <fullname-truncated>-ingress (63-char safe). */}}
{{- define "agentflow-keycloak.ingressName" -}}
{{- $suffix := "-ingress" -}}
{{- $full := include "agentflow-keycloak.fullname" . -}}
{{- $maxFull := int (sub 63 (len $suffix)) -}}
{{- printf "%s%s" ($full | trunc $maxFull | trimSuffix "-") $suffix -}}
{{- end -}}
