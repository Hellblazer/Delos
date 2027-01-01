# Delos

Delos is a set of Java libraries for Byzantine fault-tolerant distributed systems: decentralized identity, group membership, consensus, and an SQL database that is replicated on top of them.

**It is a hobby project.** Nobody runs it in production, nobody outside the project has audited it, and versions are not compatible with each other. It is tested, and fun to work on, but do not trust it with anything that matters.

[![Build Status](https://github.com/Hellblazer/delos/actions/workflows/maven.yml/badge.svg)](https://github.com/Hellblazer/Delos/actions)

**Current version**: `0.5.10-SNAPSHOT`

**Site**: [hellblazer.github.io/Delos](https://hellblazer.github.io/Delos/) explains the modules one by one, with figures to try

> Not A Coin Platform™ — Delos is a distributed database, not a cryptocurrency.

## What is in it

* **Cryptography**: digests, signatures and identifiers that name their own algorithm; Bloom filters
* **Identity**: KERI identifiers, key rotation, a distributed hash table for key logs, admission of new members
* **Networking**: gRPC over mutual TLS, with certificates made from the KERI identifiers
* **Membership**: Fireflies, with views that the members agree on
* **Consensus**: Ethereal, an implementation of Aleph-BFT, and CHOAM, which makes a chain of blocks with changing committees
* **State**: an H2 database on each member that executes the blocks, and Liquibase migrations
* **Access control**: Delphinius, in the style of Google's Zanzibar
* **Witness receipts** for key events. Experimental
* **Child domains** for tenants, in GraalVM isolates. Unfinished, and not worked on

## What works, and what does not

- The modules from cryptography to sql-state, and the node that ties them together (`ProcessDomain`), work in the tests: groups of members in one process, over real sockets, with members that stop, lag, restart and lie. The [Docker demo](examples/local-demo/README.md) runs the layers up to CHOAM in containers, and a simulation of it runs every week that has new commits.
- Child domains are unfinished: they start, but those of different hosts form no group. [Known issues](docs/known-issues.md) has what to use for tenants instead.
- All members of a group have to run the same build. Changing the version means starting with empty stores. See [changing the version](docs/UPGRADE_PROCEDURES.md).
- There are no installers, configuration files or administration tools, and no numbers for load or latency.

## Documentation

- [**Quick start for developers**](docs/DEVELOPER_QUICKSTART.md)
- [**Architecture**](docs/ARCHITECTURE.md)
- [**API reference**](docs/API_REFERENCE.md), with examples that are compiled as tests
- [**Running Delos**](docs/RUNNING.md)
- [**Threat model**](docs/SECURITY_THREAT_MODEL.md)
- [**Decision records**](docs/adr/)
- [**Contributing**](CONTRIBUTING.md)
- [**All pages**](docs/INDEX.md)

---

## Modules

Each module is a Maven module under the source root with its own README.md.

**Core Infrastructure**
* [Cryptography](cryptography/README.md) - Self-describing digests, signatures, identifiers; Bloom filters; utilities
* [Protocols](protocols/README.md) - GRPC MTLS fundamentals, rate limiters, service routing
* [Memberships](memberships/README.md) - Membership model, Context abstraction, GRPC routers, gossip patterns

**Identity & Security**
* [Stereotomy](stereotomy/README.md) - KERI implementation; KEL, KERL, key and identity management
* [Stereotomy Services](stereotomy-services/README.md) - GRPC services and Protobuf interfaces for KERI
* [Thoth](thoth/README.md) - Distributed hash table for KERI key management
* [Gorgoneion](gorgoneion/README.md) - Identity bootstrapping
* [Gorgoneion Client](gorgoneion-client/README.md) - Identity bootstrap client

**Consensus & State**
* [Fireflies](fireflies/README.md) - Byzantine membership service; virtually synchronous views; secure overlay
* [Ethereal](ethereal/README.md) - Aleph BFT; asynchronous atomic broadcast (consensus)
* [CHOAM](choam/README.md) - Committee-based replicated state machines; causal ordering on linear logs
* [Sql-State](sql-state/README.md) - JDBC-accessible SQL state machines on CHOAM

**Application Layer**
* [Delphinius](delphinius/README.md) - Zanzibar-style relation-based access control
* [Model](model/README.md) - A node made of the other modules; child domains (unfinished)
* [Tron](tron/README.md) - Finite state machine framework using Java Enums

**Specialized Services**
* [Witness-Service](witness-service/README.md) - Receipts for key events, experimental

**Platform & Storage**
* [Schemas](schemas/README.md) - Liquibase SQL definitions
* [Deterministic H2](h2-deterministic/README.md) - Deterministic H2 SQL database
* [Modified Liquibase](liquibase-modified/README.md) - Modified Liquibase with deterministic behavior
* [Isolates](isolates/README.md) - Child domains in GraalVM isolates (unfinished)
* [Isolate Functional Testing](isolate-ftesting/README.md) - Tests of the native library

## Contributing

Contributions are welcome! Before submitting:
1. Build with `./mvnw clean install` and verify tests pass
2. Run tests for modified modules: `./mvnw test -pl <module>`
3. Format code using project conventions
4. Reference related issues/ADRs in commit messages
5. Ensure no secrets (keys, tokens) are committed

For major changes, please open an issue first to discuss the approach.

---

## Administration & Setup

### Quick Start

```bash
# First-time setup (one-time, ~5 min)
./mvnw clean install -Ppre -DskipTests

# Subsequent builds
./mvnw clean install

# Run tests (small test suite by default)
./mvnw test

# Full test suite (requires 8+ GB RAM)
./mvnw clean install -Dlarge_tests=true
```

**Requirements**: JDK 25+, Maven 3.9.3+ (mvnw included)

### Building

The `mvnw` Maven wrapper is included; no separate Maven installation required. The build uses two Maven profiles:

**Pre-profile (one-time setup)**
```bash
./mvnw clean install -Ppre -DskipTests
```
Builds the deterministic SQL module (`h2-deterministic`) which must be installed in your local repository once. After this, standard builds don't need this profile.

**Isolates profile (optional)**
```bash
./mvnw clean install -Pisolates
```
Includes the unfinished child domains in GraalVM isolates (requires GraalVM 25).

**Building a single module**
```bash
./mvnw install -am -pl <module-name>
```
`-am` builds the modules that it needs as well, `-amd` those that need it.

> **Note**: The `install` goal is required for all builds since modules depend on each other via the local Maven repository.

### Optional: GraalVM Support

Install [GraalVM 25](https://www.graalvm.org/latest/docs/getting-started/) for the `isolates` profile. On macOS with Apple Silicon, use [Homebrew](https://github.com/graalvm/homebrew-tap).

### Using Delos Modules

Delos modules are published to **GitHub Packages** for consumption by external projects.

#### Consuming from GitHub Packages

Add to your project's `pom.xml`:

```xml
<repositories>
  <repository>
    <id>github</id>
    <name>GitHub Packages</name>
    <url>https://maven.pkg.github.com/Hellblazer/Delos</url>
  </repository>
</repositories>

<pluginRepositories>
  <pluginRepository>
    <id>github</id>
    <name>GitHub Packages</name>
    <url>https://maven.pkg.github.com/Hellblazer/Delos</url>
  </pluginRepository>
</pluginRepositories>

<dependencies>
  <dependency>
    <groupId>com.hellblazer.delos</groupId>
    <artifactId>fireflies</artifactId>
    <version>0.5.9</version>
  </dependency>
  <dependency>
    <groupId>com.hellblazer.delos</groupId>
    <artifactId>stereotomy</artifactId>
    <version>0.5.9</version>
  </dependency>
</dependencies>
```

> **Note**: The `<pluginRepositories>` section is required for resolving Liquibase plugin schemas. Maven plugins are not resolved from regular repositories.

#### Authenticating with GitHub Packages

Create a personal access token (PAT) with `read:packages` scope at [GitHub Settings → Developer Settings](https://github.com/settings/tokens). Then add to `~/.m2/settings.xml`:

```xml
<servers>
  <server>
    <id>github</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>YOUR_PERSONAL_ACCESS_TOKEN</password>
  </server>
</servers>
```

Alternatively, use environment variables:
```bash
export GITHUB_ACTOR=your_username
export GITHUB_TOKEN=your_pat_token
./mvnw clean deploy
```

#### Publishing Releases

Delos uses GitHub Packages for both snapshot and release deployments:

**Deploy snapshot builds** (automatic on main branch via CI)
```bash
./mvnw clean deploy
```

**Create a release** (GitHub Actions recommended)

Navigate to **Actions → Release → Run workflow** and provide:
- **Release version**: e.g., `0.1.0`
- **Next development version**: e.g., `0.1.1-SNAPSHOT`

The workflow automatically:
- Updates `pom.xml` versions in all modules
- Updates README.md with the released version
- Builds, tests, and verifies the release
- Commits and creates git tag
- Publishes artifacts to GitHub Packages
- Creates GitHub Release with auto-generated release notes
- Resets to next development version

**Available modules for consumption**:
- `fireflies` — Byzantine fault-tolerant membership
- `stereotomy` — KERI decentralized identity and key management
- `choam` — Consensus and replicated state machine
- `ethereal` — Aleph-BFT consensus
- `sql-state` — SQL state machine over JDBC
- And 15+ more. See [Modules section](#modules) above.

### Code Generation & Architecture

**Protobuf/GRPC**: All serialization and inter-process communication use Protocol Buffers and gRPC. Code generation happens in the `grpc` module (output: `grpc/target/generated-sources/`). IDE Maven integration sometimes requires manual regeneration via **Maven → generate-sources**.

**JOOQ**: SQL DSL code generation occurs in modules that define schemas (output: `{module}/target/generated-sources/jooq/`). This integrates cleanly with IDEs.

**Generated sources** are cleaned during `mvn clean` and must be regenerated. The build-helper plugin handles including them in compilation paths automatically.

### IDE Integration

#### Important: h2-deterministic Module

The `h2-deterministic` module uses package shading and **must not be imported** into your IDE. This module:
- Must be built once via `./mvnw clean install -Ppre -DskipTests`
- Can then be excluded from IDE imports (it's installed in your local Maven repository)
- Will cause compilation errors if imported into Eclipse/IntelliJ

**Setup**:
```bash
# First-time: Build deterministic SQL module from command line
./mvnw clean install -Ppre -DskipTests

# Then: Import remaining Delos modules into IDE (exclude h2-deterministic)
# Build/test from command line first with -DskipTests to warm up cache
./mvnw clean install -DskipTests
```

#### Eclipse M2E + os-maven-plugin

If Eclipse M2E can't resolve `${os.detected.classifier}`, download the [os-maven-plugin JAR](https://repo1.maven.org/maven2/kr/motd/maven/os-maven-plugin/1.7.0/os-maven-plugin-1.7.0.jar) and place it in `<ECLIPSE_HOME>/dropins`.

#### Code Generation & IDE Sync

Because Delos uses GRPC/Proto and JOOQ code generation, IDEs occasionally need a manual sync:
- **Eclipse**: Select top-level project → **Run As → Maven generate-sources**
- **IntelliJ**: Right-click pom.xml → **Run Maven → generate-sources**
- **After updates**: Build from command line first (`./mvnw clean install -DskipTests`), then refresh IDE

> The `build-helper` plugin automatically configures generated source directories; no manual configuration needed.

### Testing

```bash
# The standard tests
./mvnw test

# Larger groups in the same tests, needs 8 GB of memory or more
./mvnw test -Dlarge_tests=true

# Smaller groups also in the few tests that take the large ones by default
./mvnw test -Dlarge_tests=false
```

With `CI=true` in the environment, some tests take smaller groups and other time limits. The [testing guide](docs/TESTING_GUIDE.md) has more.

**Metrics**: Fireflies, the gossip in memberships, Ethereal, CHOAM, Thoth and the witness service record through Micrometer, if the application gives them a registry.

## License

See [LICENSE](LICENSE) file in the repository.
