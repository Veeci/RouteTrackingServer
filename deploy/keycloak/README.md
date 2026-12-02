# Keycloak for staff, drivers and guests

The identity provider of the admin dashboard (phase 12g, decision D7) and of the mobile app's drivers and guests
(decisions row 27). `rts-realm.json` defines the realm `rts`:

- Four realm roles. The server maps `rts-admin`, `rts-operator`, `rts-driver` and `rts-guest` to ADMIN, OPERATOR,
  DRIVER and GUEST (`OIDC_ADMINROLE`, `OIDC_OPERATORROLE`, `OIDC_DRIVERROLE`, `OIDC_GUESTROLE`). An account with
  several roles acts in the widest: admin, then operator, then driver, then guest. A user with none of them gets 403
  `NO_STAFF_ROLE` from the API.
- The default roles. `default-roles-rts` holds Keycloak's usual defaults and `rts-guest`, so every new account is a
  guest. Staff, and drivers, also hold `rts-guest`, which the order above makes harmless.
- Self-registration with email and password (`registrationAllowed`, `registrationEmailAsUsername`). It grants the
  default roles only, so a sign-up is a guest and never a driver. The "Register" link shows on every client's login
  page, the dashboard's too. A guest who signs up there gets "No staff role".
- The public client `rts-admin-web`. It uses the Authorization Code flow with PKCE (S256 required) and has no secret.
  An audience mapper adds `rts-api` to `aud`, which the server requires (`OIDC_AUDIENCE`). The redirect URIs list the
  dev server (5173) and the E2E build (4174).
- The public client `rts-mobile` for the Android app. See [Mobile login](#mobile-login).
- Access tokens last 5 minutes. The dashboard refreshes them 60 s before expiry with the refresh token.
- Five users for local development and CI: `operator`, `admin`, `driver`, `guest` and `nobody` (none of the four
  roles). Their passwords are in the file and are for local use only.

The server checks the issuer, the signature and that `aud` holds `rts-api`. It does not check which client asked for
the token (`azp`). So any client of this realm with the `rts-api` audience mapper gets tokens the API accepts, and the
role in the token decides what the caller may do. A client without the mapper gets tokens the API refuses with 401.

The first request with a provider token stores the person in the server's `users` table, with the name from the token
(`name`, then `preferred_username`, then `email`). Staff can then disable a driver from the dashboard, and the fleet
view shows the driver's name.

## Run it locally

```bash
docker run --rm --name rts-keycloak -p 8180:8080 -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD=admin -e KC_HOSTNAME=http://localhost:8180 -v "$PWD/deploy/keycloak:/opt/keycloak/data/import:ro" quay.io/keycloak/keycloak:26.8.1 start-dev --import-realm
```

Then start the server with `OIDC_ISSUER=http://localhost:8180/realms/rts`. The admin console is at
http://localhost:8180/admin.

## Staging

Staging runs Keycloak from `deploy/staging/compose.yml`, with its own Postgres and the realm in `staging/rts-realm.json`.
Step 6.7 of [the staging guide](../../docs/ops/staging-setup.md) turns it on. Compared with the development setup:

- `staging/rts-realm.json` has the same roles, clients and token lifetimes, and no users. Its redirect and logout URLs
  read `${RTS_ADMIN_WEB_URL}`, which Keycloak fills from the container's environment when it imports the file. Staff
  accounts are created in the admin console.
- `check-realms.sh` fails when the two files differ in anything but the users and those URLs. CI runs it, so change
  both files together.
- Keycloak runs with `start --import-realm`, on HTTP behind `tailscale serve`, which serves HTTPS on port 8444 to
  the tailnet only. `KC_HOSTNAME` is that URL. The server reaches the JWKS at `http://keycloak:8080` instead
  (`OIDC_JWKS`).
- The import only creates a missing realm. Once the realm exists, its database is the source of truth: a change to
  `staging/rts-realm.json` does not reach a running staging realm. Make the same change in the admin console, or
  apply it with the admin API. `backup.sh` dumps that database every night. Step 6.8 of the staging guide applies the
  driver and guest login this way.

## Create a driver

Drivers never sign up themselves. A staff member with access to the admin console creates the account:

1. Open the admin console, switch to the realm **rts**, and open **Users**, then **Add user**.
2. Fill in the email, the first name and the last name. Keycloak 26 requires all three. The first and last name
   become the driver's name in the dashboard. Turn on **Email verified**, and press **Create**.
3. Open **Credentials**, then **Set password**. Give a temporary password, so that the driver chooses their own at
   the first login.
4. Open **Role mapping**, then **Assign role**, **Filter by realm roles**, and pick `rts-driver`.
5. Give the driver the email and the temporary password. They log in in the app.

To stop a driver, either disable them in the dashboard (the server refuses their tracking sessions at once) or
remove `rts-driver` in Keycloak. The second takes effect when their access token expires, within 5 minutes, and the
account is then a guest.

## Mobile login

The Android app (another repository) logs drivers and guests in with [AppAuth for Android](https://github.com/openid/AppAuth-Android),
the OAuth library for native apps that [RFC 8252](https://www.rfc-editor.org/rfc/rfc8252) describes. What the app
must do:

- Use the client id `rts-mobile`. It is a public client: the app holds no secret, because anyone can read an APK.
- Use the Authorization Code flow with PKCE, method S256. Keycloak refuses a request without a code challenge.
  AppAuth adds PKCE by default.
- Open the login in a Custom Tab, never a WebView. AppAuth does this.
- Use the redirect URI `veeci.practicing.rts:/oauth2redirect`. In the app's `build.gradle.kts`, set
  `manifestPlaceholders["appAuthRedirectScheme"] = "veeci.practicing.rts"`. If the app needs another scheme, change
  `redirectUris` and `post.logout.redirect.uris` of `rts-mobile` in both realm files, and in the running realms.
- Discover the endpoints from `<issuer>/.well-known/openid-configuration`. The issuer is `OIDC_ISSUER` of the server:
  `http://localhost:8180/realms/rts` locally, `https://rts-staging.<tailnet>.ts.net:8444/realms/rts` on staging.
- Ask for the scopes `openid offline_access`. `offline_access` gives an offline refresh token, which outlives the
  realm's 30-minute idle timeout and its 10-hour session limit. A driver's app can then keep its login for days
  (Keycloak's default offline idle timeout is 30 days) without asking for the password again.
- Send the access token as `Authorization: Bearer <token>` on the REST calls and on the upgrade request of
  `/ws/v1/driver` and `/ws/v1/guest`. The server checks it once, at the upgrade, so a socket stays open after the
  token expires. Before each new request or reconnect, call AppAuth's `performActionWithFreshTokens`, which refreshes
  an access token that is about to expire.
- Do not send a scope or an audience for the API. The `rts-api` audience comes from the client's audience mapper.
- Store the `AuthState` encrypted, for example with the Android Keystore. It holds the refresh token.
- To log out, call the end-session endpoint with the ID token, and drop the stored `AuthState`.

The "Register" link on Keycloak's login page is the guest sign-up. The app needs no screen of its own for it.

On staging, Keycloak answers on the tailnet only (port 8444), so a phone must run Tailscale to log in there.

## Before production

A production realm needs the same changes as staging, and more:

- Remove the five test users, and create real staff accounts in the admin console.
- Turn on email verification and password reset for sign-ups, which need an SMTP server in **Realm settings**,
  **Email**. Today a guest's email is not checked.
- Change the `rts-mobile` redirect URI if the app's scheme is not `veeci.practicing.rts`.
- Replace the localhost redirect URIs and post-logout URIs with the dashboard's real URL.
- Run Keycloak with `start`, not `start-dev`, behind HTTPS, with its own database.
- Set `KC_HOSTNAME` to the URL that browsers use. The server checks `iss` against `OIDC_ISSUER`, so both must name the
  same URL. When the server reaches Keycloak at another address, set `OIDC_JWKS` to that address's JWKS URL.
- Build a custom image with `kc.sh build` and run `start --optimized`, which saves the configuration build at each
  start. Size the memory and the database for the real number of sessions.
