# MyVantage

A native Android app for controlling a **Vantage InFusion** lighting system directly over your local network. No cloud and no Home Assistant needed. It targets controllers on **3.x firmware** (e.g. 3.6.0.7), and the protocol it uses goes back to 2.x.

## ⬇️ Download

**[Download the latest APK](https://github.com/jamalxcode/myvantage/releases/latest/download/VantageControl.apk)**

All versions are on the [releases page](https://github.com/jamalxcode/myvantage/releases). Every push to `main` builds and publishes a new release automatically.

Install: open the APK on your phone and allow "install unknown apps" for your browser or file manager. Or, with USB debugging on:

```bash
adb install -r VantageControl.apk
```

Needs Android 8.0 (API 26) or newer.

## Features

- **Lights**: on/off switch and a brightness slider for dimmers; on/off only for relays. Light groups get On/Off buttons.
- **Blinds**: open / stop / close, with position shown when the controller reports it.
- **Scenes**: run any Vantage *Task* with one tap.
- **Live status**: keypad presses and other changes show up instantly.
- Everything is grouped by **area**, with search.
- **Console** tab: shows all controller traffic and lets you send raw host commands (e.g. `GETLOAD 123`) for troubleshooting.
- Credentials are stored with `EncryptedSharedPreferences` (backed by the Android Keystore). Backups are turned off.
- Reconnects automatically with backoff and a keepalive.

## Setup

1. Put your phone on the same network as the controller.
2. Enter the controller's IP, plus a username and password if your project has authentication turned on.
3. Leave **Use TLS** on (ports 2010/3010). If it can't connect, try turning it off; some 3.x controllers only have the plain ports 2001/3001 open.

## Design

### Background

Vantage's own apps need controller firmware 4.x, but a 3.x controller still has the local protocols that third-party integrations use. The [Home Assistant Vantage integration](https://github.com/loopj/home-assistant-vantage) is built on [aiovantage](https://github.com/loopj/aiovantage), a Python library that speaks those protocols, and supports firmware back to 2.x. This app re-implements the parts of aiovantage it needs, natively in Kotlin, so a phone can talk to the controller directly.

### Two controller services

| Service | Ports (plain / TLS) | Format | Used for |
|---|---|---|---|
| **ACI / Config** | 2001 / 2010 | XML RPC | Listing objects: areas, loads, blinds, tasks |
| **Host Commands** | 3001 / 3010 | Line-based text | Control and live status |

**Config (ACI) flow:** `ILogin.Login`, then `IConfiguration.OpenFilter` (by object type). `GetFilterResults` is called repeatedly (50 per page, whole objects) until it comes back empty, then `CloseFilter`. Objects are parsed with `XmlPullParser`. The fields used are `VID`, `Name`/`DName`, `Area` and `LoadType`.

Object types fetched (same lists as aiovantage):
- Areas: `Area`
- Lights: `Load`, `LoadGroup`
- Blinds: `QISBlind`, `QubeBlind`, `RelayBlind`, `Somfy.RS-485_Shade_CHILD`, `Somfy.URTSI_2_Shade_CHILD`, `BlindGroup`, `Somfy.RS-485_Group_CHILD`, `Somfy.URTSI_2_Group_CHILD`
- Scenes: `Task`

**Host command flow:**

| Purpose | Command | Reply / event |
|---|---|---|
| Log in | `LOGIN "user" "pass"` | `R:LOGIN …` or `R:ERROR…` |
| Subscribe | `STATUS LOAD`, `STATUS BLIND` | `S:LOAD <vid> <level>`, `S:BLIND <vid> <pos>` |
| Read a level | `GETLOAD <vid>`, `GETBLIND <vid>` | `R:GETLOAD <vid> <level>` |
| Set a light | `LOAD <vid> <0-100>` | |
| Set a light group | `INVOKE <vid> Load.SetLevel <0-100>` | (LoadGroup implements the Load interface) |
| Blind | `BLIND <vid> OPEN\|CLOSE\|STOP` | |
| Scene | `INVOKE <vid> Task.Start` | |
| Keepalive | `ECHO` every 60 s; 120 s of silence = dead link | |

The classic `LOAD`/`BLIND` commands were chosen for single lights and blinds because they work on every firmware generation. `INVOKE` (also what aiovantage uses) is used where no classic command exists.

### TLS

Controllers ship self-signed certificates, so the app connects with TLS but **doesn't verify the certificate**. This matches aiovantage's default. Traffic is encrypted, but someone already on your LAN could in theory intercept it.

### App architecture

```
app/src/main/java/com/vantagecontrol/app/
├── VantageProtocol.kt   ConfigClient (XML/ACI) + CommandClient (host commands)
├── VantageViewModel.kt  Session lifecycle, reconnect/backoff, device state, credentials
└── MainActivity.kt      Jetpack Compose UI (Material 3): Lights / Blinds / Scenes / Console + Settings
```

- **Kotlin + Jetpack Compose + coroutines**, a single activity, and one `AndroidViewModel`.
- `CommandClient` runs a reader coroutine. Each `R:` reply is matched to the command waiting for it (commands go one at a time behind a mutex, with a 10 s timeout). Unsolicited `S:`/`EL:` lines go to a `SharedFlow` that updates device state.
- Session loop: fetch the config, connect host commands, subscribe, read initial levels, then keepalive. Any failure leads to a reconnect with exponential backoff (2 s to 30 s). A bad login stops retrying and shows the error.
- Slider changes are applied optimistically and then confirmed by `S:LOAD` events.

### Known limitations / not yet tested

- Not yet tested against a live controller. If something doesn't respond, check the Console tab for `R:ERROR` replies.
- `GETBLIND` / `BLIND …` may not work for every blind type (e.g. some Somfy children).
- Not yet supported: thermostats, RGB / color-temperature loads, sensors, keypad buttons, GMem variables. aiovantage covers all of these and is the reference for adding them.

## Building

Requirements: JDK 17 and the Android SDK (platform 35).

```bash
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
```

### Releases & signing

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs on every push to `main`. It builds a signed release APK with version `1.0.<run number>`, then publishes it as GitHub release `v1.0.<run number>`, attached as `VantageControl.apk`. That's why the download link above always points to the newest build.

Signing uses two repo secrets: `KEYSTORE_BASE64` (the base64-encoded `.jks`) and `KEYSTORE_PASSWORD` (key alias `myvantage`). Every release is signed with the same key, so updates install over each other. If the secrets are missing, CI falls back to debug signing and prints a warning.

## Credits

The protocol knowledge comes from [loopj/aiovantage](https://github.com/loopj/aiovantage) and [loopj/home-assistant-vantage](https://github.com/loopj/home-assistant-vantage).
