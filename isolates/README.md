# Delos Isolates

This module produces the Demesne GraalVM native shared library for the Delos stack: a `DelegatedDomain` in an isolate of
its own, with its own heap, inside the process of its host.

It is part of the child domains, which are unfinished and not worked on. See [known issues](../docs/known-issues.md).

## Build and test

Needs GraalVM 25, with `JAVA_HOME` and `GRAALVM_HOME` set to it.

```bash
./mvnw install -Pisolates -DskipTests
./mvnw test -Pisolates -pl isolates          # the same classes on a JVM
./mvnw test -Pisolates -pl isolate-ftesting  # the native library, loaded by a JVM
```

## How it works

- `JniBridge` in the model module is the side of the host. One thread makes all its calls, as a thread of an isolate
  belongs to the thread that created it.
- `DemesneIsolate` has the entry points. An exception that left one would end the process of the host, so each error is
  thrown in the host instead, as an `IllegalStateException` with the trace of the isolate in its message.
- Sockets are Netty's NIO channels ([ADR-0012](../docs/adr/0012-unix-domain-socket-architecture.md)).
- A `logback.xml` in the working directory sets up the log of the isolate.

## Reachability metadata

The image is built with `--exact-reachability-metadata`: reflection or a resource that is not in
`src/main/resources/META-INF/native-image/reachability-metadata.json` fails, also when it does not exist. After a change
that brings new reflection, record it and merge what is new into that file, without the classes of the tests:

```bash
JAVA_TOOL_OPTIONS=-agentlib:native-image-agent=config-output-dir=$PWD/isolates/target/agent/{pid} \
  ./mvnw test -Pisolates -pl isolates -Dtest='DemesneTest,FireFliesTest'
```

To see all that is missing at once, build with `NATIVE_IMAGE_OPTIONS=-R:MissingRegistrationReportingMode=Warn`.
