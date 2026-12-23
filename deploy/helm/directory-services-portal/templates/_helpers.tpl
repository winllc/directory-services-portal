{{/* Names */}}
{{- define "dsp.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "dsp.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "dsp.apiName" -}}{{ include "dsp.fullname" . | trunc 59 | trimSuffix "-" }}-api{{- end -}}
{{- define "dsp.webName" -}}{{ include "dsp.fullname" . | trunc 59 | trimSuffix "-" }}-web{{- end -}}
{{- /* The API's metrics Service: "<api name>-metrics", cut so that a long release name still gives a valid (63 character) name. */ -}}
{{- define "dsp.metricsName" -}}{{ include "dsp.fullname" . | trunc 51 | trimSuffix "-" }}-api-metrics{{- end -}}

{{- define "dsp.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "dsp.labels" -}}
helm.sh/chart: {{ include "dsp.chart" . }}
app.kubernetes.io/name: {{ include "dsp.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: directory-services-portal
{{- end -}}

{{- define "dsp.selectorLabels" -}}
app.kubernetes.io/name: {{ include "dsp.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "dsp.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "dsp.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/*
Image reference. global.imageRegistry replaces the registry part of the repository (the first
path element when it looks like a host: contains "." or ":", or is "localhost").
Call with (dict "image" .Values.api.image "root" $).
*/}}
{{- define "dsp.image" -}}
{{- $repo := .image.repository -}}
{{- $registry := "" -}}
{{- with .root.Values.global -}}{{- $registry = .imageRegistry | default "" -}}{{- end -}}
{{- if $registry -}}
{{- $parts := splitList "/" $repo -}}
{{- $first := first $parts -}}
{{- if and (gt (len $parts) 1) (or (contains "." $first) (contains ":" $first) (eq $first "localhost")) -}}
{{- $repo = join "/" (rest $parts) -}}
{{- end -}}
{{- $repo = printf "%s/%s" (trimSuffix "/" $registry) $repo -}}
{{- end -}}
{{- printf "%s:%s" $repo (toString (.image.tag | default .root.Chart.AppVersion)) -}}
{{- end -}}

{{/* Pod security context; OpenShift lets the SCC assign the IDs. */}}
{{- define "dsp.podSecurityContext" -}}
{{- $ctx := deepCopy .ctx -}}
{{- if .root.Values.openshift.enabled -}}
{{- $ctx = omit $ctx "runAsUser" "runAsGroup" "fsGroup" -}}
{{- end -}}
{{- toYaml $ctx -}}
{{- end -}}

{{- define "dsp.containerSecurityContext" -}}
{{- $ctx := deepCopy .ctx -}}
{{- if .root.Values.openshift.enabled -}}
{{- $ctx = omit $ctx "runAsUser" "runAsGroup" -}}
{{- end -}}
{{- toYaml $ctx -}}
{{- end -}}

{{/*
The API's health probe target for a group (liveness or readiness): the management port with
metrics.enabled, else the main port's /livez and /readyz. Call with (dict "group" "readiness" "root" $).
*/}}
{{- define "dsp.apiProbe" -}}
{{- if eq .group "readiness" -}}
{{- /* Readiness asks the port that serves users: a pod whose request threads are all busy must
       leave the Service, and the management port (its own connector and threads) would not show it. */ -}}
path: /readyz
port: http
{{- else if .root.Values.metrics.enabled -}}
path: /actuator/health/{{ .group }}
port: metrics
{{- else -}}
path: /livez
port: http
{{- end -}}
{{- end -}}

{{/*
topologySpreadConstraints of a workload: its own value, else, with more than one replica, a soft
spread over nodes (ScheduleAnyway: never keeps a pod from starting). Call with a dict: "root",
"component" (api or web) and "values" (.Values.api or .Values.web).
*/}}
{{- define "dsp.spread" -}}
{{- if .values.topologySpreadConstraints -}}
{{- toYaml .values.topologySpreadConstraints -}}
{{- else if gt (int .values.replicaCount) 1 -}}
- maxSkew: 1
  topologyKey: kubernetes.io/hostname
  whenUnsatisfiable: ScheduleAnyway
  labelSelector:
    matchLabels:
      {{- include "dsp.selectorLabels" .root | nindent 6 }}
      app.kubernetes.io/component: {{ .component }}
{{- end -}}
{{- end -}}

{{/* "a,b" from a list or a string (server URLs). */}}
{{- define "dsp.joinComma" -}}
{{- if kindIs "slice" . -}}{{- join "," . -}}{{- else -}}{{- . | default "" -}}{{- end -}}
{{- end -}}

{{/*
Whether a directory of .Values.directories has a bind password (inline or existing Secret), and
the chart Secret key of an inline one. Call with the directory.
*/}}
{{- define "dsp.directorySecretSet" -}}
{{- with .bindPassword -}}{{- if or .value .existingSecret -}}true{{- end -}}{{- end -}}
{{- end -}}

{{- define "dsp.directoryInlineSecret" -}}
{{- with .bindPassword -}}{{- if and .value (not .existingSecret) -}}true{{- end -}}{{- end -}}
{{- end -}}

{{/* "a;b" from a list or a string. */}}
{{- define "dsp.joinSemi" -}}
{{- if kindIs "slice" . -}}{{- join ";" . -}}{{- else -}}{{- . | default "" -}}{{- end -}}
{{- end -}}

{{/* ENS_SESSION_IDLE_TIMEOUT: the deprecated server.sessionTtlMinutes (minutes) when set, else server.session.idleTimeout. */}}
{{- define "dsp.idleTimeout" -}}
{{- if .Values.server.sessionTtlMinutes -}}
{{- printf "%sm" (include "dsp.str" .Values.server.sessionTtlMinutes) -}}
{{- else -}}
{{- include "dsp.str" .Values.server.session.idleTimeout -}}
{{- end -}}
{{- end -}}

{{/* Whether browsers reach the portal over HTTPS (ENS_COOKIE_SECURE=auto). */}}
{{- define "dsp.cookieSecure" -}}
{{- $v := .Values.server.cookieSecure -}}
{{- if or (eq (toString $v) "auto") (eq (toString $v) "") -}}
{{- if or .Values.tls.enabled (and .Values.ingress.enabled .Values.ingress.tls) .Values.route.enabled -}}true{{- else -}}false{{- end -}}
{{- else -}}
{{- toString $v -}}
{{- end -}}
{{- end -}}

{{/*
A secret value: {value, existingSecret, existingSecretKey}. "dsp.secretSet" says whether one is
configured; "dsp.secretRef" renders the secretKeyRef (the chart's Secret under chartKey for an
inline value).
Call with (dict "v" .Values.ldap.bindPassword "chartKey" "ldap-bind-password" "root" $).
*/}}
{{- define "dsp.secretSet" -}}
{{- if or .v.value .v.existingSecret -}}true{{- end -}}
{{- end -}}

{{- define "dsp.secretRef" -}}
secretKeyRef:
{{- if .v.existingSecret }}
  name: {{ .v.existingSecret }}
  key: {{ required (printf "existingSecretKey is required with existingSecret %s" .v.existingSecret) .v.existingSecretKey }}
{{- else }}
  name: {{ include "dsp.fullname" .root }}
  key: {{ .chartKey }}
{{- end }}
{{- end -}}

{{/* Whether the chart creates its own Secret. */}}
{{- define "dsp.hasChartSecret" -}}
{{- $v := .Values -}}
{{- $directorySecret := false -}}
{{- range $v.directories -}}{{- if include "dsp.directoryInlineSecret" . -}}{{- $directorySecret = true -}}{{- end -}}{{- end -}}
{{- if or $directorySecret (and $v.ldap.bindPassword.value (not $v.ldap.bindPassword.existingSecret)) (and $v.audit.splunk.token.value (not $v.audit.splunk.token.existingSecret)) (and $v.integrations.governance.token.value (not $v.integrations.governance.token.existingSecret)) (and $v.ldap.truststore.password.value (not $v.ldap.truststore.password.existingSecret)) (and $v.database.password.value (not $v.database.password.existingSecret)) (and $v.sso.oidc.clientSecret.value (not $v.sso.oidc.clientSecret.existingSecret)) (include "dsp.secretsKeyValue" .) -}}true{{- end -}}
{{- end -}}

{{- define "dsp.licenseSecretName" -}}
{{- if .Values.license.existingSecret -}}{{ .Values.license.existingSecret }}{{- else -}}{{ include "dsp.fullname" . }}-license{{- end -}}
{{- end -}}

{{- define "dsp.tlsSecretName" -}}
{{- if .Values.tls.existingSecret -}}{{ .Values.tls.existingSecret }}{{- else -}}{{ include "dsp.fullname" . }}-tls{{- end -}}
{{- end -}}

{{/* The CA file the API checks client certificates against: "" when none. */}}
{{- define "dsp.x509CaConfigured" -}}
{{- if or .Values.x509.trustedCa.value .Values.x509.trustedCa.existingSecret .Values.tls.enabled -}}true{{- end -}}
{{- end -}}

{{- define "dsp.x509Header" -}}
{{- .Values.x509.header | default "X-SSL-Client-Cert" -}}
{{- end -}}

{{/* Edge termination: the ingress controller, not the web pod, verifies client certificates. */}}
{{- define "dsp.x509Edge" -}}
{{- if and .Values.x509.enabled (not .Values.tls.enabled) -}}true{{- end -}}
{{- end -}}

{{/*
The proxy secret, which the web pods send to the API with every request: the Secret and key
holding it. Mounted into both pods at /etc/dsp/x509-proxy/proxy-secret. The API honours
X-Forwarded-* (the client's address) and, with x509.enabled, the certificate header only from a
request that carries it.
*/}}
{{- define "dsp.x509ProxySecretName" -}}
{{- .Values.x509.proxySecret.existingSecret | default (printf "%s-x509-proxy" (include "dsp.fullname" .)) -}}
{{- end -}}

{{- define "dsp.x509ProxySecretKey" -}}
{{- if .Values.x509.proxySecret.existingSecret -}}
{{- required "x509.proxySecret.existingSecretKey is required with x509.proxySecret.existingSecret" .Values.x509.proxySecret.existingSecretKey -}}
{{- else -}}proxy-secret{{- end -}}
{{- end -}}

{{/*
What this render has generated, kept for the rest of the render. A helper that draws a random
value is run again at every include, so without this the Secret would get one value and each
checksum annotation would be computed over another: the annotations would not describe the
stored Secret, and the first upgrade would restart the pods for nothing.
*/}}
{{- define "dsp.generatedOnce" -}}
{{- if not (hasKey .Values "generatedOnce") -}}{{- $_ := set .Values "generatedOnce" dict -}}{{- end -}}
{{- end -}}

{{/*
The generated proxy secret (base64): the value already in the cluster, so that upgrades keep it,
else a new random one, the same wherever this render uses it. Without access to the cluster
(helm template) it is new on every render.
*/}}
{{- define "dsp.x509ProxySecretValue" -}}
{{- include "dsp.generatedOnce" . -}}
{{- if not (hasKey .Values.generatedOnce "proxySecret") -}}
{{- $existing := lookup "v1" "Secret" .Release.Namespace (printf "%s-x509-proxy" (include "dsp.fullname" .)) -}}
{{- $data := dict -}}
{{- if $existing -}}{{- $data = $existing.data | default dict -}}{{- end -}}
{{- if index $data "proxy-secret" -}}
{{- $_ := set .Values.generatedOnce "proxySecret" (index $data "proxy-secret") -}}
{{- else -}}
{{- $_ := set .Values.generatedOnce "proxySecret" (randAlphaNum 64 | b64enc) -}}
{{- end -}}
{{- end -}}
{{- index .Values.generatedOnce "proxySecret" -}}
{{- end -}}

{{/*
"true" when both pods get the proxy secret: always with x509.enabled or an existing Secret;
otherwise when this render can see the cluster, so that a generated secret is kept by the next
upgrade. Rendered without the cluster (helm template, Argo CD) a new one would be generated on
every render and restart the pods each time: there the secret needs x509.proxySecret.existingSecret.
*/}}
{{- define "dsp.proxySecretEnabled" -}}
{{- if or .Values.x509.enabled .Values.x509.proxySecret.existingSecret (include "dsp.clusterVisible" .) }}true{{ end }}
{{- end -}}

{{/*
"true" when this render can see the cluster (helm install or upgrade), so that lookup answers and
a value generated now is found and kept by the next upgrade. Empty under helm template,
--dry-run=client and tools that render that way (Argo CD), where lookup always answers nothing.
*/}}
{{- define "dsp.clusterVisible" -}}
{{- if hasKey (lookup "v1" "Secret" .Release.Namespace "") "items" }}true{{ end }}
{{- end -}}

{{/*
The secrets key (DSP_SECRETS_KEY) for the chart's Secret: given inline, kept from the last
release, or - on a new installation that can see the cluster, with generate - a new random
32-byte key (base64). Never generated on an upgrade, so a key never appears or changes under
stored secrets. Empty with existingSecret (that Secret holds it) or when there is none.
*/}}
{{- define "dsp.secretsKeyValue" -}}
{{- $k := .Values.integrations.webhooks.secretsKey -}}
{{- if $k.existingSecret -}}
{{- else if $k.value -}}
{{- $k.value -}}
{{- else if $k.generate -}}
{{- $existing := lookup "v1" "Secret" .Release.Namespace (include "dsp.fullname" .) -}}
{{- if and $existing $existing.data (hasKey $existing.data "secrets-key") -}}
{{- index $existing.data "secrets-key" | b64dec -}}
{{- else if and .Release.IsInstall (include "dsp.clusterVisible" .) -}}
{{- /* Generated once for the whole render (see dsp.generatedOnce). */ -}}
{{- include "dsp.generatedOnce" . -}}
{{- if not (hasKey .Values.generatedOnce "secretsKey") -}}{{- $_ := set .Values.generatedOnce "secretsKey" (randBytes 32) -}}{{- end -}}
{{- index .Values.generatedOnce "secretsKey" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/* Whether the API gets a secrets key (mounted at /etc/dsp/secrets/key). */}}
{{- define "dsp.secretsKeySet" -}}
{{- if or .Values.integrations.webhooks.secretsKey.existingSecret (include "dsp.secretsKeyValue" .) -}}true{{- end -}}
{{- end -}}

{{/*
A setting whose safer value is the default for new installations only: the value when set
(true/false); otherwise "true" on a new installation that can see the cluster, and on an upgrade
whatever the last release's ConfigMap had (nothing for a release from before the setting: the
API's default, as before). Call with (dict "root" $ "value" <value> "key" "<ENV NAME>").
*/}}
{{- define "dsp.newInstallDefault" -}}
{{- $set := .value -}}
{{- if not (and (kindIs "string" $set) (eq $set "")) -}}
{{- toString $set -}}
{{- else if include "dsp.clusterVisible" .root -}}
{{- if .root.Release.IsInstall -}}
true
{{- else -}}
{{- $existing := lookup "v1" "ConfigMap" .root.Release.Namespace (include "dsp.apiName" .root) -}}
{{- if and $existing $existing.data (hasKey $existing.data .key) -}}
{{- index $existing.data .key -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/* Validation of value combinations that would otherwise fail at runtime. */}}
{{- define "dsp.validate" -}}
{{- $ids := list -}}
{{- range $i, $d := .Values.directories -}}
{{- if not (regexMatch "^[a-z0-9][a-z0-9_-]{0,31}$" (toString $d.id)) -}}
{{- fail (printf "directories[%d].id must be 1-32 lower-case letters, digits, - or _ (got %q)" $i (toString $d.id)) -}}
{{- end -}}
{{- if has $d.id $ids -}}
{{- fail (printf "directories: the id %s is used more than once" $d.id) -}}
{{- end -}}
{{- $ids = append $ids $d.id -}}
{{- if not $d.urls -}}
{{- fail (printf "directories[%d] (%s): urls is required" $i $d.id) -}}
{{- end -}}
{{- end -}}
{{- if gt (int .Values.api.replicaCount) 1 -}}
{{- if not .Values.database.url -}}
{{- fail "api.replicaCount > 1 needs database.url (the shared PostgreSQL database for sessions, the sign-in lockout, configuration, the audit store and jobs)" -}}
{{- end -}}
{{- if and .Values.persistence.data.enabled (not (has "ReadWriteMany" .Values.persistence.data.accessModes)) -}}
{{- fail "api.replicaCount > 1 with persistence.data ReadWriteOnce: the data volume is only read by the first start with the database (to import it); once that has run, set persistence.data.enabled=false (or use ReadWriteMany)" -}}
{{- end -}}
{{- if and .Values.audit.file.enabled .Values.audit.file.persistence.enabled (not (has "ReadWriteMany" .Values.audit.file.persistence.accessModes)) -}}
{{- fail "api.replicaCount > 1 with audit.file.persistence ReadWriteOnce: use ReadWriteMany or no persistence for the audit file (the audit store itself is in the database)" -}}
{{- end -}}
{{- end -}}
{{- range $tier := list "api" "web" -}}
{{- $t := index $.Values $tier -}}
{{- if le (int $t.terminationGracePeriodSeconds) (int $t.preStopDelaySeconds) -}}
{{- fail (printf "%s.terminationGracePeriodSeconds must be longer than %s.preStopDelaySeconds, with time left for the shutdown itself" $tier $tier) -}}
{{- end -}}
{{- end -}}
{{- if and .Values.audit.file.enabled .Values.audit.file.persistence.enabled (not (contains "{host}" .Values.audit.file.path)) (or (gt (int .Values.api.replicaCount) 1) (eq (include "dsp.apiStrategy" .) "RollingUpdate")) -}}
{{- fail "audit.file.persistence is shared by more than one API pod (several replicas, or old and new pods during a rolling update), and they would all write and roll the same audit file: put {host} in audit.file.path (e.g. /var/log/ens/directory-portal/audit-{host}.jsonl), so each pod writes its own, and have the forwarder read audit-*.jsonl" -}}
{{- end -}}
{{- if and .Values.database.url (not (hasPrefix "jdbc:postgresql://" .Values.database.url)) -}}
{{- fail "database.url must be a PostgreSQL JDBC URL: jdbc:postgresql://host:5432/database" -}}
{{- end -}}
{{- if not (has .Values.api.updateStrategy (list "" "Recreate" "RollingUpdate")) -}}
{{- fail "api.updateStrategy must be empty (automatic), Recreate or RollingUpdate" -}}
{{- end -}}
{{- if and (eq .Values.api.updateStrategy "RollingUpdate") (not .Values.database.url) -}}
{{- fail "api.updateStrategy RollingUpdate needs database.url: without the shared database two API pods during an update would both write the audit files and portal-config.json" -}}
{{- end -}}
{{- if and (eq .Values.api.updateStrategy "RollingUpdate") (include "dsp.apiRwoVolume" .) -}}
{{- fail "api.updateStrategy RollingUpdate with a ReadWriteOnce volume mounted (persistence.license, persistence.data or audit.file.persistence): the new pod could not attach it while the old one runs" -}}
{{- end -}}
{{- if and .Values.sso.saml.metadataUrl .Values.sso.saml.metadataXml -}}
{{- fail "sso.saml: give metadataUrl or metadataXml, not both" -}}
{{- end -}}
{{- if and (or .Values.sso.saml.metadataUrl .Values.sso.saml.metadataXml) (not .Values.server.publicUrl) (not .Values.sso.saml.entityId) -}}
{{- fail "sso.saml needs server.publicUrl (or sso.saml.entityId): the SAML entity id and assertion consumer service must not come from the request's Host" -}}
{{- end -}}
{{- if and .Values.server.publicUrl (not (or (regexMatch "^https://[A-Za-z0-9.-]+(:[0-9]+)?/?$" .Values.server.publicUrl) (regexMatch "^http://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/?$" .Values.server.publicUrl))) -}}
{{- fail "server.publicUrl must be https://host[:port] without a path or user info (http:// only for localhost or 127.0.0.1), e.g. https://portal.example.com" -}}
{{- end -}}
{{- if and .Values.sso.oidc.issuerUri (not .Values.sso.oidc.clientId) -}}
{{- fail "sso.oidc.issuerUri needs sso.oidc.clientId" -}}
{{- end -}}
{{- if and .Values.x509.enabled (not .Values.tls.enabled) (eq (lower (include "dsp.x509Header" .)) "x-ssl-client-cert") -}}
{{- fail "x509.enabled without tls.enabled (edge termination) needs x509.header set to the header your ingress controller forwards the certificate in (ingress-nginx: ssl-client-cert); the web tier blanks X-SSL-Client-Cert on plain HTTP" -}}
{{- end -}}
{{- if and .Values.x509.enabled (not (include "dsp.x509CaConfigured" .)) -}}
{{- fail "x509.enabled needs x509.trustedCa (the CA certificates that issue user certificates; with tls.enabled, tls's ca.pem is used): the API validates every forwarded certificate itself and refuses to start without them" -}}
{{- end -}}
{{- if and (include "dsp.x509Edge" .) (not .Values.x509.allowUnrestrictedWebIngress) (not (and .Values.networkPolicy.enabled .Values.networkPolicy.webIngressFrom)) -}}
{{- fail "x509.enabled without tls.enabled (edge termination) trusts the certificate header the ingress controller sets, so only the ingress controller may reach the web pods: set networkPolicy.enabled=true and networkPolicy.webIngressFrom to the ingress controller's pods (for example its namespace). If other controls already ensure this, set x509.allowUnrestrictedWebIngress=true" -}}
{{- end -}}
{{- if and .Values.tls.enabled (not .Values.tls.existingSecret) (not (and .Values.tls.certificate .Values.tls.key .Values.tls.clientCa)) -}}
{{- fail "tls.enabled needs tls.existingSecret (keys server.pem, server.key, ca.pem) or tls.certificate, tls.key and tls.clientCa" -}}
{{- end -}}
{{- if and .Values.route.enabled (has .Values.route.tls.termination (list "passthrough" "reencrypt")) (not .Values.tls.enabled) -}}
{{- fail "route.tls.termination passthrough/reencrypt needs tls.enabled (the web pod serves HTTPS on 8443)" -}}
{{- end -}}
{{- if and .Values.route.enabled (eq .Values.route.tls.termination "edge") .Values.tls.enabled -}}
{{- fail "route.tls.termination edge with tls.enabled would loop (the web pod redirects HTTP to HTTPS): use passthrough or reencrypt" -}}
{{- end -}}
{{- if not (has .Values.directory.mode (list "ldap" "memory")) -}}
{{- fail "directory.mode must be ldap or memory" -}}
{{- end -}}
{{- end -}}

{{/* A value as an env string: whole numbers without exponent notation (values parse as float64). */}}
{{- define "dsp.str" -}}
{{- if kindIs "float64" . -}}
{{- if eq (float64 (int64 .)) . -}}{{- int64 . -}}{{- else -}}{{- . -}}{{- end -}}
{{- else if kindIs "invalid" . -}}
{{- else -}}
{{- toString . -}}
{{- end -}}
{{- end -}}

{{/*
JAVA_OPTS: api.javaOpts plus the LDAP trust store (its password through $(DSP_TRUSTSTORE_PASSWORD)),
and -XX:+ExitOnOutOfMemoryError unless api.javaOpts sets that flag itself (-XX:-ExitOnOutOfMemoryError
turns it off) or asks for a crash (CrashOnOutOfMemoryError): a JVM out of heap then stops and the pod
restarts. Other OutOfMemoryError options (a heap dump, OnOutOfMemoryError) keep the flag.
*/}}
{{- define "dsp.javaOpts" -}}
{{- $opts := list -}}
{{- with .Values.api.javaOpts -}}{{- $opts = append $opts . -}}{{- end -}}
{{- if not (regexMatch "(Exit|Crash)OnOutOfMemoryError" (toString .Values.api.javaOpts)) -}}
{{- $opts = append $opts "-XX:+ExitOnOutOfMemoryError" -}}
{{- end -}}
{{- $ts := .Values.ldap.truststore -}}
{{- if $ts.existingSecret -}}
{{- $opts = append $opts (printf "-Djavax.net.ssl.trustStore=/etc/dsp/truststore/%s -Djavax.net.ssl.trustStoreType=%s" $ts.key $ts.type) -}}
{{- if include "dsp.secretSet" (dict "v" $ts.password) -}}
{{- $opts = append $opts "-Djavax.net.ssl.trustStorePassword=$(DSP_TRUSTSTORE_PASSWORD)" -}}
{{- end -}}
{{- end -}}
{{- join " " $opts -}}
{{- end -}}

{{/* Whether the API mounts a ReadWriteOnce volume (which pins an update to Recreate). */}}
{{- define "dsp.apiRwoVolume" -}}
{{- $v := .Values -}}
{{- if and (include "dsp.licensePvcMounted" .) (not (has "ReadWriteMany" $v.persistence.license.accessModes)) -}}true
{{- else if and $v.persistence.data.enabled (not (has "ReadWriteMany" $v.persistence.data.accessModes)) -}}true
{{- else if and $v.audit.file.enabled $v.audit.file.persistence.enabled (not (has "ReadWriteMany" $v.audit.file.persistence.accessModes)) -}}true
{{- end -}}
{{- end -}}

{{/*
The API's update strategy: api.updateStrategy, else RollingUpdate only with the shared database
and no ReadWriteOnce volume; Recreate otherwise (without the database, two pods would both write
the audit files and configuration, even on ReadWriteMany storage).
*/}}
{{- define "dsp.apiStrategy" -}}
{{- if .Values.api.updateStrategy -}}{{ .Values.api.updateStrategy }}
{{- else if or (not .Values.database.url) (include "dsp.apiRwoVolume" .) -}}Recreate
{{- else -}}RollingUpdate
{{- end -}}
{{- end -}}

{{/* Whether single sign-on needs the SAML metadata ConfigMap. */}}
{{- define "dsp.samlMetadataXml" -}}
{{- if .Values.sso.saml.metadataXml -}}true{{- end -}}
{{- end -}}

{{/*
Whether the API mounts the license PVC. Always without the shared database (the license state is
on it) and with one replica (its first start with the database imports the installation id from
it). With the database and several replicas a ReadWriteOnce volume can't follow every pod: the
state is in the database by then (imported at that single-replica start; the API refuses to start
rather than make a new id if it wasn't), so the pods get an emptyDir and the PVC is kept, unused.
*/}}
{{- define "dsp.licensePvcMounted" -}}
{{- $v := .Values -}}
{{- if and $v.persistence.license.enabled (or (not $v.database.url) (le (int $v.api.replicaCount) 1) (has "ReadWriteMany" $v.persistence.license.accessModes)) -}}true{{- end -}}
{{- end -}}

{{/* GOVERNANCE_SYSTEMS from integrations.governance.systems: "dir=system;..." in key order. */}}
{{- define "dsp.governanceSystems" -}}
{{- $m := .Values.integrations.governance.systems -}}
{{- $out := list -}}
{{- range $k := keys $m | sortAlpha -}}
{{- $out = append $out (printf "%s=%s" $k (index $m $k)) -}}
{{- end -}}
{{- join ";" $out -}}
{{- end -}}
