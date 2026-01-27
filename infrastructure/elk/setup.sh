#!/bin/sh
# Prepares Elasticsearch and Kibana once they are up (run by the elk-setup service):
#  - a policy that deletes log indices 30 days after they are created
#  - an index template that gives every booking-logs-* index that policy and a mapping
#  - a data view and the saved searches for the usual questions (infrastructure/elk/kibana)
set -eu

ES="${ELASTICSEARCH_URL:-http://elasticsearch:9200}"
KIBANA="${KIBANA_URL:-http://kibana:5601}"
RETENTION="${LOG_RETENTION:-30d}"

wait_for() {
  until curl -fsS "$1" > /dev/null 2>&1; do
    echo "waiting for $1"
    sleep 5
  done
}

wait_for "$ES/_cluster/health?wait_for_status=yellow&timeout=5s"

curl -fsS -X PUT "$ES/_ilm/policy/booking-logs-retention" \
  -H 'Content-Type: application/json' -d "{
  \"policy\": {
    \"phases\": {
      \"hot\": { \"actions\": {} },
      \"delete\": { \"min_age\": \"$RETENTION\", \"actions\": { \"delete\": {} } }
    }
  }
}"
echo

curl -fsS -X PUT "$ES/_index_template/booking-logs" \
  -H 'Content-Type: application/json' -d '{
  "index_patterns": ["booking-logs-*"],
  "template": {
    "settings": {
      "index.lifecycle.name": "booking-logs-retention",
      "number_of_shards": 1,
      "number_of_replicas": 0
    },
    "mappings": {
      "properties": {
        "@timestamp": { "type": "date" },
        "message": { "type": "text" },
        "stack_trace": { "type": "text" },
        "level": { "type": "keyword" },
        "logger_name": { "type": "keyword" },
        "thread_name": { "type": "keyword" },
        "service": { "type": "keyword" },
        "traceId": { "type": "keyword" },
        "spanId": { "type": "keyword" },
        "correlationId": { "type": "keyword" }
      }
    }
  }
}'
echo

wait_for "$KIBANA/api/status"
curl -fsS -X POST "$KIBANA/api/saved_objects/_import?overwrite=true" \
  -H 'kbn-xsrf: true' --form file=@/kibana/saved-objects.ndjson
echo
