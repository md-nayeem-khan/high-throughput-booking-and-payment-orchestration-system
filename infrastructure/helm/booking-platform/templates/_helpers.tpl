{{/* Labels of every resource. "name" is the component (api-gateway, kafka, ...). */}}
{{- define "bp.labels" -}}
{{ include "bp.selectorLabels" . }}
app.kubernetes.io/part-of: booking-platform
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
app.kubernetes.io/version: {{ include "bp.imageTag" .root | quote }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
booking-platform/environment: {{ .root.Values.global.environment }}
{{- end }}

{{/* Labels that select a component's pods. They never change, so selectors stay valid. */}}
{{- define "bp.selectorLabels" -}}
app.kubernetes.io/name: {{ .name }}
{{- end }}

{{- define "bp.imageTag" -}}
{{ default .Chart.AppVersion .Values.global.image.tag }}
{{- end }}

{{/* The image of a service: [registry/]prefix/name:tag */}}
{{- define "bp.serviceImage" -}}
{{- $g := .root.Values.global.image -}}
{{- $repo := printf "%s/%s" $g.repositoryPrefix .name -}}
{{- if $g.registry }}{{ $repo = printf "%s/%s" (trimSuffix "/" $g.registry) $repo }}{{ end -}}
{{ printf "%s:%s" $repo (include "bp.imageTag" .root) }}
{{- end }}

{{/* A service's settings: serviceDefaults merged under its own entry */}}
{{- define "bp.serviceValues" -}}
{{- $own := index .root.Values.services .name -}}
{{- toYaml (mergeOverwrite (deepCopy .root.Values.serviceDefaults) (deepCopy $own)) -}}
{{- end }}

{{- define "bp.secretName" -}}
{{- if .Values.secrets.create }}booking-platform{{ else }}{{ required "secrets.existingSecret is required when secrets.create is false" .Values.secrets.existingSecret }}{{ end -}}
{{- end }}

{{- define "bp.postgresHost" -}}
{{- if .Values.postgresql.enabled }}postgresql{{ else }}{{ required "externalPostgresql.host is required when postgresql.enabled is false" .Values.externalPostgresql.host }}{{ end -}}
{{- end }}

{{- define "bp.postgresPort" -}}
{{- if .Values.postgresql.enabled }}5432{{ else }}{{ .Values.externalPostgresql.port }}{{ end -}}
{{- end }}

{{- define "bp.jdbcUrl" -}}
{{- $root := .root -}}
{{- $url := printf "jdbc:postgresql://%s:%s/%s_db" (include "bp.postgresHost" $root) (include "bp.postgresPort" $root) .database -}}
{{- if and (not $root.Values.postgresql.enabled) $root.Values.externalPostgresql.parameters }}{{ $url = printf "%s?%s" $url $root.Values.externalPostgresql.parameters }}{{ end -}}
{{ $url }}
{{- end }}

{{/* The read replicas, host:port,... (DB_REPLICA_HOSTS); empty without */}}
{{- define "bp.replicaHosts" -}}
{{- if .Values.postgresql.enabled -}}
{{- $hosts := list -}}
{{- range $i := until (int .Values.postgresql.readReplicas) -}}
{{- $hosts = append $hosts (printf "postgresql-replica-%d.postgresql-replica:5432" $i) -}}
{{- end -}}
{{ join "," $hosts }}
{{- else -}}
{{ join "," .Values.externalPostgresql.replicaHosts }}
{{- end -}}
{{- end }}

{{- define "bp.kafkaBootstrap" -}}
{{- if .Values.kafka.enabled -}}
{{- $hosts := list -}}
{{- range $i := until (int .Values.kafka.replicas) -}}
{{- $hosts = append $hosts (printf "kafka-%d.kafka-headless.%s.svc.cluster.local:9092" $i $.Release.Namespace) -}}
{{- end -}}
{{ join "," $hosts }}
{{- else -}}
{{ required "externalKafka.bootstrapServers is required when kafka.enabled is false" .Values.externalKafka.bootstrapServers }}
{{- end -}}
{{- end }}

{{- define "bp.schemaRegistryUrl" -}}
{{- if .Values.schemaRegistry.enabled }}http://schema-registry:8081{{ else }}{{ required "externalSchemaRegistry.url is required when schemaRegistry.enabled is false" .Values.externalSchemaRegistry.url }}{{ end -}}
{{- end }}

{{- define "bp.redisHost" -}}
{{- if .Values.redis.enabled }}redis{{ else }}{{ required "externalRedis.host is required when redis.enabled is false" .Values.externalRedis.host }}{{ end -}}
{{- end }}

{{- define "bp.redisPort" -}}
{{- if .Values.redis.enabled }}6379{{ else }}{{ .Values.externalRedis.port }}{{ end -}}
{{- end }}

{{/* Spring profiles of the services */}}
{{- define "bp.springProfiles" -}}
{{- $profiles := list -}}
{{- if .Values.config.springProfiles }}{{ $profiles = append $profiles .Values.config.springProfiles }}{{ end -}}
{{- if .Values.auth.devToken.enabled }}{{ $profiles = append $profiles "dev-token" }}{{ end -}}
{{ join "," $profiles }}
{{- end }}

{{/* Pod security of the services: distroless "nonroot" user, nothing writable but /tmp */}}
{{- define "bp.podSecurityContext" -}}
runAsNonRoot: true
runAsUser: 65532
runAsGroup: 65532
fsGroup: 65532
seccompProfile:
  type: RuntimeDefault
{{- end }}

{{- define "bp.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: ["ALL"]
{{- end }}

{{/* A secret value, base64: the given one, else the one in the cluster, else (generate) a new one */}}
{{- define "bp.secretValue" -}}
{{- if .given }}{{ .given | b64enc }}{{ else if hasKey .existing .key }}{{ index .existing .key }}{{ else if .generate }}{{ randAlphaNum 32 | b64enc }}{{ end -}}
{{- end }}
