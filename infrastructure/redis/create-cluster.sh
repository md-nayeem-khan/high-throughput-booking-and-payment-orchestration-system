#!/bin/sh
# Joins the six nodes into 3 masters with 1 replica each. Does nothing if they already are a
# cluster, which the nodes remember in their volumes.
set -eu

: "${SUBNET_PREFIX:?}"

node() {
  echo "$SUBNET_PREFIX.1$1:1700$1"
}

# A node that has joined a cluster knows more nodes than itself
known_nodes=$(redis-cli -h "$SUBNET_PREFIX.11" -p 17001 cluster info |
  tr -d '\r' | sed -n 's/^cluster_known_nodes://p')

if [ "$known_nodes" = 1 ]; then
  redis-cli --cluster create \
    "$(node 1)" "$(node 2)" "$(node 3)" "$(node 4)" "$(node 5)" "$(node 6)" \
    --cluster-replicas 1 --cluster-yes
fi

# Succeeds only once every node agrees that all slots are served
for i in 1 2 3 4 5 6; do
  attempts=0
  until redis-cli -h "$SUBNET_PREFIX.1$i" -p "1700$i" cluster info | grep -q 'cluster_state:ok'; do
    attempts=$((attempts + 1))
    if [ "$attempts" -ge 30 ]; then
      echo "Node $i does not report cluster_state:ok" >&2
      exit 1
    fi
    sleep 1
  done
done
echo "Redis cluster is ready"
