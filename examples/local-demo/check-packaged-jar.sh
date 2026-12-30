#!/usr/bin/env bash
#
# Copyright (c) 2026, Hal Hildebrand.
#  All rights reserved.
#  GNU Affero General Public License
#  For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
#  This file is part of the Delos Distributed Systems Framework.
#
# Starts the four founders from the packaged jar, as processes of this machine and without Docker, and waits until all of
# them have the same block of a chain that goes on. The tests of the module run from its classes, and so do not notice what
# the jar lacks.
#
#   ./mvnw package -Pdocker -Ddocker.skip -DskipTests -pl examples/local-demo -am
#   examples/local-demo/check-packaged-jar.sh
#
# Usage: check-packaged-jar.sh [jar] [directory for the logs]
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
jar=${1:-$here/target/delos-node.jar}
logs=${2:-$here/target/packaged-jar}
height=${HEIGHT:-5}     # of the block that all must have. Genesis alone would not need the committee
seconds=${SECONDS_TO_WAIT:-180}
java=${JAVA_HOME:+$JAVA_HOME/bin/}java

[ -f "$jar" ] || { echo "No such jar: $jar"; exit 2; }
mkdir -p "$logs"
# The nodes start in another directory
jar=$(cd "$(dirname "$jar")" && pwd)/$(basename "$jar")
logs=$(cd "$logs" && pwd)

nodes=(bootstrap-0 kernel-1 kernel-2 kernel-3)
pids=()
chains=("" "" "" "")

stop_nodes() {
    [ ${#pids[@]} -gt 0 ] || return 0
    kill "${pids[@]}" 2>/dev/null || true
    for _ in {1..20}; do
        kill -0 "${pids[@]}" 2>/dev/null || break # succeeds as long as one of them is there
        sleep 0.5
    done
    kill -9 "${pids[@]}" 2>/dev/null || true
    wait 2>/dev/null || true
}
trap stop_nodes EXIT

fail() {
    echo "FAILED: $1"
    for i in 0 1 2 3; do
        echo "--- ${nodes[$i]} last answered: ${chains[$i]:-nothing}. The end of $logs/${nodes[$i]}.log:"
        tail -n 40 "$logs/${nodes[$i]}.log" 2>/dev/null || true
    done
    exit 1
}

# Three free ports for each node, all held until the last is known
read -r -a ports <<< "$(python3 -c '
import socket
held = [socket.socket() for _ in range(12)]
for s in held: s.bind(("", 0))
print(*(s.getsockname()[1] for s in held))')"

for i in 0 1 2 3; do
    type=kernel
    [ "$i" = 0 ] && type=bootstrap
    # Not with the classes or the configuration of the module: all has to come from the jar
    (cd "$logs" && exec env HOSTNAME=localhost DELOS_NODE_TYPE=$type DELOS_NODE_ID="${nodes[$i]}" \
        DELOS_BOOTSTRAP_HOST=localhost DELOS_BOOTSTRAP_PORT="${ports[0]}" DELOS_GRPC_PORT="${ports[$((i * 3))]}" \
        DELOS_METRICS_PORT="${ports[$((i * 3 + 1))]}" DELOS_DISCOVERY_PORT="${ports[$((i * 3 + 2))]}" \
        DELOS_TRANSACTION_INTERVAL_MS=500 DELOS_DATA_DIR="$logs/$i" DELOS_CHECKPOINT_DIR="$logs/$i/checkpoints" \
        "$java" -Xmx512m -Djava.net.preferIPv4Stack=true -jar "$jar") > "$logs/${nodes[$i]}.log" 2>&1 &
    pids+=($!)
done

end=$((SECONDS + seconds))
while [ $SECONDS -lt $end ]; do
    sleep 1
    hashes=()
    for i in 0 1 2 3; do
        kill -0 "${pids[$i]}" 2>/dev/null || fail "${nodes[$i]} has ended"
        chain=$(curl -sf -m 5 "http://localhost:${ports[$((i * 3 + 2))]}/chain?height=$height" || true)
        [ -n "$chain" ] && chains[i]=$(tr '\n' ' ' <<< "$chain")
        hash=$(sed -n 's/^hash=//p' <<< "$chain")
        # The log too, as a jar without its logging runs in silence
        if [ -n "$hash" ] && grep -q "Node started successfully" "$logs/${nodes[$i]}.log"; then
            hashes+=("$hash")
        fi
    done
    if [ ${#hashes[@]} = 4 ]; then
        [ "$(printf '%s\n' "${hashes[@]}" | sort -u | wc -l)" -eq 1 ] || fail "not the same block $height: ${hashes[*]}"
        curl -sf -m 5 "http://localhost:${ports[1]}/metrics" > /dev/null || fail "no metrics from ${nodes[0]}"
        echo "All four nodes have block $height: ${hashes[0]}, after $((SECONDS - end + seconds)) s"
        exit 0
    fi
done
fail "not all nodes had started and had block $height within $seconds s"
