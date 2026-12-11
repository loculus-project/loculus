{{/* Per organism, what the backend's query engine needs: the same database config, lineage definitions
     and hierarchical filters as the SILO importer gets */}}
{{- define "loculus.queryEngineConfig" }}
{{- $commonMetadata := (include "loculus.commonMetadata" . | fromYaml).fields }}
{{- range $_, $item := (include "loculus.enabledOrganisms" . | fromJson).organisms }}
{{- $organismContent := $item.contents }}
{{- $args := dict
  "schema" ($organismContent.schema | include "loculus.patchMetadataSchema" | fromYaml)
  "commonMetadata" $commonMetadata
  "referenceGenomes" $organismContent.referenceGenomes
}}
{{- $lineageDefinitions := dict }}
{{- range $system := $organismContent | include "loculus.lineageSystemForOrganism" | fromYamlArray }}
  {{- $_ := set $lineageDefinitions $system (index $.Values.lineageSystemDefinitions $system) }}
{{- end }}
{{ $item.key }}:
  databaseConfig: {{ include "loculus.siloDatabaseConfig" $args | fromYaml | toJson }}
  lineageDefinitions: {{ $lineageDefinitions | toJson }}
  hierarchicalFilters: {{ $organismContent | include "loculus.hierarchicalFiltersForOrganism" | fromYaml | default dict | toJson }}
{{- end }}
{{- end }}
