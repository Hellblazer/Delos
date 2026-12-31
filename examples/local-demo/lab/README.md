# Measuring a group on several machines

`LabNode` is a Delos node without an application. It writes, rests, records what it sees, and ends by itself. One process
is one member, so a group can be spread over machines. The nodes keep nothing and their keys follow from their names, so
this is for measurements only, on machines that nobody else can reach.

Build the jar, with Java 25 (the first line only once, see the main [README](../../../README.md)):

```bash
./mvnw install -Ppre -DskipTests
./mvnw install -DskipTests -am -pl examples/local-demo
./mvnw package -DskipTests -Pdocker -Ddocker.skip=true -pl examples/local-demo    # target/delos-node.jar
```

On each machine, with the same `members` file (a line `address:port` for each member):

```bash
PBYZ=0.2 DELOS_LAB_WARMUP_S=180 DELOS_LAB_WRITE_S=240 DELOS_LAB_REST_S=60 lab/node.sh members 0 delos-node.jar records/00
```

The number is the line of this member, from 0. Start member 0 some seconds before the others. A member listens at its
address, so that has to be one of the machine itself.

Collect the directories of records in one, and:

```bash
lab/figures.py records       # -v: also when a node had no seat in the committee, or no block for over a second
```

- **Size of the committee:** `PBYZ` decides it, not only the number of members. With 0.1 it is four for up to 13 members. With
  0.2, 7, 10 and 13 members all have a seat. Until the first change of the view all founders have one, whatever `PBYZ` is.
- **Pause between two writes of a member:** `DELOS_LAB_PAUSE_MS`, 500. With 0 a group fills the machines.
- **Resting:** `DELOS_LAB_SLOWEST_PACE_MS`, 1000 by default. With 0 members never rest. One with nothing to send then waits the
  batch interval, `DELOS_LAB_BATCH_MS`, 100, before each of its units, so writes are slow unless that is short. Members that
  rest don't wait for it. Between two of their units is at least `DELOS_LAB_FASTEST_PACE_MS`, 10.
- **How long a committee serves:** `DELOS_LAB_EPOCHS`, 3 by default, and below 50. A busy group of five changes its committee every
  one or two seconds with 3, and a member that loses its seat then waits for the broadcast.
- **Offering a write again:** a write that comes while the committee changes is refused, and offered again after
  `DELOS_LAB_RETRY_MS`, 25 by default (500 up to 0.5.8). Each further pause is longer.
- **What is sent:** each member writes `counters.csv`, and the figures say how many membership digests matched, how many blocks
  came again, and the KB/s of each kind of message, without what gRPC and TLS add.
- **Load:** `DELOS_LAB_WRITERS` write at once in each member, 1 by default. For the most that a group takes, use 0 for the pause
  and more and more writers, and see where the writes a second stop growing. `DELOS_LAB_PAYLOAD` is the size, 256 bytes.
- **Large committees need processors and time to warm up.** 13 members on one machine with 4 cores made a block every few
  seconds for the first four minutes, and only then came up to speed. If `machine` in the figures is near 100%, the run
  shows the processors and not the network.
- **Gossip:** Delos's defaults, unless `DELOS_LAB_ORDERING_MS` or `DELOS_LAB_BROADCAST_MS` is given. That of Fireflies is
  `DELOS_GOSSIP_DURATION_MS`, 50.
- **Idle cost:** `DELOS_LAB_WRITE_S=60 DELOS_LAB_REST_S=300`. For a profile: `JAVA_OPTS=-XX:StartFlightRecording=filename=node.jfr`.
