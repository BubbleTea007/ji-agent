# Contributing to `ji-agent`

Thank you for your interest in contributing to `ji-agent`!

## Prerequisites

* **JDK 21+** (CI verifies on Temurin 21 and 25 across Linux and Windows)
* No global Maven installation is required — always use the repository wrapper `./mvnw` (`mvnw.cmd` on Windows).

## Architecture & Engineering Invariants

Before designing or submitting changes, read **[AGENTS.md](AGENTS.md)**. It defines the non-negotiable engineering constraints enforced by our [ArchUnit suite](arch-tests/src/test/java/io/github/bubbletea007/ji/arch/ArchitectureTest.java):

1. **Single-dependency core**: `ji-agent-core` depends only on Jackson 3 (`tools.jackson.core:jackson-databind`), with zero file/process I/O, zero SLF4J, and zero third-party types in any public signature.
2. **Acyclic 4-package core DAG**: `ji.ai -> ji.core -> {ji.session, ji.middleware}`, where `ji.middleware` uses only `public` APIs of `ji.ai` and `ji.core`.
3. **Mutually independent optional modules**: `ji-workspace`, `ji-skills`, `ji-codemode`, `ji-mcp`, `ji-acp`, `ji-eval`, and `ji-spring-boot-starter` never cross-couple, and no package is split across modules (`ji-agent` is a zero-source umbrella aggregating `core` + `workspace` + `skills`).
4. **No `.internal` subpackages**: hide implementation details using package-private visibility and `public final` concrete classes.

## Local Build, Formatting & Verification

Code formatting (4-space indentation, 120-column line width, strict import ordering via Palantir Java Format) is enforced by Spotless on every build.

Before opening a Pull Request, run:

```bash
# 1. Apply Spotless formatting across all modules
./mvnw -pl ji-agent-core,ji-workspace,ji-skills,ji-agent,ji-codemode,ji-mcp,ji-acp,ji-eval,ji-spring-boot-starter,examples,arch-tests \
  com.diffplug.spotless:spotless-maven-plugin:3.12.0:apply

# 2. Run all unit tests, integration tests, JaCoCo, ArchUnit rules, and Spotless verification
./mvnw clean verify
```

## Pull Request Checklist

* Focused scope: solve one problem cleanly without unrelated refactoring.
* Tests included: cover edge cases, cancellation/concurrency paths (use virtual-thread executors on test `HttpServer` instances to prevent deadlocks), and both `SESSION` and `STATELESS` modes for MCP transport changes.
* Documentation updated: keep English and Simplified Chinese (`*.zh-CN.md`) user guides in sync when changing public APIs or `JiProperties`.
