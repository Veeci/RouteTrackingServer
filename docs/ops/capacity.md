# Capacity of the staging laptop

T10.7, run on 2026-12-02 in two parts: first through Tailscale Funnel, then from a client inside the tailnet. This page
records how many simulated drivers the staging laptop handled, what limited each run, and what that means for sizing
production (T10.5).

## The answer

The staging laptop handled 1 000 drivers and 2 admin dashboards without breaking any stop rule. Every driver
connected, no fix was rejected, the outbox never fell behind, and the dashboards got their delta every 2 s. The first
sign of strain came at 1 000 drivers: the client's ack p95 rose from 31 ms at 500 drivers to 135 ms, and the slowest
ack took 2.1 s. The run stopped there by choice, so the laptop's breaking point is above 1 000 drivers and not
measured.

- **No resource was near its limit at 500 drivers.** The whole laptop used 16 to 19 % of its CPU and the app 6 to 9 %.
  At 250 drivers the app container used 330 MiB of its 2 GiB and Postgres 180 MiB.
- **The resource behind the slower acks at 1 000 drivers is not known.** No server metrics were sampled during that
  step. CPU grew about in line with the drivers up to 500. A straight-line estimate puts the laptop near 35 to 40 % at
  1 000, so CPU alone would not explain a 2 s ack. A GC pause, a WAL flush or the ramp's storm of 429 answers are the candidates.
- **The rate limit, not the server, slowed every ramp.** All simulated drivers share one client IP, and the limit is
  300 requests a minute per IP. The simulator retried 565, 3 244 and 10 761 rejected socket upgrades at 250, 500 and
  1 000 drivers. Real phones each have their own address, so this is an artifact of the test.
- **Funnel caps one client at about 20 connections.** The first part of the test went through the public Funnel URL
  and never got past 20 drivers. [The Funnel run](#first-run-through-funnel) has the numbers.

For production (T10.5), one small instance holds 1 000 drivers with room to spare, as long as no relay like Funnel sits
in front of the driver sockets. [What it means for production](#what-it-means-for-production) has the details.

## Hardware and setup

| Part | What |
|---|---|
| Server | Staging laptop `rts-staging`: Intel i5-4210H (2 cores, 4 threads, 2014), 16 GB, SSD, Debian 13 |
| Stack on it | One app container (`mem_limit: 2g`, heap max 1.5 GB), Postgres 16, admin-web (nginx), Keycloak and its Postgres, all in compose project `rts-staging` (`deploy/staging/compose.yml`) |
| App settings | Staging defaults: DB pool 20 plus relay pool 2, rate limit 300 requests a minute per client IP, fleet tick 2 s, no Redis |
| Tailnet path | `https://rts-staging.tail80a3bb.ts.net:8443`: `tailscale serve` ends TLS on the laptop and forwards to admin-web's nginx, which proxies `/api/` and `/ws/` to the app's admin port 8081 (`deploy/admin-web/nginx.conf`). The admin port also serves the driver routes |
| Funnel path | `https://rts-staging.tail80a3bb.ts.net`: Funnel ends TLS on the laptop's `tailscaled` and proxies to `127.0.0.1:8080` |
| Clients | Tailnet run: the Mac mini `veecis-mac-mini` (macOS 26.3, in the tailnet), Java 21. Funnel run: an Apple M4 Mac mini (10 cores, 16 GB) outside the tailnet, Java 21 |

## Method

- Each step was one `simulator fleet --drivers N --dashboards 2` run. Each driver sends a batch of 5 fixes every 5 s,
  so N connected drivers write N fixes a second and N / 5 relay events a second. Each dashboard opens the admin fleet
  socket over Hanoi and records the gap between two `fleet_delta` messages.
- Every step reused the same users (`sim-driver-NNN`) and started from an empty outbox.
- On the client, a loop read `/metrics` every 10 s: open sockets, the oldest outbox event, and CPU and load for the
  app and the whole laptop. On the laptop, `docker stats --no-stream` split memory and CPU by container.
- Client ack latency is the time from sending a batch to its ack, measured by the simulator. It includes the path
  through the tailnet and nginx.
- The stop rule was any of: ack p95 over 500 ms, the oldest outbox event over 30 s, failed connections other than the
  rate limit, or the laptop's CPU pinned. None fired.

## Results

### Steps from inside the tailnet

| Step | Drivers connected | Batches acked | Fixes stored | Client ack p50, p95, max | Dashboard gap p95, max | 429 retries |
|---|---|---|---|---|---|---|
| 100 drivers, 6 min | 100 | 6 996 | 34 980 | 25.7, 131, 329 ms | 2 023, 2 216 ms | 0 |
| 250 drivers, 7 min | 250 | 20 309 | 101 545 | 18.4, 116, 184 ms | 2 020, 2 194 ms | 565 |
| 500 drivers, 9 min | 500 | 45 689 | 228 445 | 14.6, 31.3, 220 ms | 2 027, 2 065 ms | 3 244 |
| 1 000 drivers, 15 min | 1 000 | 135 385 | 676 925 | 19.4, 135, 2 139 ms | 2 089, 3 381 ms | 10 761 |

No fix was rejected in any step. Every failed connection was `WebSocketException: Handshake exception, expected
status code 101 but was 429`, from the rate limit, and the simulator retried each until it connected. The first two steps have a higher ack p95 than
the 500-driver step. The reason was not measured.

The four steps stored 1 041 895 fixes and wrote 208 379 outbox rows, about 290 MB of outbox at about 1.4 KB a row
([fleet-lag side findings](fleet-lag-investigation.md#side-findings)).

### The laptop during each step

| Step | Open sockets | Laptop CPU | App CPU, share of the laptop | Load, 1 min | Oldest outbox event | `docker stats` |
|---|---|---|---|---|---|---|
| Idle | 0 | 2 % | 0.2 % | 0.0 to 0.2 | 0 s | app 0.84 % CPU, 267 MiB. Postgres 6.75 %, 79 MiB |
| 100 drivers | 102 | 7 to 8 % | 3 to 4 % | 0.1 to 0.5 | 0 s | app 3.0 %, 296 MiB. Postgres 6.5 %, 111 MiB |
| 250 drivers | 252 | 10 to 11 % | 3 to 4 % | 0.4 to 0.6 | 0 s | app 13.4 %, 330 MiB. Postgres 17.2 %, 180 MiB |
| 500 drivers | 502 | 16 to 19 % | 6 to 9 % | 1.6 to 2.4 | 0 s | not taken |
| 1 000 drivers | not sampled | not sampled | not sampled | not sampled | not sampled | not taken |

`docker stats` counts 100 % as one thread, and the laptop has 4, so the app's 13.4 % is about 3 % of the laptop.
Keycloak, its Postgres and nginx stayed under 0.3 % CPU throughout. Keycloak's 640 MiB is its idle size.

## First run through Funnel

The first part of the test sent drivers only, with no dashboards, through the public Funnel URL from a client outside the tailnet. It
never got past about 20 drivers, while the laptop used 3 to 5 % of its CPU.

- **Funnel caps open connections at about 20 from one client.** A 100-driver run connected 19 drivers in 6 minutes
  and counted 680 failed connections. A 30-driver run connected 20. Two runs of 15 at once connected 14 together,
  and the second run could not get one token.
- **Funnel completes about 4 new TLS connections a second.** 30 parallel requests waited 5 s on average for TLS,
  and 60 parallel requests lost 37 to timeouts.
- **Funnel adds about 225 ms to every ack.** The server acked at p95 in 15 to 22 ms. The client saw p50 236 ms and
  p95 388 ms.

| Run | Drivers connected | Failed connections | Batches acked | Client ack (p50, p95) |
|---|---|---|---|---|
| 100 drivers, 6 min | 19 | 680 | 1 031 | 236 ms, 388 ms |
| 30 drivers, 90 s | 20 | 99, all `EOFException: Not enough data available` | 304 | 246 ms, 394 ms |
| Two processes of 15 drivers, 90 s | 14, and 0 in the second process | 60: 41 connect timeouts, 19 EOF | 125 | not compared |

An `EOFException` during a WebSocket upgrade means the peer closed the TCP connection before it sent any HTTP status.
A refusal by the server, such as a 429, comes back as a handshake error with a status code, as it did in every tailnet
step. The server's engine is Netty with no connection limit, and the tailnet run held 1 002 sockets on the same server.
So the connections closed in the Funnel path.

At 17 to 19 drivers the server acked in 11 ms on average (p95 of each 10 s window 17 to 112 ms, from the
`rts_ack_latency_seconds` buckets), with 36 MB old gen after GC and 0 to 3 active connections in the main DB pool.

### What the simulator needed

`simulator fleet` could not run against staging before this task. Three changes in `tools/simulator` came out of it:

- `DevTokens` sends the `X-Staging-Token` header, only to the dev token endpoint, when `STAGING_ACCESS_TOKEN` is set.
  `DevTokensTest` checks that it sends nothing to the ticket endpoint.
- `DevTokens` sends at most 4 requests at a time, so the client reuses kept-alive connections, and it retries a failed
  connection like a 429. Before this, 100 drivers opened 100 TLS connections at once, one timed out, and the
  uncaught exception ended the whole run.
- The report prints failed connections by cause (`Failed connections by cause: {...}`).

## What it means for production

- **A small instance is enough for 1 000 drivers.** This laptop is a 2014 CPU with 2 cores and 4 threads, and it ran
  the app, Postgres, Keycloak and nginx together. At 500 drivers it used under a fifth of its CPU, and the app used
  330 MiB of memory at 250 drivers. A 2 vCPU instance for the app, with Postgres on its own host, should hold 1 000
  drivers with headroom. Keep the app's 2 GB memory limit until the heap at 1 000 drivers is measured.
- **Watch the ack tail first.** The first change with load was the slowest acks, not the averages: at 1 000 drivers
  p95 was 135 ms and the maximum 2.1 s. The `AckLatencyHigh` alert (p95 over 500 ms for 5 minutes,
  `deploy/monitoring/alerts.yml`) fires before users notice. Add a dashboard panel for the ack maximum as well.
- **No relay in front of driver sockets.** Funnel is fine for testers and the smoke job, which use a few connections.
  Production ingress has to hold one long-lived socket per driver: a cloud load balancer, or a public IP with TLS
  ended in nginx or Caddy. nginx's default `worker_connections` of 1 024 holds about 500 proxied sockets per worker,
  because each socket uses one connection to the client and one to the app. Check the provider's limit on concurrent connections and its idle timeout, which must be above the 15 s
  ping period (phase 10 notes).
- **The outbox relay is still the expected server limit beyond this.** At 1 000 drivers it delivers 200 events a
  second. The fleet-lag runs measured its ceiling at about 1 800 to 2 430 events a second with Postgres on the same
  machine, and estimated about 1 000 a second (about 5 000 drivers) with Postgres on another host after fix A1. Measure
  `rts_outbox_oldest_age_seconds` on the chosen host before going past a few thousand drivers.
- **Per-IP rate limits and carrier NAT.** Phones behind one carrier NAT share an address. 300 requests a minute is
  plenty for reconnects in normal use, but a mass reconnect after a deploy from one NAT would meet the same 429 storm
  as this test. The simulator and the SDK back off and retry, so drivers come back, only slower.

## Still open

- **The breaking point.** The run stopped at 1 000 drivers by choice. A 2 000-driver step needs about 25 minutes
  because of the rate limit, or less with the limit raised for the run (`HTTP_RATELIMITPERMINUTE`).
- **Server metrics at 1 000 drivers.** CPU, heap, GC and the outbox age were not sampled during that step, so the
  cause of the 2.1 s ack is not known.

## Side findings

- `/metrics` answered on the public Funnel URL to anyone, with pool sizes, socket counts and JVM details. It now
  answers 404 to Funnel requests (`Metrics.kt`). The next run must sample it on the laptop: run the sampler there with
  `BASE_URL=http://127.0.0.1:8080`, or through `ssh rts-staging curl -s 127.0.0.1:8080/metrics`.
- A simulator run writes to the staging database. These runs stored about 7 300 fixes and about 1 460 outbox rows,
  under the `sim-driver-NNN` users that every run reuses.

## How to repeat it

From a machine inside the tailnet, with `STAGING_ACCESS_TOKEN` read from a file so it stays out of the shell history:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./gradlew :tools:simulator:installDist
STAGING_ACCESS_TOKEN="$(tr -d '\n' < ~/.rts-staging-token)" \
  tools/simulator/build/install/simulator/bin/simulator fleet --drivers 500 --dashboards 2 --duration 9m \
  --url https://rts-staging.tail80a3bb.ts.net:8443
```

On the laptop, during the step:

```bash
ssh -t <user>@rts-staging 'sudo docker stats --no-stream'
```

To see the Funnel limit without the simulator, time parallel TLS handshakes:

```bash
seq 30 | xargs -P 30 -I{} curl -s -m 15 -o /dev/null -w '%{http_code} %{time_appconnect}\n' https://rts-staging.tail80a3bb.ts.net/health/live
```
