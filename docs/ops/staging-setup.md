# Staging on a home laptop: setup guide

This guide builds the staging environment from [phase 1.5](../plan/phase-01b-staging.md) on one old laptop, at
no cost. Follow the parts in order. Each step ends with a check, and you should not move on until it passes.

| Machine | Hostname | Role |
|---|---|---|
| Staging laptop (i5-4210H, 16 GB) | `rts-staging` | Runs the app, Postgres, the admin dashboard and its Keycloak, serves the public URL |
| Your Mac | | Admin access over Tailscale, deploy key generation |

The end result is `https://rts-staging.<tailnet>.ts.net`, deployed on every merge to `main`.

You need: a USB stick of 1 GB or more, an Ethernet cable for the laptop if you can, a free Tailscale account (sign in
with GitHub), and admin rights on the GitHub repository.

---

## Part 1. Prepare the laptop

Do steps 1.1 to 1.6 on the staging laptop. Use hostname `rts-staging`.

### 1.1 Check the hardware

Boot any Linux live USB, or the existing OS, and check that the disk is an SSD.

```bash
lsblk -o NAME,SIZE,ROTA,MODEL
```

`ROTA=0` means SSD. If the laptop still has a spinning disk (`ROTA=1`), replace it before you continue: Postgres and
the graph load are slow on a hard disk.

### 1.2 BIOS settings

Open the BIOS setup (usually F2, F10 or Del at power-on) and set these where the laptop has them:

- "Restore on AC power loss" or "Power on with AC": On.
- Wake on LAN: optional.
- Boot order: USB first for the install, then the internal disk.

Many laptops have no power-loss option. The battery then acts as a small UPS, which is enough for short cuts.

### 1.3 Install Debian 13

1. Download the Debian 13 "netinst" amd64 image from <https://www.debian.org/distrib/> and write it to the USB
   stick, for example with balenaEtcher or `dd`.
2. Boot from the stick and choose "Install" (the text installer is fine).
3. Hostname: `rts-staging`. Domain: leave empty.
4. Leave the root password empty. The installer then gives your user `sudo`.
5. Partitioning: "Guided, use entire disk", all files in one partition.
6. Software selection: untick every desktop environment. Tick only "SSH server" and "standard system utilities".
7. Finish and reboot, then remove the stick.

Check: log in on the laptop and run `hostnamectl`. It shows the right hostname and `Debian GNU/Linux 13`.

### 1.4 Keep the laptop awake with the lid closed

```bash
sudo sed -i 's/^#\?HandleLidSwitch=.*/HandleLidSwitch=ignore/' /etc/systemd/logind.conf
sudo sed -i 's/^#\?HandleLidSwitchExternalPower=.*/HandleLidSwitchExternalPower=ignore/' /etc/systemd/logind.conf
sudo sed -i 's/^#\?HandleLidSwitchDocked=.*/HandleLidSwitchDocked=ignore/' /etc/systemd/logind.conf
sudo systemctl restart systemd-logind
sudo systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target
```

Check: close the lid, wait two minutes, then `ping rts-staging.local` or the laptop's IP from your Mac. It still
answers. Keep the closed laptop on a hard surface with its vents clear, because a closed lid traps heat.

### 1.5 Network and updates

1. Plug the laptop into the router with Ethernet if you can. Wi-Fi works, but it drops more often.
2. In the router's admin page, reserve a fixed DHCP address for the laptop. Tailscale makes this optional, but it
   helps when Tailscale itself is down.
3. Install security updates automatically:

```bash
sudo apt update && sudo apt full-upgrade -y
sudo apt install -y unattended-upgrades curl rsync
sudo dpkg-reconfigure -plow unattended-upgrades   # answer Yes
```

### 1.6 Install Tailscale

```bash
curl -fsSL https://tailscale.com/install.sh | sh
```

Do not run `tailscale up` yet. Part 2 sets up tags first.

---

## Part 2. Set up the tailnet

Do this part in the Tailscale admin console (<https://login.tailscale.com/admin>) and on the laptop.

### 2.1 Install Tailscale on your Mac

Install the Tailscale app from <https://tailscale.com/download> and sign in. This creates your tailnet. Your
tailnet's DNS name, for example `tail1234.ts.net`, is on the admin console's **DNS** page.

### 2.2 Turn on MagicDNS and HTTPS

On the **DNS** page:

1. Enable **MagicDNS** if it is off.
2. Under **HTTPS Certificates**, click **Enable HTTPS**.

Funnel needs both.

### 2.3 Edit the access policy

Open **Access controls**. The default policy lets every device reach every other device. Replace that with rules
that give each machine only what it needs. Merge these sections into the policy file and save:

```jsonc
{
  "tagOwners": {
    "tag:staging": ["autogroup:admin"],
    "tag:ci":      ["autogroup:admin"],
  },

  "grants": [
    // You and your own devices reach everything (SSH, metrics, psql through SSH).
    {"src": ["autogroup:member"], "dst": ["*"], "ip": ["*"]},
    // GitHub Actions deploy jobs reach SSH on the staging laptop, the dashboard's port 8443 and Keycloak's ports 8444
    // (phase 12g) and 10000 (step 6.9) for the smoke tests.
    {"src": ["tag:ci"], "dst": ["tag:staging"], "ip": ["22", "8443", "8444", "10000"]},
  ],

  "nodeAttrs": [
    // Funnel is allowed on the staging laptop. Tagged devices are not members, so the tag is listed explicitly.
    {"target": ["autogroup:member", "tag:staging"], "attr": ["funnel"]},
  ],
}
```

If your policy has an `"acls"` section with an allow-all rule (`"src": ["*"], "dst": ["*:*"]`), remove that rule.
Otherwise the CI node could reach every device in your tailnet.

### 2.4 Join the laptop with a tag

On the staging laptop:

```bash
sudo tailscale up --advertise-tags=tag:staging
```

The command prints a login URL. Open it on your Mac and approve. A tagged device is owned by the tailnet, not by
your user, and its key does not expire, so the laptop does not drop off the tailnet after six months.

Check, from your Mac:

```bash
ssh <your-user>@rts-staging
```

It connects by MagicDNS name. From now on you can administer the laptop from the Mac, from anywhere.

### 2.5 Lock down SSH

On your Mac, copy your public key to the laptop, then turn off password logins:

```bash
ssh-copy-id <your-user>@rts-staging
```

Then, on the laptop:

```bash
echo 'PasswordAuthentication no' | sudo tee /etc/ssh/sshd_config.d/10-no-passwords.conf
sudo systemctl reload ssh
```

Check: `ssh <your-user>@rts-staging` still connects without a password.

---

## Part 3. Set up the staging laptop (`rts-staging`)

Run every command in this part on the laptop unless the step says otherwise.

### 3.1 Install Docker from Docker's apt repository

Docker documents the apt repository as the recommended method on Debian 13 (trixie). The convenience script is
meant only for testing.

```bash
sudo apt install -y ca-certificates curl
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/debian/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
sudo tee /etc/apt/sources.list.d/docker.sources > /dev/null <<EOF
Types: deb
URIs: https://download.docker.com/linux/debian
Suites: $(. /etc/os-release && echo "$VERSION_CODENAME")
Components: stable
Signed-By: /etc/apt/keyrings/docker.asc
EOF
sudo apt update
sudo apt install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

Check: `sudo docker run --rm hello-world` prints "Hello from Docker!".

### 3.2 Create the `deploy` user and the folder layout

```bash
sudo adduser --disabled-password --gecos "" deploy
sudo usermod -aG docker deploy
sudo mkdir -p /srv/rts/osm /srv/rts/backups /srv/rts/keycloak
sudo chown -R deploy:deploy /srv/rts
```

`deploy` has no password and logs in only with SSH keys. Membership in the `docker` group is equal to root on this
machine, so treat the deploy key as a root key.

Layout:

| Path | Content |
|---|---|
| `/srv/rts/.env` | Secrets, mode 600 |
| `/srv/rts/compose.yml`, `deploy.sh`, `backup.sh` | Copied in by each deploy |
| `/srv/rts/current-tag` | The SHA that is running now |
| `/srv/rts/keycloak/rts-realm.json` | The staging realm, copied in by each deploy. Keycloak imports it once, on its first start |
| Docker volume `rts-staging_keycloak-db-data` | Keycloak's database: the realm, the staff accounts and their roles |
| `/srv/rts/osm/hanoi.osm` | The road graph, mounted read-only |
| Docker volume `rts-staging_osm-cache` | The binary graph cache, `hanoi.graph`, mounted at `/app/data/osm/cache` |
| `/srv/rts/backups/` | Local dumps, 14 days: `rts-<date>.dump`, and `keycloak-<date>.dump` once Keycloak runs |

### 3.3 Write the secrets file

```bash
sudo -u deploy bash -c 'umask 077; cat > /srv/rts/.env' <<EOF
DB_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -hex 32)
STAGING_ACCESS_TOKEN=$(openssl rand -hex 24)
EOF
sudo ls -l /srv/rts/.env
```

Check: the file shows `-rw------- deploy deploy`. Hex values are used because they contain no characters that
need quoting when `deploy.sh` reads the file. `openssl rand -hex 24` gives 48 characters. The app refuses to start
in staging when `STAGING_ACCESS_TOKEN` is missing or shorter than 32 characters.

If you wrote this file earlier with a `DB_MIGRATEONSTART=true` line, delete that line. `deploy.sh` now runs the
migrations itself, with `/app/bin/migrate`.

Save `STAGING_ACCESS_TOKEN` in your password manager. Testers need it to get tokens:

```bash
sudo grep STAGING_ACCESS_TOKEN /srv/rts/.env
```

### 3.4 Download the Hanoi road graph

```bash
sudo -u deploy curl --fail --show-error --user-agent 'rts-osm-download/1.0' --output /srv/rts/osm/hanoi.osm \
  --data-urlencode 'data=[out:xml][timeout:180];way["highway"~"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|service)(_link)?$"](20.95,105.75,21.10,105.90);(._;>;);out body;' \
  https://overpass-api.de/api/interpreter
ls -lh /srv/rts/osm/hanoi.osm
```

This is the same query as [`docs/data/osm.md`](../data/osm.md). Expect about 30 MB. Keep `--user-agent`: Overpass
answered 406 without it. If it answers 429, 502 or 504, wait a minute and retry.

Check: the file exists, is larger than 20 MB and ends with `</osm>` (`tail -c 20 /srv/rts/osm/hanoi.osm`). Do this before the first deploy. If the file is missing when the
container starts, Docker creates an empty directory at that path and the graph load fails.

The first start after a new `hanoi.osm` parses the XML, which takes tens of seconds on this laptop, and writes a
binary cache to the `osm-cache` volume. Later starts hash the OSM file, find a matching cache and read it in well under
a second. Check it in the app logs:

```bash
sudo docker logs rts-staging-app-1 2>&1 | grep -i "road graph"
```

The first start logs "Wrote the road graph cache". Later starts log "Read the road graph from the cache". A new
download of `hanoi.osm` changes its hash, so the next start rebuilds the cache by itself. To force a rebuild, remove
the volume while the app is stopped: `sudo docker volume rm rts-staging_osm-cache`.

### 3.5 Turn on Funnel

```bash
sudo tailscale funnel --bg 8080
tailscale funnel status
```

`--bg` keeps Funnel running in the background and brings it back after a reboot. The public port is 443 and the
target is `http://127.0.0.1:8080`. Funnel allows only public ports 443, 8443 and 10000.

Check: `tailscale funnel status` shows `https://rts-staging.<tailnet>.ts.net` with `proxy http://127.0.0.1:8080`
and says the address is available on the internet. Public DNS for the name can take up to 10 minutes to appear.

Funnel points at 8080 only. The app's admin port, 8081 (phase 12a), must never be behind Funnel. On 8080 every
`/api/v1/admin` route and `/ws/v1/admin` socket answers 404, so the internet never reaches the admin API.

Until the app runs, the URL answers 502. That is expected.

Then add the admin dashboard's entry (phase 12f). `tailscale serve` is the tailnet-only sibling of Funnel: the same
name and certificate, but only devices in your tailnet can connect.

```bash
sudo tailscale serve --bg --https=8443 http://127.0.0.1:8090
tailscale serve status
```

Check: `tailscale serve status` lists both entries. Port 443 shows `proxy http://127.0.0.1:8080` and "(Funnel on)".
Port 8443 shows `proxy http://127.0.0.1:8090` and is tailnet only. If the 8443 entry also says Funnel is on, turn it
off with `sudo tailscale funnel --https=8443 off`: the dashboard must never be public.

Until the first deploy starts the `admin-web` container, `https://rts-staging.<tailnet>.ts.net:8443` answers 502.

Keycloak, the staff login of the dashboard, gets a third entry on port 8444 later, in step 6.7. Step 6.9 adds a
fourth, Funnel on port 10000, which publishes only Keycloak's login paths for phones.

### 3.6 Create the deploy key

On your **Mac**, create a key used only by GitHub Actions:

```bash
ssh-keygen -t ed25519 -N "" -C "rts-staging-deploy" -f ~/.ssh/rts-staging-deploy
```

Install the public half for the `deploy` user on the laptop:

```bash
ssh <your-user>@rts-staging "sudo -u deploy bash -c 'install -d -m 700 ~/.ssh && cat >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys'" < ~/.ssh/rts-staging-deploy.pub
```

Record the laptop's host key, which GitHub will trust:

```bash
ssh-keyscan -t ed25519 rts-staging > ~/rts-staging-known-hosts
cat ~/rts-staging-known-hosts
```

Check: `ssh -i ~/.ssh/rts-staging-deploy deploy@rts-staging docker ps` lists no containers and no error.

---

## Part 4. The deploy files in the repository (tasks T1b.5 and T1b.7)

These files are in the repository. Nothing to type in. Each deploy copies the first four to `/srv/rts/`.

| File | What it does |
|---|---|
| [`deploy/staging/compose.yml`](../../deploy/staging/compose.yml) | The stack: `db` (Postgres 16, no published port), `app` (the image `:<sha>`, public port `127.0.0.1:8080`, admin port `127.0.0.1:8081`, 2 GB limit, the road graph mounted read-only) `admin-web` (the dashboard's nginx, `:<sha>` from the same commit, `127.0.0.1:8090`), and `keycloak` with its own `keycloak-db` (phase 12g, pinned to 26.8.1, `127.0.0.1:8180`, started only once `.env` sets `KEYCLOAK_URL`). One instance and no Redis: `REDIS_URL` is empty |
| [`deploy/staging/deploy.sh`](../../deploy/staging/deploy.sh) | `bash /srv/rts/deploy.sh <full-sha>`: pull both images, start Keycloak if `.env` sets `KEYCLOAK_URL` and wait for it, run `/app/bin/migrate`, start the app, wait up to 180 s for `/health/ready`, start `admin-web` and smoke-test it. If either fails, start the previous tags of both again |
| [`deploy/staging/smoke-admin-web.sh`](../../deploy/staging/smoke-admin-web.sh) | `bash smoke-admin-web.sh <base-url> [sha]`: the dashboard's files, headers, the worker's MIME type, and a 401 from the admin port through the proxy. `deploy.sh`, the deploy job and CI run it |
| [`deploy/staging/backup.sh`](../../deploy/staging/backup.sh) | Nightly `pg_dump` of the app's database, and of Keycloak's when it runs, kept 14 days in `/srv/rts/backups` on the laptop |
| [`deploy/keycloak/staging/rts-realm.json`](../../deploy/keycloak/staging/rts-realm.json) | The staging realm `rts`: the roles, the dashboard's client and the token lifetimes of the development realm, with no users. Its redirect URLs read `ADMIN_WEB_URL` from `.env`. Each deploy copies it to `/srv/rts/keycloak/`. CI's `check-realms.sh` keeps it in step with the development realm |
| [`.github/workflows/deploy-staging.yml`](../../.github/workflows/deploy-staging.yml) | After CI succeeds on a push to `main`: join the tailnet, copy the files, run `deploy.sh`, smoke-test the dashboard through `tailscale serve` (and in a browser once `STAGING_ACCESS_TOKEN` is set), then a smoke test through Funnel from a second runner (readiness, and a simulator replay of `straight_2km.gpx` that fails unless every batch is acked) and a job summary. `workflow_dispatch` with `image_sha` redeploys any earlier image |
| [`deploy/admin-web/`](../../deploy/admin-web/) | The dashboard's `Dockerfile` and `nginx.conf`. CI builds `ghcr.io/veeci/route-tracking-admin-web:<sha>` next to the server image |

Points worth knowing:

- Binding the app to `127.0.0.1` matters. Docker publishes ports by writing its own iptables rules, which bypass
  `ufw`. A plain `"8080:8080"` would expose the app to everyone on your home network.
- The app listens on two ports (phase 12a). 8080 is the public port behind Funnel: drivers, guests, trips, routes, dev
  tokens, health and metrics. `/metrics` answers 404 to a request that came through Funnel (it carries the header
  `Tailscale-Funnel-Request`), so read it on the laptop with `curl 127.0.0.1:8080/metrics`. 8081 is the admin port (`HTTP_ADMINPORT`). The `/api/v1/admin` routes and the
  `/ws/v1/admin` sockets answer only there, and the routes of 8080 answer there too. Both are on loopback. The admin
  dashboard reaches 8081 through its nginx (`admin-web`, 8090), and operators reach nginx through `tailscale serve`
  on port 8443 (phase 12f).
- The rate limit is 300 requests a minute per client (`HTTP_RATELIMITPERMINUTE`, default in `compose.yml`). To change
  it, for example for a load test, add `HTTP_RATELIMITPERMINUTE=<n>` to `/srv/rts/.env` and run `deploy.sh` with the
  current tag. Delete the line afterwards to go back to 300.
- `admin-web` keeps its own tag in `/srv/rts/current-admin-web-tag`. A manual deploy of a commit from before 12f has
  no dashboard image, so `deploy.sh` keeps the running dashboard and says so.
- `deploy.sh` runs the migrations with `docker compose run --rm --no-deps --entrypoint /app/bin/migrate app`. The
  `--entrypoint` flag matters, because the image's `ENTRYPOINT` is `/app/bin/app`. If a migration fails, the script
  stops and the old version keeps serving.
- The workflow does nothing until the repository variable `STAGING_URL` exists (step 5.2). Merges before that only
  show a skipped run.
- `backup.sh` uses `docker exec rts-staging-db-1`, not `docker compose exec`, because compose would need
  `IMAGE_TAG` to read `compose.yml`.
- CI runs `shellcheck` on the three scripts and on `deploy/keycloak/check-realms.sh`.
- Keycloak's version is pinned in `compose.yml`, not tied to the commit. A rollback of the app and the dashboard leaves
  Keycloak as it is. To upgrade it, change the tag in a pull request and read Keycloak's upgrading guide first: the
  database schema migrates on the first start of the new version, and only a restore goes back.

A rollback with `workflow_dispatch` to a SHA older than these files fails at the copy step, because that commit has
no `deploy/staging/` folder. Roll back only to commits after phase 1.5 merged.

---

## Part 5. Connect GitHub to the tailnet (task T1b.6)

### 5.1 Create the Tailscale OAuth client

In the admin console, open **Settings**, then **OAuth clients** (newer consoles may call these trust credentials).

1. Click **Generate OAuth client**.
2. Scope: **Auth Keys**, with **Write**.
3. Tag: `tag:ci`.
4. Copy the client ID and the secret. The secret is shown only once.

The action uses this client to create an ephemeral node for each job. The node disappears when the job ends.

### 5.2 Create the GitHub environment

In the repository, open **Settings**, then **Environments**, then **New environment**, and name it `staging`.

1. Under **Deployment branches and tags**, choose **Selected branches and tags** and add `main`.
2. Add these **environment secrets**:

| Secret | Value |
|---|---|
| `TS_OAUTH_CLIENT_ID` | From step 5.1 |
| `TS_OAUTH_SECRET` | From step 5.1 |
| `STAGING_SSH_KEY` | The whole private key: `cat ~/.ssh/rts-staging-deploy` |
| `STAGING_KNOWN_HOSTS` | `cat ~/rts-staging-known-hosts`. The file must come from `ssh-keyscan` with the short name `rts-staging` (step 3.6), because the workflow connects to `deploy@rts-staging`. A scan of the full `.ts.net` name does not match and the deploy fails with "Host key verification failed" |
| `STAGING_ACCESS_TOKEN` | The same value as in `/srv/rts/.env`. The Funnel smoke job needs it for the driver replay (T2.9), and fails without it; each run adds one DRIVER user named "Staging smoke driver". With it, each deploy also logs in to the dashboard in a real browser (TC-12-HOST-04), which adds one OPERATOR user named "Staging smoke" |
| `STAGING_SMOKE_USERNAME`, `STAGING_SMOKE_PASSWORD` | Only after step 6.7: the Keycloak account `smoke`. With them, the browser smoke test logs in through Keycloak instead of the dev login |

3. Add the variable `STAGING_URL` = `https://rts-staging.<tailnet>.ts.net`, with no trailing slash, as a
   **repository variable**: **Settings**, then **Secrets and variables**, then **Actions**, then the **Variables**
   tab. Do not add it to the environment: a job-level `if` cannot read environment variables, and the workflow skips
   itself while `vars.STAGING_URL` is empty. Add it last, once the secrets are in place, because it turns the
   deploys on.

Keep `~/.ssh/rts-staging-deploy` on the Mac for manual deploys (Part 6). The known-hosts file is no longer needed:

```bash
rm ~/rts-staging-known-hosts
```

### 5.3 Ask for approval on fork pull requests

In **Settings**, then **Actions**, then **General**, under **Fork pull request workflows**, choose **Require
approval for all external contributors**. The deploy workflow never runs for pull requests, but this keeps other
workflows from running unreviewed code with your Actions minutes.

---

## Part 6. First deploy, by hand

Do the first deploy manually so that problems show up one at a time.

### 6.1 Copy the files and deploy the current `main`

On your **Mac**, from the repository root on an up-to-date `main` that includes phase 1.5:

```bash
scp -i ~/.ssh/rts-staging-deploy deploy/staging/compose.yml deploy/staging/deploy.sh deploy/staging/backup.sh deploy/staging/smoke-admin-web.sh deploy@rts-staging:/srv/rts/
```

```bash
scp -i ~/.ssh/rts-staging-deploy deploy/keycloak/staging/rts-realm.json deploy@rts-staging:/srv/rts/keycloak/
```

```bash
ssh -i ~/.ssh/rts-staging-deploy deploy@rts-staging "bash /srv/rts/deploy.sh $(git rev-parse origin/main)"
```

`origin/main` has an image in GHCR, because CI pushed it. A local SHA that was never pushed has none.

Expect the pull to take a few minutes the first time. Then `deploy.sh` waits for readiness and prints `Ready: <sha>`.

### 6.2 Check it from the laptop

```bash
ssh <your-user>@rts-staging
```

```bash
cd /srv/rts && cat current-tag
sudo -u deploy IMAGE_TAG=$(cat current-tag) docker compose -p rts-staging -f compose.yml ps
curl -s 127.0.0.1:8080/health/ready
curl -s -o /dev/null -w '%{http_code}\n' 127.0.0.1:8080/api/v1/admin/overview   # 404: no admin API on the public port
curl -s -o /dev/null -w '%{http_code}\n' 127.0.0.1:8081/api/v1/admin/overview   # 401: the admin port asks for a token
sudo docker stats --no-stream
```

Your own user is not in the `docker` group, so plain `docker` commands need `sudo` (the `deploy` user does not).

Check: the three containers `db`, `app` and `admin-web` are running (five with Keycloak, step 6.7), `db` is `healthy`, `/health/ready` reports UP including `graph`, and the
app uses well under its 2 GB limit.

### 6.3 Check it from a phone on mobile data

Turn Wi-Fi off on the phone. Open `https://rts-staging.<tailnet>.ts.net/health/ready` in its browser. It shows the
readiness JSON.

Then test a WebSocket. Tailscale's Funnel docs do not say whether WebSockets are supported, so this is the most
important check (TC-1b-NET-01). From any computer that is **not** on your tailnet, or from the phone with a WebSocket
client app:

```bash
npx wscat -c wss://rts-staging.<tailnet>.ts.net/ws/v1/echo
```

Type `{"hello":"phone"}`. The same object comes back. Leave it open for 10 minutes: the 15 s server ping keeps
the connection alive.

If the socket fails while plain HTTPS works, use the Cloudflare quick tunnel instead
(`cloudflared tunnel --url http://localhost:8080` on the laptop) and note the result in the phase plan.

### 6.4 Get a token through the staging gate

From any machine, with the token from step 3.3:

```bash
curl -fsS -X POST https://rts-staging.<tailnet>.ts.net/api/v1/dev/tokens -H "X-Staging-Token: <STAGING_ACCESS_TOKEN>" -H "Content-Type: application/json" -d '{"role":"DRIVER"}'
```

Check: the answer holds a `token`. Without the header, or with a wrong token, the answer is 401 with code
`UNAUTHORIZED`. Keep the token out of shell history on shared machines.

### 6.5 Check Funnel's forwarding headers (T1b.4)

The app has a flag, `HTTP_TRUSTFORWARDEDHEADERS`, that makes the rate limit count each client by the address in
`X-Forwarded-For`. `deploy/staging/compose.yml` defaults it to `true`. The app then trusts the header from a loopback
or private-address peer, such as the Docker bridge gateway `172.18.0.1`, which is where Funnel's connection arrives
inside the container. Items 1 to 3 show what Funnel sends. The check after a deploy follows them.

1. On the staging laptop, stop the app for a minute and listen on its port with netcat:

   ```bash
   sudo -u deploy IMAGE_TAG=$(cat /srv/rts/current-tag) docker compose -p rts-staging -f /srv/rts/compose.yml stop app
   ```

   Debian may install `netcat-traditional`, which ignores the address in `nc -l 127.0.0.1 8080`. Install the OpenBSD
   version and use its name:

   ```bash
   sudo apt install netcat-openbsd
   ```

   ```bash
   nc.openbsd -l 127.0.0.1 8080
   ```

   The listener needs port 8080 free, so the app must be stopped first. If `nc.openbsd` says the address is in use,
   the app is still running. If you leave the listener without starting the app again, staging is down. Restart the
   app with the command in item 3, run from `/srv/rts`:

   ```bash
   cd /srv/rts && sudo -u deploy IMAGE_TAG=$(cat current-tag) docker compose -p rts-staging -f compose.yml up -d app
   ```

2. From the phone on mobile data, open `https://rts-staging.<tailnet>.ts.net/health/live`. Netcat prints the raw
   request with every header. Look for `X-Forwarded-For` and `X-Forwarded-Proto`, and note the address in them.
3. Press Ctrl-C, then start the app again:

   ```bash
   sudo -u deploy IMAGE_TAG=$(cat /srv/rts/current-tag) docker compose -p rts-staging -f /srv/rts/compose.yml up -d app
   ```

If `X-Forwarded-For` holds the phone's public address, the default is right. After a deploy, check that each
client gets its own rate limit. Every response carries `x-ratelimit-remaining`, the tokens left in that client's
bucket of 300 a minute, and `x-ratelimit-reset`, the time the bucket refills. Read them instead of forcing a `429`:
through the tailnet each request takes about 1 second, so one client cannot send 300 in a minute.

1. From your Mac, run this. It reads your counter, waits 20 seconds, and reads it again:

   ```bash
   U=https://rts-staging.<tailnet>.ts.net/health/live; h(){ curl -s -D - -o /dev/null $U | grep -iE 'remaining|reset'; }; h; echo ">>> reload the phone 5 times now"; sleep 20; h
   ```

2. During the 20 seconds, reload `https://rts-staging.<tailnet>.ts.net/health/live` 5 times on a phone on mobile data.

If `remaining` falls by 1 and `reset` stays the same, each client has its own bucket. If it falls by about 6, the
phone and the Mac share one. If `reset` changed, a new minute started between the reads, so run it again.

If they share one, Funnel sent no usable header, or the flag is off. Run
`sudo grep HTTP_TRUSTFORWARDEDHEADERS /srv/rts/.env` to see whether `.env` overrides the default. If Funnel sends no
usable header, set `HTTP_TRUSTFORWARDEDHEADERS=false`, raise `HTTP_RATELIMITPERMINUTE` for staging in `.env`, and note
it in the phase plan. Record what you saw in the phase plan.

### 6.6 Open the admin dashboard (phase 12f)

1. On the Mac (in the tailnet), open `https://rts-staging.<tailnet>.ts.net:8443`. Log in with a display name, a role
   and the staging access token from `/srv/rts/.env`. The live map shows the drivers that are online.
2. From the Mac, run the smoke test:

   ```bash
   bash deploy/staging/smoke-admin-web.sh https://rts-staging.<tailnet>.ts.net:8443
   ```

3. Check TC-12-HOST-01 from the phone on mobile data, with Tailscale off: port 8443 does not answer, and
   `https://rts-staging.<tailnet>.ts.net/api/v1/admin/overview` answers 404.
4. Check that each operator gets their own rate limit. The app's admin port trusts the address nginx sends, and nginx
   takes it from the `X-Forwarded-For` that `tailscale serve` writes. On the staging laptop, run
   `sudo docker logs --tail 5 rts-staging-admin-web-1` after a page load from the Mac. The first field of each line
   must be the Mac's tailnet address (`100.x.y.z`), not a `172.x` Docker address. If it is a `172.x` address,
   `tailscale serve` sent no usable header. All operators then share one limit of 300 requests a minute, which is
   enough for a few. Record what you saw in the phase 12 plan, under "As built (12f)".

To invite an operator, share the device or invite them to the tailnet (Tailscale admin console, **Users**). The free
Personal plan limits the number of users, so check the current limit first.

### 6.7 Turn on the staff login (Keycloak, phase 12g)

Until now the dashboard has the development login: a display name, a role and the staging access token. This step
starts Keycloak on the laptop and builds the dashboard with the real login. Keycloak is reachable from the tailnet
only, on port 8444, like the dashboard on 8443. Do the steps in this order. Keycloak must run before a dashboard that
sends operators to it is deployed.

1. Add four lines to the secrets file on the staging laptop. Use your tailnet name, with no trailing slash:

   ```bash
   sudo -u deploy bash -c 'cat >> /srv/rts/.env' <<EOF
   KEYCLOAK_URL=https://rts-staging.<tailnet>.ts.net:8444
   ADMIN_WEB_URL=https://rts-staging.<tailnet>.ts.net:8443
   KC_DB_PASSWORD=$(openssl rand -hex 24)
   KC_BOOTSTRAP_ADMIN_PASSWORD=$(openssl rand -hex 24)
   EOF
   ```

   `KEYCLOAK_URL` is the address browsers use. Keycloak writes it into every token as the issuer, and the app accepts
   only tokens whose issuer is `KEYCLOAK_URL/realms/rts`, character for character. `ADMIN_WEB_URL` fills the realm's
   redirect and logout URLs on the first start.

2. Add Keycloak's tailnet-only entry:

   ```bash
   sudo tailscale serve --bg --https=8444 http://127.0.0.1:8180
   tailscale serve status
   ```

   Check: port 8444 shows `proxy http://127.0.0.1:8180` and is tailnet only. If it says Funnel is on, run
   `sudo tailscale funnel --https=8444 off`.

3. Deploy the running commit again, with **Deploy staging**, then **Run workflow** and the SHA from
   `/srv/rts/current-tag`. `deploy.sh` now starts `keycloak-db` and `keycloak` and waits up to 5 minutes for
   Keycloak's readiness. The first start creates the database schema and imports the realm. The app gets
   `OIDC_ISSUER`, and still accepts the dev tokens. The dashboard keeps the development login.

   Check: `curl -s https://rts-staging.<tailnet>.ts.net:8444/realms/rts/.well-known/openid-configuration` from the
   Mac prints JSON whose `issuer` is `KEYCLOAK_URL/realms/rts`.

4. Replace the temporary admin. Open `https://rts-staging.<tailnet>.ts.net:8444/admin` and log in as
   `bootstrap-admin` with `KC_BOOTSTRAP_ADMIN_PASSWORD`. In the realm **Keycloak master**, open **Users**, create
   your own user, set a password under **Credentials**, and give it the role `admin` under **Role mapping**. Log out,
   log in as that user, and delete `bootstrap-admin`. Save the new password in your password manager.

5. Create the staff accounts. Switch to the realm **rts**. For each person: **Users**, then **Add user**, then
   **Credentials** (a temporary password, so they choose their own), then **Role mapping**, then **Assign role**,
   **Filter by realm roles**, and `rts-operator` or `rts-admin`. A user with neither role gets "No staff role" on
   the dashboard.

   Create one more user, `smoke`, with the role `rts-operator` and a long, not temporary password. Keycloak 26's
   declarative user profile requires an email, a first name and a last name. Fill in all three for `smoke`. Without
   them the CI browser smoke test meets the "Update Account Information" page after the password step and fails. Add it to the
   `staging` environment as the secrets `STAGING_SMOKE_USERNAME` and `STAGING_SMOKE_PASSWORD` (step 5.2).

6. Build the dashboard with the real login. Add the **repository variable** `STAGING_OIDC_ISSUER` =
   `https://rts-staging.<tailnet>.ts.net:8444/realms/rts`, next to `STAGING_URL`. CI reads it when it builds the
   `admin-web` image on `main`. Then open the last **CI** run on `main` and press **Re-run all jobs**. The rebuilt
   image deploys when CI passes.

   `deploy.sh` checks the new image: its `version.json` names the issuer it was built with, and the smoke test fails
   the deploy, and rolls back, if that is not `KEYCLOAK_URL/realms/rts`. The deploy job also asks Keycloak for its
   discovery document through port 8444.

7. Check it. Open `https://rts-staging.<tailnet>.ts.net:8443`. The login page says "Log in with your staff
   account". Press **Log in**, log in on Keycloak's page, and the dashboard opens with your name and role. From the
   phone on mobile data, with Tailscale off, port 8444 does not answer.

To turn the real login off again, delete the variable `STAGING_OIDC_ISSUER` and re-run CI on `main`. The next
dashboard image has the development login. Keycloak keeps running, and the app keeps accepting both kinds of token.

### 6.8 Turn on the driver and guest login (Keycloak)

The server accepts `rts-driver` and `rts-guest` from Keycloak once the commit that added them is deployed. No
setting changes on the server. The realm needs the new roles, the sign-up page and the mobile client. Keycloak imports
`staging/rts-realm.json` only when the realm is missing, and the staging realm exists since step 6.7, so a deploy does
not bring these changes. Make them by hand, once, in the admin console. The steps leave the dashboard and the staff
accounts as they are.

Open `https://rts-staging.<tailnet>.ts.net:8444/admin`, log in with your master-realm admin, and switch to the realm
**rts**.

1. Add the two roles. **Realm roles**, then **Create role**:
   - Name `rts-driver`, description `Maps to the server's DRIVER role. Only staff grant it, never self-registration`.
   - Name `rts-guest`, description `Maps to the server's GUEST role. Every new account gets it from default-roles-rts`.
2. Make every new account a guest. **Realm settings**, tab **User registration**, **Default roles**, then **Assign
   role**, **Filter by realm roles**, and pick `rts-guest`. The tab then lists `offline_access`, `uma_authorization`,
   `rts-guest` and the two `account` roles. Do not add `rts-driver` here.
3. Turn on the sign-up page. **Realm settings**, tab **Login**: turn on **User registration** and **Email as
   username**. Leave **Forgot password** and **Verify email** off: staging has no mail server. On the tab
   **General**, set **Display name** to `RouteTracking`.
4. Add the mobile client. **Clients**, then **Import client**. Paste the `rts-mobile` object from
   `deploy/keycloak/staging/rts-realm.json` (the second entry of `clients`), check that **Client ID** reads
   `rts-mobile`, and press **Save**.
5. Check the client. Open `rts-mobile`: **Client authentication** is off, only **Standard flow** is on, the valid
   redirect URI is `veeci.practicing.rts:/oauth2redirect`, and under **Advanced**, **Proof Key for Code Exchange
   Code Challenge Method** is `S256`. Under **Client scopes**, `rts-mobile-dedicated` lists the mapper
   `rts-api audience`.
6. Create a test driver as in [Create a driver](../../deploy/keycloak/README.md#create-a-driver), for example
   `driver-test@<your domain>`.

Check: open this URL in a browser on the tailnet. Keycloak's login page shows a **Register** link. Register a test
guest with an email address that you own.

```text
https://rts-staging.<tailnet>.ts.net:8444/realms/rts/protocol/openid-connect/auth?client_id=rts-mobile&response_type=code&scope=openid&redirect_uri=veeci.practicing.rts:/oauth2redirect&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256
```

After the sign-up the browser cannot open the `veeci.practicing.rts:` address, which is expected on a computer. In
the admin console, **Users** lists the new account, and its **Role mapping** shows `default-roles-rts` only, with
`rts-guest` inside it.

Existing staff accounts also get `rts-guest`, through the default roles. Their staff role wins, so nothing changes
for them.

### 6.9 Open the login to phones without Tailscale

Until now Keycloak answers on the tailnet only, so a phone must run Tailscale to log in. This step publishes the
login of the realm `rts` through Funnel on port 10000, one of the three ports Funnel allows (443 is the app's, 8443
the dashboard's). Only `/realms/rts` and `/resources` go public. The admin console and the `master` realm stay on port
8444, tailnet only. The commands were checked against Tailscale 1.104 and Keycloak 26.8.1.

The issuer becomes `https://rts-staging.<tailnet>.ts.net:10000/realms/rts`. Four things read it and must move in one
deploy: Keycloak's `KC_HOSTNAME`, the server's `OIDC_ISSUER` (both from `KEYCLOAK_URL`), and the dashboard image
(`STAGING_OIDC_ISSUER`, read at build time). Steps 1 to 5 change nothing that users see. Step 6 switches all of
it in one deploy, so the staff login is broken only for the minutes between Keycloak's restart and the new dashboard.
Everyone logged in before must log in again: tokens and refresh tokens with the old issuer are refused. See
[What the public login exposes](../../deploy/keycloak/README.md#what-the-public-login-exposes) for the risks.

1. Merge the commit that adds `KEYCLOAK_ADMIN_URL` to `compose.yml`. Its deploy restarts Keycloak once and changes
   nothing else, because an unset `KEYCLOAK_ADMIN_URL` equals `KEYCLOAK_URL`.

2. Let the CI runner reach port 10000 in the tailnet. Inside the tailnet, MagicDNS sends the name to the laptop's
   private address, so the access policy applies. In **Access controls** (step 2.3), change the `tag:ci` grant to
   `"ip": ["22", "8443", "8444", "10000"]` and save. The deploy job's Keycloak check and the browser smoke test log
   in through 10000.

3. In the admin console (`https://rts-staging.<tailnet>.ts.net:8444/admin`), with your master-realm admin:
   - Realm **rts**, **Realm settings**, tab **Security defenses**, tab **Brute force detection**. Check that
     **Brute Force Mode** is **Lockout temporarily**. If it reads **Disabled**, pick **Lockout temporarily**, keep
     the defaults, and press **Save**.
   - Realm **Keycloak master**, **Realm settings**, tab **General**. Set **Frontend URL** to
     `https://rts-staging.<tailnet>.ts.net:8444` and press **Save**. Today this is the address Keycloak uses
     anyway, so nothing changes yet. After step 6 it keeps the console's own login on 8444. Without it, the login
     form would post to port 10000, where Funnel answers 404 for the `master` realm.

4. On the laptop, add the two Funnel handlers and check them:

   ```bash
   sudo tailscale funnel --bg --https=10000 --set-path=/realms/rts http://127.0.0.1:8180/realms/rts
   sudo tailscale funnel --bg --https=10000 --set-path=/resources http://127.0.0.1:8180/resources
   tailscale funnel status
   ```

   Tailscale strips the mount path and appends the rest to the target's path, so `/realms/rts/x` reaches Keycloak as
   `/realms/rts/x`. Check: the status lists port 10000 with exactly the two paths, and the other entries are as
   before (443 Funnel, 8443 and 8444 tailnet only). From a phone on mobile data with Tailscale off, open
   `https://rts-staging.<tailnet>.ts.net:10000/realms/rts/.well-known/openid-configuration`: it shows JSON (its
   issuer still names 8444 until step 6). `https://rts-staging.<tailnet>.ts.net:10000/admin/` answers 404 (not
   found). Public DNS already has the name, so this works at once.

5. On the laptop, point the secrets file at the new addresses. The first command replaces `KEYCLOAK_URL`, the second
   adds `KEYCLOAK_ADMIN_URL`:

   ```bash
   sudo -u deploy sed -i 's#^KEYCLOAK_URL=.*#KEYCLOAK_URL=https://rts-staging.<tailnet>.ts.net:10000#' /srv/rts/.env
   echo 'KEYCLOAK_ADMIN_URL=https://rts-staging.<tailnet>.ts.net:8444' | sudo -u deploy tee -a /srv/rts/.env > /dev/null
   sudo grep -E '^KEYCLOAK_(ADMIN_)?URL=' /srv/rts/.env
   ```

   Check: the grep prints the two lines with 10000 and 8444. `deploy.sh` reads the file only when it deploys, so
   nothing changes yet.

6. Change the repository variable `STAGING_OIDC_ISSUER` to `https://rts-staging.<tailnet>.ts.net:10000/realms/rts`,
   then open the last **CI** run on `main` and press **Re-run all jobs**. CI builds the dashboard for the new issuer,
   and **Deploy staging** restarts Keycloak with the new hostname, the app with the new `OIDC_ISSUER`, and the new
   dashboard.

   Check: the deploy job's **Keycloak from the tailnet** and the smoke job's **Keycloak through Funnel** are green.
   The second runs outside the tailnet. It fails if `/admin`, `/admin/master/console/` or the `master` realm's
   discovery document answers through Funnel.

7. Check it by hand:
   - On the phone, on mobile data with Tailscale off, open the login URL of step 6.8 with port 10000 instead of 8444.
     Keycloak's login page shows, with the **Register** link.
   - On the Mac, open the dashboard on 8443 and log in. The browser goes to port 10000 and comes back.
   - Open `https://rts-staging.<tailnet>.ts.net:8444/admin` and log in. The address stays on 8444.

To go back, set `KEYCLOAK_URL` to the 8444 address, delete the `KEYCLOAK_ADMIN_URL` line, set the variable back, and
re-run CI on `main`. Then close the public entry with the commands of step 4, each with `off` in place of its
target, for example `sudo tailscale funnel --https=10000 --set-path=/realms/rts off`. If the deploy of
step 6 fails its smoke test, `deploy.sh` rolls the app and the dashboard back but leaves Keycloak on the new
hostname, so the staff login stays broken until you either fix the cause and re-run, or go back as above.

---

## Part 7. Automatic deploys

### 7.1 Merge the branch

The deploy files are already on `main`. Once step 5.2 has set `STAGING_URL`, the next merge to `main` deploys on its
own: CI runs, and when it succeeds, **Deploy staging** starts.

Check (TC-1b-DEP-01): within about 10 minutes, the run's summary shows the URL and the merged SHA, and
`cat /srv/rts/current-tag` on the laptop shows the same SHA.

### 7.2 Prove the failure paths once (task T1b.8)

Do these on a throwaway branch. Run **Deploy staging** with `workflow_dispatch` and the branch's pushed SHA. That SHA
needs an image in GHCR, so build and push it first from the Mac (`docker login ghcr.io` with a personal access token that has
`write:packages`, then `docker buildx build --platform linux/amd64 -f deploy/Dockerfile -t ghcr.io/veeci/route-tracking-server:<sha> --push .`),
or temporarily let CI push branch images.

| Test | How | Expected |
|---|---|---|
| DEP-02 bad migration | Add a migration with invalid SQL | Deploy job red, `current-tag` unchanged, staging still answers |
| DEP-03 never ready | Make `/health/ready` return DOWN | `deploy.sh` restarts the previous tag, job red |
| DEP-05 manual rollback | `workflow_dispatch` with an older good SHA | Staging runs that SHA |
| DEP-06 reboot | `sudo reboot` on the staging laptop | App, database and Funnel return without help |

Record the run links in the pull request.

---

## Part 8. Nightly backups

`backup.sh` writes dumps to `/srv/rts/backups` on the staging laptop and keeps 14 days. The dumps share the laptop's
disk, so a disk failure loses both the data and the dumps. Copy the dumps elsewhere if staging data ever matters.

### 8.1 Schedule the backup

On the staging laptop:

```bash
sudo -u deploy bash /srv/rts/backup.sh
```

Check: it prints `backup ok`, and `ls /srv/rts/backups` shows today's dump. Once Keycloak runs (step
6.7), it prints a second line for `keycloak-<date>.dump`. Then schedule it for 03:30 in the `deploy` user's cron:

```bash
echo '30 3 * * * /bin/bash /srv/rts/backup.sh >> /srv/rts/backup.log 2>&1' | sudo crontab -u deploy -
sudo crontab -u deploy -l
```

### 8.2 Restore drill (TC-1b-OPS-01)

Run this once now and again whenever the schema changes a lot. On the staging laptop, restore from `/srv/rts/backups`
into a scratch database:

```bash
sudo docker exec rts-staging-db-1 createdb -U rts rts_restore
sudo docker exec -i rts-staging-db-1 pg_restore -U rts -d rts_restore < /srv/rts/backups/rts-$(date +%F).dump
sudo docker exec rts-staging-db-1 psql -U rts -d rts_restore -c "select count(*) from flyway_schema_history"
sudo docker exec rts-staging-db-1 dropdb -U rts rts_restore
```

Check: the count matches the same query against `rts`.

Once Keycloak runs, restore its dump the same way. The staff accounts must be in it:

```bash
sudo docker exec rts-staging-keycloak-db-1 createdb -U keycloak kc_restore
sudo docker exec -i rts-staging-keycloak-db-1 pg_restore -U keycloak -d kc_restore --no-owner < /srv/rts/backups/keycloak-$(date +%F).dump
sudo docker exec rts-staging-keycloak-db-1 psql -U keycloak -d kc_restore -c "select r.name, u.username from user_entity u join realm r on r.id = u.realm_id order by 1, 2"
sudo docker exec rts-staging-keycloak-db-1 dropdb -U keycloak kc_restore
```

Check: the list shows your admin in `master` and the staff accounts and `smoke` in `rts`. To restore for real, stop
`keycloak`, drop and recreate the `keycloak` database, restore into it, and start `keycloak` again. The realm file is
not imported again, because the realm exists in the restored database.

---

## Day-to-day operations

All commands run on the staging laptop. Reach it with `ssh <your-user>@rts-staging` from anywhere.

| Task | Command |
|---|---|
| See what runs | `cat /srv/rts/current-tag /srv/rts/current-admin-web-tag` |
| Follow app logs | `sudo -u deploy IMAGE_TAG=$(cat /srv/rts/current-tag) docker compose -p rts-staging -f /srv/rts/compose.yml logs -f app` |
| Open `psql` | `sudo docker exec -it rts-staging-db-1 psql -U rts -d rts` |
| Read metrics | `curl -s 127.0.0.1:8080/metrics` |
| Call the admin API on the laptop | `curl -s -H "Authorization: Bearer <staff token>" 127.0.0.1:8081/api/v1/admin/overview` (port 8080 answers 404) |
| Roll back | GitHub, then Actions, then **Deploy staging**, then **Run workflow** with an older SHA |
| Restart the app | `sudo -u deploy IMAGE_TAG=$(cat /srv/rts/current-tag) docker compose -p rts-staging -f /srv/rts/compose.yml restart app` |
| Follow dashboard logs | `sudo docker logs -f rts-staging-admin-web-1` |
| Follow Keycloak logs | `sudo docker logs -f rts-staging-keycloak-1` |
| Manage staff accounts | `https://rts-staging.<tailnet>.ts.net:8444/admin`, realm **rts** (step 6.7) |
| Create a driver | The same console, then [Create a driver](../../deploy/keycloak/README.md#create-a-driver) (step 6.8) |
| Check the dashboard | `bash /srv/rts/smoke-admin-web.sh http://127.0.0.1:8090` |
| Dashboard entry state | `tailscale serve status` (8443 and 8444 must say tailnet only) |
| Funnel state | `tailscale funnel status` |
| Pause public access | `sudo tailscale funnel reset`, then `sudo tailscale funnel --bg 8080` to restore |
| Disk use | `df -h /` and `sudo docker system df` |
| Refresh the road graph | Repeat step 3.4, then restart the app |

### Rotate a secret

1. Edit `/srv/rts/.env` as `deploy`.
2. For `JWT_SECRET` or `STAGING_ACCESS_TOKEN`: restart the app. Every issued token stops working, so testers request new ones.
3. For `KC_DB_PASSWORD`: first change it in Keycloak's Postgres (`sudo docker exec -it rts-staging-keycloak-db-1 psql -U keycloak -d keycloak -c "alter user keycloak password '<new>'"`), then edit `.env`, then run `deploy.sh` with the current tag, which recreates the `keycloak` container with the new value. `KC_BOOTSTRAP_ADMIN_PASSWORD` does nothing once `bootstrap-admin` is deleted (step 6.7).
4. For `DB_PASSWORD`: first change it in Postgres (`sudo docker exec -it rts-staging-db-1 psql -U rts -d rts -c "alter user rts password '<new>'"`), then edit `.env`, then restart the app. The `POSTGRES_PASSWORD` variable only applies when the volume is first created.

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| Public URL answers 502 | App not running or not on `127.0.0.1:8080` | Check `docker ps` and the app logs |
| An admin route answers 404 | It was called on 8080 or through Funnel. Admin routes answer only on the admin port | Call `127.0.0.1:8081` on the laptop |
| Dashboard answers 502 | `admin-web` not running, or the app is down (then `/healthz` works and `/api` fails) | `sudo docker ps`, then the app logs. `curl -s 127.0.0.1:8090/healthz` checks nginx alone |
| Dashboard loads, but the map stays empty and the console says a module script has a wrong MIME type | An `admin-web` image whose nginx does not map `.mjs` | Run the smoke test. It names the worker file and its type |
| Deploy job fails at "Admin web through tailscale serve" with a timeout | The `tailscale serve` entry is missing, or the grant for `tag:ci` lacks port 8443 | `tailscale serve status` on the laptop, and step 2.3 |
| `deploy.sh` stops with "KEYCLOAK_URL is set, so /srv/rts/.env also needs ..." | Step 6.7 added only some of its lines | Add the missing line from step 6.7 |
| `deploy.sh` times out waiting for `keycloak` | Keycloak's database is not reachable, or its password changed in `.env` only | `sudo docker logs --tail 50 rts-staging-keycloak-1` |
| "Log in" opens Keycloak's page with "HTTPS required" | Keycloak did not get `X-Forwarded-Proto: https` from `tailscale serve`, so it took the request for plain HTTP from a non-private address (`100.x`) | Update Tailscale on the laptop (`tailscale version`) and check that the 8444 entry targets `http://127.0.0.1:8180`. If it persists, set **Require SSL** to "none" in the realm settings of `master` and `rts`. That is safe here: Keycloak listens only on loopback, and `tailscale serve` already encrypts the connection |
| Keycloak's page says "Invalid parameter: redirect_uri" | `ADMIN_WEB_URL` was wrong on Keycloak's first start, and the realm kept it | Admin console, realm **rts**, **Clients**, `rts-admin-web`: fix **Valid redirect URIs** and **Valid post logout redirect URIs** |
| Login works, then every API call answers 401 | The token's issuer is not `OIDC_ISSUER`: `KEYCLOAK_URL` and `STAGING_OIDC_ISSUER` differ | Compare the two. The deploy job's "Keycloak through tailscale serve" step prints the issuer Keycloak uses |
| Login works, then the dashboard says "No staff role" | The account has neither `rts-operator` nor `rts-admin` | Assign a realm role (step 6.7, item 5) |
| Public URL does not resolve | Public DNS not out yet, or Funnel off | Wait 10 minutes. Check `tailscale funnel status` |
| `/health/ready` stays DOWN on `graph` | `hanoi.osm` missing, or a directory instead of a file | `ls -l /srv/rts/osm/`, redo step 3.4, restart the app |
| Every start takes tens of seconds and logs "Could not write the road graph cache" | The `osm-cache` volume is not writable by the `app` user | Stop the app, `sudo docker volume rm rts-staging_osm-cache`, deploy again so the volume is created from the image |
| Deploy job fails at "Join the tailnet" | OAuth client lacks `auth_keys` write, or `tag:ci` is not in `tagOwners` | Fix in the admin console |
| Deploy job fails at `scp` with "Host key verification failed" | Laptop reinstalled, so its host key changed | Redo `ssh-keyscan` and update `STAGING_KNOWN_HOSTS` |
| Deploy job fails at `scp` with a timeout | Laptop off, or the grant for `tag:ci` to `tag:staging` port 22 is missing | Check the laptop and the policy |
| `deploy.sh` stops at the migrate step | A migration failed | Fix the migration in a new commit. The old version is still serving |
| Laptop unreachable after closing the lid | Sleep not masked | Redo step 1.4 |
| Everything slow, fans loud | Thermal throttling | Clean the vents, raise the laptop, check `sensors` (package `lm-sensors`) |
