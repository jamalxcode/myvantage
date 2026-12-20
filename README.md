# MyVantage & RemoteVantage

Two native Android apps for controlling a **Vantage InFusion** system directly, with no cloud and no Home Assistant needed. **MyVantage** works on your home network; **RemoteVantage** also works from anywhere over the internet. It targets controllers on **3.x firmware** (e.g. 3.6.0.7), and the protocol it uses goes back to 2.x.

## ⬇️ Download

| App | For | Download |
|---|---|---|
| **MyVantage** | Control at home, on the same network as the controller | **[VantageControl.apk](https://github.com/jamalxcode/myvantage/releases/latest/download/VantageControl.apk)** |
| **RemoteVantage** | Control from anywhere: directly at home, over the internet when away | **[remotevantage.apk](https://github.com/jamalxcode/myvantage/releases/latest/download/remotevantage.apk)** |

The two apps install side by side; both use the same photo icon.

All versions are on the [releases page](https://github.com/jamalxcode/myvantage/releases). Every push to `main` builds and publishes a new release automatically.

Install: open the APK on your phone and allow "install unknown apps" for your browser or file manager. Or, with USB debugging on:

```bash
adb install -r VantageControl.apk
adb install -r remotevantage.apk
```

**First launch of RemoteVantage:** Settings opens. Enter your home's internet address (public IP or a dynamic DNS name), and optionally the controller's home address, plus your username and password. They're stored encrypted on the phone; no address is built into the app.

Needs Android 8.0 (API 26) or newer.

### Status

| | |
|---|---|
| Latest app changes | **v1.0.36**: full bug review (9 fixes) on top of two connection robustness passes, plus control through the Equinox port (v1.0.30–v1.0.35) (see [Version history](#version-history)). Later releases may be documentation-only rebuilds of the same code; always install the newest. |
| Apps | MyVantage and RemoteVantage, built together on every release |
| Confirmed on a real controller | InFusion, firmware 3.6.0.7: lights, shutters, curtains |
| Tested on the simulator only | Thermostats (CC-STAT), systems with more than one controller, RemoteVantage (remote access still needs the router set up) |
| RemoteVantage needs | Router forwarding ports 2010 and 3010 to the controller (see [Setup](#setup)), or only the Equinox app's port 41101 plus 2001 (see [Equinox port](#only-the-equinox-apps-port-is-forwarded-41101)) |
| Automated tests | 72, run by CI before every release |

<img src="docs/climate-tab.png" alt="Climate tab" width="280" align="right">

## Features

- **Lights**: on/off switch and a brightness slider for dimmers; on/off only for relays and motors. Light groups get On/Off buttons.
- **Blinds**: open / stop / close, with position shown when the controller reports it.
- **Climate**: Vantage thermostats (e.g. the CC-STAT wall thermostat) and HVAC zones. Shows the room temperature and whether it's heating or cooling, and lets you change the mode (Off / Cool / Heat / Auto), the heat and cool set points (0.5° steps) and the fan (Auto / On).
- **Scenes**: run any Vantage *Task* with one tap.
- **Live status**: keypad presses and other changes show up instantly.
- Everything is grouped by **area**, with search.
- **Console** tab: shows all controller traffic and lets you send raw host commands (e.g. `GETLOAD 123`) for troubleshooting.
- **Find controllers** on the network automatically (mDNS, the same `_secure_aci._tcp` / `_aci._tcp` services Home Assistant uses).
- **Encryption: Auto / TLS / Plain.** Auto tries TLS first and falls back to the plain ports, like aiovantage, but never once the controller is known to speak TLS.
- **Works offline:** the last device list is saved, so the app opens instantly and still shows your rooms when the controller can't be reached.
- **Clear errors:** controller error codes (e.g. "object is offline", "login required") are shown as messages. If a command fails, the switch, slider or thermostat value goes back to where it was.
- **A wrong password isn't retried.** The error stays on screen, also after reopening the app, until you tap Retry or change Settings.
- Credentials are stored with `EncryptedSharedPreferences` (backed by the Android Keystore) and are left out of cloud backup and device-to-device transfer.
- **Remembers the controller's certificate:** the first encrypted connection saves it, and a different one is refused, so nobody can impersonate the controller. **Forget certificates** in Settings (with a confirmation) is for a replaced controller.
- **Screen-reader friendly:** every switch, slider and button is named after its device.

### RemoteVantage

- **Home or away, automatically.** On Wi-Fi it tries the controller's home address first; if that doesn't answer (or you're on someone else's Wi-Fi) it uses the remote address. On mobile data it goes straight to the remote address. The top bar says *Connected at home* or *Connected remotely*.
- **Encrypted when possible.** Auto tries the encrypted ports first and falls back to unencrypted only if they don't answer; the top bar then says *unencrypted*.
- **Easy to tell apart:** on the home screen it is named RemoteVantage (same photo icon as MyVantage), and inside the app the title reads **Remote MyVantage** (MyVantage just says MyVantage).
- **Tuned for mobile data:** longer timeouts, and keepalives every 30 s so the carrier doesn't drop the connection.
- You type the remote address in Settings once; it is stored encrypted on the phone and is not built into the app or kept in this repo.
- No logout needed: leaving the app closes the connection, and the controller keeps no session. The stored password is encrypted with a key in the phone's Keystore; anyone who can use the unlocked phone can still open the app, so use a screen lock, and if the phone is lost, change the controller password.

## Setup

1. Put your phone on the same network as the controller.
2. Tap **Find controllers**, or type the controller's IP. A DHCP reservation (fixed IP) for the controller is recommended.
3. Enter a username and password if your project has authentication turned on. A non-admin user needs the **Read State**, **Write State** and **Read Config** permissions in Design Center.
4. Leave **Encryption** on **Auto**.

**Remote access (RemoteVantage).** Your router must pass the controller's ports through to it from the internet:
- **Recommended:** forward **2010 and 3010** (encrypted) to the controller. Turn on authentication in Design Center and use a strong password.
- **Avoid** forwarding 2001/3001: everything, including the password, then crosses the internet unencrypted.
- If RemoteVantage says *"answers … but not on its command port 3010 or 3001"*, the address is right but the router forwards only some ports: add a forward for **3010** (and 2010).
- **Alternative:** a VPN to your home network (e.g. WireGuard or Tailscale). Then nothing is forwarded; use MyVantage, or RemoteVantage with the controller's home address. See [No access to the router](#no-access-to-the-router-tailscale).

- In RemoteVantage, enter the remote address (required) and the controller's home address (optional, for direct connection at home).
- **Set RemoteVantage up at home, on your own Wi-Fi.** The first certificate it sees is trusted, so let that be your controller's.
- Use the app at home first: the controller's certificate is then remembered on your own network.

### Only the Equinox app's port is forwarded (41101)

Many installers forward only the port the official **Equinox** app uses (41101) plus the config port 2001. RemoteVantage can control the house through that port too: it speaks the Equinox app's own protocol.

1. In **RemoteVantage → Settings**, enter the **remote address** and the **Equinox passcode** (the same passcode you type in the Equinox app; your installer set it in Design Center as the *Equinox Mobile Passcode*).
2. Save. If ports 3010/3001 don't answer but 41101 does, the app connects through it; the top bar shows *"· Equinox port"*.

Good to know:
- The controller treats the phone as one more Equinox device, so it needs a **free Equinox license** on the controller (Equinox licenses are per device). If none is free, the Console tab shows the license reply; ask your dealer for one more.
- The Equinox port is **unencrypted**, as it is for the Equinox app itself. A VPN (below) is more private.
- There are no live status updates on this port: the app re-reads lights and blinds every 45 s and after each change.
- The protocol isn't documented by Vantage. It was worked out from the Equinox app (see the [spec](docs/SPEC.md#24-equinox-port-41101)); every message is shown in the Console tab, which is what to send when something doesn't work.

### No access to the router (Tailscale)

The controller's **config port (2001/2010) can only read the device list; it can't switch anything** (checked on firmware 3.6.0.7: device calls on it return nothing). Control needs port 3010 or 3001, or the Equinox port 41101 (above). If none of those is forwarded, use Tailscale: it needs **no router changes**, because each device makes its own outgoing connection. It's free for personal use.

1. **A device that stays at home**, on the home Wi-Fi and plugged in: an old Android phone or tablet, an Android TV, an Apple TV, or any always-on computer.
2. Install **Tailscale** on it and sign in. Turn on **Subnet routing** (Android: avatar → Settings → Subnet routing → Add route; Apple TV: Subnet Router) and add your home network, e.g. `192.168.1.0/24`.
3. In the Tailscale admin console (login.tailscale.com → Machines), approve the route on that device.
4. Install **Tailscale** on your own phone and sign in with the same account. Leave it connected.
5. In **RemoteVantage → Settings**, set the **remote address** to the controller's **home IP** (e.g. `192.168.1.50`; at home, *Find controllers* shows it). Leave Encryption on Auto.

The connection is then encrypted by Tailscale end to end, and nothing on the router changes. The [Tailscale subnet router guide](https://tailscale.com/kb/1019/subnets) has screenshots for each device.

**If port 2001 is forwarded to the controller and project authentication is off,** anyone on the internet can read the house's device list (not control it). Ask whoever manages the router to remove that forward when it's no longer needed, or turn on authentication in Design Center.

## Design

### Background

Vantage's own apps need controller firmware 4.x, but a 3.x controller still has the local protocols that third-party integrations use. The [Home Assistant Vantage integration](https://github.com/loopj/home-assistant-vantage) is built on [aiovantage](https://github.com/loopj/aiovantage), a Python library that speaks those protocols, and supports firmware back to 2.x. This app re-implements the parts of aiovantage it needs, natively in Kotlin, so a phone can talk to the controller directly.

### Two controller services

| Service | Ports (plain / TLS) | Format | Used for |
|---|---|---|---|
| **ACI / Config** | 2001 / 2010 | XML RPC | Listing objects: areas, loads, blinds, tasks |
| **Host Commands** | 3001 / 3010 | Line-based text | Control and live status |

**Config (ACI) flow:** `ILogin.Login`, then `IIntrospection.GetSysInfo` (other controllers in the system), then `IConfiguration.OpenFilter` (by object type). `GetFilterResults` is called repeatedly (50 per page, whole objects) until it comes back empty, then `CloseFilter`. Objects are parsed one at a time with a SAX parser, so a malformed object is skipped instead of failing the whole page. The fields used are `VID`, `Name`/`DName`, `Area`, `LoadType` and `Parent` (with its `Position` attribute).

Object types fetched (same lists as aiovantage):
- Areas: `Area`
- Lights: `Load`, `LoadGroup`
- Blinds: `QISBlind`, `QubeBlind`, `RelayBlind`, `Somfy.RS-485_Shade_CHILD`, `Somfy.URTSI_2_Shade_CHILD`, `BlindGroup`, `Somfy.RS-485_Group_CHILD`, `Somfy.URTSI_2_Group_CHILD`
- Scenes: `Task`
- Climate: `Thermostat`, `Vantage.Generic_HVAC_RS485_Zone_CHILD`, `Vantage.Generic_HVAC_RS485_Zone_without_FanSpeed_CHILD`, `Vantage.HVAC-IU-Zone_CHILD`, `Vantage.VirtualThermostat_PORT`
- Thermostat sensors: `Temperature` objects whose `Parent` is a thermostat. The parent position says which reading it is: 1 = indoor, 3 = cool set point, 4 = heat set point (same as the Home Assistant integration).

**Host command flow:**

| Purpose | Command | Reply / event |
|---|---|---|
| Log in | `LOGIN "user" "pass"` | `R:LOGIN …` or `R:ERROR…` |
| Subscribe | `STATUS LOAD`, `STATUS BLIND` (and the thermostat statuses below) | `S:LOAD <vid> <level>`, `S:BLIND <vid> <pos>` |
| Read a level | `GETLOAD <vid>`; `INVOKE <vid> Blind.GetPosition` | `R:GETLOAD <vid> <level>`; `R:INVOKE <vid> <pos> Blind.GetPosition` |
| Set a light | `LOAD <vid> <0-100>` | |
| Set a light group | `INVOKE <vid> Load.SetLevel <0-100>` | `R:INVOKE …`, or `R:LOAD <vid> …` on older firmware |
| Blind | `INVOKE <vid> Blind.Open\|Close\|Stop` | `R:INVOKE <vid> <rcode> Blind.Open` |
| Scene | `INVOKE <vid> Task.Start` | |
| Thermostat status | `STATUS THERMOP`, `STATUS THERMFAN`, `STATUS TEMP` | `S:THERMOP <vid> OFF\|COOL\|HEAT\|AUTO`, `S:THERMFAN <vid> ON\|AUTO`, `S:TEMP <child vid> <°C>` |
| Read a thermostat (on connect, after each change, every 30 s) | `INVOKE <vid> Thermostat.GetIndoorTemperature` (also `GetHeatSetPoint`, `GetCoolSetPoint`, `GetOperationMode`, `GetFanMode`, `GetStatus`) | `R:INVOKE <vid> <value> Thermostat.Get…`. Values are °C, and modes are a number or a name. |
| Thermostat mode | `INVOKE <vid> Thermostat.SetOperationMode <0 Off\|1 Cool\|2 Heat\|3 Auto>` | |
| Set point | `INVOKE <vid> Thermostat.SetHeatSetPoint <°C>` / `SetCoolSetPoint` | |
| Fan | `INVOKE <vid> Thermostat.SetFanMode <0 Auto\|1 On>` | |
| Thermostat fallback (if the controller refuses an `INVOKE`) | `GETTHERMTEMP <vid> INDOOR\|HEAT\|COOL`, `GETTHERMOP <vid>`, `GETTHERMFAN <vid>`, `THERMTEMP <vid> HEAT\|COOL <°C>`, `THERMOP <vid> OFF\|COOL\|HEAT\|AUTO`, `THERMFAN <vid> ON\|AUTO` | The classic thermostat commands from aiovantage's host-command notes. Once one works, the app keeps using it for that thermostat and method. |
| Keepalive | `ECHO` every 60 s (switches to `VERSION` if the firmware doesn't answer `ECHO`); 120 s of silence = dead link | `R:ECHO` |
| Errors | | `R:ERROR:<code> <description>` (e.g. 20 = object offline, 21 = login required) |

Single lights use the classic `LOAD`/`GETLOAD` commands, which work on every firmware generation. Blinds, groups and scenes use `INVOKE`, exactly as aiovantage does. Replies are matched to their command by verb, object id and (for `INVOKE`) method name, including the legacy verbs older firmware uses for some `INVOKE` calls. A late reply to a timed-out command is therefore never taken as the answer to the next one.

On the config port, the app checks whether a login is required the same way aiovantage does (`IIntrospection.GetSysInfo`).

### TLS

Controllers ship self-signed certificates, so no certificate authority can vouch for them. Instead the app **remembers the controller's certificate on first use** and refuses a different one afterwards (see [Features](#features)). It enables every TLS version the phone supports, including 1.0/1.1, because older controller firmware may not speak anything newer. The one exposure is the very first connection, so set the app up on your own network.

### App architecture

```
app/src/main/java/com/vantagecontrol/app/
├── VantageProtocol.kt   ConfigClient (XML/ACI) + CommandClient (host commands); pure JVM, unit-tested
├── VantageViewModel.kt  Session lifecycle, reconnect/backoff, device state, commands
├── SettingsStore.kt     Encrypted credentials (crash-safe) + saved device list
├── Discovery.kt         mDNS controller discovery (NsdManager)
└── MainActivity.kt      Jetpack Compose UI (Material 3): Lights / Blinds / Climate / Scenes / Console + Settings
app/src/remote/res/      RemoteVantage's icon colour
```

- **Two apps, one code base:** Gradle product flavors `home` (MyVantage, `com.vantagecontrol.app`) and `remote` (RemoteVantage, `com.vantagecontrol.remote`). `BuildConfig.REMOTE` turns on the remote address, home/away routing and the mobile tuning.

- **Kotlin + Jetpack Compose + coroutines**, a single activity, and one `AndroidViewModel`.
- `CommandClient` runs a reader coroutine. Each `R:` reply is matched to the command waiting for it (commands go one at a time behind a mutex, with a 10 s timeout). Unsolicited `S:`/`EL:` lines go to a `SharedFlow` that updates device state.
- Session loop: pick TLS or plain, log in to host commands and subscribe to status. With a saved device list the app is usable at once and refreshes the config in the background; on first run it reads the config first. It then reads initial levels and thermostats, polls thermostats every 30 s and sends keepalives. Any failure leads to a reconnect with exponential backoff. A bad login stops retrying and shows the error. Sessions run only while the app is in the foreground.
- Slider and thermostat changes are applied optimistically and then confirmed by `S:LOAD` events or a thermostat read-back; on error they are undone.
- The full behaviour, with every timeout and limit, is in [docs/SPEC.md](docs/SPEC.md).

### Robustness

| Failure | What the app does |
|---|---|
| Controller unreachable, Wi-Fi drops, controller reboots | Shows an "Offline" banner and keeps the saved device list. Reconnects with backoff (1 s to 30 s), and right away when the network comes back. |
| Link dies silently (half-open TCP) | `ECHO` keepalive every 60 s (30 s remotely). Two unanswered keepalives in a row close the link and reconnect, about 35–45 s after it died remotely (it used to take 90–120 s). A late reply or any status message in between counts as alive, so a very slow link (tested with 8 s per reply) isn't mistaken for a dead one. A long silence (120 s, 90 s remotely) also counts as dead. |
| A tap while the link is dropping | The command waits up to 20 s for the reconnect and is then sent. If a command gets no reply, a quick `VERSION` checks the link; if that fails too, the app reconnects and sends level, blind and thermostat commands again (setting them twice is harmless). Scenes and console commands are never sent twice. |
| Status polling while you tap | Background reads (levels, thermostats, keepalive) step aside, so your command goes next instead of waiting behind them. |
| Phone has no network at all | Says *No network connection* and waits, instead of failing attempt after attempt; reconnects within seconds when Wi-Fi or mobile data comes back. |
| Slow or broken DNS (a dynamic DNS name as the remote address) | Lookups time out after 10 s with a clear message. If the name has several addresses, IPv4 is tried first, then the others. |
| Connection that drops right after connecting, over and over | The backoff only resets after a connection held for 30 s, so a flapping link isn't hammered every second. Retries are at most 15 s apart, so a controller that comes back is found quickly. |
| Network flapping on and off | Waits 2 s for the network to settle before reconnecting, so fewer connections are stranded on the controller (it never hears that a vanished phone's connection is gone). |
| Controller hangs up as soon as the app connects | Says it may have run out of connection slots (e.g. stranded by a phone that lost its network) and keeps retrying; it connects again once the controller frees them. |
| Odd or garbage lines from the controller | Ignored one by one; an odd line can never end the session. A line over 1 MB without a newline ends that connection (a broken stream) instead of filling memory. |
| Anything else stuck while connecting | A watchdog abandons an attempt that hasn't connected after 2 minutes (4 without a saved device list) and starts a fresh one. |
| Device list service half-answering | After two categories fail, the rest come from the saved list instead of waiting a timeout for each. |
| Stuck connect or TLS handshake | Every connect, handshake and read has a timeout, and sockets are closed on failure. |
| TLS stops answering after it has worked | Auto mode stays on TLS for that controller, so a TLS outage never sends the password over plain TCP. |
| Firmware doesn't answer the `ECHO` keepalive | Switches to `VERSION`, so a quiet house doesn't look like a dead link. |
| Wrong password / login required | Stops retrying and says what's wrong (including the permissions hint) until settings change. |
| One malformed object in the config | That object is skipped; the rest load. Characters XML doesn't allow are stripped. |
| One category fails to load (e.g. blinds) | The others still load; the failed category comes from the saved list. |
| A command fails or is rejected (`R:ERROR:<code>`) | A message explains it, and an optimistic UI change is undone. |
| A controller doesn't answer `GETLOAD`/`Blind.GetPosition` | Short timeouts; after 3 misses in a row the app stops asking. Controls keep working. |
| Late reply to a timed-out command | Timed-out commands are remembered for 10 s, so their late replies and errors are never taken as the answer to the next command. |
| Phone switches network (e.g. Wi-Fi to mobile data) | Reconnects at once on the new network. |
| Controller refuses a thermostat `INVOKE` | Falls back to the classic thermostat commands and keeps using them for that thermostat. |
| Controller's certificate changes (possible interception) | Refuses to connect and explains why; never falls back to unencrypted. **Forget certificates** in Settings accepts a replaced controller. |
| RemoteVantage on someone else's Wi-Fi | The home address doesn't answer (or has the wrong certificate), so it uses the remote address. Once the controller's certificate is known, an unencrypted answer never gets the password. |
| Encrypted port blocked on the way (remote) | Once TLS is known, the app keeps retrying TLS instead of dropping to unencrypted. |
| Can't connect over the internet | The reason stays on screen while the app keeps retrying, instead of flashing by between attempts. |
| Router forwards 3010 but not 2010 | Says to forward 2010 within about 20 s, instead of 100 s of "Reading configuration…". |
| At home on Wi-Fi with only the remote address set | Explains that many routers can't reach their own internet address from inside, and to enter the home address too. |
| Router forwards some ports but not the command port | The error says the address is right and which port to forward (3010), instead of a bare timeout. |
| Network changes while connecting | The session starts over, so home/away is chosen for the new network. |
| Wrong password | Stops and shows the error, also after reopening the app; only Retry, Save or Forget tries again, so a bad password isn't sent over and over. |
| Controller still starting up (login refused with another error) | Retried with backoff, not reported as a wrong password. |
| One controller in a multi-controller system misbehaves | The others' devices still load. |
| App goes to the background | Disconnects (no battery drain or stale sockets), and reconnects when you return. |
| Encrypted storage can't be read (Keystore reset) | Resets it instead of crashing, so you re-enter the settings. |
| A newline in a console command | Replaced with a space, so one typed command can't send several. |

### Tests

`app/src/test` has 72 unit tests that run the protocol clients against a scripted **fake controller** over real sockets. They cover:
- login success, failure and "required" (including a controller that hangs up)
- paging through objects, malformed objects, and systems with several controllers
- dropped connections, silent controllers and timeouts
- status events mixed in with replies
- late replies and late errors after a timeout
- error codes and command injection
- thermostat value parsing (numbers or names, fixed-point temperatures)
- certificate remembering and refusal

CI runs them before every release:

```bash
./gradlew testHomeReleaseUnitTest testRemoteReleaseUnitTest
```

### Known limitations / not yet tested

- **Confirmed on a real controller** (InFusion, firmware 3.6.0.7): lights, shutters and curtains.
- **Thermostats** were added afterwards and so far are tested only against the simulated controller. If something doesn't respond, check the Console tab for `R:ERROR` replies.
- Temperatures are shown in °C (Vantage works in Celsius internally). Unconfirmed: a controller set to Fahrenheit might report °F through the older fallback thermostat commands.
- **Systems with more than one controller:** objects are listed from every controller, as aiovantage does: each is asked with a `<?Master n?>` request prefix, using the peer list from `GetSysInfo`. Not yet tested on such a system. Live status for objects on the other controllers depends on the controller the app connects to passing it on.
- Blind position reporting may vary by blind type (e.g. some Somfy children).
- `targetSdk` is 35. Raising it to 37+ turns on Android 17's local network protection, and the app would then have to request `ACCESS_LOCAL_NETWORK`.
- **Connection slots:** a phone that loses its network leaves its connection open on the controller until the controller times it out. If the network switches on and off every few seconds and the controller allows only a few connections, these leftovers can block a reconnect for a while. The app explains this on screen and connects by itself once the controller frees them. The real controller's limit is unknown.
- **Ideas for more reliable remote control** (a companion phone at home, messaging and voice) are written up in [docs/IDEAS.md](docs/IDEAS.md); none is built yet.
- Not yet supported: fan speeds on HVAC gateway zones, RGB / color-temperature loads, sensors, keypad buttons, GMem variables. aiovantage covers all of these and is the reference for adding them.

## Version history

Every push builds a release, so the numbers skip; these are the milestones. Details are in the [conversation log](docs/CONVERSATION.md).

| Version | What changed |
|---|---|
| v1.0.39 | A controller that resets the connection as soon as the app connects is explained like one that hangs up (no free connection slots), instead of a bare "connection reset"; two timing-sensitive tests made reliable; design ideas for remote control ([IDEAS.md](docs/IDEAS.md)) |
| v1.0.36 | Bug review: a cancelled connection attempt can no longer show a stale error or overwrite the device list; reconnecting really waits for a flapping network to settle; a certificate is remembered only after a successful login; a device-list hang-up without a username is retried, not reported as a bad login; a failed controller in a multi-controller system is skipped for the rest of the load; heating/cooling status updates even with a chatty room sensor; a reply arriving exactly at the timeout is no longer lost; a write stuck on a dead link is cut off |
| v1.0.30–35 | RemoteVantage can control the house through the Equinox app's port (41101) when the router forwards only that (see [above](#only-the-equinox-apps-port-is-forwarded-41101)) |
| v1.0.28 | Second robustness pass: a slow link isn't mistaken for a dead one; waits for a flapping network to settle; explains a controller that hangs up (no free connection slots); retries at most 15 s apart; connecting watchdog; odd status lines can't end the session |
| v1.0.27 | Connection robustness: dead links are noticed in about 40 s instead of up to 2 minutes; a command tapped as the link drops is sent after reconnecting; your taps go before background polling; *No network* is shown and waited out; DNS lookups have a time limit and try every address; flapping links back off; photo app icon (v1.0.26) |
| v1.0.24 | RemoteVantage connection check: the error stays visible while retrying, faster first answer, clear advice when 2010 isn't forwarded or the router can't reach its own address; in-app titles *MyVantage* / *Remote MyVantage* (v1.0.23) |
| v1.0.19 | Full review by two reviewers: network switches reconnect at once, wrong passwords aren't retried, controller boot errors are retried, thermostat polls and rollback fixed, password kept on rotation, screen-reader labels, release tag fix |
| v1.0.18 | RemoteVantage review fixes: no unencrypted fallback once TLS is known, certificate errors on both ports, network change while connecting |
| v1.0.15 | Remote address typed in Settings, not built in; v1.0.14 deleted and history rewritten to remove it |
| v1.0.14 | **RemoteVantage** added: home/away switching, remembered certificate, mobile-data tuning |
| v1.0.12 | Specification ([SPEC.md](docs/SPEC.md)) |
| v1.0.10 | Multi-controller systems, late-error handling, faster start, app icon, renamed MyVantage |
| v1.0.9 | Thermostat review: classic-command fallback, values kept across reconnects |
| v1.0.8 | **Climate tab**: CC-STAT thermostats and HVAC zones |
| v1.0.7 and earlier | Lights, blinds, scenes, console, discovery, TLS, robustness and reviews |

## Project docs

- [docs/SPEC.md](docs/SPEC.md): the full specification of both apps. It covers scope, both controller protocols message by message, timeouts and limits, app behaviour, UI, data and security, tests, and the release process.
- [docs/CONVERSATION.md](docs/CONVERSATION.md): how the app was built, request by request, with the decisions made along the way.
- [docs/IDEAS.md](docs/IDEAS.md): design ideas and implementation notes, not built yet: a companion phone at home that takes commands from outside (Telegram, Tailscale, MQTT, SMS, WhatsApp and more), voice control, and why answering phone calls isn't feasible.
- [docs/LESSONS-LEARNED.md](docs/LESSONS-LEARNED.md): what went wrong or surprised us, and what to do next time.
- [tools/fake_vantage.py](tools/fake_vantage.py): a simulated controller for testing without the real one with `--tls`, `--no-echo` and `--classic-thermo` modes (see the spec, §6.2).

## Building

Requirements: JDK 17 and the Android SDK (platform 35).

```bash
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew assembleHomeDebug     # MyVantage:     app/build/outputs/apk/home/debug/app-home-debug.apk
./gradlew assembleRemoteDebug   # RemoteVantage: app/build/outputs/apk/remote/debug/app-remote-debug.apk
```

### Releases & signing

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs on every push to `main`. It builds both signed release APKs with version `1.0.<run number>`, then publishes them as GitHub release `v1.0.<run number>`, attached as `VantageControl.apk` and `remotevantage.apk`. That's why the download links above always point to the newest build.

**Nothing personal in the repo.** The repo and its releases are public, so no home address, name or credential is built into the code or the APKs: everything that identifies a house is entered in the app's encrypted settings. Release v1.0.14 was deleted and the history rewritten for this reason (see the [conversation log](docs/CONVERSATION.md)). Use v1.0.15 or newer.

Signing uses two repo secrets: `KEYSTORE_BASE64` (the base64-encoded `.jks`) and `KEYSTORE_PASSWORD` (key alias `myvantage`). Every release is signed with the same key, so updates install over each other. If the secrets are missing, the release job fails instead of publishing an APK that couldn't update the installed app.

## Credits

The protocol knowledge comes from [loopj/aiovantage](https://github.com/loopj/aiovantage) and [loopj/home-assistant-vantage](https://github.com/loopj/home-assistant-vantage).
