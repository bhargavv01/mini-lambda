# Next steps, without AI

This is the part that makes the project yours. Work through it in order. Each task says how to find out
whether you are done, and gives hints instead of finished code.

0. [Prepare](#0-prepare)
1. [Optimise and benchmark cold starts](#1-optimise-and-benchmark-cold-starts)
2. [Deploy on AWS EC2](#2-deploy-on-aws-ec2)
3. [Add features yourself](#3-add-features-yourself)

Commands are for PowerShell in the project folder unless noted otherwise.

## 0. Prepare

1. **Install a JDK 21**, for example Eclipse Temurin: `winget install EclipseAdoptium.Temurin.21.JDK`.
   Open a new terminal. `java -version` must say 21.
2. **Install k6:** `winget install GrafanaLabs.k6`. Check with `k6 version`.
3. **Run all tests** with Docker running: `.\mvnw.cmd clean verify`.
4. **Trace one request by hand.** Put a breakpoint in `InvokeController.invoke`, start the application in the
   debugger, invoke `hello` twice, and follow both calls down to `ContainerRuntime`.

You are ready when you can explain, without looking, why the second call never reaches `ContainerRuntime.start`.

## 1. Optimise and benchmark cold starts

### How to measure

Use the packaged application, and close everything else that uses the processor.

```powershell
docker build -t mini-lambda-runtime runtime
docker compose up -d --wait
.\mvnw.cmd clean package -DskipTests
```

**Cold starts.** Start the application so that it stops idle containers immediately:

```powershell
java -jar target/mini-lambda-0.0.1-SNAPSHOT.jar --mini-lambda.pool.idle-timeout=0s --mini-lambda.pool.reap-interval=200ms
```

In a second terminal, upload the function once and run the benchmark:

```powershell
curl.exe -F code=@examples/hello.py -F name=hello http://localhost:8080/functions
k6 run -e ITERATIONS=50 benchmarks/cold.js
```

**Warm calls.** Restart the application without the two extra settings, then:

```powershell
k6 run -e DURATION=30s benchmarks/warm.js
```

Read `http_req_duration` for cold starts and `warm_duration` for warm calls. `med` is p50: half of the
requests were faster. `p(95)` is p95: 95 percent were faster. All checks must be at 100 percent,
otherwise the result is worthless. `cold.js` fails if a call was warm by accident.

**Rules for honest numbers**
- Run everything three times and write down the median run. The first run after starting the application is
  slower, because Java is still warming up, so do one run that you throw away.
- Change one thing at a time.
- Write down the machine, the operating system and the commit (`git rev-parse --short HEAD`). Docker Desktop on
  Windows runs containers in a virtual machine, so numbers from Linux will be different.
- Compare p95 as well as p50, because the slow requests are the ones users notice.

### Results

| Variant | Cold p50 | Cold p95 | Warm p50 | Warm p95 | Commit |
|---|---|---|---|---|---|
| A. Baseline: full `python:3.12` image | | | | | |
| B. Slim image (current state) | | | | | |
| C. Warm reuse (current state) | not applicable | not applicable | | | |
| D. Pre-warmed generic containers | | | | | |
| E. Pausing idle containers | | | | | |

Machine: ____ · Operating system: ____ · Docker version: ____ · Date: ____

### Where does the time go?

Before optimising, find out which part is slow. In `PooledContainer.start`, measure the three calls (`start`,
`connect`, `awaitReady`) with `System.nanoTime()` and log them. Write the three numbers here: ____ / ____ / ____.
They tell you which of the variants below can help at all.

### A and B: does the image matter?

1. Copy `runtime/Dockerfile` to `runtime/Dockerfile.full` and change `FROM` to `python:3.12`.
2. Build it: `docker build -t mini-lambda-runtime-full -f runtime/Dockerfile.full runtime`
3. Select it with `$env:RUNTIME_IMAGE = "mini-lambda-runtime-full"` in the terminal where you start the application.
4. Compare the sizes with `docker images`, and run the cold benchmark for both.

**Predict the result first.** Think about what Docker does with an image when a container starts: does
it copy all of it? If your prediction is wrong, finding out why is the most valuable part of this exercise.

### C: warm reuse

Already built. Only measure it. Then run `k6 run -e VUS=5 benchmarks/warm.js` and after that with `VUS=20`. With
the default limit of 5 containers, explain why the second one is slower although all calls are warm.

### D: pre-warmed generic containers

Idea: keep a few containers running that have started Python but do not have a function yet. A cold start then only has to
load the user's code.

This is the hardest task, because two things are fixed when a container is created:
- **The code is a mount, and Docker cannot add a mount later.** Instead, send the code through the bridge as the first
  message, for example `{"load": "<source code>", "handler": "handler"}`. The agent writes it to `/tmp` and imports it there.
- **So is the memory limit, at first.** It can be changed while running with `docker update`
  (`updateContainerCmd` in docker-java). Set memory and memory-swap together.

Steps:
1. Change `agent.py` so that it opens its port immediately if `HANDLER` is not set, and imports the code when the
   load message arrives. Try it by hand with `docker run` and `docker exec -i` before touching any Java.
2. Add a `GenericContainers` class that keeps N started containers in a `BlockingQueue` and refills it in the background.
3. In `PooledContainer.start`, take one from there if there is one, and fall back to the normal way if not.
4. Include the containers in the cleanup at shutdown.

Questions to answer in DESIGN.md: what does this cost while nobody uses the platform? Does it
contradict "scale to zero"? Why must a generic container never go back after it has been used by a function?

### E: pausing idle containers

`docker pause` freezes all processes in a container, and `docker unpause` continues them. This does not make cold starts
faster. It makes it cheaper to keep containers warm, because a paused container uses no processor time. It keeps its memory.

1. Add `pause` and `unpause` to `ContainerRuntime`.
2. Pause in `FunctionPool.release` and unpause after a successful claim.
3. Think about the order. When must the pause happen, compared with the change to IDLE? What goes wrong if a request claims
   the container while it is being paused? Write down your answer before you write code.
4. Test that deleting a function and the reaper still work with paused containers.

Measure warm calls with and without it, and compare `docker stats`. Is it worth it here? "No, because ..." is a
perfectly good result.

### Done when

The table is complete, and you can say in two sentences which optimisation helped most and why.

## 2. Deploy on AWS EC2

> **Security first.** The application has no login and runs the code that people upload. Never open its port
> to the internet. This guide uses an SSH tunnel, so that only you can reach it.

### Create the server

1. Set up a budget alert in the AWS Billing console. Prices and free offers change, so check what applies to your account.
2. EC2 → Launch instance:
   - **Image:** Ubuntu Server 24.04 LTS, 64-bit x86
   - **Type:** `t3.medium` (2 vCPU, 4 GB). Java, PostgreSQL and five function containers do not fit comfortably into 1 GB.
   - **Key pair:** create one and download the `.pem` file
   - **Security group:** one inbound rule only, SSH (port 22), source "My IP". Not 8080, and not 5432.
   - **Storage:** 20 GB
3. Connect: `ssh -i my-key.pem ubuntu@PUBLIC_IP`

If your IP address changes, SSH stops working until you update the rule.

### Install Docker and Java

On the server:

```bash
sudo apt update
sudo apt install -y openjdk-21-jre-headless
curl -fsSL https://get.docker.com | sudo sh     # Docker's official install script
sudo usermod -aG docker ubuntu                  # allows docker without sudo
exit                                            # the new group only applies after logging in again
```

Log in again. `docker run --rm hello-world` and `java -version` must both work.

Membership in the `docker` group is as powerful as root, because you could start a container that mounts the whole disk.
Our application needs it. Explain in an interview why that makes the missing login even more serious.

### Copy and start the application

On your computer:

```powershell
.\mvnw.cmd clean package -DskipTests
ssh -i my-key.pem ubuntu@PUBLIC_IP "mkdir -p mini-lambda"
scp -i my-key.pem -r target/mini-lambda-0.0.1-SNAPSHOT.jar docker-compose.yml runtime examples benchmarks ubuntu@PUBLIC_IP:mini-lambda/
```

On the server:

```bash
cd ~/mini-lambda
docker build -t mini-lambda-runtime runtime
docker compose up -d --wait
java -jar mini-lambda-0.0.1-SNAPSHOT.jar
```

On your computer, open the tunnel and leave it running. Stop your local copy of the application first, because it uses the same port.

```powershell
ssh -i my-key.pem -L 8080:localhost:8080 ubuntu@PUBLIC_IP
```

Now http://localhost:8080/swagger-ui.html on your computer is the application on the server.

### Keep it running

Create `/etc/systemd/system/mini-lambda.service` with `sudo nano`:

```ini
[Unit]
Description=Mini-Lambda
Requires=docker.service
After=docker.service

[Service]
User=ubuntu
WorkingDirectory=/home/ubuntu/mini-lambda
ExecStartPre=/usr/bin/docker compose up -d --wait
ExecStart=/usr/bin/java -jar mini-lambda-0.0.1-SNAPSHOT.jar
# Java ends with code 143 after a normal stop, which systemd would otherwise call a failure.
SuccessExitStatus=143
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now mini-lambda
systemctl status mini-lambda
journalctl -u mini-lambda -f      # the logs, Ctrl+C to leave
```

### Try these on the server

1. Invoke a function, then run `sudo systemctl restart mini-lambda`. Does `docker ps` show leftover containers?
2. Invoke a function, then `sudo systemctl kill -s SIGKILL mini-lambda`. Watch what happens at the next start, and find
   the code that is responsible.
3. Restart the whole server with `sudo reboot`. Does everything come back, including your functions?
4. Repeat the benchmarks **on the server**, so that you do not measure your internet connection. k6 runs there with Docker:
   `docker run --rm --network host -v "$PWD/benchmarks:/b:ro" grafana/k6 run /b/warm.js`.
   `t3` instances slow down when they have used up their CPU credits, so check the credit balance in the AWS console.

### When you are finished

**Stop** the instance when you are not using it, and **terminate** it when the project is done. A stopped instance still costs money for its
disk, and possibly for a fixed IP address.

### Done when

You can draw on paper: your computer, the tunnel, the security group, the application, Docker, the containers and PostgreSQL,
and say which of them can talk to which.

## 3. Add features yourself

Sorted by difficulty. For each one: write the test first, then the code, then add the decision to DESIGN.md.

### 3.1 Pool metrics (easy)

Show how many containers exist and how many requests are waiting, for each function.

- **Where:** `FunctionPool`, `PoolManager`. `/actuator/metrics` is already switched on.
- **Hints:** let Spring inject a `MeterRegistry` and register a `Gauge` per pool, with the function's name as a tag.
  `Semaphore.getQueueLength()` gives the number of waiting requests.
- **Watch out:** remove the gauges when a function is deleted. Otherwise they keep the pool in memory.
- **Done when:** `/actuator/metrics/minilambda.containers` changes while you run `warm.js`.

### 3.2 Concurrency limit per function (easy)

Let the uploader choose `maxConcurrency` instead of using one setting for all.

- **Where:** everything that `memoryMb` goes through: `CreateFunctionRequest`, `FunctionEntity`, `FunctionResponse`, `FunctionService`,
  and then `PoolManager.poolOf`.
- **Hints:** add a new migration `V3__...sql`, and never change V1 or V2. Existing rows need a `DEFAULT`.
- **Done when:** a function with a limit of 1 handles two parallel calls one after the other.

### 3.3 API key (medium)

Reject requests without the right `X-Api-Key` header with a 401.

- **Hints:** a class that extends `OncePerRequestFilter`, and the key from an environment variable. Leave `/actuator/health` open.
  Compare with `MessageDigest.isEqual` and find out why `equals` is not ideal here.
- **Watch out:** exceptions in a filter do not reach `ApiExceptionHandler`. Find out why.
- **Done when:** tests cover a missing key, a wrong key and the right key.

### 3.4 Limit for the whole machine (medium)

Today every function can have 5 containers, so 20 functions can have 100.

- **Hints:** one more `Semaphore` in `PoolManager`, shared by all pools, with one permit per existing container.
- **Think first:** if all permits are used by IDLE containers of other functions, must a new function wait for the reaper? What
  would be better? Can two pools ever wait for each other (deadlock)?
- **Done when:** a test with several functions shows that the total is never exceeded and that nothing hangs.

### 3.5 Minimum number of warm instances (hard)

Let a function keep N containers warm, so that its users never see a cold start. AWS calls this provisioned concurrency.

- **Where:** `FunctionPool.stopIdle` must leave N containers, and something has to start them in the first place.
- **Watch out:** so far, only requests start containers. Yours must follow the central rule in DESIGN.md as well: whoever starts a container
  holds a slot. What should happen at application start, after a crash, and when the function is deleted during the start?
- **Done when:** the first call after an upload is warm, and the containers survive the reaper.

### 3.6 Update a function (hard)

`PUT /functions/{name}` with new code, without a moment in which the function does not exist.

- **Hints:** the new code gets a new `codeId`. The existing pool has to be replaced, not changed.
- **Think first:** what happens to invocations that are running the old code? What if the database update works but something after it
  fails? Write down the order of steps, as in `FunctionService`.
- **Done when:** a test updates a function under constant load and every response is either completely old or completely new.

## Before an interview

- Delete `FunctionPool.java` on a separate branch and write it again from memory until the tests pass. If you can do this, you own the project.
- Give the two-minute explanation from [INTERVIEW-PREP.md](INTERVIEW-PREP.md) out loud.
- Draw the architecture without looking.
- Put your own benchmark results and the link to the code into your CV. Only numbers that you measured yourself.
