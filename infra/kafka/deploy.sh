#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

export KAFKA_PRIVATE_IP=${1:?usage: deploy.sh PRIVATE_IPV4}
release_dir=$(cd -- "$(dirname -- "$0")" && pwd)
deploy_root=$(dirname -- "$release_dir")
exec 9>"$deploy_root/.deploy.lock"
flock -n 9 || { echo 'Another Kafka deployment is running.' >&2; exit 1; }

addresses=$(ip -4 -o addr show scope global | awk '{ split($4, address, "/"); print address[1] }')
grep -Fxq -- "$KAFKA_PRIVATE_IP" <<< "$addresses" || { echo 'Kafka IP is not assigned to this host.' >&2; exit 1; }

compose() { docker compose -f "$1/compose.yaml" "${@:2}"; }
topic() { compose "$1" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:19092 "${@:2}"; }
compose "$release_dir" config --quiet
if ! docker inspect --format '{{.State.Running}}' sweetgirl-dataops-kafka 2>/dev/null | grep -qx true; then
  awk '/^MemAvailable:/ { available = $2 } END { exit !(available >= 1048576) }' /proc/meminfo ||
    { echo 'Kafka requires 1 GiB of available memory for first start.' >&2; exit 1; }
fi
compose "$release_dir" pull
docker volume create sweetgirl-dataops-kafka-data >/dev/null

previous=''
if [ -L "$deploy_root/current" ]; then previous=$(readlink -f "$deploy_root/current"); fi

rollback() {
  status=$?
  trap - ERR
  if [ -n "$previous" ] && [ "$previous" != "$release_dir" ]; then
    echo 'Kafka deployment failed; restoring the previous release.' >&2
    compose "$previous" up -d kafka || echo 'Kafka rollback failed.' >&2
  else
    echo 'First Kafka deployment failed; check the Kafka container logs.' >&2
  fi
  exit "$status"
}
trap rollback ERR

compose "$release_dir" up -d kafka
topic "$release_dir" --create --if-not-exists --topic dataops-automatic-apply-v1 \
  --partitions 1 --replication-factor 1
description=$(topic "$release_dir" --describe --topic dataops-automatic-apply-v1)
printf '%s\n' "$description"
grep -Eq 'PartitionCount: 1[[:space:]]+ReplicationFactor: 1([[:space:]]|$)' <<< "$description"
grep -Eq 'Leader: 1([[:space:]]|$)' <<< "$description"

ln -sfn "$release_dir" "$deploy_root/current.next"
mv -Tf "$deploy_root/current.next" "$deploy_root/current"
trap - ERR
compose "$release_dir" ps kafka
