# MyVantage and RemoteVantage specification

This is the reference for what the app does and how it does it. It describes both apps as built from the current code: **MyVantage** (home network) and **RemoteVantage** (home and away). Where they differ, the spec says so. Every number below (timeouts, intervals, limits) is the value the code uses.

The other docs cover different ground:
- The [README](../README.md) is the overview.
- [CONVERSATION.md](CONVERSATION.md) explains how and why each decision was made.
- [LESSONS-LEARNED.md](LESSONS-LEARNED.md) covers what went wrong along the way.

Protocol behaviour follows the Python library [aiovantage](https://github.com/loopj/aiovantage), and the Home Assistant integration [home-assistant-vantage](https://github.com/loopj/home-assistant-vantage) where noted. When this spec and aiovantage disagree, aiovantage is assumed to be right, and the spec should change.

---

## 1. Scope

### 1.1 Goal
Control a Vantage InFusion system from an Android phone on the same local network:
- directly, with no cloud, hub or Home Assistant in between;
- on controller firmware 3.x, the owner's is 3.6.0.7, which Vantage's own apps don't support.

### 1.2 In scope
| Area | Capability |
|---|---|
| Lights | On/off and dimming for loads; on/off for relays and motors; on/off for load groups |
| Blinds | Open / stop / close; position display where reported |
| Climate | Thermostats and HVAC zones: room temperature, heating/cooling activity, mode, heat/cool set points, fan |
| Scenes | Run Vantage Tasks |
| Status | Live updates from the controller (keypads, schedules, other apps) |
| Diagnostics | Console with all traffic, and raw host commands |
| Setup | mDNS discovery; host, credentials and TLS mode settings |
| Remote (RemoteVantage) | Connects over the internet when away, directly when at home; remembers the controller's certificate |

### 1.3 Out of scope (current version)
- Fan speeds on HVAC gateway zones
- RGB / colour-temperature loads
- Sensors other than thermostat temperatures
- Keypad button events
- GMem variables
- Ramp/fade times
- Widgets and tiles
- Fahrenheit display
- Background operation (the app is connected only while visible)
- A VPN built into the app (an external VPN works with either app)

### 1.4 Platform
| Item | Value |
|---|---|
| Language / UI | Kotlin 2.1, Jetpack Compose (Material 3, BOM 2024.12.01) |
| minSdk / targetSdk / compileSdk | 26 / 35 / 35 |
| Build | AGP 8.7.3, Gradle 8.11.1, JDK 17 |
| Permissions | `INTERNET`, `ACCESS_NETWORK_STATE` only |
| Packages | `com.vantagecontrol.app` (**MyVantage**) and `com.vantagecontrol.remote` (**RemoteVantage**), from one code base as product flavors `home` and `remote` |

**targetSdk is kept at 35 on purpose.** Android 17 requires the `ACCESS_LOCAL_NETWORK` permission only for apps with targetSdk 37 or higher. Raising targetSdk means adding that permission and a runtime request.

---

## 2. Controller interfaces

The controller exposes two TCP services. The app uses both.

| Service | Plain port | TLS port | Format | Used for |
|---|---|---|---|---|
| ACI (config) | 2001 | 2010 | XML request/response | Listing objects, controller info |
| Host commands | 3001 | 3010 | Text lines, `\n`-terminated | Control, status, live events |
| Equinox bus (RemoteVantage fallback) | 41101 | — | Text envelopes `<…>` | Control when 3010/3001 aren't reachable (§2.4) |

### 2.1 Transport
- **Connect timeout:** 10 s. The TLS handshake is also bounded by 10 s.
- **TCP:** keepalive and `TCP_NODELAY` are enabled.
- **TLS:**
  - Controllers use self-signed certificates, so there is no certificate-authority check (aiovantage does the same). Instead the certificate is **remembered on first use** and must match afterwards (§2.2a).
  - Every TLS protocol version the phone supports is enabled, including 1.0/1.1 for older firmware.
- **Read limit:** 16 MiB per reply. A larger reply is an error.

### 2.2 TLS mode selection
| Mode | Behaviour |
|---|---|
| **Auto** (default) | Try a TLS connection to 3010 (5 s timeout), then a plain one to 3001. The first that connects decides the mode. Once TLS has worked for a host, that host is **pinned to TLS**: a later TLS failure is treated as an outage, never as a reason to fall back to plain text. |
| TLS | Always 2010/3010 |
| Plain | Always 2001/3001 |

TLS (3010) and plain (3001) are tried **at the same time**, so a router that silently drops both costs one timeout (15 s away), not two; TLS still wins whenever it works. If neither port connects, the app checks (3 s each, in parallel, no data sent) whether the config ports 2010/2001 accept a connection, and says what to do:
- **A config port answers:** *"The controller answers at ⟨host⟩ on port ⟨2010/2001⟩, but not on its command port 3010 or 3001 (⟨reason⟩). If this is your home's internet address, set your router to also forward port 3010…"*. This is the typical case of a router forwarding only some ports.
- **Nothing answers:** *"Can't reach the controller at ⟨host⟩ on port 3010 or 3001 (⟨reason⟩). Check the address. From outside the home, your router must forward ports 2010 and 3010…"*.

The reason is short ("timed out", "connection refused"), never a Java exception name.

TLS is remembered per address. In addition, once **any** controller certificate is remembered (§2.2a), Auto mode treats every address as TLS-only: the controller is known to speak TLS, so a plain answer (someone else's Wi-Fi at the home address, or a blocked TLS port on the way) never receives the password.

### 2.2a Remembered certificate (trust on first use)
Both apps:
- On the first TLS connection to each port (2010, 3010), the SHA-256 fingerprint of the controller's certificate is saved.
- Later connections must present the same certificate. A different one raises **CertificateChangedException**:
  - the session stops retrying and shows *"The controller at ⟨host⟩:⟨port⟩ presented a different security certificate than before…"*;
  - in Auto mode this never causes a fallback to plain text.
- **Forget certificates** in Settings (shown once a certificate is remembered, and confirmed in a dialog) clears the fingerprints and the TLS-confirmed addresses. Use it only when the controller was replaced or reset.
- A mismatch on either port stops the session, including the config port during a background refresh.
- Saving settings for a **different controller** (the home address, or for RemoteVantage without one the remote address, changes) forgets the certificates too, since a new controller has a new certificate.
- Fingerprints are stored per port, not per address: the home and remote addresses reach the same controller, so a certificate learned at home also protects remote connections.

### 2.3 ACI (config) service

Each request is one XML document. Its reply ends with the matching closing tag (`</ILogin>`, `</IIntrospection>`, `</IConfiguration>`). The read timeout is 30 s.

**Session start**
1. **Login.** If a username is set, the app sends `<ILogin><Login><call><User>u</User><Password>p</Password></call></Login></ILogin>`, with both values XML-escaped. Any reply other than `<return>true</return>` raises a **LoginException**.
2. **System info.** The app sends `<IIntrospection><GetSysInfo><call></call></GetSysInfo></IIntrospection>`:
   - **Without a username**, this is the login check, as aiovantage does it:
     - a reply without `<SysInfo>` means a login is required (**LoginException**, "requires a username and password");
     - so does the controller closing the connection (aiovantage notes that unauthorized requests can close it).
   - **With a username**, it's optional and asked once per client. If it fails, the app reconnects, logs in again and carries on with a single controller.
   - **Peers:** `<Peers><App>n</App>…</Peers>` lists the other running controllers. Controllers listed under `<Boot>` are still starting up and are skipped.

**Object listing** (per category):
1. `OpenFilter` with the object types, e.g. `<IConfiguration><OpenFilter><call><Objects><ObjectType>Load</ObjectType>…</Objects></call></OpenFilter></IConfiguration>`. The reply's `<return>` is the filter handle.
2. `GetFilterResults` with the fields in aiovantage's order: `<call><hFilter>h</hFilter><Count>50</Count><WholeObject>true</WholeObject></call>`. This repeats until a page contains no `<Object` element at all, up to 2,000 pages. A page whose objects are all malformed doesn't end the listing.
3. `CloseFilter` with the handle, sent even after an error, as long as the connection is still open.
4. **Multiple controllers:**
   - Steps 1–3 run first on the connected controller, then on each peer.
   - Requests to a peer start with `<?Master n?>`; replies may start with `<?Master n?>` too.
   - An object returned by more than one controller is kept once (first copy wins).
   - If one peer fails, its objects are skipped and the others are kept.

**Object parsing**
- Each `<Object>…</Object>` is parsed separately with SAX, so a malformed object is skipped instead of failing the page.
- Characters that XML 1.0 forbids are removed first.
- `VID` comes from the `<Object>` or type element.
- The type is the name of the type element.
- Each child element's text is a field. Child attributes are kept as `Element.Attribute`, e.g. `Parent.Position`.
- The name is `DName` if present, otherwise `Name`, otherwise "⟨Type⟩ ⟨vid⟩".

**Object types fetched** (same as aiovantage):

| Category | Types |
|---|---|
| Areas | `Area` |
| Lights | `Load`, `LoadGroup` |
| Blinds | `QISBlind`, `QubeBlind`, `RelayBlind`, `Somfy.RS-485_Shade_CHILD`, `Somfy.URTSI_2_Shade_CHILD`, `BlindGroup`, `Somfy.RS-485_Group_CHILD`, `Somfy.URTSI_2_Group_CHILD` |
| Scenes | `Task` |
| Climate | `Thermostat`, `Vantage.Generic_HVAC_RS485_Zone_CHILD`, `Vantage.Generic_HVAC_RS485_Zone_without_FanSpeed_CHILD`, `Vantage.HVAC-IU-Zone_CHILD`, `Vantage.VirtualThermostat_PORT` |
| Thermostat sensors | `Temperature`. Fetched only when there are thermostats; optional |

**Derived properties**
- **Area:** the `Area` field is looked up in the area list. If it isn't found, the cached area is used, and failing that "Other".
- **Relay or motor:** `LoadType` is one of "High Voltage Relay", "Low Voltage Relay", "[MDR8RW101]" (aiovantage's `is_relay`), or "Motor". These loads get on/off only, with no dimmer.
- **Thermostat sensors:** a `Temperature` object whose `Parent` is a thermostat and whose `Parent.Position` is 1, 3 or 4 is that thermostat's indoor temperature, cool set point or heat set point respectively. This mapping comes from the Home Assistant integration.

### 2.4 Host command service

**Framing**
- One command per line, terminated with `\n`.
- Any `\r` or `\n` inside a command is replaced with a space, so a value can't inject a second command.
- Replies start with `R:`; unsolicited events start with `S:` (and `EL:`).

**Reply matching.** Only one command is in flight at a time (a mutex). A line beginning `R:` answers the in-flight command if:
- its verb matches the command's verb. For `INVOKE`, the legacy verbs `R:GETLOAD`, `R:LOAD` and `R:GETTASK` are also accepted for `Load.GetLevel`, `Load.SetLevel` and `Task.GetState` (aiovantage `_LEGACY_REPLIES`);
- for commands that carry an object id (`LOAD`, `GETLOAD`, `BLIND`, `GETBLIND`, `INVOKE`, `TASK`, `RAMPLOAD`, `THERMOP`, `GETTHERMOP`, `THERMFAN`, `GETTHERMFAN`, `THERMTEMP`, `GETTHERMTEMP`, `GETTEMP`), the reply's id equals the command's id;
- for `R:INVOKE <vid> <result> <method> …`, the method equals the command's method (case-insensitive);
- for `GETTHERMTEMP`, the reading type (INDOOR/HEAT/COOL) matches when the reply repeats it.

`R:ERROR:<code> <description>` doesn't say which command it answers. It answers the in-flight command, except right after a timeout (see below).

**Timeouts and late replies**
- **Default reply timeout:** 10 s. Level reads and thermostat reads use 3 s; the keepalive uses 5 s.
- **Timed-out commands:** a command that times out is remembered for 10 s as possibly still being answered. While any are remembered, an `R:ERROR`, or an `R:` line that doesn't match the in-flight command, is taken as the late answer and doesn't complete the waiting command. The controller answers in order, so a matching non-error reply means the earlier replies were lost, and the remembered ones are cleared.
- **Dead link:** if no data at all arrives for 120 s, the connection is treated as dead.

**Error codes** (aiovantage `errors.py`):

| Code | Meaning |
|---|---|
| 4 | Invalid parameter |
| 5 | Wrong number of parameters |
| 6 | Syntax error |
| 7 | Invalid object |
| 8 | Not implemented |
| 12 | Failed |
| 14 | Not configured |
| 16 | Not initialized |
| 17 | Not supported |
| 20 | Object is offline |
| 21 | Login required |
| 23 | Login failed |

**Session commands**

| Step | Command | Expected |
|---|---|---|
| Login (if username set) | `LOGIN "user" "pass"` (quotes doubled inside values) | `R:ERROR:23` (login failed) or `:21` raises **LoginException**; any other error (e.g. a controller still starting up) is an ordinary, retried failure |
| Login check (no username) | `VERSION` | Error 21 raises **LoginException** |
| Subscribe | `STATUS LOAD`, `STATUS BLIND`, `STATUS THERMOP`, `STATUS THERMFAN`, `STATUS TEMP` | An error is logged only |
| Keepalive, every 60 s (30 s remotely) | `ECHO`, or `VERSION` if `ECHO` gets no reply or an error once | A reply within 5 s (10 s remotely). After a miss the next check comes after 5 s; two misses in a row close the link and the session reconnects. |

**Reading state**

| Object | Command | Reply |
|---|---|---|
| Load (type `Load`) | `GETLOAD <vid>` | `R:GETLOAD <vid> <0–100>` |
| Blind (not groups) | `INVOKE <vid> Blind.GetPosition` | `R:INVOKE <vid> <pos> Blind.GetPosition` |
| Thermostat | `INVOKE <vid> Thermostat.GetIndoorTemperature`, also `GetHeatSetPoint`, `GetCoolSetPoint`, `GetOperationMode`, `GetFanMode`, `GetStatus` | `R:INVOKE <vid> <value> Thermostat.<method>` |
| Thermostat (classic fallback) | `GETTHERMTEMP <vid> INDOOR\|HEAT\|COOL`, `GETTHERMOP <vid>`, `GETTHERMFAN <vid>` | `R:GETTHERM… <vid> … <value>`, where the value is the last field |

Level reads stop for a category after 3 commands in a row get no reply.

**Control**

| Action | Command |
|---|---|
| Set a load | `LOAD <vid> <level, 1 decimal>` |
| Set a load group | `INVOKE <vid> Load.SetLevel <level>` |
| Blind | `INVOKE <vid> Blind.Open` / `Blind.Close` / `Blind.Stop` |
| Scene | `INVOKE <vid> Task.Start` |
| Thermostat mode | `INVOKE <vid> Thermostat.SetOperationMode <0 Off\|1 Cool\|2 Heat\|3 Auto>`, or the fallback `THERMOP <vid> OFF\|COOL\|HEAT\|AUTO` |
| Thermostat fan | `INVOKE <vid> Thermostat.SetFanMode <0 Auto\|1 On>`, or the fallback `THERMFAN <vid> AUTO\|ON` |
| Set point | `INVOKE <vid> Thermostat.SetHeatSetPoint <°C, 3 decimals>` / `SetCoolSetPoint`, or the fallback `THERMTEMP <vid> HEAT\|COOL <°C, 1 decimal>` |

**Classic fallback rule.** The `INVOKE` form is tried first:
- If it's refused (`R:ERROR`), the classic form is sent.
- If the classic form works, that thermostat and method use it for the rest of the session.
- If both fail, the user sees the `INVOKE` error.

**Events**

| Event | Effect |
|---|---|
| `S:LOAD <vid> <level>` | Sets the load level |
| `S:BLIND <vid> <pos>` | Sets the blind position |
| `S:THERMOP <vid> OFF\|COOL\|HEAT\|AUTO` | Sets the thermostat mode |
| `S:THERMFAN <vid> ON\|AUTO` | Sets the fan mode |
| `S:TEMP <temperature vid> <°C>` | If the sensor is a thermostat's child (§2.3), sets its indoor temperature, cool set point or heat set point |
| `R:ECHO` | Ignored (keepalive) |

**Value parsing**
- **Enums** accept a number or a name, case-insensitive (aiovantage accepts both):
  - mode: Off, Cool, Heat, Auto;
  - fan: Off/Auto = 0, On = 1;
  - status: Off/Idle, Cooling, Heating, Offline.
- **Temperatures** are °C:
  - "23.000" is accepted;
  - so is the fixed-point form "23000" (a value with no decimal point and |v| ≥ 1000 is divided by 1000);
  - values outside −50…100 are rejected.
- **Levels** are clamped to 0…100.

---

### 2.4 Equinox port (41101)

The official Equinox app (`com.vantage.EquinoxApp2` 1.6.13) controls the house over TCP port 41101 only. Its protocol was read from that app's native library (`libtptng`: `VEthernetBus::CommandWriter/CommandReader`, `VEthernetBusClient`, the `I<Device>` classes' `MethodID` enums). It is not documented by Vantage. Code: `EquinoxBus.kt`.

**Framing.** Plain text, no TLS, one message per `<…>` envelope (`\>` escapes a `>` inside):

| Kind | Form |
|---|---|
| Command | `<0:DEST-SEQ:IFACE.METHOD(ARGS)>` |
| Reply | `<0:DEST-SEQ:IFACE.METHOD(OUT-ARGS)=RESULT[:EXTRA]>` (header and call echoed) |
| Alert | `<0:DEST:IFACE.METHOD(ARGS)>` (no sequence, no reply) |

`0` is the protocol version. `DEST` is the object VID (0 = the controller), `SEQ` counts up per command. `IFACE` and `METHOD` are decimal, `#hex` or names. Arguments: decimal integers; byte arrays as uppercase hex in brackets (`[0A1B]`); real numbers as integers ×1000.

**Sign-in.** The controller calls the phone's `Client` interface (id 1):

| Call | Phone's answer |
|---|---|
| `1.3` find() | reply, then after 0.1–1.5 s the alert `<0:0:0.1(SERIAL)>` (also `0.0(SERIAL)`). If the controller sends nothing within 3 s, the phone announces itself anyway. |
| `1.1` challenge(bytes[20]) | `HMAC-SHA1(passcode, AES-128-CBC-decrypt(first 16 bytes))`, 20 bytes. AES key: the passcode's first 16 bytes, zero padded; IV `140CF8B6F5877D677619D6795346B755`. |
| `1.11` authenticationResult(r) | 0 accepted, 4 no passcode configured, anything else refused (→ login error, no retry). The real controller sends it as a one-way alert `<0:0:1.11(0)>`; acceptance completes sign-in and the phone requests its license. |
| `1.7` setId(id) | reply; also triggers the license request `<0:0-SEQ:0.7(1)>` if not sent yet. Not sent to remote phones in practice. |
| `1.12` licenseStatus(a,b) | logged; `a = 0` is reported as "no license" |
| `1.4` getInfo, `1.5` getSerialNumber, `1.10` getObjectType, `1.9` ping, others | `1,6,13`; the serial; `"EqUX"`; plain acknowledgements |

On connect the phone first looks up the interface ids, as the Equinox app's status client does: `<0:0-SEQ:0.6([4C6F616400])>` for "Load" (text is hex with a trailing `00`), and the same for Blind, Task and Thermostat. A positive result (or extra field) is taken as the interface id and used for commands; otherwise commands use the name, and a refused numbered call is retried by name once. It announces itself after 1 s if the controller hasn't called `find()`.

If no challenge arrives within 8 s, the controller is taken not to use sign-in on this port and commands are sent anyway, provided it has answered anything at all; total silence is an error. Once a challenge arrives, sign-in must finish within 25 s.

The serial is a random number made once per installation and kept, because the controller licenses Equinox devices per serial.

**Control.** Host commands are translated (`translateHostCommand`):

| Host command | Bus |
|---|---|
| `LOAD v x`, `INVOKE v Load.SetLevel x` | `Load.0(x×1000)` |
| `GETLOAD v`, `INVOKE v Load.GetLevel` | `Load.3221225473()` (0xC0000001) |
| `INVOKE v Blind.Open/Close/Stop` | `Blind.0/1/2()` |
| `INVOKE v Blind.GetPosition` | `Blind.3221225476()` |
| `INVOKE v Task.Start` | `Task.0(v,0,0,0)` (as the Equinox app calls it) |
| `INVOKE v Thermostat.Set{Heat,Cool}SetPoint x` | `Thermostat.3/5(x×1000)` |
| `INVOKE v Thermostat.SetOperationMode m`, `SetFanMode f` | `Thermostat.7(m)`, `Thermostat.9(f)` |
| `INVOKE v Thermostat.Get…` | getter ids (0xC0000000 + index) |

Getter values are taken from the first out-argument, else from the result, and scaled back from ×1000 where the value is fixed point. A non-zero result on a setter becomes `R:ERROR:12`. Classic thermostat commands aren't available (`R:ERROR:8`), so the INVOKE forms are used. `STATUS` is accepted but there are no events: lights and blinds are re-read every 45 s. `ECHO`/`VERSION` read the first load's level as a real round trip. Lines typed in the Console that start with `<` are sent unchanged.

**Route.** RemoteVantage, away from home: the command port is now probed. If it doesn't answer but 41101 does, the session uses the Equinox link for control and the config port for the device list (2010 if it answers, else 2001). The address is remembered, and next time 41101 is tried first.

## 3. App behaviour

### 3.1 Connection lifecycle
```
App visible ──► Session loop ──► [TLS mode] ──► Host commands: connect + login
                    ▲                                 │
                    │                 STATUS subscriptions
                    │                                 │
                    │        ┌─ saved devices? ──yes──► Connected → read levels;
                    │        │                          refresh config in background
                    │        └─ no ──► read config ──► Connected → read levels
                    │                                 │
                    │      keepalive every 60 s; thermostat poll every 30 s
                    │                                 │
              backoff 1→2→4…15 s ◄── error / connection lost
App hidden ──► session cancelled, sockets closed, state Idle
```
- **Only while visible.** Sessions run only while the app is visible (`ProcessLifecycleOwner`). Going to the background closes the sockets.
- **Backoff:** retries wait 1 s, doubling to at most 15 s.
- **No network:** when `ConnectivityManager.activeNetwork` is null the loop shows *No network connection* and waits for the network callback (re-checking every 30 s) instead of attempting.
- **Backoff reset:** only after a session stayed connected for 30 s, so a link that drops right after connecting keeps backing off.
- **Commands survive a reconnect** (`sendReliably`): with no live connection a command waits up to 20 s for one. `NotSentException` (nothing went out) is always resent on the new connection. On `NoReplyException` a 4 s `VERSION` checks the link; if that fails the client is closed (reconnect) and idempotent commands (levels, blinds, thermostat) are sent again, at most twice. `Task.Start` and console commands are never resent.
- **Priority:** background sends (level reads, thermostat polls, keepalive) never queue on the command lock; they take it only when it's free and no user command is waiting.
- **DNS:** host names are looked up with a 10 s limit (the system lookup has none). IPv4 addresses are tried first, up to 3 addresses.
- **Config fetch:** after two categories fail, the rest use the saved list.
- **Liveness:** `CommandClient.lastReceivedMs` is updated by every line received. A keepalive or command without a reply counts as a miss only if nothing at all arrived since it was sent.
- **Network change:** the old socket is closed at once, but the new session starts 2 s after the last change, so a flapping network doesn't strand a connection on the controller for every blip.
- **Watchdog:** an attempt that hasn't logged in after 120 s (240 s with no saved device list) is abandoned and a new one starts. After login it stops: each later step has its own timeout, and a large configuration over mobile data can take minutes.
- **Certificates (trust on first use) are committed after login** (`PendingPins`): certificates first seen in a session are held back until the command-port login succeeds, so a device that merely answers on the port (someone else's Wi-Fi using the home address) is never remembered.
- **Cancelled sessions:** every error handler in the session first checks the session is still active, so an attempt cancelled by Retry, Save or backgrounding never writes its socket error or an old device list over the new session.
- **Network settle:** a network change sets `holdUntil` (now + 2 s); the session loop waits for it before any attempt, and later changes extend it.
- **Replies and timeouts:** the reader and a timing-out `send` decide under one lock, so a reply is either delivered or the command is marked timed out, never both. An idempotent command that got no reply on a live link is sent once more (its reply may have been taken as a late answer to an earlier command).
- **Writes:** a write that doesn't finish within the reply timeout closes the socket (the link is dead and the command lock is held).
- **Config:** with no username, a hang-up on the config port is retried (the command port already showed no login is needed). A peer controller that fails is skipped for the rest of that client's life.
- **Thermostat polls** are discarded only for mode, fan and set-point events, not room-temperature reports.
- **Status lines:** each is handled in its own try/catch; a line over 1 MB ends the connection.
- **Hang-up at login:** if the controller closes the connection before answering LOGIN, the error says it may be out of connection slots.
- **The last error stays on screen while retrying** (`Connecting.lastError`), with a *Retry now* button, until a session connects or the user changes something. An attempt over the internet can take 20 s, and the error state itself only lasts for the backoff pause, so otherwise the reason would flash by.
- **Config port unreachable:** if the device-list port can't be opened at all (`ConfigPortUnreachableException`), loading stops at once instead of timing out once per object type, and the error says to forward that port (typically 2010).
- **Home Wi-Fi without a home address (RemoteVantage):** if the remote address fails while on Wi-Fi and no home address is set, the error adds that many routers can't reach their own internet address from inside, so the home address should be entered too. A retry tap or a network change wakes the wait early.
- **Login and certificate errors stop retrying.** The state becomes `Error(retrying = false)` and stays on screen, also after the app is reopened. Nothing retries it (not reopening, not tapping a control) until the user taps Retry, saves settings, or forgets certificates.
- **Network:** the app follows the phone's *default* network.
  - If that network is lost, the session is closed at once.
  - If it changes (e.g. Wi-Fi to mobile data), or comes back after being lost, the whole session is restarted at once, even mid-login or mid-configuration, with the backoff reset.
- **Cancelling a session** closes its sockets, which unblocks any blocking read.

### 3.1a Home or away (RemoteVantage)
Settings has a **home address** (optional) and a **remote address** (required), typed in once and stored encrypted with the other settings. No address is built into the app. Set the app up at home: the first certificate seen is trusted, so the first connection should be on your own network. Each session picks a route:
1. If a home address is set and the phone is on **Wi-Fi or Ethernet**, the home address is tried with a 3 s timeout (in Auto mode, TLS on 3010 then plain on 3001).
2. If that fails for any reason, including someone else's Wi-Fi or a different certificate on that network, the remote address is used.
3. On mobile data the remote address is used directly.

A network change (e.g. arriving home and joining Wi-Fi) reconnects at once, so the route is chosen again. This includes a change while the route is still being chosen or the connection is opening: the session notices and starts over. The top bar shows *"Connected at home"* or *"Connected remotely"*, plus *"· unencrypted"* when the remote link is plain text.

**Remote-link tuning** (route = away):

| Setting | Home | Away |
|---|---|---|
| Connect / TLS handshake timeout | 10 s | 20 s |
| TLS detection timeout per port | 5 s | 15 s |
| Command reply timeout | 10 s | 15 s |
| Level and thermostat read timeout | 3 s | 6 s |
| Keepalive interval / reply timeout | 60 s / 5 s | 30 s / 10 s (keeps carrier NAT from dropping the idle link) |
| Dead-link timeout (no data) | 120 s | 90 s |

**Router setup.** The remote address must forward the controller's ports. Forward **2010 and 3010** (encrypted). If only 2001/3001 are forwarded, Auto mode connects unencrypted, and the password and all traffic cross the internet in plain text. A VPN to the home network avoids forwarding entirely.

### 3.2 Device list and cache
- **Cache:** after a fully successful config read, the device list (vid, name, area, kind, type, relay) is cached as JSON, keyed by the controller (the home address, or for RemoteVantage without one, the remote address).
- **Start-up:** the cache is shown immediately. With a cache, controls are enabled as soon as host commands log in. Without one, they're enabled once the config has been read.
- **Per-category fallback:** each category is fetched on its own. A failed category falls back to its cached entries, and a "partial configuration" notice is shown. If nothing at all could be fetched and there's no cache, the session fails and retries.
- **Background refresh:** if the refresh fails, the cached list stays and the user sees a notice. Devices that are new after the refresh get their levels read.
- **Reconnects** keep the levels and thermostat values already shown.

### 3.3 Optimistic updates
- **Loads:** the new level shows at once. If the controller returns `R:ERROR`, or the command fails, the old level is restored, but only if the level on screen is still the optimistic one.
- **Thermostats:** the change shows at once and is rolled back the same way, field by field: only the changed value is restored, so a room-temperature update in between doesn't block the undo. 1.5 s after the command, the thermostat is read back.
- **Thermostat polls:** a poll result is discarded if the user changed that thermostat, or a status event for it arrived, while it was being read.
- **Not optimistic:** groups, blinds and scenes show their result from status events.

### 3.4 Thermostat polling
- **When:** every 30 s for each thermostat, while connected. This is needed because heating/cooling activity has no status event.
- **What:** the six values in §2.4, each optional. A value the firmware doesn't support stays unknown ("—").
- **Stopping early:** a thermostat's read stops at the first timeout, so a silent unit can't hold up the shared command channel.

### 3.5 Error reporting
- **Banner:** connection errors appear in a banner with **Retry** and **Settings**.
- **Snackbar:** command errors appear in a snackbar, as a readable description of the error code (§2.4).
- **Socket errors:** these are shortened, e.g. "connection refused" or "host unreachable", instead of the raw Java text.
- **Console:** keeps the last 500 lines of traffic. `LOGIN` can't be sent from the console, and credentials are never logged.

---

## 4. User interface

**Tabs**
- **Lights, Blinds, Climate, Scenes:** devices grouped by area, sorted by area then name, with search by name or area.
- **Console:** all traffic, plus a box for raw host commands.

**Device cards**

| Card | Controls |
|---|---|
| Load | Switch (on = 100 %), and a 0–100 slider unless it's a relay or motor; shows the level |
| Load group | Off / On buttons |
| Blind | Open ▲, Stop ■, Close ▼; shows "n % open" when the position is known |
| Scene | Run, with a 1 s cooldown so a double tap doesn't run it twice |
| Thermostat | Room temperature (°C, 1 decimal) and activity (Idle / Heating / Cooling / Thermostat offline); mode chips Off / Cool / Heat / Auto; Heat to / Cool to rows with − / + in 0.5° steps, clamped to 5–40 °C; fan chips Auto / On |

**Thermostat set points**
- Taps are collected and sent as **one** command 0.7 s after the last tap.
- If the card leaves the screen first (tab switch, scroll, rotation), the pending value is sent straight away.
- A unit that reports only one set point shows only that row.

**Controls are disabled** unless the state is Connected.

**Top bar:** shows the state:
- Paused
- the current step (e.g. "Logging in…")
- "Connected · ⟨host⟩"
- "Offline · retrying"
- Offline

It has buttons to reconnect and to open Settings.

**Settings**
- Find controllers (mDNS)
- Host (RemoteVantage: home address, optional, and remote address, required)
- Username
- Password, with a show/hide toggle
- Encryption: Auto / TLS / Plain
- A note on the user permissions needed: Read State, Write State, Read Config

**Discovery**
- Searches for `_secure_aci._tcp` (TLS) and `_aci._tcp` (plain) for 10 s, preferring an IPv4 address.
- **Use** fills in the host. For a TLS service it also selects TLS.
- If nothing is found, a snackbar says so.

**Host input** accepts `192.168.1.2`, `host:port`, `https://host/…` and `[IPv6]:port`, and keeps only the host.

**Launch and theme**
- Launcher: an adaptive icon made from a photo (`mipmap-*/ic_launcher_foreground.png`, same for both flavors, no monochrome layer), named **MyVantage** or **RemoteVantage**. Inside the app, the top bar and the Settings screen show **MyVantage** or **Remote MyVantage** (`app_title`), so it's always clear which one is open.
- The launch window follows light or dark mode.

---

## 5. Data and security

| Data | Storage |
|---|---|
| Host, remote host, username, password, TLS mode | `EncryptedSharedPreferences` (`vantage_secure`, AES-256, Android Keystore master key) |
| Device cache, TLS-confirmed addresses, certificate fingerprints | Plain `SharedPreferences` (`vantage_cache`); no secrets |
| Password in UI state | Not put in saved-instance state |

- **No backups:** backups and device-to-device transfer are disabled (`allowBackup=false`, data extraction rules exclude everything).
- **Storage failures:**
  - If the encrypted store can't be read, it is reset.
  - If it can't be created at all, settings live in memory for the session, and the user is told.
  - Settings load off the main thread.
- **Network security:** the app uses raw sockets only; the network security config forbids cleartext HTTP, which the app never needs. Controller certificates are remembered on first use (§2.2a).
- **No other traffic:** the app makes no internet requests and has no analytics.

---

## 6. Quality

### 6.1 Automated tests (`app/src/test`, run in CI before every release)
50 JVM tests run the real clients over real sockets against scripted fake controllers:
- **Config client:**
  - login, missing or required credentials;
  - paging, malformed objects, element order;
  - attributes;
  - multiple controllers, with duplicates;
  - a hang-up on GetSysInfo, with and without credentials;
  - XML escaping;
  - closed clients;
  - timeouts.
- **Command client:**
  - login and status events;
  - errors and timeouts;
  - dropped connections and read timeouts;
  - injection;
  - legacy `INVOKE` replies;
  - late replies to another object or another method;
  - late errors.
- **Helpers:** host parsing, error text, enum, temperature and fan parsing, reply parsing.
- **Certificates:** first certificate remembered, a different one refused, one per port, SHA-256 fingerprint.

### 6.2 Manual and end-to-end testing
- **Fake controller.** [`tools/fake_vantage.py`](../tools/fake_vantage.py) simulates a controller with areas, loads, a group, a blind, a scene and a CC-STAT thermostat. It has these modes:
  - `--tls`: TLS on 2010/3010;
  - `--no-echo`: firmware without `ECHO`;
  - `--classic-thermo`: refuses `INVOKE Thermostat.*`.
- **RemoteVantage on the emulator** (the emulator's host is 10.0.2.2) was checked for: connecting remotely on mobile data, connecting at home on Wi-Fi, falling back to the remote address when the home address doesn't answer, refusing a changed certificate (with no plain-text fallback), Forget certificates, and the unencrypted fallback when only the plain ports answer.
- **Emulator:** the app is checked against it at the host address 10.0.2.2.
- **Real controller (3.6.0.7):** lights, shutters and curtains are confirmed. Thermostats are not yet confirmed on real hardware.

---

## 7. Build and release
- **Trigger:** every push to `main`, or a manual run, triggers `.github/workflows/release.yml`.
- **Steps:**
  1. Decode the signing key.
  2. Run the unit tests.
  3. Run `assembleRelease`, which builds both flavors.
  4. Publish GitHub release `v1.0.<run number>`, with `VantageControl.apk` (MyVantage) and `remotevantage.apk` (RemoteVantage), as **latest**.
- **Versioning:** `versionCode` is the run number; `versionName` is `1.0.<run number>`.
- **Signing:** every release is signed with the same key, so updates install over each other.
  - The key comes from repo secrets `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD`; the alias is `myvantage`.
  - If the secret is missing, the job **fails** rather than publish an APK that couldn't update the installed one.
- **Re-runs** replace the APK in the existing release.
- **Download links** (always the newest):
  - `https://github.com/jamalxcode/myvantage/releases/latest/download/VantageControl.apk`
  - `https://github.com/jamalxcode/myvantage/releases/latest/download/remotevantage.apk`
