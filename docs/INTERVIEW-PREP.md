# Interview preparation

How to use this: cover the answer, say yours out loud, then compare. Open the linked code every time.
In an interview, "I'll show you where that is" is stronger than any definition.

- [The project in two minutes](#the-project-in-two-minutes)
- [Questions about the project](#questions-about-the-project)
- [Java concurrency](#java-concurrency)
- [Spring Boot](#spring-boot)
- [Database and JPA](#database-and-jpa)
- [Docker and isolation](#docker-and-isolation)
- [Testing](#testing)
- [Weak points](#weak-points)
- [Questions without answers](#questions-without-answers)

## The project in two minutes

> Mini-Lambda is a small version of AWS Lambda that runs on one machine. You upload a Python function and call
> it over HTTP, and the platform runs it in an isolated Docker container.
>
> Starting a container is slow, so each function has a pool of warm containers that are reused. The interesting part is
> concurrency: two requests must never get the same container, the number of containers is limited, extra requests wait in a bounded
> queue, and containers that nobody uses are stopped. I solved this with a small state machine that uses compare-and-set, and two semaphores.
>
> The containers have no network at all, for security. That raised the question how the platform talks to them. I use one
> `docker exec` per container that stays open, and pass one line of JSON each way.
>
> It is built with Java 21, Spring Boot, PostgreSQL and docker-java, and the tests run real Python code in real containers.

Then stop. Let them choose where to go deeper.

**If they ask whether you used AI, tell the truth**, and then show that you understand the code: explain a decision,
or talk about a feature from [NEXT-STEPS.md](NEXT-STEPS.md) that you built alone.

## Questions about the project

**What happens when I call `POST /invoke/hello`?**
The controller reads the JSON and calls the service, which looks up the function. The runner asks the pool for a container. If
it is a new one, the runner starts it and waits until the Python code is imported. Then it sends the event and waits for the answer,
at most as long as the function's timeout. The container goes back to the pool, the invocation is saved, and the result is returned.
→ [FunctionRunner.run](../src/main/java/com/minilambda/invocation/FunctionRunner.java), and the request flow in [DESIGN.md](DESIGN.md)

**What is a cold start, and what makes it slow?**
The first call needs a new container: Docker creates it and sets up its isolation, Python starts, the user's code is imported,
and the bridge connects. A warm call skips all of that. The code is imported once per container, not once per call.
→ [PooledContainer.start](../src/main/java/com/minilambda/pool/PooledContainer.java), [agent.py](../runtime/agent.py)

**The container has no network. How do you talk to it?**
It still has its own `localhost`. With `docker exec` I start a small script inside, and Docker connects its stdin and stdout to my application.
The script passes each line on to the agent. It stays open, because starting a new process for every call was much slower.
→ [bridge.py](../runtime/bridge.py), [ContainerRuntime.connect](../src/main/java/com/minilambda/container/ContainerRuntime.java)

**50 requests arrive at once for a function without containers. What happens?**
With a limit of 5, five requests get a slot and each starts a container. The other 45 wait in the queue and get a container as soon as one
is returned. So there are at most 5 cold starts, not 50. With more than 55 requests, the rest get a 429 immediately.
→ [FunctionPool.acquire](../src/main/java/com/minilambda/pool/FunctionPool.java), test `fiftyParallelInvocationsShareAtMostFiveContainers`

**Why is the queue bounded?**
An endless queue only hides overload: waiting requests use memory, and their clients have often given up by the time it is their turn. A fast
429 is honest, and the client can try again later. This is called backpressure.

**What happens to a function with an endless loop?**
The platform stops waiting after the timeout, kills the container and answers 504. It never reuses the container, because the code
may still be running. Python could not stop this reliably from inside.
→ [AgentConnection.nextLine](../src/main/java/com/minilambda/container/AgentConnection.java), the `finally` block in [FunctionRunner](../src/main/java/com/minilambda/invocation/FunctionRunner.java)

**Why 502 and 504, and not always 500?**
500 means that my platform is broken. 502 and 504 mean that the thing behind it failed or was too slow. So a client can tell a
broken function from a broken platform.
→ [InvokeController.httpStatus](../src/main/java/com/minilambda/invocation/InvokeController.java)

**What happens if your application crashes?**
Containers keep running, but each has a label with the id of the application run that started it. At the next start, containers of earlier runs are removed.
Invocations that were running are lost and not recorded.
→ [ContainerRuntime.removeAll](../src/main/java/com/minilambda/container/ContainerRuntime.java)

**How would you scale this to several machines?**
The pool lives in one Java process, so it cannot simply be copied. I would separate a router from worker machines. The router sends calls for a function
preferably to workers that have warm containers for it. Code would go to shared storage such as S3, and the limit per function would have to be coordinated between the workers.

**What was the hardest part?**
Choose something you can explain in depth. A good one: "A request can miss a container that becomes idle behind its back" in
[FunctionPool.claimOrCreate](../src/main/java/com/minilambda/pool/FunctionPool.java). Another: the end of a `docker exec` stream
looks like an error on Windows, so the protocol must not depend on it.

## Java concurrency

**What is a race condition? Give an example from your project.**
The result depends on which thread happens to be faster. Example: "if the container is idle, take it". Two threads can both see IDLE before either of them changes it, and
both take it. The check and the change have to be one step.
→ [PooledContainer.tryClaim](../src/main/java/com/minilambda/pool/PooledContainer.java)

**How does compare-and-set work?**
`compareAndSet(IDLE, BUSY)` means: change it to BUSY only if it is still IDLE, and tell me whether it worked. The processor does this as one
step that nobody can interrupt. If two threads try, one gets `true` and the other `false`, and neither has to wait for a lock.

**Why not just `synchronized`?**
It would work for the short checks, but I could not hold a lock while a container starts, because that takes long and would block everybody. So I would need the states STARTING and
STOPPING anyway, and with them compare-and-set is enough.

**Can the reaper kill a container that is in use?**
No. It can only change IDLE to STOPPING, and a container in use is BUSY. If a request and the reaper try at the same moment, only one of the two changes succeeds.
→ [PooledContainer.tryStop](../src/main/java/com/minilambda/pool/PooledContainer.java), test `onlyOneThreadGetsAnIdleContainer`

**What is a semaphore, and why do you have two?**
A counter of permits that threads take and return. `admission` decides whether a request may come in, and never waits. `slots` decides who may own a container, and does wait. The requests
waiting for `slots` are the queue. One semaphore alone could limit the containers, but not the length of the queue.

**What does "fair" mean for a semaphore?**
Permits go to the thread that has waited longest. Without it, a new request could overtake the queue, and an old one might wait very long. The price is slightly lower throughput, which does not
matter next to the running time of a function.

**What does `volatile` do, and where do you need it?**
A change made by one thread becomes visible to the others. Without it, a thread might keep using an old value. `AgentConnection.open` is written by docker-java's thread and
read by request threads. `volatile` does not make "read, then write" one step, so it would not be enough for the state.

**`id` and `connection` in `PooledContainer` are not volatile. Is that a bug?**
No. The owner writes them before it changes the atomic state, and the next owner reads them after its own successful change. Java guarantees that everything written before the first change is visible after the second.
This is the "happens-before" rule.

**What are virtual threads, and why use them here?**
Threads that Java manages itself. When one waits, it does not block an operating system thread. Requests here mostly wait for containers, so thousands of them are no problem. They do not make
calculations faster.
→ `spring.threads.virtual.enabled` in [application.yml](../src/main/resources/application.yml)

**Do virtual threads have disadvantages?**
They no longer limit the load, so you need your own limits. And in Java 21, a virtual thread that waits inside a `synchronized` block keeps its operating system thread occupied ("pinning"). Java 24 largely fixed that.

**Why `computeIfAbsent` and not `get` followed by `put`?**
Two first requests could both find nothing and create two pools, and the function would get twice its limit. `ConcurrentHashMap.computeIfAbsent` does both as one step per key.
→ [PoolManager.poolOf](../src/main/java/com/minilambda/pool/PoolManager.java)

**Could your pool deadlock?**
A deadlock needs threads that hold something while they wait for something else that the others hold. Every request takes the permits in the same order, first `admission` and then `slots`, and
both are always returned in `finally`. The reaper never waits for a slot, it only tries.

**Why not use `PipedInputStream` for the requests?**
It remembers the thread that wrote last and fails when that thread has ended. Every request has its own short thread, so the second call to a warm container would fail.
→ [RequestStream](../src/main/java/com/minilambda/container/RequestStream.java)

## Spring Boot

**What is dependency injection?**
A class does not create the objects it needs, but receives them, here through its constructor. Spring creates them and passes them in. That makes classes
easier to test: `FunctionRunnerTest` simply passes in a fake `ContainerRuntime`.
→ the constructor of [FunctionRunner](../src/main/java/com/minilambda/invocation/FunctionRunner.java)

**Why constructor injection and not `@Autowired` on fields?**
The fields can be `final`, an object can never exist without its dependencies, and tests can call the constructor without Spring.

**What is a bean?**
An object that Spring creates and manages. By default there is one of each type for the whole application (singleton). All requests share it, so it must not keep data of a single request in its fields.

**What is the difference between `@Component`, `@Service`, `@RestController` and `@Bean`?**
The first three mark my own classes so that Spring finds them. `@Service` is technically the same as `@Component` and only says what the class is for. `@RestController` also turns return values into
JSON. `@Bean` is for objects of foreign classes that I cannot annotate.
→ [DockerConfig](../src/main/java/com/minilambda/container/DockerConfig.java)

**Describe the life of a bean.**
Spring creates it through its constructor with its dependencies, calls `@PostConstruct` methods, uses it, and calls `@PreDestroy` methods at shutdown. Beans are destroyed before the beans they
depend on, so `PoolManager` can still use Docker in its `shutdown`.
→ [PoolManager](../src/main/java/com/minilambda/pool/PoolManager.java)

**Why does the cleanup of old containers run on `ApplicationReadyEvent`?**
The event comes when the application has started completely, including its web server. If a second copy is started by accident, it fails because the port is taken, and never gets to
remove the containers of the first one.

**What is auto-configuration?**
Spring Boot looks at the libraries and settings that are present and creates suitable beans. PostgreSQL's driver and a URL are there, so I get a `DataSource`. Flyway is there, so the migrations run. If I define such a bean
myself, Spring Boot usually leaves its own out. Start with `--debug` to see all decisions.

**What does `@SpringBootApplication` do?**
It combines three annotations: this class may define beans, auto-configuration is on, and this package and everything below it is searched for components.
→ [MiniLambdaApplication](../src/main/java/com/minilambda/MiniLambdaApplication.java)

**How does `@Transactional` work?**
Spring puts an object in front of mine, a proxy. It starts a transaction, calls my method, and then commits. On a `RuntimeException` it rolls back. On a checked exception it commits by default, which surprises many people.

**Why does `@Transactional` sometimes do nothing?**
If a method calls another method of the same class, the call does not go through the proxy. The same happens with private methods.

**Why is `invoke` not `@Transactional`?**
The transaction would hold a database connection while the function runs. There are 10 by default, so 10 slow functions would block everything that needs the database.
→ [InvocationService](../src/main/java/com/minilambda/invocation/InvocationService.java)

**How does validation work?**
Constraints such as `@Min` are on the request class, and `@Valid` in the controller makes Spring check them before my code runs. A violation becomes an exception, and `ApiExceptionHandler` turns it into a 400.
→ [CreateFunctionRequest](../src/main/java/com/minilambda/function/CreateFunctionRequest.java), [ApiExceptionHandler](../src/main/java/com/minilambda/common/ApiExceptionHandler.java)

**Why do you have response classes and do not return entities?**
The entity describes the table, and the response is a promise to clients. If they are separate, I can change the table without breaking clients, and internal fields such as `codeId` are not exposed by accident.

**What does `@Scheduled(fixedDelay…)` do, compared with `fixedRate`?**
`fixedDelay` waits a certain time after the end of the last run. `fixedRate` aims for a certain time between the starts.
→ [Reaper](../src/main/java/com/minilambda/pool/Reaper.java)

## Database and JPA

**Two users upload a function with the same name at the same moment. What happens?**
One gets a 201, the other a 409. I do not check first, because both checks could pass. The `UNIQUE` constraint decides, and I translate its error.
→ [FunctionService.create](../src/main/java/com/minilambda/function/FunctionService.java), [V1 migration](../src/main/resources/db/migration/V1__create_functions.sql)

**A function is a row and a file. How do you keep them in step?**
A transaction cannot undo a file. So I chose the order: when creating, first the file and then the row. When deleting, first the row and then the file. A crash can leave an unused file, but never a function without code.

**Why Flyway and not `ddl-auto: update`?**
Every change is a SQL file in Git that can be reviewed and that runs the same way everywhere. `update` guesses, never removes anything, and nobody reviews it. I use `validate`, so a mismatch stops the application at startup.

**Why is there an index on `(function_id, id)`?**
The history asks for the newest rows of one function. With this index PostgreSQL can read exactly those, already in order. PostgreSQL does not create an index for a foreign key by itself.
→ [V2 migration](../src/main/resources/db/migration/V2__create_invocations.sql)

**What is the N+1 problem, and do you have it?**
One query loads N rows, and then one more query runs for each of them, usually because of lazy relations. I do not have it, because `InvocationEntity` only stores `functionId` and has no relation.

**What does `open-in-view: false` do?**
By default, Spring keeps the database session open until the response is sent, and that can hold a connection for the whole request. My requests can take seconds, so I switched it off.

## Docker and isolation

**What is a container, really?**
A normal process on the host that the kernel treats in a special way. Namespaces limit what it can see, and cgroups limit how much it can use. There is no second operating system as in a virtual machine.

**What are namespaces?**
Separate views of parts of the system, for example processes, network, mounts and host name. With `--network none`, the container has a network namespace that contains nothing except its own `localhost`.

**What are cgroups?**
Limits and measurements for groups of processes. I use them for memory, processor time and the number of processes.
→ [ContainerRuntime.isolation](../src/main/java/com/minilambda/container/ContainerRuntime.java)

**What happens when a function uses too much memory?**
The kernel's OOM killer ends a process in the container. The connection breaks, I wait until Docker has registered that the container stopped, read `OOMKilled`, and record `OUT_OF_MEMORY`.
→ [ContainerRuntime.ranOutOfMemory](../src/main/java/com/minilambda/container/ContainerRuntime.java)

**Why do you set memory-swap as well?**
It is the sum of memory and swap. Setting it to the same value means no swap. Otherwise a function over its limit could become extremely slow instead of being stopped.

**And CPU? What happens above that limit?**
Nothing is killed. The kernel pauses the processes until the next period, so they just run slower. Memory cannot be taken away again like that, so there the only answer is to kill.

**Why a non-root user, if it is isolated anyway?**
Several layers. Without user namespaces, root in the container is the same user as root on the host. If somebody finds a way out, they should not be root there.

**What are capabilities and `no-new-privileges`?**
Linux splits the power of root into pieces called capabilities, and I remove all of them. `no-new-privileges` makes sure that a process cannot gain more rights later, for example through a setuid program.

**Is Docker a secure sandbox?**
Good isolation, but not a strong sandbox. All containers share the host's kernel, so one kernel bug can be enough to escape. For code from strangers I would want a stronger border.

**What does AWS do instead?**
Firecracker: very small virtual machines that start in a fraction of a second. Each has its own kernel, and the border is the processor's virtualisation support. Another option is gVisor, which puts a second kernel, written in
Go, between the program and the real one.

**Your application can talk to Docker. Why is that dangerous?**
Whoever controls the Docker socket can start a container that mounts the whole disk, and that is as good as root. The platform therefore is the most sensitive part, and function containers never get access to the socket.

## Testing

**How do you test race conditions?**
With a fake runtime that counts living containers, so that thousands of rounds take seconds. 50 threads take and return containers, some break theirs, and a reaper tries to stop everything all the time. The tests check that no container has two users,
the limit holds, and no permit is lost.
→ [FunctionPoolTest](../src/test/java/com/minilambda/pool/FunctionPoolTest.java)

**How do you know that these tests are any good?**
Bugs were put into the pool on purpose to see whether the tests fail. They found a non-atomic claim, a lost permit and a leaked container. They did not find a missing check of the container count, because that only matters in one very rare timing.
That part is justified by reasoning, which is written down in the code. Try it yourself: change `compareAndSet` to a check followed by a `set`, and run the tests.

**Why Testcontainers and not H2 or mocks?**
The tests use the same PostgreSQL as the real application, so migrations, constraints and the index are tested as well. H2 behaves differently in details.

**When do you use a mock, then?**
For failures that are hard to produce, such as "Docker is not running", and when only one class is of interest.
→ [FunctionRunnerTest](../src/test/java/com/minilambda/invocation/FunctionRunnerTest.java)

## Weak points

Interviewers like candidates who know the limits of their work. Say what is missing and what you would do.

| Weak point | What I would do |
|---|---|
| No login. Anybody who reaches the port can run code. | API keys or OAuth2, and until then no public port |
| No limit for all functions together | A shared limit for containers or memory across all pools |
| Logs are lost after a timeout, crash or OOM | Send log lines while the function runs, not at the end |
| Docker is not a strong sandbox | gVisor or Firecracker |
| One machine, and the pool is in memory | A router and workers, see above |
| No size limit for events | Reject large bodies early |
| Deleting a function at the exact moment of a call can give a 500 instead of a 404 | Detect it in `PoolManager` and treat the function as missing |

## Questions without answers

Work these out alone. The code has everything you need.

1. Why does `acquire` return a container that is still STARTING, instead of starting it itself?
2. In `release`, what could go wrong if `closed` were checked before `makeIdle`?
3. Why does the reaper need a slot? Find a sequence of steps that goes wrong without it.
4. Why is `containerCount` reduced only after the container has been removed?
5. A function changes a global variable. Who sees the new value?
6. Why does the agent replace `sys.stdout` once, and not for every call?
7. The timeout is 3 seconds and the handler needs 2.9. Can the client still get a 504? Can the client wait longer than 3 seconds and get a 200?
8. What happens if PostgreSQL stops while a function is running?
