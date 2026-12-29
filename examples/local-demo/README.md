# Delos Local Demo - Docker Compose Cluster

A group of Delos nodes on one machine, for trying it out and for the simulations. It is not a way to deploy Delos.

## Overview

1. **Bootstrap Node** - The first node, and the one that the others join through
2. **Kernel Nodes** (3) - With the bootstrap node, the four that form the genesis block. One of four may fail
3. **Member Nodes** (N) - Join afterwards

Each node runs Fireflies and CHOAM over mutual TLS with the certificates of its KERI identifier. There is no database behind
the chain: the transactions count, and do nothing else. There are no witnesses, and nothing survives a restart of the
container.

## Architecture

```
┌─────────────────────────────────────────────────────────────────────┐
│                        Docker Network: delos-net                     │
├─────────────────────────────────────────────────────────────────────┤
│                                                                      │
│  ┌───────────────┐     ┌───────────────┐     ┌───────────────┐      │
│  │   Bootstrap   │     │   Kernel 1    │     │   Kernel 2    │      │
│  │   (Genesis)   │◄───►│   (Quorum)    │◄───►│   (Quorum)    │      │
│  │               │     │               │     │               │      │
│  │  Port: 9999   │     │               │     │               │      │
│  │  Port: 9090   │     │               │     │               │      │
│  └───────┬───────┘     └───────┬───────┘     └───────┬───────┘      │
│          │                     │                     │               │
│          │         ┌───────────┴───────────┐         │               │
│          │         │                       │         │               │
│          │    ┌────▼─────┐           ┌─────▼────┐    │               │
│          │    │ Kernel 3 │           │ Member 1 │    │               │
│          │    │ (Quorum) │           │ (Scale)  │    │               │
│          │    └──────────┘           └──────────┘    │               │
│          │                                           │               │
│          │    ┌──────────┐           ┌──────────┐    │               │
│          └───►│ Member 2 │    ...    │ Member N │◄───┘               │
│               │ (Scale)  │           │ (Scale)  │                    │
│               └──────────┘           └──────────┘                    │
│                                                                      │
└─────────────────────────────────────────────────────────────────────┘
```

## Quick Start

### 1. Build the Docker Image

```bash
# From project root
./mvnw package -Pdocker -pl examples/local-demo -am -DskipTests
```

To see that the jar starts, without Docker, build it with `-Ddocker.skip` added to the command above and run
`examples/local-demo/check-packaged-jar.sh`. It starts four nodes from the jar on this machine and waits until all of them
have the same block. The build on GitHub does this too.

### 2. Start the Cluster

```bash
cd examples/local-demo

# Start complete cluster (bootstrap + 3 kernel + 1 member)
docker compose up -d

# View logs
docker compose logs -f

# Check status
docker compose ps
```

### 3. Scale Member Nodes

```bash
# Add 10 member nodes
docker compose up -d --scale node=10

# Each node is a JVM of its own: mind the memory
docker compose up -d --scale node=30
```

### 4. Stop the Cluster

```bash
docker compose down -v
```

## Project Structure

```
local-demo/
├── compose.yaml           # Combined cluster definition
├── bootstrap/
│   └── compose.yaml       # Standalone bootstrap node
├── kernel/
│   └── compose.yaml       # Kernel quorum (needs bootstrap first)
├── nodes/
│   └── compose.yaml       # Scalable members (needs kernel first)
├── Dockerfile             # Node container image
├── pom.xml                # Maven build configuration
└── src/
    ├── main/
    │   ├── java/
    │   │   └── com/hellblazer/delos/demo/
    │   │       ├── DelosNode.java     # Main entry point
    │   │       └── NodeConfig.java    # Environment config
    │   └── resources/
    │       └── logback.xml            # Logging configuration
    └── test/
        └── java/
            └── com/hellblazer/delos/demo/
                └── SmokeTest.java     # Integration tests
```

## Configuration

Environment variables for node configuration:

| Variable | Default | Description |
|----------|---------|-------------|
| `DELOS_NODE_TYPE` | member | Node type: bootstrap, kernel, or member |
| `DELOS_NODE_ID` | auto | Unique node identifier |
| `DELOS_BOOTSTRAP_HOST` | bootstrap | Bootstrap node hostname |
| `DELOS_BOOTSTRAP_PORT` | 9999 | Bootstrap node gRPC port |
| `DELOS_GRPC_PORT` | 9999 | This node's gRPC port |
| `DELOS_METRICS_PORT` | 9090 | Prometheus metrics port |
| `DELOS_FOUNDERS` | bootstrap-0,kernel-1,kernel-2,kernel-3 | Ids of the nodes that form the genesis block, the same on every node. 4, 5, 7, 8, ... of them |
| `DELOS_CARDINALITY` | 10 | Expected cluster size |
| `DELOS_BIAS` | 3 | Fireflies ring bias, 3 or more |
| `DELOS_PBYZ` | 0.1 | Byzantine fault probability |
| `DELOS_GOSSIP_DURATION_MS` | 100 | Gossip interval (ms) |
| `DELOS_SEEDING_TIMEOUT_S` | 30 | Join timeout (seconds) |
| `DELOS_DISCOVERY_PORT` | 8080 | Port of the HTTP endpoints below |
| `DELOS_TRANSACTION_INTERVAL_MS` | 0 | Time between the transactions that the node submits by itself (ms), 0 for none |
| `DELOS_DRAIN_PERIOD_MS` | 500 | Time a stopping node gives to calls in progress (ms) |
| `JAVA_OPTS` | "" | Additional JVM options |

## Keys of the Other Nodes

The demo keeps the key event logs of the other nodes in memory and takes the first valid one that it is shown for a node.
It does not compare it with what others have, and a restart forgets it. `ProcessDomain` does both, and that is what to
start from where stolen keys matter.

## Staged Bootstrap (Alternative)

For fine-grained control, use the separate compose files:

```bash
# Stage 1: Start bootstrap
docker compose -f bootstrap/compose.yaml up -d
docker compose -f bootstrap/compose.yaml logs -f
# Wait for "Bootstrap node is operational"

# Stage 2: Start kernel quorum
docker compose -f kernel/compose.yaml up -d
docker compose -f kernel/compose.yaml logs -f
# Wait for all kernel nodes to be healthy

# Stage 3: Scale member nodes
docker compose -f nodes/compose.yaml up -d --scale node=5
```

## Running Tests

```bash
# Build the Docker image first
./mvnw package -Pdocker -pl examples/local-demo -am -DskipTests

# Run integration tests (requires Docker)
./mvnw test -Pe2e -pl examples/local-demo
```

## Monitoring

### HTTP Endpoints

On the discovery port, 8080:

- `/health` answers `UP`, or `DOWN` with status 503
- `/chain?height=n` gives the height of the chain, whether the node has halted, and the hash of its block `n`

On the metrics port, 9090, `/metrics` answers Prometheus, with next to nothing: the metrics of the modules are recorded in the
node, and not exported yet.

### Container Logs

```bash
# All containers
docker compose logs -f

# Specific container
docker compose logs -f bootstrap
docker compose logs -f kernel1
```

### Health Checks

```bash
# Check container health
docker compose ps

# Detailed health
docker inspect delos-bootstrap --format='{{.State.Health.Status}}'
```

## Node Components

Each container runs `DelosNode` with:

```
┌─────────────────────────────────────────┐
│           Delos Node Container          │
├─────────────────────────────────────────┤
│  ┌─────────────────────────────────┐    │
│  │      Fireflies (Gossip)         │    │
│  │  - Membership view               │    │
│  │  - Ring-based gossip             │    │
│  │  - View change coordination      │    │
│  └─────────────────────────────────┘    │
│                  │                       │
│  ┌─────────────────────────────────┐    │
│  │      CHOAM (Consensus)          │    │
│  │  - Chain of blocks               │    │
│  └─────────────────────────────────┘    │
│                  │                       │
│  ┌─────────────────────────────────┐    │
│  │      Stereotomy (KERI)          │    │
│  │  - Identity management           │    │
│  │  - Key event logs               │    │
│  └─────────────────────────────────┘    │
│                                          │
│  Ports: 9999 (gRPC), 8080 (HTTP),       │
│         9090 (metrics)                  │
└─────────────────────────────────────────┘
```

## Troubleshooting

### Container Won't Start

1. Check if the image is built:
   ```bash
   docker images | grep delos-node
   ```

2. Rebuild if needed:
   ```bash
   ./mvnw package -Pdocker -pl examples/local-demo -am -DskipTests
   ```

### Nodes Not Joining

1. Check bootstrap is healthy:
   ```bash
   docker compose logs bootstrap | tail -20
   ```

2. Verify network connectivity:
   ```bash
   docker compose exec kernel1 ping bootstrap
   ```

3. Increase seeding timeout:
   ```yaml
   environment:
     DELOS_SEEDING_TIMEOUT_S: '120'
   ```

### Out of Memory

Reduce heap size for large clusters:
```yaml
environment:
  JAVA_OPTS: '-Xmx256m -Xms128m'
```

## Development

### Modifying Node Code

1. Make changes to `DelosNode.java` or `NodeConfig.java`
2. Rebuild: `./mvnw package -Pdocker -pl examples/local-demo -DskipTests`
3. Restart: `docker compose down && docker compose up -d`

### Debugging

Enable remote debugging:
```yaml
environment:
  JAVA_OPTS: '-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005'
ports:
  - "5005:5005"
```

## License

GNU Affero General Public License v3.0 - see LICENSE file in repository root.
