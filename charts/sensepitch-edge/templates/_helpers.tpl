{{/* Chart name, overridable for derived charts. */}}
{{- define "sensepitch-edge.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/* Fully qualified release name. */}}
{{- define "sensepitch-edge.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/* Chart label value. */}}
{{- define "sensepitch-edge.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Image reference. The tag defaults to the appVersion, which `helm package --app-version` sets to
the released version; the chart in the source tree has none and uses main, the moving tag of the
newest build of main.
*/}}
{{- define "sensepitch-edge.image" -}}
{{- printf "%s:%s" .Values.image.repository (.Values.image.tag | default .Chart.AppVersion | default "main") }}
{{- end }}

{{/* Common labels. */}}
{{- define "sensepitch-edge.labels" -}}
helm.sh/chart: {{ include "sensepitch-edge.chart" . }}
{{ include "sensepitch-edge.selectorLabels" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/* Labels used by selectors; changing these breaks existing Deployments. */}}
{{- define "sensepitch-edge.selectorLabels" -}}
app.kubernetes.io/name: {{ include "sensepitch-edge.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/* The HTTP listener and its host-port mapping must use the same pod port. */}}
{{- define "sensepitch-edge.nodeHttpPort" -}}
{{- $port := int (dig "listen" "httpPort" 17080 .Values.config) -}}
{{- if le $port 0 -}}
{{- fail "nodeIngress.enabled requires a positive config.listen.httpPort" -}}
{{- end -}}
{{- $port -}}
{{- end -}}
