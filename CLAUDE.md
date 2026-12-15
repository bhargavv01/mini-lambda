# Mini-Lambda: a self-hosted serverless platform

## What this is
A single-machine "AWS Lambda" clone. Users upload a Python function and invoke it over HTTP.
The platform runs each function inside a Docker container and manages warm pools,
scale-to-zero, concurrency limits, timeouts, resource limits and per-invocation logs.

This is a portfolio project for SDE internship interviews. The owner is a final-year student
who is a BEGINNER in Spring Boot (knows basic REST controllers and JPA) and will have to
explain every part of this code in interviews without AI help later. Optimise for
clarity and explainability over cleverness.

## Tech stack (do not change without asking)
- Java 21, Spring Boot 3.x, Maven wrapper (./mvnw)
- Spring Web, Spring Data JPA, Spring Boot Actuator, Bean Validation
- PostgreSQL (via docker-compose.yml) with Flyway migrations
- docker-java (com.github.docker-java) with the httpclient5 transport to talk to Docker
- `docker exec` (through docker-java) to call the agent inside function containers, because `--network none` rules out HTTP from the host (see docs/DESIGN.md)
- Virtual threads for invocation handling
- Testcontainers + JUnit 5 for tests
- Runtime agent inside function containers: small Python 3.12 HTTP server (stdlib only), image based on python:3.12-slim

## Architecture
- `FunctionController`: POST /functions (multipart: code .py file, name, handler, memoryMb, timeoutMs), GET /functions, GET /functions/{name}, DELETE /functions/{name}
- `InvokeController`: POST /invoke/{name}, which passes the JSON body to the handler and returns its result
- `InvocationController`: GET /functions/{name}/invocations, history with duration, cold/warm, status, logs
- `PoolManager`: one pool per function. Each container has a state machine:
  STARTING -> IDLE <-> BUSY -> STOPPING. All state transitions use atomic compare-and-set (AtomicReference)
  so two requests can never claim the same container and the reaper can never kill a claimed container.
- Concurrency: per-function max concurrency; extra requests wait in a bounded queue; return 429 when the queue is full.
  Never start more containers than the cap (avoid thundering herd on cold start).
- `Reaper` (@Scheduled): stops containers idle longer than the configured idle timeout -> scale to zero.
- `ContainerRuntime`: the only class that talks to docker-java (wrap it so the rest of the code is testable).
- Runtime agent: imports the user's handler ONCE at container start (so warm calls skip the import), exposes
  POST /invoke, captures stdout/stderr per invocation and returns {result, logs, error}.
- Function code is stored on disk under a configurable directory and mounted read-only into the container.

## Isolation and limits (every function container)
- --network none (the platform talks to the container through a mechanism that still works without network; explain the chosen approach in DESIGN.md)
- memory limit, CPU limit, pids limit, read-only root filesystem, non-root user
- platform-side timeout per invocation; on timeout KILL the container (never reuse a possibly stuck container)
- detect OOM kills via container inspect and record them on the invocation

## Persistence
- Tables: functions, invocations (id, function, started_at, duration_ms, cold_start boolean, status, error, logs)
- Record every invocation, including failures, timeouts and OOMs.

## Rules for working on this repo
1. Work milestone by milestone. Before coding, give a short plan. After coding, RUN it and verify it end to end (build, tests, curl) before saying it is done.
2. Comment the WHY, not just the what, especially for concurrency, Docker and Spring annotations. Assume the reader is a Spring beginner.
3. Keep classes small and names obvious. No unnecessary abstractions, no Lombok magic that hides behaviour.
4. Write tests for the pool state machine and concurrency (e.g. 50 parallel invocations) and for timeouts.
5. Commit after each milestone with a clear message.
6. Keep `docs/DESIGN.md` up to date: architecture diagram (ASCII or Mermaid), request flow, every design decision with its trade-off, race conditions and how they are prevented.
7. Never invent benchmark numbers. Performance numbers only come from measurements the owner runs.
8. Out of scope for now: multi-node, languages other than Python, per-function pip dependencies, a web UI (Swagger/OpenAPI is enough).

## Docs to produce by the end
- `README.md`: what it is, architecture diagram, how to run (docker compose up + ./mvnw spring-boot:run), example curl commands
- `docs/DESIGN.md`: see rule 6
- `docs/INTERVIEW-PREP.md`: likely interview questions about this project, Spring Boot (DI, bean lifecycle, @Transactional, auto-configuration), Java concurrency, Docker isolation (namespaces, cgroups, why Docker is not a strong sandbox, Firecracker), each with a concise answer that points to the relevant code
- `docs/NEXT-STEPS.md`: step-by-step guide the owner will follow WITHOUT AI:
  1. cold-start optimisations to implement and benchmark (baseline vs slim pre-built image vs warm reuse vs pre-warmed generic containers vs pause/unpause), with how to measure p50/p95 using k6 and a results table template
  2. deploying on AWS EC2 (instance type, Docker install, security groups, running the app)
  3. small features to add yourself to prove understanding (e.g. metrics endpoint, per-function min warm instances)
