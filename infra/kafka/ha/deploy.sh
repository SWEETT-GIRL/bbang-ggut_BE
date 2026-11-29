#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

mode=${1:?usage: deploy.sh MODE NODE_ID PRIVATE_IPV4 VOTERS CLUSTER_ID}
export KAFKA_NODE_ID=${2:?Node ID is required}
export KAFKA_PRIVATE_IP=${3:?Private IP is required}
export KAFKA_QUORUM_VOTERS=${4:?Controller voters are required}
export KAFKA_CLUSTER_ID=${5:?Cluster ID is required}

release_dir=$(cd -- "$(dirname -- "$0")" && pwd)
deploy_root=$(dirname -- "$release_dir")
container=sweetgirl-dataops-kafka-ha
volume=sweetgirl-dataops-kafka-ha-data
topic=dataops-automatic-apply-v1
compose() { docker compose -f "$release_dir/compose.yaml" "$@"; }

[[ "$KAFKA_NODE_ID" =~ ^[123]$ && "$KAFKA_CLUSTER_ID" =~ ^[A-Za-z0-9_-]{22}$ ]]
python3 - <<'PY'
from ipaddress import IPv4Address
from os import environ

entries = environ['KAFKA_QUORUM_VOTERS'].split(',')
assert len(entries) == 3
addresses = []
for node, entry in enumerate(entries, 1):
    identifier, endpoint = entry.split('@')
    address, port = endpoint.split(':')
    assert identifier == str(node) and port == '29095'
    addresses.append(IPv4Address(address))
assert len(set(addresses)) == 3
assert addresses[int(environ['KAFKA_NODE_ID']) - 1] == IPv4Address(environ['KAFKA_PRIVATE_IP'])
PY
addresses=$(ip -4 -o addr show scope global | awk '{ split($4, address, "/"); print address[1] }')
grep -Fxq -- "$KAFKA_PRIVATE_IP" <<< "$addresses" || { echo 'Kafka IP is not assigned to this host.' >&2; exit 1; }
compose config --quiet

kafka() {
  local command=$1
  shift
  timeout 10s docker exec "$container" "/opt/kafka/bin/$command" --bootstrap-server 127.0.0.1:19094 "$@"
}

preflight() {
  local desired actual
  if docker container inspect "$container" >/dev/null 2>&1; then
    desired=$(compose config --hash kafka-ha | awk '{ print $2 }')
    actual=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.config-hash"}}' "$container")
    [[ -n "$desired" && "$desired" == "$actual" ]] || {
      echo 'Existing Kafka HA configuration differs. Apply changes with a quorum-aware rolling update.' >&2
      exit 1
    }
    if [[ $(docker inspect --format '{{.State.Running}}' "$container") == true ]]; then
      return
    fi
  fi
  awk '/^MemAvailable:/ { available = $2 } END { exit !(available >= 786432) }' /proc/meminfo || {
    echo 'Kafka HA requires 768 MiB of available host memory before startup.' >&2
    exit 1
  }
}

case "$mode" in
  preflight)
    preflight
    ;;
  up)
    exec 9>"$deploy_root/.deploy.lock"
    flock -n 9 || { echo 'Another Kafka HA deployment is running.' >&2; exit 1; }
    preflight
    compose pull kafka-ha
    docker volume create "$volume" >/dev/null
    image=$(compose config --images)
    metadata=$(docker run --rm --network none --mount "type=volume,src=$volume,dst=/data,readonly" \
      --entrypoint sh "$image" -c 'if [ -f /data/meta.properties ]; then cat /data/meta.properties; fi')
    if [[ -n "$metadata" ]]; then
      grep -Fxq "cluster.id=$KAFKA_CLUSTER_ID" <<< "$metadata"
      grep -Fxq "node.id=$KAFKA_NODE_ID" <<< "$metadata"
    fi
    compose up -d --no-recreate kafka-ha
    ;;
  verify)
    for attempt in {1..18}; do
      if quorum=$(kafka kafka-metadata-quorum.sh describe --status 2>/dev/null) &&
        grep -Eq "^ClusterId:[[:space:]]+${KAFKA_CLUSTER_ID}$" <<< "$quorum" &&
        kafka kafka-topics.sh --create --if-not-exists --topic "$topic" --replica-assignment 1:2:3 \
          --config min.insync.replicas=2 --config unclean.leader.election.enable=false >/dev/null 2>&1 &&
        description=$(kafka kafka-topics.sh --describe --topic "$topic" 2>/dev/null) &&
        grep -Eq 'PartitionCount: 1[[:space:]]+ReplicationFactor: 3([[:space:]]|$)' <<< "$description" &&
        grep -Fq 'min.insync.replicas=2' <<< "$description" &&
        grep -Fq 'unclean.leader.election.enable=false' <<< "$description" &&
        grep -Eq 'Isr: ([123],){2}[123]([[:space:]]|$)' <<< "$description"; then
        printf '%s\n' "$quorum" "$description"
        compose ps kafka-ha
        exit 0
      fi
      sleep 2
    done
    echo 'Kafka HA topic did not reach 3 in-sync replicas with the expected settings.' >&2
    exit 1
    ;;
  *) echo 'Unknown Kafka HA deployment mode.' >&2; exit 1 ;;
esac
