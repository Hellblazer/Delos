# Code Quality

How new code should look. Older code does not follow all of it. Change that where you work on it anyway.

## Threads

- Prefer what `java.util.concurrent` has: atomics for one value, `ConcurrentHashMap` for a shared map, a queue between producer and
  consumer
- Where several values change together, use a `ReentrantLock` or `ReentrantReadWriteLock`, and release it in a `finally`. New
  code doesn't use `synchronized`. Older code does in many places
- Two calls of a concurrent collection are not atomic together. Use `computeIfAbsent`, `putIfAbsent` and the like
- Don't call other members, or code that is handed in, with a lock held
- Take several locks in one order. `headLock` and `viewStateLock` of CHOAM are never held together
- Virtual threads are used throughout. Don't pool them

Say in the Javadoc what a class promises about threads, if it promises anything.

## What all members execute

Code that a transaction runs has to give the same result on every member. Not allowed there:

- the clock, random numbers without the seed of the block, generated identifiers
- the order of a `HashMap` or `HashSet`, `hashCode()` of an object without its own, anything with a memory address
- files, the environment, the size of the memory
- threads that race for the result

See [What Can Make the Members Differ](../h2-deterministic/RISKS.md) for SQL.

## Errors

See [Exceptions and Faulty Members](BYZANTINE_EXCEPTION_HANDLING.md).

## Style

- Java 25. Use records, sealed interfaces, pattern matching and `var` where they make it shorter
- 4 spaces, lines of about 120 characters
- Classes `PascalCase`, methods and fields `camelCase`, constants `UPPER_SNAKE_CASE`
- Logging with SLF4J and placeholders: `log.debug("Refused: {} on: {}", what, member.getId())`
- Metrics with Micrometer
- Prefer immutable objects. Copy the collections that a constructor takes

A comment says why. Name what the next reader would otherwise get wrong, not what the code says already. Don't claim more than a
test shows.

Every source file begins with

```java
/*
 * Copyright (c) <current year>, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
```

## Modules

How they fit together is in [ARCHITECTURE.md](ARCHITECTURE.md). A lower module doesn't depend on a higher one, and there are no cycles.
All Protobuf definitions are in `grpc`. Versions of libraries belong in the parent POM, where the enforcer checks that
they converge.

## Tests

See [TESTING_GUIDE.md](TESTING_GUIDE.md). A fix comes with a test that fails without it.

## Before a merge

- It does what it says, and a test shows it
- The tests of the module pass, and of those that depend on it if it is a lower one
- What is shared between threads is safe, and what a transaction runs gives the same on all members
- The README and the decision records still say what is true
