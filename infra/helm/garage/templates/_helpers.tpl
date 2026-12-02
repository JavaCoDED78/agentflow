{{- /* Expand the chart name. */}}
{{- define "agentflow-garage.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end }}

{{- /* Fully qualified application name (release + chart name). */}}
{{- define "agentflow-garage.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else }}
{{- printf "%s-%s" .Release.Name (include "agentflow-garage.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end }}
{{- end }}

{{- /* Common labels applied to every resource. */}}
{{- define "agentflow-garage.labels" -}}
app.kubernetes.io/name: {{ include "agentflow-garage.name" . | quote }}
app.kubernetes.io/instance: {{ .Release.Name | quote }}
app.kubernetes.io/part-of: agentflow
app.kubernetes.io/component: garage
app.kubernetes.io/managed-by: {{ .Release.Service | quote }}
{{- end }}

{{- /* Selector labels — the stable set used by the StatefulSet, Service and NetworkPolicy. */}}
{{- define "agentflow-garage.selectorLabels" -}}
app.kubernetes.io/name: {{ include "agentflow-garage.name" . | quote }}
app.kubernetes.io/instance: {{ .Release.Name | quote }}
{{- end }}

{{- /* Service name (fullname) — the name other charts reference. */}}
{{- define "agentflow-garage.serviceName" -}}
{{- include "agentflow-garage.fullname" . -}}
{{- end }}

{{- /* StatefulSet name (fullname) — the PVC names derive from it (<meta>-<sts>-0). */}}
{{- define "agentflow-garage.statefulSetName" -}}
{{- include "agentflow-garage.fullname" . -}}
{{- end }}

{{- /* ServiceAccount name. */}}
{{- define "agentflow-garage.serviceAccountName" -}}
{{- if .Values.serviceAccount.name }}
{{- .Values.serviceAccount.name -}}
{{- else }}
{{- include "agentflow-garage.fullname" . -}}
{{- end -}}
{{- end }}

{{- /* ConfigMap name — carries the non-secret garage.toml. */}}
{{- define "agentflow-garage.configMapName" -}}
{{- include "agentflow-garage.fullname" . -}}
{{- end }}

{{- /* NetworkPolicy name. */}}
{{- define "agentflow-garage.networkPolicyName" -}}
{{- include "agentflow-garage.fullname" . -}}
{{- end }}

{{- /* VolumeClaim names — stable, referenced by the StatefulSet. */}}
{{- define "agentflow-garage.metaVolumeName" -}}
meta
{{- end }}
{{- define "agentflow-garage.dataVolumeName" -}}
data
{{- end }}

{{- /* Image reference — digest pin wins over tag (tag kept for human readability). */}}
{{- define "agentflow-garage.image" -}}
{{- $img := printf "%s:%s" .Values.image.repository .Values.image.tag -}}
{{- if .Values.image.digest -}}
{{- printf "%s@%s" .Values.image.repository .Values.image.digest -}}
{{- else -}}
{{- $img -}}
{{- end -}}
{{- end }}

{{- /* Container securityContext — verbatim from values. */}}
{{- /* Container securityContext — verbatim from values. */}}
{{- define "agentflow-garage.containerSecurityContext" -}}
{{- toYaml .Values.containers.securityContext }}
{{- end }}

{{- /* Pod securityContext — verbatim from values. */}}
{{- define "agentflow-garage.podSecurityContext" -}}
{{- toYaml .Values.containers.podSecurityContext }}
{{- end }}
