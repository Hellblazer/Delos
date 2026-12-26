#!/usr/bin/env bash
#
# A simulation of any length on this machine: build, start the cluster, run, stop the cluster.
#
#   examples/local-demo/simulate.sh <hours> [nodes]
#   examples/local-demo/simulate.sh <minutes>m [nodes]
#
# Needs a JDK 25 and Docker with compose. A node takes up to 1280 MB. The containers have fixed names and ports, so there
# can be one simulation at a time on a machine. Ends with the exit code of the simulation. The reports and logs are in
# examples/local-demo/simulation-results.

set -euo pipefail

usage() {
    echo "usage: $0 <hours, or minutes as in 10m> [nodes, at least 4, default 10]" >&2
    exit 2
}

[[ $# -ge 1 && $# -le 2 ]] || usage
duration=$1
nodes=${2:-10}
[[ $duration =~ ^[1-9][0-9]*m?$ && $nodes =~ ^[1-9][0-9]*$ && $nodes -ge 4 ]] || usage
if [[ $duration == *m ]]; then
    duration=-Dsimulation.duration.minutes=${duration%m}
else
    duration=-Dsimulation.duration.hours=$duration
fi

cd "$(dirname "$0")/../.."
demo=examples/local-demo
export COMPOSE_PROJECT_NAME=delos-simulation # one that is set would win over the name in the file, and "down -v" removes
compose=(docker compose -f "$demo/compose-simulation.yaml")

refuse_if_running() {
    if [[ -n $("${compose[@]}" ps -q) ]]; then
        echo "A simulation is running on this machine. Stop it with: ${compose[*]} down -v" >&2
        exit 3
    fi
}
refuse_if_running

mkdir -p "$demo"/simulation-data/{heapdumps,checkpoints} "$demo"/simulation-results/{metrics,reports,logs}

./mvnw -B clean install -pl "$demo" -am -DskipTests
./mvnw -B package -Pdocker -pl "$demo" -am -DskipTests

stop() {
    # The simulation writes the logs itself before it stops the cluster. This is for when it did not get there
    if [[ ! -s $demo/simulation-results/logs/docker-compose.log ]]; then
        "${compose[@]}" logs --no-color --timestamps > "$demo/simulation-results/logs/docker-compose.log" 2>&1 || true
    fi
    "${compose[@]}" down -v || true
}
rm -f "$demo/simulation-results/logs/docker-compose.log"
refuse_if_running # another may have started during the build
trap stop EXIT

"${compose[@]}" up -d --scale node=$((nodes - 4))

for ((i = 0; ; i++)); do
    if curl -fs http://localhost:8080/health > /dev/null && curl -fs http://localhost:9091/-/healthy > /dev/null; then
        break
    fi
    if ((i == 60)); then
        echo "The cluster is not healthy after 10 minutes" >&2
        exit 1
    fi
    sleep 10
done

./mvnw -B exec:java -pl "$demo" -Psimulation \
    -Dexec.mainClass=com.hellblazer.delos.demo.simulation.SimulationOrchestrator \
    "$duration" \
    -Dsimulation.nodeCount="$nodes" \
    -Dsimulation.enableHeapDumps=true \
    -Dsimulation.prometheusUrl=http://localhost:9091 \
    -Dsimulation.resultsDir="$demo/simulation-results" \
    -Dsimulation.composeFile="$demo/compose-simulation.yaml"
