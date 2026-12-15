# Hubitat UniFi Presence Integration

Direct local presence detection against a UniFi OS console (UDM, UDM-Pro, Cloud Key
Gen2+) — no cloud, no separate proxy service. Polls the console's REST API for
connected clients and reflects presence for a configured list of devices onto child
presence-sensor devices.

## Contents

- `apps/UniFi-Presence-App.groovy` — polling app; logs into the controller, fetches
  the active-client list, matches configured devices by MAC or name, and updates
  child devices
- `drivers/UniFi-Presence-Sensor.groovy` — one per tracked device, standard
  `PresenceSensor` capability

## Install

1. In Hubitat, open **Drivers Code**, **New Driver**, paste in
   `drivers/UniFi-Presence-Sensor.groovy`, save.
2. Open **Apps Code**, **New App**, paste in `apps/UniFi-Presence-App.groovy`, save.
3. From **Apps**, **Add User App**, choose **UniFi Presence Integration**.
4. Enter the controller's IP, port (443 for a UniFi OS console), username, password,
   and site name (usually `default`).
5. List the devices to track, one per line: `identifier:Label`. Use a MAC address
   (`aa:bb:cc:dd:ee:ff:Andrew's Phone`) for the most reliable match, or a client
   hostname/name if you don't know the MAC.

## Status

Verified against a real UniFi OS console: login, session-cookie/CSRF handling, and
client polling all confirmed working, with the session persisting across poll cycles
as intended.

- Login is `POST /api/auth/login` with a JSON body; UniFi OS returns a session cookie
  and a CSRF token that must be echoed back as `X-Csrf-Token` on later requests. This
  integration captures both automatically from the login response headers.
- The client list is fetched from `/proxy/network/api/s/<site>/stat/sta` — the
  `/proxy/network` prefix is specific to UniFi OS consoles and differs from a classic
  self-hosted controller's `/api/s/<site>/stat/sta`. If you're on a classic controller
  instead, this integration needs that path changed.
- The session is kept across polls and only re-authenticated when a request comes
  back unauthorized, rather than re-logging in on every poll cycle.

## Polling recovery

An independent watchdog checks polling every minute. If an HTTP cycle has not
completed within 60 seconds, or the next scheduled poll is more than 60 seconds
overdue, it restarts polling with a fresh login. Late responses from abandoned
cycles are ignored. Request and response-handler exceptions log warnings and
schedule a retry; a failing child device does not block the others. Invalid client
responses preserve the existing presence values until a valid response arrives.

After updating the app code in Hubitat, open the installed app and select **Done**
once to initialize the watchdog. No setting change is needed.

For scheduling diagnostics, initialization logs an info message and registers the
watchdog using the explicit cron expression `0 * * * * ?`. With debug logging
enabled, the app logs each scheduling call completing and each watchdog execution.
A completed scheduling call alone does not confirm that Hubitat retained the job;
check App Status for a recurring `pollWatchdog` job alongside the one-shot `poll`.
The `lastInitializedAt` and `lastWatchdogAt` state values record initialization and
the most recent watchdog execution (Unix milliseconds). Keep HTTP trace logging
off when sharing diagnostics, since it includes session credentials.

Local recovery tests (requires Java and a Groovy 3+ jar):

```text
java -cp <path-to-groovy.jar> groovy.ui.GroovyMain tests/PollingRecoveryTest.groovy
```
