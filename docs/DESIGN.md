# Design

Sections marked **(planned)** describe decisions that are made but not built yet.

## Architecture

```mermaid
flowchart TD
    Client -->|/functions| FC[FunctionController]
    FC --> FS[FunctionService]
    FS --> FR[FunctionRepository]
    FS --> CS[CodeStorage]
    FR --> DB[(PostgreSQL)]
    CS --> Disk[(code directory)]

    Client -.->|/invoke/name| IC[InvokeController]
    IC -.-> PM[PoolManager]
    PM -.-> CR[ContainerRuntime]
    Reaper -.-> PM
    CR -.->|docker exec| Agent[Agent in function container]
    Disk -.->|read-only mount| Agent
```

Solid lines exist today. Dotted lines are planned.

| Class | Job |
|---|---|
| `FunctionController` | Translates HTTP to method calls and back. Contains no logic. |
| `FunctionService` | The rules: order of steps, cleanup, which error to raise. |
| `FunctionRepository` | Database access, implemented by Spring Data. |
| `CodeStorage` | The only class that touches code files on disk. |
| `ApiExceptionHandler` | Turns exceptions into JSON error responses. |

## Request flow: uploading a function

1. Tomcat receives the multipart request on a virtual thread. An upload over 1 MB gets a 413.
2. Spring builds a `CreateFunctionRequest` from the form fields, and omitted fields get defaults.
3. `@Valid` checks the constraints. A failure becomes a 400 that lists every wrong field.
4. `FunctionService` writes the code to a new directory, `<code-dir>/<uuid>/function.py`.
5. It inserts the row. If the name is taken, the database rejects the insert, the new directory is
   deleted, and the client gets a 409.
6. The client gets a 201 with a `Location` header.

## Decisions

### Code goes on disk, metadata in PostgreSQL
Docker can mount a directory into a container directly, so code on disk needs no extra step before
running. **Trade-off:** there are two places to keep in step (see the next decision), and a second
server could not see the files. That is acceptable because this is a single-machine platform.

### Ordered steps instead of a transaction across disk and database
A database transaction cannot undo a file write. So the order is chosen such that a crash at any
point is harmless: create writes the file and then the row, delete removes the row and then the file.
**Trade-off:** a crash in between leaves an unused directory. It wastes a little space but is never
visible to users. The opposite order could leave a function whose code is missing.

### The code directory has a random name
Directories are named with a UUID, not the function name. No user input reaches a file path, which
rules out path traversal. Re-creating a deleted function also gives a new directory, so a container
of the old version can never see new code. **Trade-off:** you need the database to tell which
directory belongs to which function.

### Functions cannot be updated
To change a function, delete it and create it again. Updates would raise the question of what to do with
warm containers that still run the old code. **Trade-off:** less convenient, and there is a short
moment in which the function does not exist.

### `handler` is only a function name
AWS uses `file.function`. Here there is always exactly one file, so the file part would carry no
information.

### Flyway creates the tables and Hibernate only validates
Letting Hibernate update the schema is convenient but unreviewed and can behave unexpectedly on
existing data. With Flyway every change is a SQL file in Git. **Trade-off:** each schema change
means writing SQL and updating the entity. `ddl-auto: validate` catches some mismatches, such as a missing
column, at startup.

### Virtual threads
An invocation mostly waits for a container. With platform threads, each waiting request occupies an
operating system thread (Tomcat has 200 by default). A waiting virtual thread does not.
**Trade-off:** threads no longer limit the load, so something else must. That will be the
per-function concurrency cap and the bounded queue.

### The JVM runs in UTC
The PostgreSQL driver sends the JVM's timezone when it connects. Windows can report the old name
`Asia/Calcutta`, which the `postgres:16` image rejects, so the app could not connect. UTC avoids this
and makes timestamps independent of the machine.

### Calling containers with `docker exec` (planned)
Function containers run with `--network none`, so user code cannot reach the internet, the database
or other containers. But then the platform cannot reach the container over the network either.
A container without a network still has its own loopback interface, so processes inside it can talk to each
other on `localhost`.

The plan is for the agent to listen on `127.0.0.1` inside the container. For each invocation, the
platform uses `docker exec` to start a tiny client in the container. The client passes the request
from its stdin to the agent and prints the response to stdout.

| Option | Why not |
|---|---|
| HTTP from the host with `HttpClient` | Needs a network, so it contradicts `--network none`. |
| Unix socket in a shared directory | `HttpClient` does not support Unix sockets, and sharing them between Windows and Docker Desktop's Linux VM is unreliable. |
| Internal Docker network | Containers could reach each other, and on Docker Desktop the host cannot reach container addresses directly. |

**Trade-off:** every invocation, including a warm one, pays for starting a process in the container.
How much has to be measured. The user's handler is still imported only once, in the long-running agent.

## Race conditions and how they are prevented

| Race | Prevention |
|---|---|
| Two uploads with the same name at the same time | The `UNIQUE` constraint on `functions.name`. A check in Java first would leave a gap between check and insert. Tested with 20 simultaneous uploads: one gets 201, 19 get 409, and one directory remains. |
| Two deletes of the same function at the same time | `DELETE` returns the number of rows removed. Only the request that gets 1 deletes the files. The other gets a 404. |
| Delete and re-create while another delete is running | The delete uses the row's `id`, not its name, so it cannot remove the new function. |

Container races (claiming, reaping, cold-start bursts) will be added with the pool.

## Known limits

- There is no authentication, so anyone who can reach port 8080 can manage functions.
- The Python code is not checked on upload. Syntax errors will show up at the first invocation.
- Directories left by a crash are not cleaned up automatically.
