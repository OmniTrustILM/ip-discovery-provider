{{/*
What is fixed for this connector and not a choice of the user. The README of chart-lib describes the settings:
https://github.com/OmniTrustILM/helm-common#settings
*/}}
{{- define "network-discovery-provider.settings" -}}
{{- /* the default is the chart name, which is an alias with capital letters in the platform chart */}}
containerName: network-discovery-provider
names:
  deployment: network-discovery-provider-deployment
  service: network-discovery-provider-service
  secret: network-discovery-provider-secret
env:
  - name: PORT
    value: {{ .Values.service.port | quote }}
  - name: LOGGING_LEVEL_COM_OTILM
    value: {{ .Values.logging.level | quote }}
  - name: JAVA_OPTS
    value: {{ .Values.javaOpts | quote }}
  {{- with .Values.discovery.probe.connectTimeoutMs }}
  - name: DISCOVERY_PROBE_CONNECT_TIMEOUT_MS
    value: {{ . | quote }}
  {{- end }}
{{- /* values.yaml has the keys of the older charts, so a key that is missing was set to null by the user */}}
legacyValues: true
{{- /* also in values.yaml, whose new defaults an upgrade with --reuse-values does not read */}}
strategy: {type: Recreate}
proxy: true
database:
  env: jdbc
{{- end -}}
