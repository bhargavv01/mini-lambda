# Mini-Lambda

A self-hosted, single-machine serverless platform, like a small AWS Lambda. You upload a Python
function and (soon) invoke it over HTTP, and the platform runs it in an isolated Docker container.

**Status: milestone 1.** You can upload, list, inspect and delete functions. Invoking them is not
built yet. [docs/DESIGN.md](docs/DESIGN.md) has the architecture, the design decisions and what is planned.

## Architecture

```mermaid
flowchart LR
    Client -->|HTTP| App[Spring Boot app]
    App -->|metadata| DB[(PostgreSQL)]
    App -->|code files| Disk[(data/functions)]
    App -.->|planned| C[Function containers]
```

## Requirements

- **JDK 21.** Check with `java -version`. With an older JDK the build fails with
  `release version 21 not supported`. If you have several JDKs, set `JAVA_HOME` to the JDK 21 folder.
- **Docker**, running. It is used for PostgreSQL and by the tests.

Maven is not needed: the `mvnw` wrapper script downloads it.

## Run

```bash
docker compose up -d --wait
./mvnw spring-boot:run
```

On Windows PowerShell use `.\mvnw.cmd` instead of `./mvnw`. The app listens on http://localhost:8080.

Stop the app with Ctrl+C and the database with `docker compose down`
(add `-v` to delete its data as well).

## Try it

On Windows PowerShell, type `curl.exe` instead of `curl`.

```bash
# Upload. handler, memoryMb and timeoutMs are optional.
curl -F code=@examples/hello.py -F name=hello -F handler=handler -F memoryMb=128 -F timeoutMs=3000 http://localhost:8080/functions

# List all, or get one
curl http://localhost:8080/functions
curl http://localhost:8080/functions/hello

# Delete
curl -X DELETE http://localhost:8080/functions/hello
```

| Field | Default | Rule |
|---|---|---|
| `code` | required | a non-empty `.py` file, at most 1 MB |
| `name` | required | lowercase letters, digits and `-`, starting with a letter, at most 63 characters |
| `handler` | `handler` | name of the Python function to call inside the file |
| `memoryMb` | 128 | 64 to 1024 |
| `timeoutMs` | 3000 | 100 to 60000 |

Also available: Swagger UI at http://localhost:8080/swagger-ui.html and the health check at
http://localhost:8080/actuator/health.

## Test

```bash
./mvnw verify
```

The tests start their own temporary PostgreSQL, so `docker compose` does not need to be running.

## Configuration

Set these environment variables to override the defaults in `src/main/resources/application.yml`:
`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `CODE_DIR`.
