# Capacity of the staging laptop

T10.7, first run on 2026-12-02. T10.7 stays open until the run from inside the tailnet. This page records what limited a simulated driver fleet on staging, what the server did
under that load, and what it means for sizing production (T10.5).

## The answer

The first limit was the public path, not the server. Through Tailscale Funnel, one client machine holds about 20
connections at once. Every connection beyond that closes during its handshake, and that includes plain HTTP requests.
At that load the staging laptop used 3 to 5 % of its CPU, acked in about 11 ms on average, and had no outbox backlog.
So this run does not find the server's own limit. It finds the following:

- **Funnel caps open connections at about 20 from one client.** A 100-driver run connected 19 drivers in 6 minutes
  and counted 680 failed connections. A 30-driver run connected 20. Two runs of 15 at once connected 14 together,
  and the second run could not get one token.
- **Funnel completes about 4 new TLS connections a second.** 30 parallel requests waited 5 s on average for TLS,
  and 60 parallel requests lost 37 to timeouts.
- **Funnel adds about 225 ms to every ack.** The server acked at p95 in 15 to 22 ms. The client saw p50 236 ms and
  p95 388 ms.

For production, this means the driver sockets must not go through Funnel or any relay like it. T10.5 needs a load
balancer or a public IP with TLS that holds thousands of sockets. The server's own ceiling on this laptop is still to
be measured from inside the tailnet. [The next run](#the-next-run) says how.

## Hardware and setup

| Part | What |
|---|---|
| Server | Staging laptop `rts-staging`: Intel i5-4210H (2 cores, 4 threads, 2014), 16 GB, SSD, Debian 13 |
| Stack on it | One app container (`mem_limit: 2g`, heap max 1.5 GB), Postgres 16, admin-web, Keycloak and its Postgres, all in compose project `rts-staging` (`deploy/staging/compose.yml`) |
| App settings | Staging defaults: DB pool 20 plus relay pool 2, rate limit 300 requests a minute per client IP, fleet tick 2 s, no Redis |
| Path | The public Funnel URL `https://rts-staging.tail80a3bb.ts.net`. Funnel ends TLS on the laptop's `tailscaled`, which proxies to `127.0.0.1:8080` |
| Client | Apple M4 Mac mini (10 cores, 16 GB), Java 21, `simulator fleet`, on a home connection. It is not in the staging tailnet |

## Method

- Each step was one `simulator fleet --drivers N --dashboards 0` run through Funnel. Each driver sends a batch of 5
  fixes every 5 s, so N connected drivers write N fixes a second and N / 5 relay events a second.
- A sampler on the client read the server's `/metrics` every 10 s: sockets, ingest and relay rates, outbox backlog and
  age, the server's ack histogram, heap and GC, the main DB pool, and CPU and load for the app and for the whole
  laptop.
- Server ack p95 comes from the `rts_ack_latency_seconds` buckets in each 10 s window. Client ack latency, from the
  simulator, adds the round trip through Funnel.
- The planned stop rule was any of: server ack p95 over 500 ms, the oldest outbox event over 30 s, over 1 % failed
  connections, old gen after GC over 80 % of the heap, or the laptop's CPU pinned. Only failed connections fired.
- The planned steps were 100, 250, 500 and 1 000 drivers. They stopped after 100, because the path capped the
  connected drivers at about 20.
- Dashboards were not tested. The admin sockets answer only on the admin port, which is reachable only inside the
  tailnet.

## Results

### Runs

| Run | Drivers connected | Failed connections | Batches acked | Client ack (p50, p95) |
|---|---|---|---|---|
| 100 drivers, 6 min | 19 | 680 | 1 031 | 236 ms, 388 ms |
| 30 drivers, 90 s | 20 | 99, all `EOFException: Not enough data available` | 304 | 246 ms, 394 ms |
| Two processes of 15 drivers, 90 s | 14, and 0 in the second process | 60: 41 connect timeouts, 19 EOF | 125 | not compared |

An `EOFException` during a WebSocket upgrade means the peer closed the TCP connection before it sent any HTTP status.
A refusal by the server, such as a 429 from the rate limit, comes back as a handshake error with a status code. None
did. The server's engine is Netty with no connection limit, and the same app held 10 000 sockets in the
[fleet-lag runs](fleet-lag-investigation.md). So the connections closed in the Funnel path.

### The server at 17 to 19 drivers

Steady state of the 100-driver run, 14:57 to 15:01, from 25 samples of `/metrics`:

| Measure | Min | Max | Mean |
|---|---|---|---|
| Driver sockets | 17 | 19 | 17.7 |
| Fixes stored a second | 9 | 25 | 16.6 |
| Relay events a second | 2 | 5 | 3.3 |
| Oldest outbox event | 0 s | 0 s | 0 s |
| Server ack, mean of each window | 10 ms | 16 ms | 11.2 ms |
| Server ack p95 of each window | 17 ms | 112 ms | 24.3 ms |
| Heap used | 38 MB | 73 MB | 56 MB |
| Old gen after GC | 36 MB | 36 MB | 36 MB |
| App CPU, share of the laptop | 1 % | 2 % | 1 % |
| Laptop CPU, all processes | 3 % | 5 % | 4 % |
| Load average, 1 min | 0.1 | 0.3 | 0.2 |

The one 112 ms window was a single slow batch. The main DB pool showed 0 to 3 active connections.

### What the simulator needed

`simulator fleet` could not run against staging before this task. Two changes in `tools/simulator` came out of it:

- `DevTokens` sends the `X-Staging-Token` header, only to the dev token endpoint, when `STAGING_ACCESS_TOKEN` is set.
  `DevTokensTest` checks that it sends nothing to the ticket endpoint.
- `DevTokens` sends at most 4 requests at a time, so the client reuses kept-alive connections, and it retries a failed
  connection like a 429. Before this, 100 drivers opened 100 TLS connections at once, one timed out, and the
  uncaught exception ended the whole run.
- The report prints failed connections by cause (`Failed connections by cause: {...}`).

## What it means for production

- **No relay in front of driver sockets.** Funnel is fine for testers and the smoke job, which use a few connections.
  Production ingress has to hold one long-lived socket per driver: a cloud load balancer, or a public IP with TLS
  ended in nginx or Caddy. Check the provider's limit on concurrent connections and its idle timeout, which must be
  above the 15 s ping period (phase 10 notes).
- **The relay is still the expected first server limit.** The fleet-lag runs on the M4 measured a relay ceiling of
  about 1 800 to 2 430 events a second with Postgres on the same machine. One event is one batch, so that is about
  9 000 to 12 000 drivers. The relay is bound by round trips. With Postgres on another host, at about 0.5 ms a round
  trip, the estimate was about 500 events a second with 4 round trips per event. Fix A1 cut that to 2, so the
  estimate is about 1 000 events a second, about 5 000 drivers. Measure it on the chosen host before you trust it.
- **This laptop has a quarter of the M4's cores.** The app, Postgres, Keycloak and `tailscaled` share 4 threads. Do
  not size production from the M4 numbers alone. A production instance with 2 vCPU is closer to this laptop than to
  the M4.
- **Memory is not the first limit at small scale.** At 18 drivers the old gen after GC stayed at 36 MB of a 1.5 GB
  heap. The heap per socket was not measured, because the run never held more than 20.

## The next run

To find the server's own ceiling, the load must skip Funnel. In order of effort:

1. **A client inside the tailnet.** Put a machine in the `veeci.github` tailnet and point the fleet at
   `https://rts-staging.tail80a3bb.ts.net:8443`. That reaches the app through `tailscale serve` and nginx
   (`deploy/admin-web/nginx.conf`), which also serves the admin sockets, so dashboards can join. nginx's default
   `worker_connections` (1 024 per worker) limits the proxied sockets to about 2 000.
2. **Raise the rate limit for the run.** All simulated drivers share one client IP, and each driver costs 2 requests
   (a token and a socket upgrade), so 1 000 drivers need over 3 minutes of ramp at 300 a minute.
   `deploy/staging/compose.yml` does not pass `HTTP_RATELIMITPERMINUTE` to the app yet. Add
   `HTTP_RATELIMITPERMINUTE: ${HTTP_RATELIMITPERMINUTE:-300}` there first, so a run can raise it in `/srv/rts/.env`.
3. **Run the same steps**, 100, 250, 500, 1 000 and 2 000 drivers, with the stop rule above, and add a
   `docker stats --no-stream` snapshot on the laptop at each step to split CPU between the app and Postgres.

## Side findings

- `/metrics` answered on the public Funnel URL to anyone, with pool sizes, socket counts and JVM details. It now
  answers 404 to Funnel requests (`Metrics.kt`). The next run must sample it on the laptop: run the sampler there with
  `BASE_URL=http://127.0.0.1:8080`, or through `ssh rts-staging curl -s 127.0.0.1:8080/metrics`.
- A simulator run writes to the staging database. These runs stored about 7 300 fixes and about 1 460 outbox rows,
  under the `sim-driver-NNN` users that every run reuses.

## How to repeat it

With `STAGING_ACCESS_TOKEN` in the environment, read from a file so it stays out of the shell history:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./gradlew :tools:simulator:installDist
STAGING_ACCESS_TOKEN="$(tr -d '\n' < ~/.rts-staging-token)" \
  tools/simulator/build/install/simulator/bin/simulator fleet --drivers 100 --dashboards 0 --duration 6m \
  --url https://rts-staging.tail80a3bb.ts.net
```

To see the Funnel limit without the simulator, time parallel TLS handshakes:

```bash
seq 30 | xargs -P 30 -I{} curl -s -m 15 -o /dev/null -w '%{http_code} %{time_appconnect}\n' https://rts-staging.tail80a3bb.ts.net/health/live
```
