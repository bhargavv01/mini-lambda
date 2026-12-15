# Mini-Lambda

A self-hosted, single-machine serverless platform, like a small AWS Lambda. You upload a Python
function and invoke it over HTTP, and the platform runs it in an isolated Docker container.

**Status: milestone 2.** You can manage and invoke functions and see their history. Every invocation
still starts a new container: the warm pool, scale-to-zero and concurrency limits come next.
[docs/DESIGN.md](docs/DESIGN.md) has the architecture, the design decisions and what is planned.

## Architecture

```mermaid
flowchart LR
    Client -->|HTTP| App[Spring Boot app]
    App -->|metadata| DB[(PostgreSQL)]
    App -->|code files| Disk[(data/functions)]
    App -->|docker exec| C[Function containers]
    Disk -->|read-only mount| C
```

## Requirements

- **JDK 21.** Check with `java -version`. With an older JDK the build fails with
  `release version 21 not supported`. If you have several JDKs, set `JAVA_HOME` to the JDK 21 folder.
- **Docker**, running. It runs the functions, PostgreSQL and the tests.

Maven is not needed: the `mvnw` wrapper script downloads it.

## Run

```bash
docker build -t mini-lambda-runtime runtime   # once, and again after changing runtime/
docker compose up -d --wait
./mvnw spring-boot:run
```

On Windows PowerShell use `.\mvnw.cmd` instead of `./mvnw`. The app listens on http://localhost:8080.

Stop the app with Ctrl+C and the database with `docker compose down`
(add `-v` to delete its data as well).

## Try it

On Windows use Git Bash for these, because PowerShell 5 removes the quotes inside the JSON.
Swagger UI (see below) works everywhere.

```bash
# Upload. handler, memoryMb and timeoutMs are optional.
curl -F code=@examples/hello.py -F name=hello -F handler=handler -F memoryMb=128 -F timeoutMs=3000 http://localhost:8080/functions

# List all, or get one
curl http://localhost:8080/functions
curl http://localhost:8080/functions/hello

# Invoke: the JSON body is passed to the handler, and its return value comes back
curl -H "Content-Type: application/json" -d '{"name": "Ada"}' http://localhost:8080/invoke/hello

# History, newest first (limit is optional, 1 to 100)
curl "http://localhost:8080/functions/hello/invocations?limit=5"

# Delete, including the history
curl -X DELETE http://localhost:8080/functions/hello
```

| Field | Default | Rule |
|---|---|---|
| `code` | required | a non-empty `.py` file, at most 1 MB |
| `name` | required | lowercase letters, digits and `-`, starting with a letter, at most 63 characters |
| `handler` | `handler` | name of the Python function to call inside the file |
| `memoryMb` | 128 | 64 to 1024 |
| `timeoutMs` | 3000 | 100 to 60000 |

A function is a Python file with a handler that takes the event and returns something that can be
converted to JSON. Only Python's standard library is available. [examples/](examples) also has functions
that time out and run out of memory.

| Invocation ends with | HTTP status |
|---|---|
| `SUCCESS` | 200, with the handler's return value |
| `FUNCTION_ERROR`, `OUT_OF_MEMORY`, `CRASHED` | 502 |
| `TIMEOUT` | 504 |
| `PLATFORM_ERROR` | 500 |

Also available: Swagger UI at http://localhost:8080/swagger-ui.html and the health check at
http://localhost:8080/actuator/health.

## Test

```bash
./mvnw verify
```

The tests build their own runtime image and start a temporary PostgreSQL, so `docker compose` does
not need to be running.

## Configuration

Set these environment variables to override the defaults in `src/main/resources/application.yml`:
`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `CODE_DIR`, `RUNTIME_IMAGE`.
