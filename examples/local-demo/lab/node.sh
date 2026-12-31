#!/usr/bin/env bash
# Starts one member of a group for a measurement, see LabNode. All members found the group.
#
#   node.sh <members file> <number> <jar> <directory for the records>
#
# The members file has a line "host:port" for each member. The number is the line of this one, from 0; the first is the
# one that the others ask to join, so start it first. On one machine each member needs its own port. The two other ports
# of a member, for its health and its metrics, are 1000 and 2000 above that, and nothing needs to reach them.
#
# PBYZ, 0.1 if it isn't set, decides the size of the committee. With 0.1 it is four for up to 13 members, with 0.2 all of
# 7, 10 or 13. All other settings of LabNode can be given as environment variables, and those of Java in JAVA_OPTS.
set -euo pipefail
members=$1 number=$2 jar=$3 records=$4

mapfile -t all < <(grep -v '^\s*$' "$members")
names=()
for i in "${!all[@]}"; do names+=("member-$i"); done
self=${all[$number]}
mkdir -p "$records"

export DELOS_NODE_TYPE=$([ "$number" = 0 ] && echo bootstrap || echo kernel)
export DELOS_NODE_ID=member-$number
export HOSTNAME=${self%:*} DELOS_GRPC_PORT=${self#*:}
export DELOS_DISCOVERY_PORT=$((DELOS_GRPC_PORT + 1000)) DELOS_METRICS_PORT=$((DELOS_GRPC_PORT + 2000))
export DELOS_BOOTSTRAP_HOST=${all[0]%:*} DELOS_BOOTSTRAP_PORT=${all[0]#*:}
export DELOS_FOUNDERS=$(IFS=,; echo "${names[*]}")
export DELOS_CARDINALITY=${#all[@]} DELOS_PBYZ=${PBYZ:-0.1}
export DELOS_GOSSIP_DURATION_MS=${DELOS_GOSSIP_DURATION_MS:-50}
export DELOS_DATA_DIR=$records
exec java -Xmx512m ${JAVA_OPTS:-} -cp "$jar" com.hellblazer.delos.demo.LabNode > "$records/log.txt" 2>&1
