# Design

## Architecture

```mermaid
flowchart TD
    Client -->|/functions| FC[FunctionController]
    Client -->|/invoke/name| IC[InvokeController]
    Client -->|/functions/name/invocations| HC[InvocationController]
    FC --> FS[FunctionService]
    IC --> IS[InvocationService]
    HC --> IS
    IS --> FS
    IS --> FR[FunctionRunner]
    FS --> CS[CodeStorage]
    FR --> CR[ContainerRuntime]
    FS --> DB[(PostgreSQL)]
    IS --> DB
    CS --> Disk[(code directory)]

    subgraph container [Function container, no network]
        Bridge[bridge.py] -->|localhost| Agent[agent.py + user code]
    end
    CR -->|docker exec, stdin/stdout| Bridge
    Disk -->|read-only mount| Agent
```

| Class | Job |
|---|---|
| `FunctionController`, `InvokeController`, `InvocationController` | Translate HTTP to method calls and back. Contain no logic. |
| `FunctionService` | Rules for creating and deleting functions: order of steps, cleanup, errors. |
| `CodeStorage` | The only class that touches code files on disk. |
| `InvocationService` | Measures and records every invocation. |
| `FunctionRunner` | Runs a function once and turns whatever happens into an `InvocationOutcome`. |
| `ContainerRuntime` | The only class that talks to Docker: start, connect, check for OOM, remove. |
| `AgentConnection` | Sends a line, waits for a line, with a time limit. Knows nothing about Docker. |
| `ApiExceptionHandler` | Turns exceptions into JSON error responses. |

**Planned:** a `PoolManager` that keeps containers for reuse, and a `Reaper` that stops idle ones.

## Request flow: uploading a function

1. Tomcat receives the multipart request on a virtual thread. An upload over 1 MB gets a 413.
2. Spring builds a `CreateFunctionRequest` from the form fields, and omitted fields get defaults.
3. `@Valid` checks the constraints. A failure becomes a 400 that lists every wrong field.
4. `FunctionService` writes the code to a new directory, `<code-dir>/<uuid>/function.py`.
5. It inserts the row. If the name is taken, the database rejects the insert, the new directory is
   deleted, and the client gets a 409.
6. The client gets a 201 with a `Location` header.

## Request flow: invoking a function

1. `InvokeController` reads the JSON body. Invalid JSON gets a 400, and no body counts as `{}`.
2. `InvocationService` looks up the function (404 if it does not exist) and starts the stopwatch.
3. `ContainerRuntime.start` creates and starts a container with all limits. Inside, `agent.py`
   imports the user's file and only then opens its port.
4. `ContainerRuntime.connect` starts `bridge.py` in the container with `docker exec`. It waits for
   the agent's port and prints `ready`. Steps 3 and 4 have their own limit, `start-timeout`.
5. `AgentConnection.invoke` sends the event as one line and waits up to the function's `timeoutMs`.
6. The agent calls the handler and answers `{result, logs, error}`.
7. The container is removed in a `finally` block, whatever happened.
8. The invocation is recorded and the client gets the result.

`duration_ms` covers steps 3 to 7, so it currently includes removing the container.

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

### Calling containers through `docker exec`
Function containers run with `--network none`, so user code cannot reach the internet, the database
or other containers. But then the platform cannot reach the container over the network either.

A container without a network still has its own `localhost`, and `docker exec` can start a process in
it. So `bridge.py` runs inside and passes messages between its stdin/stdout, which Docker connects to
the platform, and the agent on `127.0.0.1`.

| Option | Why not |
|---|---|
| HTTP from the host with `HttpClient` | Needs a network, so it contradicts `--network none`. |
| Unix socket in a shared directory | `HttpClient` does not support Unix sockets, and sharing them between Windows and Docker Desktop's Linux VM is unreliable. |
| Internal Docker network | Containers could reach each other, and on Docker Desktop the host cannot reach container addresses directly. |
| A new `docker exec` for every invocation | Simpler, but starts a Python process each time. In a quick comparison this was many times slower than keeping one open. |

So there is **one bridge per container, open as long as the container lives**.
**Trade-off:** we need our own small protocol. It is as simple as possible: one line of JSON each way.
JSON escapes line breaks inside strings, so a line break can only mean "end of message".

Two details that are easy to get wrong:
- **The end of the stream is not an answer.** On Windows, Docker's named pipe reports a normal end as an
  `IOException`. We therefore read until the line break, and treat any end of the stream as a crash.
- **`PipedInputStream` does not work here.** It fails once the thread that wrote last has ended, and
  each request has its own short-lived virtual thread. `RequestStream` uses a queue instead.

### Two processes in the container instead of one
The agent could use its own stdin and stdout directly. But the user's code runs in the same process,
and a child process or C library that prints would then corrupt the protocol. The bridge has its
own stdout, which such output does not reach. **Trade-off:** a second process that uses some memory, and
this counts towards the function's limit.

### The platform enforces the timeout and kills the container
Python cannot reliably stop running code from inside: the code could be in an endless loop or in a C
function. Removing the container always works, and a possibly stuck container is never reused.
**Trade-off:** the logs of that invocation are lost, because they are part of the response that never came.
The same is true for crashes and OOM kills.

### Importing and invoking have separate time limits
The function's `timeoutMs` starts when the event is sent, not when the container starts. Otherwise a
short timeout would fail on a cold start and succeed on a warm one. Importing is limited by `start-timeout`.

### Output from the container is not trusted
The agent limits logs and results, but user code shares its process and could bypass that. So
`AgentConnection` has its own limit per line, invalid JSON counts as a crash, and characters that PostgreSQL
cannot store are replaced.

### No database transaction around an invocation
`@Transactional` on `invoke` would hold a database connection while the function runs. The connection
pool is small (10 by default), so a few slow functions would block every other request.
**Trade-off:** if the platform itself crashes during an invocation, that invocation is not recorded.

## Isolation of a function container

Set in `ContainerRuntime.isolation` and checked from inside a container by `InvocationApiTest`.

| Setting | Prevents |
|---|---|
| `--network none` | Attacking other systems, sending data out |
| Memory limit, no swap | Using up the machine's memory. The kernel kills the function instead (OOM). |
| CPU limit | Slowing down everything else |
| Process limit | Fork bombs |
| Read-only root file system and code | Changing the agent or the code. Only `/tmp` is writable, in memory. |
| Non-root user, all capabilities dropped, `no-new-privileges` | Having or regaining root powers |
| Size limit for Docker's own log file | Filling the disk by printing around the agent |

All containers share the host's kernel, so a kernel bug could still allow an escape. Docker is good
isolation but not a strong sandbox. AWS Lambda uses small virtual machines (Firecracker) for this reason.

**How an OOM kill is detected:** the connection ends without an answer, so we wait until Docker has
registered that the container stopped and then read `State.OOMKilled`. If it is not set, the status is `CRASHED`.

## Race conditions and how they are prevented

| Race | Prevention |
|---|---|
| Two uploads with the same name at the same time | The `UNIQUE` constraint on `functions.name`. A check in Java first would leave a gap between check and insert. Tested with 20 simultaneous uploads: one gets 201, 19 get 409, and one directory remains. |
| Two deletes of the same function at the same time | `DELETE` returns the number of rows removed. Only the request that gets 1 deletes the files. The other gets a 404. |
| Delete and re-create while another delete is running | The delete uses the row's `id`, not its name, so it cannot remove the new function. |
| A function is deleted while it runs | Recording the invocation breaks the foreign key. That is caught, and the caller still gets the result. |
| A container crashes just as Docker is asked why | We wait for the container to stop before reading the OOM flag. |

Container races (claiming, reaping, cold-start bursts) will be added with the pool.

## Known limits

- There is no authentication, so anyone who can reach port 8080 can manage functions.
- The Python code is not checked on upload. Syntax errors will show up at the first invocation.
- Directories left by a crash are not cleaned up automatically. Neither are containers, if the platform is
  killed during an invocation. `docker ps -a --filter label=mini-lambda` finds them.
- Nothing limits how many invocations run at once, so many requests start many containers. The pool will.
- The size of an event is not limited.
