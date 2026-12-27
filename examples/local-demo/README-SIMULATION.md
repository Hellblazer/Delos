# Delos 168-Hour Simulation Framework

Runs the [local demo](README.md) for hours or days, and checks that all nodes keep the same growing chain.

## Overview

- **Chain checks:** every node must have the same chain, and it must keep growing on each of them
- **Any length and size:** by default 168 hours and 100 nodes. The run on GitHub every week has 1 hour and 10 nodes
- **Heap dumps and logs** of the nodes, and a report
- **Workflows** for GitHub Actions

The classes for fault injection (network partitions, node churn, resource exhaustion) are there, but the simulation does
not run them yet: its phases have their names only. The nodes also don't export their metrics yet, so what depends
on those has nothing to show: the dashboards, the rules in Prometheus, the comparison with a baseline, and the performance
numbers in the report.

## Quick Start

### Local Execution (Manual)

1. **Build the project:**
   ```bash
   cd examples/local-demo
   ./mvnw clean package -Pdocker
   ```

2. **Start cluster (10 nodes for testing):**
   ```bash
   docker compose -f compose-simulation.yaml up -d --scale node=6
   ```

3. **Run short simulation (1 hour):**
   ```bash
   ./mvnw exec:java -Psimulation \
     -Dsimulation.duration.hours=1 \
     -Dsimulation.nodeCount=10 \
     -Dsimulation.enableHeapDumps=true
   ```

4. **View results:**
   ```bash
   open simulation-results/reports/simulation-report.html
   ```

5. **Cleanup:**
   ```bash
   docker compose -f compose-simulation.yaml down -v
   ```

### CI/CD Execution (GitHub Actions)

#### Short Validation (1 hour)
Runs weekly on `main` (Sundays, 07:17 UTC). The scheduled run is skipped when a run has already passed on the latest
commit. To run it by hand, for example before a release:

```bash
gh workflow run simulation-short.yml
```

#### 5-Hour Soak Test
Manual trigger. GitHub ends a job on its own runners after 6 hours, so this is the longest run there:

```bash
gh workflow run simulation-5h.yml
```

#### Longer Runs on a Machine of Your Own
Builds, starts the cluster, runs and stops the cluster, for example 24 hours with 50 nodes. The exit code is that of the
simulation:

```bash
nohup examples/local-demo/simulate.sh 24 50 > simulation.log 2>&1 &
```

A node takes up to 1280 MB of memory. The folder must be one that Docker may share with containers (on a Mac, one below the
home folder), and Docker needs free disk: nodes on a full disk stop with errors that do not name it.

#### Full 168-Hour Simulation
By hand with `simulate.sh 168 100`, or as a workflow, which **requires a self-hosted runner** (see setup below):

```bash
gh workflow run simulation-168h.yml \
  --field node_count=100 \
  --field enable_heap_dumps=true \
  --field notify_slack=true
```

## Configuration

### System Properties

The simulation orchestrator accepts the following system properties:

| Property | Default | Description |
|----------|---------|-------------|
| `simulation.duration.hours` | 168 | Simulation duration in hours |
| `simulation.duration.minutes` | | Simulation duration in minutes, instead of the hours |
| `simulation.nodeCount` | 100 | Total number of nodes (min 4 for BFT) |
| `simulation.enableHeapDumps` | `true` | Enable periodic heap dumps |
| `simulation.prometheusUrl` | `http://localhost:9090` | Prometheus endpoint for metrics |
| `simulation.composeFile` | `compose-simulation.yaml` | Docker Compose file to use |
| `simulation.resultsDir` | `simulation-results` | Where the reports and logs go |

### What makes a run fail

The nodes submit a transaction every second (`DELOS_TRANSACTION_INTERVAL_MS`), and each answers
`GET /chain?height=n` on its discovery port with its height, whether it has halted, and the hash of its block `n`. The
simulation asks all of them at every health check. It stops at once, writes its reports and ends with exit code 1 when

- not every node has a chain 15 minutes after the start,
- two nodes have different blocks at the same height,
- a node has halted, or
- a node does not answer, or its chain does not grow, for 5 minutes.

At the end it reads the logs of the nodes, and fails if one of them has logged an error.

### Example: Custom 48-hour run with 50 nodes

```bash
./mvnw exec:java -Psimulation \
  -Dsimulation.duration.hours=48 \
  -Dsimulation.nodeCount=50 \
  -Dsimulation.enableHeapDumps=false \
  -Dsimulation.prometheusUrl=http://localhost:9091
```

## Docker Compose Files

### `compose.yaml`
- Standard cluster for manual testing and development
- Memory: 256MB per node
- No volume mounts for simulation data
- Use for quick tests and development

### `compose-simulation.yaml`
- Extended configuration for long-running simulations
- Memory: 512MB per node (increased for stability)
- Volume mounts for heap dumps, checkpoints, and metrics
- JMX monitoring enabled on port 9010
- Heap dumps on OOM with auto-exit
- 30-day Prometheus retention (vs 7 days in standard)

## Monitoring

Prometheus is on http://localhost:9091 and Grafana on http://localhost:3000 (admin / delos). They run, and see which nodes
answer. The rules in `monitoring/prometheus/rules/` and the dashboard are for metrics that the nodes don't export yet.

## Results and Artifacts

### Directory Structure

```
simulation-results/
├── reports/
│   ├── simulation-report.html    # Interactive HTML report
│   ├── simulation-report.json    # Machine-readable JSON
│   └── simulation-report.md      # Markdown summary
├── metrics/
│   ├── baseline.json             # Baseline metrics (first 2h)
│   └── snapshots/                # Periodic metric snapshots
├── logs/
│   ├── orchestrator.log          # Orchestrator logs
│   └── docker-compose.log        # All container logs
└── EXECUTIVE_SUMMARY.md          # High-level summary

simulation-data/
├── heapdumps/                    # Heap dumps (if enabled)
├── checkpoints/                  # State checkpoints
└── metrics/                      # Raw Prometheus data
```

The report has the phases, the results of the checks, and the events. A section on performance is there as well, and
is empty or without meaning until the nodes export metrics.

## Self-Hosted Runner Setup

The 168-hour simulation requires a self-hosted runner due to GitHub-hosted runner timeout limits (360 minutes max).

### Hardware Requirements

- **CPU:** 16+ cores recommended
- **Memory:** 64GB+ for 100-node cluster
- **Disk:** 100GB+ free space (logs, metrics, heap dumps)
- **Network:** Stable connection (avoid WiFi)

### Installation

1. **Install GitHub Actions Runner:**

   ```bash
   # Create runner directory
   mkdir -p ~/actions-runner && cd ~/actions-runner

   # Download latest runner
   curl -o actions-runner-linux-x64-2.311.0.tar.gz \
     -L https://github.com/actions/runner/releases/download/v2.311.0/actions-runner-linux-x64-2.311.0.tar.gz

   # Extract
   tar xzf ./actions-runner-linux-x64-2.311.0.tar.gz

   # Configure (follow prompts)
   ./config.sh --url https://github.com/Hellblazer/Delos --token YOUR_TOKEN

   # Install as service
   sudo ./svc.sh install
   sudo ./svc.sh start
   ```

2. **Verify Docker installed:**

   ```bash
   docker --version
   docker compose version
   ```

3. **Configure runner labels:**

   Add label `self-hosted` and `simulation` to the runner in GitHub settings.

4. **Test runner:**

   ```bash
   # Check runner status
   ./svc.sh status

   # View logs
   journalctl -u actions.runner.* -f
   ```

### Maintenance

- **Monitor disk usage:** Cleanup old simulation results periodically
- **Check Docker health:** `docker system df` and prune unused images
- **Update runner:** Follow GitHub's update procedure
- **Rotate logs:** Configure log rotation for runner logs

## Troubleshooting

### Simulation Fails to Start

**Symptom:** Docker Compose fails to start cluster

**Solutions:**
1. Check Docker is running: `docker info`
2. Verify compose file: `docker compose -f compose-simulation.yaml config`
3. Check available resources: `docker system df`
4. Clean up old containers: `docker compose down -v && docker system prune -f`

### A Node Uses Too Much Memory

1. Look at the heap dumps in `simulation-data/heapdumps/`, for example with MAT or VisualVM
2. Raise the heap and the limit of the container in `compose-simulation.yaml`
3. Run fewer nodes

### The Chain Stops

1. Compare `/chain` of the nodes, and see which of them has halted or is behind
2. Read their logs: `docker compose -f compose-simulation.yaml logs bootstrap`
3. Check that the containers reach each other, and that the disk is not full

### Cluster Health Check Fails

**Symptom:** Bootstrap node fails health check

**Solutions:**
1. Check bootstrap logs: `docker compose logs bootstrap`
2. Verify port 8080 is accessible: `curl http://localhost:8080/health`
3. Increase `start_period` in health check (currently 60s)
4. Check for port conflicts: `lsof -i :8080`

### Workflow Timeout (GitHub Actions)

**Symptom:** GitHub Actions workflow times out before completion

**Solutions:**
1. **168h simulation:** Must use self-hosted runner (see setup above)
2. **5h simulation:** Cannot be longer on a GitHub runner. Use `simulate.sh` for longer runs
3. **1h simulation:** Check cluster startup time; may need more time for scaling

### Missing Artifacts

**Symptom:** Reports or metrics not generated

**Solutions:**
1. Check orchestrator logs: `cat simulation-results/logs/orchestrator.log`
2. Verify Prometheus is running: `curl http://localhost:9091/-/healthy`
3. Ensure simulation completed without crash
4. Check file permissions on `simulation-results/` directory

## CI/CD Integration Details

### Artifact Retention

| Workflow | Reports | Metrics | Heap Dumps | Logs |
|----------|---------|---------|------------|------|
| 1h (short) | 30 days | 30 days | N/A | 7 days |
| 5h (soak) | 90 days | 90 days | 30 days | 30 days |
| 168h (full) | 365 days | 365 days | 90 days | 90 days |

### Workflow Triggers

- **Short (1h):** Weekly on `main` if it has new commits, or manual trigger via `workflow_dispatch`
- **Soak (5h):** Manual trigger via `workflow_dispatch`
- **Full (168h):** Manual trigger via `workflow_dispatch` (requires self-hosted runner)

### Notifications

Configure Slack notifications for 168h runs:

1. Create Slack webhook URL
2. Add to GitHub secrets: `SLACK_WEBHOOK_URL`
3. Enable in workflow: `notify_slack=true`

### GitHub Pages Publishing

Results from 168h runs are automatically published to GitHub Pages at:

```
https://Hellblazer.github.io/Delos/simulation-168h/<run-number>/
```

## Development and Testing

### Running Unit Tests

```bash
# Run all simulation tests
./mvnw test -pl examples/local-demo

# Run specific test
./mvnw test -Dtest=SimulationOrchestratorTest -pl examples/local-demo
```

### Debugging

```bash
# Run with debug logging
./mvnw exec:java -Psimulation -X \
  -Dsimulation.duration.hours=1

# Attach debugger (port 5005)
./mvnw exec:java -Psimulation \
  -Dexec.args="-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=5005"
```

### Local Docker Build

```bash
# Build Docker image locally
cd examples/local-demo
./mvnw package -Pdocker

# Verify image
docker images | grep delos-node

# Test single node
docker run --rm -p 8080:8080 delos-node:latest
```

## FAQ

**Q: Can I run 168h simulation on GitHub-hosted runners?**

A: No. GitHub-hosted runners have a 6-hour timeout limit. Run `simulate.sh` on a machine of your own, or use a self-hosted runner.

**Q: How much disk space does a 168h run use?**

A: Approximately 50-100GB depending on:
- Heap dump frequency
- Prometheus metric resolution
- Log verbosity

**Q: Can I pause and resume a simulation?**

A: Not currently supported. Simulations must run continuously.

**Q: What happens if the simulation crashes?**

A: The orchestrator captures all logs and artifacts up to the crash point. These are uploaded as workflow artifacts for analysis.

**Q: Can I run multiple simulations in parallel?**

A: No. Each simulation requires exclusive access to Docker Compose resources and ports.

## Support

For issues and questions:
- **GitHub Issues:** https://github.com/Hellblazer/Delos/issues
- **Tag:** `simulation`, `168h-simulation`
- **Documentation:** This file and inline JavaDoc

## License

Copyright (c) 2026, Hal Hildebrand.
All rights reserved.
GNU Affero General Public License
For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
This file is part of the Delos Distributed Systems Framework.
