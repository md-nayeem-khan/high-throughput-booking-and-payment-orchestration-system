#!/usr/bin/env sh
# Installs or upgrades the production observability stack (docs/observability-production.md):
#   monitoring  kube-prometheus-stack (Prometheus, Alertmanager, Grafana), blackbox-exporter,
#               Pushgateway, Jaeger, the synthetic probes and journey, the dashboards
#   logging     Elasticsearch, Kibana, Logstash and Filebeat (ECK), retention and S3 archival
#   booking-platform  Kafka Connect and the warehouse export (Strimzi)
# Safe to run again. Needs kubectl (connected to the cluster) and helm. The operators (ECK, Jaeger,
# Strimzi, cert-manager for Jaeger) are installed here too, at pinned versions.
#
# Secrets it expects to exist (created once, from the secret manager; never in the repository):
#   monitoring/alertmanager-receivers   PagerDuty and Slack keys (docs/alerting.md, Setup)
#   monitoring/grafana-database         GF_DATABASE_HOST, _NAME, _USER, _PASSWORD
#   monitoring/grafana-reader           password of the read-only Elasticsearch user "grafana-reader"
#   monitoring/jaeger-elasticsearch     ES_USERNAME, ES_PASSWORD of the "jaeger" user
#   monitoring/synthetic-monitor        client-secret of the Keycloak client "synthetic-monitor"
#   logging/elasticsearch-s3-credentials  s3.client.default.access_key, .secret_key
#   booking-platform/warehouse-db       username, password of notification_db's warehouse_reader
#   booking-platform/ghcr-push          registry credentials for the Kafka Connect image build
set -eu

cd "$(dirname "$0")/.."
OBS=infrastructure/observability

ECK_VERSION=2.12.1
JAEGER_OPERATOR_VERSION=1.53.0
STRIMZI_VERSION=0.40.0
CERT_MANAGER_VERSION=v1.14.4

kubectl create namespace monitoring --dry-run=client -o yaml | kubectl apply -f -
kubectl create namespace logging --dry-run=client -o yaml | kubectl apply -f -
kubectl create namespace observability --dry-run=client -o yaml | kubectl apply -f -

helm repo add prometheus-community https://prometheus-community.github.io/helm-charts > /dev/null
helm repo add elastic https://helm.elastic.co > /dev/null
helm repo add jetstack https://charts.jetstack.io > /dev/null
helm repo add strimzi https://strimzi.io/charts/ > /dev/null
helm repo update > /dev/null

echo "== Operators"
helm upgrade --install cert-manager jetstack/cert-manager -n cert-manager --create-namespace \
  --version "$CERT_MANAGER_VERSION" --set installCRDs=true --wait
helm upgrade --install elastic-operator elastic/eck-operator -n elastic-system --create-namespace \
  --version "$ECK_VERSION" --wait
kubectl apply -f "https://github.com/jaegertracing/jaeger-operator/releases/download/v${JAEGER_OPERATOR_VERSION}/jaeger-operator.yaml" -n observability
helm upgrade --install strimzi strimzi/strimzi-kafka-operator -n strimzi --create-namespace \
  --version "$STRIMZI_VERSION" --set watchAnyNamespace=true --wait

echo "== Alertmanager's routing"
# The operator mounts secrets under /etc/alertmanager/secrets/<secret>/ and the configuration's
# own files under /etc/alertmanager/config/: the same file as locally, with its paths moved
sed -e 's#/etc/alertmanager/secrets/#/etc/alertmanager/secrets/alertmanager-receivers/#' \
    -e 's#/etc/alertmanager/templates/#/etc/alertmanager/config/#' \
    observability/alertmanager/alertmanager.yml > /tmp/alertmanager.yaml
kubectl -n monitoring create secret generic alertmanager-config \
  --from-file=alertmanager.yaml=/tmp/alertmanager.yaml \
  --from-file=observability/alertmanager/templates/booking.tmpl \
  --dry-run=client -o yaml | kubectl apply -f -
rm -f /tmp/alertmanager.yaml

echo "== Grafana dashboards"
for dashboard in observability/grafana/provisioning/dashboards/*.json; do
  name="dashboard-$(basename "$dashboard" .json)"
  kubectl -n monitoring create configmap "$name" --from-file="$dashboard" --dry-run=client -o yaml \
    | kubectl label --local -f - grafana_dashboard=1 -o yaml \
    | kubectl annotate --local -f - grafana_folder="Booking Platform" -o yaml \
    | kubectl apply -f -
done

echo "== Prometheus, Alertmanager, Grafana"
helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  -n monitoring --version 57.2.0 -f "$OBS/kube-prometheus-stack.values.yaml" --wait --timeout 15m
helm upgrade --install blackbox-exporter prometheus-community/prometheus-blackbox-exporter \
  -n monitoring --version 8.12.0 -f "$OBS/blackbox-exporter.values.yaml" --wait
helm upgrade --install pushgateway prometheus-community/prometheus-pushgateway \
  -n monitoring --version 2.8.0 -f "$OBS/pushgateway.values.yaml" --wait

echo "== Logs"
kubectl apply -f "$OBS/elastic.yaml"
kubectl -n logging wait elasticsearch/booking-logs --for=jsonpath='{.status.health}'=green --timeout=20m
kubectl -n logging delete job elasticsearch-setup --ignore-not-found
kubectl apply -f "$OBS/elasticsearch-setup.yaml"
kubectl -n logging wait job/elasticsearch-setup --for=condition=complete --timeout=10m

echo "== Traces"
# Jaeger stores spans in the logging cluster: it needs that cluster's CA in its own namespace
kubectl -n logging get secret booking-logs-es-http-certs-public -o jsonpath='{.data.ca\.crt}' \
  | base64 -d > /tmp/es-ca.crt
kubectl -n monitoring create secret generic booking-logs-es-http-certs-public \
  --from-file=ca.crt=/tmp/es-ca.crt --dry-run=client -o yaml | kubectl apply -f -
rm -f /tmp/es-ca.crt
kubectl apply -f "$OBS/jaeger.yaml"

echo "== Synthetic monitoring"
kubectl apply -f "$OBS/synthetic.yaml"

echo "== Warehouse export"
kubectl apply -f "$OBS/warehouse/kafka-connect.yaml"
kubectl -n booking-platform wait kafkaconnect/warehouse --for=condition=Ready --timeout=20m

echo "Done. Grafana: https://grafana.booking.example.com (Keycloak sign-in)"
