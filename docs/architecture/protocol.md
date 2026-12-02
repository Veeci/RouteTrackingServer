# WebSocket Protocol v1

Human-readable description. The normative, machine-readable contract is
`protocol/src/main/resources/asyncapi/rts-ws-v1.yaml` (AsyncAPI 3.0) plus golden samples in
`protocol/src/test/resources/golden/` (one file per message type). `GoldenFilesTest` in the `protocol`
module checks that the code encodes each message to its golden file, decodes the file back, and that
the AsyncAPI schema accepts the file. The Kotlin classes, error codes (`WsErrorCodes`) and close codes
(`WsCloseCodes`) are in the same module.

## Using the library from the SDK

The `protocol` module is published as `veeci.practicing:rts-protocol` to GitHub Packages
(`https://maven.pkg.github.com/Veeci/RouteTrackingServer`). The `Publish protocol` workflow runs on every
push to `main` that changes `protocol/**` or the version catalog, runs `:protocol:check`, and publishes
version `1.0.<run number>`. Pin an exact version. The jar also carries `asyncapi/rts-ws-v1.yaml`.

Requirements for a consumer:

- Java 17 bytecode or newer. The classes are compiled for Java 17, so Android projects can use them.
- Kotlin 2.3 or newer, with the matching `org.jetbrains.kotlin.plugin.serialization`. The library is built
  with Kotlin 2.4, and a compiler reads metadata at most one version ahead. Kotlin 2.0 fails with a compiler
  exception.
- `kotlinx-serialization-json` comes in as an `api` dependency.

GitHub Packages needs a token to read, even for a public repository. On a developer machine, put a classic
token with `read:packages` in `~/.gradle/gradle.properties` as `gpr.user` and `gpr.key`. The SDK's CI cannot
use its own `GITHUB_TOKEN`: Maven packages take their permissions from the linked repository, so only workflows
in this repository can read them with `GITHUB_TOKEN`, and the package settings have no **Manage Actions access**.
Store the same kind of token as the secret `GPR_KEY` in the SDK repository and pass it to Gradle as
the job variables `GPR_USER: Veeci` and `GPR_KEY: ${{ secrets.GPR_KEY }}`. Avoid
`ORG_GRADLE_PROJECT_gpr.key`: Gradle did not see a variable name with a dot in it on GitHub Actions.

```kotlin
// settings.gradle.kts of the SDK
dependencyResolutionManagement {
    repositories {
        maven("https://maven.pkg.github.com/Veeci/RouteTrackingServer") {
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GPR_USER")
                password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GPR_KEY")
            }
            content { includeGroup("veeci.practicing") }
        }
    }
}
```

To try a change before it is merged, run `./gradlew :protocol:publishToMavenLocal` here. It publishes
`1.0.0-SNAPSHOT`. Add `mavenLocal()` to the SDK's repositories for that test only.

## Endpoints

| Path | Who | Auth | Purpose |
|---|---|---|---|
| `/ws/v1/driver` | Driver SDK | `Authorization: Bearer <token>` (header) or `?token=` (fallback for clients that can't set headers) | Upload fixes and device status; receive ACKs and commands |
| `/ws/v1/guest` | Guest app | same | Subscribe to one trip; receive driver position, progress and events |
| `/ws/v1/admin/fleet` | Admin dashboard (browser) | `?ticket=` only, from `POST /api/v1/admin/ws-tickets` (phase 11c) | Watch the drivers in a map area: a snapshot, then a delta or cluster counts every 2 s |
| `/ws/v1/admin/trip` | Admin dashboard (browser) | same as the fleet socket (phase 12a) | Watch any one trip live, with the guest's messages |

Since phase 3 both endpoints need an access token (a JWT; in dev and test, get one from
`POST /api/v1/dev/tokens`). The server checks the token on the upgrade request: without a valid token the
upgrade fails with HTTP 401 and no socket opens. A valid token with the wrong role (a GUEST on the driver
endpoint, a DRIVER on the guest endpoint) opens the socket and closes it at once with 4403. The driver is
identified by the token; `deviceId` in `hello` only names the device.

The admin sockets (fleet and trip) take no token. A browser cannot set headers on a WebSocket, and a token in a URL
ends up in proxy and access logs. The dashboard trades its token for a ticket over REST instead. A ticket is valid 30 s,
works once and opens either admin socket. The ticket route accepts both kinds of staff token: the server's own HS256
token and, since 12g, the identity provider's RS256 token. Without a valid ticket the upgrade fails with HTTP 401. A ticket of a GUEST
or DRIVER closes the socket with 4403.

When the server has an admin port (`HTTP_ADMINPORT`, phase 12a), the admin sockets answer only there, and the public
port answers their upgrade with 404. The driver and guest sockets answer on both ports. Staging publishes the admin port
on its private network only, so a phone on the internet never reaches the admin sockets.

## Envelope

Every frame is a JSON text frame holding one message. Polymorphism uses kotlinx.serialization's
class discriminator `"type"`:

```json
{ "type": "fix_batch", "seq": 42, "fixes": [ ... ] }
```

Messages are grouped into sealed hierarchies in the `protocol` module, one pair per endpoint:

```kotlin
@Serializable sealed interface ClientMessage        // sent by driver devices
@Serializable sealed interface ServerMessage        // sent by the server on the driver socket; `error` on both sockets
@Serializable sealed interface GuestClientMessage   // sent by guest apps
@Serializable sealed interface GuestServerMessage   // sent by the server on the guest and staff trip sockets
```

Unknown `type` values are rejected with `error{code=UNKNOWN_MESSAGE}` and the session stays open
(forward compatibility: a newer SDK must not be disconnected by an older server).

## Driver session

### Handshake

```
client → hello    { protocolVersion: 1, deviceId, sessionId, lastAckedSeq, sdkVersion, device? }
server → welcome  { sessionId, resumeFromSeq, serverTime, limits: { maxFixesPerBatch, maxFrameBytes, maxMessagesPerSecond } }
```

- `sessionId` is generated by the SDK when tracking starts (UUID) so it survives reconnects.
- The location provider is a field of each fix, not of the session: the SDK can fall back from GMS
  to AOSP while a session runs.
- `device` (phase 9, optional) describes the phone: `manufacturer`, `model`, `androidSdk`, `rom`, `hasGms`, each
  optional. The server stores it on the session for the provider report. A hello without it keeps the stored one.
- `resumeFromSeq` = highest seq the server has stored for that session + 1. The client resends
  everything from there. The server's number wins over the client's `lastAckedSeq`.
- No `hello` within 10 s → close `4401 HANDSHAKE_TIMEOUT`.
- `protocolVersion` unsupported → close `4400 UNSUPPORTED_VERSION`.

### Upload

```
client → fix_batch      { seq, fixes: [Fix, ...] }            // 1..maxFixesPerBatch fixes
server → ack            { seq, accepted, rejected: [{index, reason}] }
client → device_status  { at, battery: { levelPercent, isCharging, temperatureC?, profile? }, motion? }   // phase 4; gnss in phase 9
```

`device_status` is sent every 30 s while tracking runs, also while the driver is parked: it is the driver's
heartbeat, and it moves the session's last-seen time. The server sends no reply. A `levelPercent` outside 0 to
100 gets `error{INVALID_MESSAGE}` and the session stays open. Before `hello` it closes the socket with 4401.
`profile` and `motion` are free strings; a server treats a value it does not know as normal.

```
```

`Fix`:

```json
{ "lat": 10.7769, "lng": 106.7009, "accuracyM": 8.5,
  "speedMps": 11.2, "speedAccuracyMps": 0.8,
  "bearingDeg": 87.0, "bearingAccuracyDeg": 4.0,
  "altitudeM": 12.0, "verticalAccuracyM": 3.5,
  "recordedAt": "2026-09-30T02:15:04.120Z", "provider": "GMS_FUSED", "mock": false,
  "satellites": { "usedInFix": 14, "meanCn0DbHz": 31.5 } }
```

| Field | Required | Meaning | Android SDK source (`location_sdk`) |
|---|---|---|---|
| `lat`, `lng` | yes | WGS 84 degrees | `LocationReading.latitude`, `.longitude` |
| `accuracyM` | yes | Horizontal accuracy radius in meters (68% confidence) | `accuracyMeters` |
| `speedMps`, `speedAccuracyMps` | no | Meters per second | `speedMetersPerSecond`, `speedAccuracyMetersPerSecond` |
| `bearingDeg`, `bearingAccuracyDeg` | no | Degrees, 0 = north | `bearingDegrees`, `bearingAccuracyDegrees` |
| `altitudeM`, `verticalAccuracyM` | no | Meters | `altitudeMeters`, `verticalAccuracyMeters` |
| `recordedAt` | yes | UTC time at which the device recorded the fix (device clock) | `timeMs` |
| `provider` | no, default `UNKNOWN` | `GMS_FUSED`, `AOSP_GPS`, `AOSP_NETWORK`, `AOSP_FUSED`, `UNKNOWN`; an unknown string decodes to `UNKNOWN` | Needs an SDK change: `LocationReading.provider` is `"fused"` for both GMS and AOSP fused fixes |
| `mock` | no, default `false` | The OS marked the fix as coming from a mock location provider | `isMock` |
| `satellites.usedInFix`, `satellites.meanCn0DbHz` | no (absent for Wi-Fi or cell fixes) | Satellites used in the fix and their mean carrier-to-noise density | Needs an SDK change: `GnssReading` (the latest reading at the time of the fix) is internal today |

A fix with `mock = true` is rejected with reason `MOCK_LOCATION`. It is still part of the ACKed batch.

### ACK semantics

1. The server sends `ack{seq}` **only after the batch is durably stored** (transaction committed).
2. Writes are **idempotent** per `(sessionId, seq)`: a batch whose seq is already stored is not
   stored again, but is ACKed again with the original counts.
3. Rejected fixes (failed validation or filters) are still part of an ACKed batch: `ack` means "the
   server has processed this batch", not "every fix was kept". The client deletes the batch either way.
4. Batches may arrive out of order after a reconnect; the server stores them by seq and does not
   require contiguity. Gaps are reported in telemetry, not treated as errors.
5. The client deletes a batch from its local queue only on receipt of its `ack`.

### Batch numbering (client rules)

The server identifies a batch by `(sessionId, seq)`. Points need no IDs of their own: a point is
identified by `(sessionId, seq, index)`. Retries are safe only if the client follows these rules:

1. `seq` starts at 1 for each `sessionId` and increases by 1 for every new batch.
2. The client assigns `seq` when it writes the batch to its on-disk queue, before the first send.
3. After a batch has a `seq`, its content never changes: no adding, removing, splitting or merging of points.
4. After a reconnect, the client resends the same batch with the same `seq` and the same content.
5. If the server does not answer within 10 s (no `welcome` after `hello`, or no `ack` after a batch), the
   client closes the connection and connects again, with a wait that doubles after each failed attempt. The
   server sends an `ack` only after the batch is committed, so a missing ack can mean a slow database: the
   batch may be stored or not, and rule 4 handles both cases.

If the same `seq` arrives again with different content, the server keeps the first copy and ACKs the
original counts. The server does not compare or store the second copy.

```
Phone                                   Server
  │── fix_batch seq=41 ────────────────►│ store (session, 41)
  │◄──────────────────────── ack seq=41 ─│
  │── fix_batch seq=42 ──X  (drop)       │
  │ ...reconnect...                      │
  │── hello lastAckedSeq=41 ───────────►│
  │◄──────────── welcome resumeFrom=42 ──│
  │── fix_batch seq=42 ────────────────►│ store (session, 42)
  │◄──────────────────────── ack seq=42 ─│
```

### Commands (phase 5)

```
server → command      { commandId, kind, maxAccuracy?, minIntervalMs?, reason?, regions?: [{id, lat, lng, radiusM}] }
client → command_ack  { commandId, result: applied | rejected, reason? }
```

- `kind` is SET_CONSTRAINT (maxAccuracy HIGH/BALANCED/LOW/PASSIVE, minIntervalMs, reason), REGISTER_GEOFENCES
  (regions) or FLUSH_QUEUE (no fields).
- The server sends a command live if the driver is connected, else right after the next `welcome`, before any
  ack. It sends a command again after every reconnect until it gets `command_ack`, so **the device handles each
  `commandId` once** and acks a repeat again. A command not acked within 10 minutes expires and is never sent.
- No reply to `command_ack`. An unknown `commandId` gets `error{COMMAND_NOT_FOUND}`; a malformed one or another
  `result` gets `error{INVALID_MESSAGE}`. The session stays open.

### Trip cancelled (phase 11d)

```
server → trip_event  { tripId, event: status_changed, status: CANCELLED, at, cancelledBy: GUEST | DRIVER | OPERATOR }
```

- The trip the driver is assigned to was cancelled. It is the guest's `trip_event` frame, and the only `trip_event`
  the driver socket carries. The app can tell the driver who stopped the trip, and stop navigating.
- It goes once to the sockets open at that moment, on any instance, and is not sent again after a reconnect. A
  driver who was offline learns it from the `trip_ended` command (phase 5) or `GET /api/v1/trips/{id}`.
- No reply.

### Routes (phase 7)

```
server → route_updated  { tripId, kind: TRIP | APPROACH, routeVersion, polyline, distanceM, durationS, reason: initial | status_changed | off_route }
```

- The route the driver follows from now on, the same message the guest gets. It comes when the APPROACH route is
  planned (`initial`), when the ride starts and the TRIP route takes over (`status_changed`), after a re-route
  (`off_route`), and right after every `welcome` while the driver has an active trip with a route (`initial` or
  `off_route`, why that version exists).
- It is not acked. The resend after each `welcome` is how a device that was offline catches up; the highest
  `routeVersion` of a kind wins.

## Guest session

```
client → subscribe        { tripId }
server → subscribed       { trip: { tripId, status, pickup, destination, driverId?, updatedAt, route? } }
server → driver_position  { tripId, lat, lng, bearingDeg?, speedMps?, recordedAt }
server → trip_progress    { tripId, target: PICKUP | DESTINATION, remainingM, etaS, basis: STRAIGHT_LINE | ROUTE, routeVersion? }
server → trip_event       { tripId, event: status_changed | driver_arriving | driver_low_battery | driver_stale | driver_back | off_route, status, at, remainingM?, levelPercent?, lastSeenAt?, cancelledBy? }
server → route_updated    { tripId, kind: TRIP | APPROACH, routeVersion, polyline, distanceM, durationS, reason: initial | status_changed | off_route }
```

- One socket watches one trip. A second `subscribe` on the same socket gets `error{INVALID_MESSAGE}`.
- A guest may watch only their own trips. Another user's trip gets `error{TRIP_NOT_FOUND}`, exactly like a
  trip that does not exist, so trip ids cannot be probed. The socket stays open.
- `subscribed` carries the trip as it is now. Live messages follow while the trip runs.
- `subscribed.trip.route` (phase 7) is the route the driver follows now: `{ kind: TRIP | APPROACH, routeVersion,
  polyline, distanceM, durationS }`. TRIP (pickup to destination) during the ride, APPROACH (driver to pickup)
  before it. It is absent when there is none: before a driver accepts, and after accept until the server has
  planned the APPROACH route from the driver's first fix. `polyline` is a Google Encoded Polyline, precision 5
  (`PolyUtil.decode` on Android).
- `driver_position` and `trip_progress` are "latest wins": they are not stored, and a client that reads too
  slowly skips old ones (the server keeps at most 64 per trip). The server sends each position before the
  progress computed from it.
- `trip_progress.basis` says how `remainingM` was measured. With `ROUTE` (phase 7), the driver's fix is snapped
  onto the route `routeVersion` names, and `remainingM` is the distance left along it. `etaS` is the route's
  planned time for that distance, times the planned speed divided by the driver's smoothed speed, kept between
  0.5 and 3 times the plan. With `STRAIGHT_LINE` (no route for this stage), `remainingM` is a straight line and
  `etaS` the remaining distance divided by a smoothed speed (exponential moving average, α = 0.3), with at
  least 2 m/s, so a waiting driver does not give an endless ETA.
- `trip_event` is sent for each change of stage; the server reads the trip again first, so `status` is always
  the trip's current stage. When changes come quickly, a stage in between may be skipped.
- `trip_event` with `event: driver_arriving` (phase 4) says the driver came within 200 m of the pickup for 2 fixes in
  a row. `status` is the stage at that time and `remainingM` the straight-line distance. It is sent again only
  after the driver was beyond 300 m for 2 fixes in a row. Phase 4 adds more `event` values, so a client must
  ignore values it does not know; `status` is always present, so older clients keep decoding the message.
- `trip_event` with `event: driver_low_battery` (phase 4) says the driver's phone is at 15 % or less and not
  charging, or reports the CRITICAL profile. `levelPercent` is the level. It is sent again only after the phone
  reached 25 % or was charging. It is sent for an ACCEPTED, ARRIVED or IN_PROGRESS trip.
- `trip_event` with `event: driver_stale` (phase 4) says nothing came from the driver's phone for 60 s;
  `lastSeenAt` is when it was last heard. `driver_back` follows when the phone is heard again, within 10 s. They
  come in pairs, never two `driver_stale` in a row.
- `trip_event` with `event: off_route` (phase 7) says the driver left the planned route: 3 fixes in a row more
  than 50 m beside it, each with an accuracy of 30 m or better. A fix within 30 m resets the count. The server
  then plans again from the driver's position, at most once every 30 s per trip.
- `route_updated` (phase 7) says the driver follows a new route: draw its `polyline` instead of the old line.
  Later `trip_progress` messages carry its `routeVersion`. `reason` says why: `initial` (the APPROACH route,
  planned from the driver's first fix after accept), `status_changed` (the ride started; the TRIP route takes
  over) or `off_route` (after an `off_route` event). When no route could be planned after `off_route`, no
  `route_updated` comes and the old route stays. `reason` may get new values, so a client ignores those it does
  not know.
- When the arrival rules see the driver at the pickup, the server moves the trip to ARRIVED itself, and the guest
  gets the usual `status_changed` with `status: ARRIVED`.
- After a final stage (COMPLETED, CANCELLED) the server sends that `trip_event` and closes the socket with 1000.
- `trip_event` with `status: CANCELLED` carries `cancelledBy` (phase 11d): `GUEST`, `DRIVER` or `OPERATOR`. OPERATOR
  is staff, who may also stop a ride in progress. The staff's reason stays in the audit log and never reaches a
  client. The field is absent from older servers, and when a reconnecting guest reads an update older than the cancel.
- A guest who reconnects (phase 10) gets the trip's latest update again, which may be a `trip_event` it already
  showed. Treat `trip_event` as idempotent by `(event, at)`: the same pair is the same event.
- Reconnect after close 1001 (a deploy) or a dropped connection with "full jitter": wait a random time between 0
  and a ceiling that starts at 1 s and doubles after each failure, up to 30 s. Without the randomness, every phone
  a deploy disconnected retries at the same moments. The simulator's `Backoff` is the reference.
  A `subscribe` to a trip that has already ended gets `subscribed` and then the same close.

## Staff trip session (phase 12a)

`/ws/v1/admin/trip` is the guest session for staff: the same messages, in the same order, with the same rules as
above. Two things differ:

- It authenticates with a ticket, like the fleet socket. Only OPERATOR and ADMIN may stay.
- Staff may watch any trip. `TRIP_NOT_FOUND` then means only that the trip does not exist.

A staff watcher counts as a watcher of the trip, like a guest. The first watcher makes device control raise the
driver's tracking precision, and the last one to leave lowers it again (outside a ride). The dashboard's live trip view
therefore gets the same fix rate a guest sees.

The guest socket stays for guests only, with the token in the header (decision D8 in the phase 12 plan).

## Errors and close codes

`server → error { code, message, correlatesTo? }` for recoverable problems; the session stays open.

| Error code | Meaning |
|---|---|
| `MALFORMED_MESSAGE` | The frame is not valid JSON |
| `INVALID_MESSAGE` | Valid JSON with a wrong shape; also a `hello` with an invalid `sessionId` or `deviceId`, and a second `hello` |
| `UNKNOWN_MESSAGE` | A `type` that this server does not know (for example from a newer SDK) |
| `RATE_LIMITED` | More messages per second than `limits.maxMessagesPerSecond`; this message was dropped |
| `EMPTY_BATCH`, `BATCH_TOO_LARGE`, `INVALID_SEQ` | The batch was not stored and gets no ack; `correlatesTo` is its seq |
| `SESSION_DEVICE_MISMATCH` | The `hello` names a session that another device or driver started. Start a new session and send `hello` again |
| `TRIP_NOT_FOUND` | Guest socket: no such trip, or one this guest may not see. Staff trip socket: no such trip |

The constants are in `WsErrorCodes` (protocol errors) and `TrackingError` (business errors) in code, and in
the `Error` schema of the AsyncAPI document.

| Close code | Meaning | Client should |
|---|---|---|
| 1000 | Normal close | Stop |
| 1001 | Server shutting down | Reconnect with backoff |
| 1008 | Policy violation (auth failed mid-session) | Refresh token, reconnect |
| 1009 | Frame too large | Split batches; reconnect |
| 1011 | Internal error | Reconnect with backoff |
| 1013 | Fleet socket only: the client did not take a message within 5 s (phase 11c) | Reconnect with a new ticket |
| 4400 | Unsupported protocol version | Stop, report |
| 4401 | Handshake timeout / missing hello | Reconnect |
| 4403 | The token's role may not use this endpoint, or the driver was disabled by an admin (phase 11, reason `Driver disabled`) (`WsCloseCodes.FORBIDDEN_ROLE`) | Stop |

## Keepalive

WebSocket ping every 15 s, timeout 15 s (Ktor `pingPeriod`/`timeout`). Ktor does not tell the application
about pongs, so presence counts stored batches and `device_status` only: a driver with neither for
`events.staleAfter` (default 60 s) is reported to guests as `trip_event{driver_stale}` (phase 4). The SDK
therefore sends `device_status` every 30 s, also while parked.

## Limits

| Limit | Default | Enforced by |
|---|---|---|
| Max frame size | 64 KiB | Ktor `maxFrameSize` → close 1009 |
| Max fixes per batch | 100 | handler → `error{code=BATCH_TOO_LARGE}`, batch not ACKed |
| Max inbound messages/s per session | 20 | handler token bucket → `error{code=RATE_LIMITED}` |
