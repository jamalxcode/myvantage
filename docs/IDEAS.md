# Design ideas: other ways to control the house

Status: **ideas only, nothing here is built yet.** This file collects the options discussed in December 2026 (see [CONVERSATION.md §26](CONVERSATION.md#26-other-ways-to-send-commands-voice-calls-sms-whatsapp-a-companion-phone)) and notes on how each would fit the existing code.

## The problem

RemoteVantage reaches the controller from outside through the router: ports 2010/3010 (or 2001 + the Equinox port 41101) and the controller's credentials. That path doesn't always work: the router can't be changed, the controller has only a few connection slots, and a phone that drops its network strands them (see [README, known limitations](../README.md#known-limitations--not-yet-tested)).

The local path, a phone on the house Wi-Fi talking to the controller, works reliably (MyVantage).

## The key idea: a companion device at home

A spare Android phone or tablet stays at home, plugged in, on the house Wi-Fi, running a **companion** mode of the app. It keeps one local connection to the controller and receives commands from outside through a channel that needs **only outgoing connections** from the house:

```
 your phone ──(Telegram / Tailscale / MQTT / SMS / …)──▶ companion at home ──(LAN, 3001)──▶ controller
```

- No router changes, no open ports, no controller credentials leave the house.
- One long-lived controller connection instead of one per phone, so no stranded slots.
- The companion can report problems (lost the controller, internet back) by message.

## Ten ways to send commands to the companion

Ranked by how well they fit.

| # | Channel | How it works | Good | Watch out |
|---|---|---|---|---|
| 1 | **Telegram bot** | Message a private bot; the companion long-polls the Bot API and replies | Official API, free, reliable, outgoing only; only your Telegram user IDs accepted | Needs Telegram |
| 2 | **Tailscale + relay** | Both phones on a private Tailscale network; RemoteVantage connects to the companion instead of the router | Keeps the full app with live status; no router changes | Tailscale app on both phones; the companion must relay the host protocol |
| 3 | **MQTT (e.g. HiveMQ Cloud free tier)** | Your phone publishes commands to a hosted broker; the companion is subscribed and publishes status back | Instant, two-way, could power a built-in "remote via companion" mode | Third-party broker; use TLS + per-device credentials |
| 4 | **SMS** | Companion has its own SIM; text "kitchen lights off", get "Done" | Works without mobile data on your side; simple | Cost per text; sender numbers can be faked, so allow-list + PIN |
| 5 | **WhatsApp** | Companion reads WhatsApp notifications (NotificationListenerService) and answers with the notification's Reply action | Free, familiar, hard to fake | Fragile across WhatsApp updates; sees contact names, not numbers; only while notifications arrive |
| 6 | **Remote screen (AnyDesk / TeamViewer)** | Remotely operate MyVantage on the home tablet | **No code, works today** as a fallback | Clunky; that service's account becomes the key to the house |
| 7 | **Home Assistant** (Raspberry Pi) | Existing home-assistant-vantage integration; remote via Nabu Casa or Tailscale | Voice assistants, automations, mature | A separate system to run |
| 8 | **Cloudflare Tunnel** | A small web page served from home, reachable at a private address behind Cloudflare Access | Any browser, no app | Needs a device that runs `cloudflared` (Pi/PC, or Termux) |
| 9 | **Email** | Companion polls a mailbox (IMAP) for commands with a PIN | Very reliable, any device | Slow (up to a minute) |
| 10 | **Shared queue (Firebase / Google Sheet)** | Add a row "living room off"; companion executes and marks it done | Also good for schedules | Polling delay; Google account setup |

**Recommendation:** companion phone with **Tailscale (#2)** to keep the full RemoteVantage app, plus **Telegram (#1)** as a backup for quick commands. Use #6 today as a no-code stopgap.

## Other ideas discussed

### Voice in the app
A mic button: Android speech recognition turns speech into text, and the same command parser (below) or an AI model maps it to devices. Easiest of all voice options; no extra hardware.

### Answering phone calls
**Not feasible on a normal phone.** An app can answer a call (`ANSWER_PHONE_CALLS`), but since Android 10 only system/privileged apps can capture call audio, so it would hear nothing. Working alternative: a telephony provider (e.g. Twilio) with an AI voice agent that forwards commands to the companion (via #1/#3). Costs per month and per call; needs a spoken PIN or caller allow-list.

### Voice assistants
"Hey Google / Alexa" is best done through Home Assistant (#7).

## Implementation notes

### Reuse what exists
- `HostLink` (`VantageProtocol.kt`) is already the abstraction for "something that sends host commands and streams events"; `CommandClient` and `EquinoxLink` implement it. The companion connects with these unchanged.
- The device list comes from the config service and is cached (`Device`: vid, name, area, kind LIGHT/BLIND/SCENE/CLIMATE). The command parser matches against this cache.
- The commands already exist as ViewModel actions: `setLoad`, `blind`, `runScene`, `setClimateMode`, `setFan`, `setSetPoint`, all built on `sendReliably` (idempotent resend; `Task.Start` never resent).

### Refactor needed first
The session loop (connect, keepalive, backoff, watchdog, network callbacks, `sendReliably`) lives in `VantageViewModel`, which dies with the screen. A companion must run without a screen, so:
1. Extract it into a `ControllerSession` class (scope, settings, `StateFlow` of devices and state, the action methods).
2. `VantageViewModel` becomes a thin wrapper over it; behaviour unchanged, existing tests keep passing.
3. A **foreground service** (`type="connectedDevice"` or `specialUse`, permanent notification) owns a `ControllerSession` in companion mode; start on boot (`RECEIVE_BOOT_COMPLETED`); ask the user to exempt it from battery optimisation; hold a Wi-Fi lock.

### Third flavor or a mode?
A **mode** in MyVantage ("Companion: accept remote commands") avoids a third APK; channels are toggled individually in Settings. Secrets (bot token, PIN, broker credentials) go in the existing encrypted `SettingsStore`.

### Command parser (shared by every text channel)
- Grammar: `[PIN] <target> <action> [value]`, e.g. `1234 kitchen off`, `living room 40%`, `bedroom 22`, `scene movie`, `blinds up`, `status`, `help`.
- Target matching: normalise case and accents, match area and device names from the cache, prefer exact, then prefix, then fuzzy; area name alone means every light (or blind) in that area. Ambiguity → reply with the candidates, don't guess.
- Values: `on/off`, `%`, `up/down/stop`, °C for thermostats (`heat 22`, `cool 24`, `mode off`).
- Optional AI layer: send the text plus the device list to a model that returns structured commands (JSON) through the same executor; the parser remains the offline fallback. Never let the model emit raw host commands.
- Reply with what was actually done, read back from status events where possible ("Kitchen: off").

### Channel notes
- **Telegram:** `getUpdates` long polling (no webhook, so no inbound port); accept only configured numeric user IDs; reply with `sendMessage`. Handle network loss with the same backoff as the controller session.
- **Tailscale relay:** the companion listens on its Tailscale address only, speaks the host-command protocol (or a small JSON one) with its own token, and forwards through its `ControllerSession`. RemoteVantage gains a route "via companion". Fan-out of status events to several phones from one controller connection.
- **MQTT:** topics `vantage/<home>/cmd` and `vantage/<home>/state`; QoS 1; retained state; TLS; last-will message so the phone sees "companion offline".
- **SMS:** `RECEIVE_SMS` broadcast + `SmsManager`; sideloaded APK, so Play's SMS-permission policy doesn't apply. Allow-list numbers, require the PIN, rate-limit replies.
- **WhatsApp:** `NotificationListenerService`, filter `com.whatsapp`, read `EXTRA_TEXT`, reply through the notification's `RemoteInput` action. Allow-list contact names; PIN required.
- **Email:** IMAP IDLE or 60 s polling; PIN in subject.

### Security rules for every channel
- Allow-list of senders **and** a PIN; failed-PIN lockout and rate limit.
- Log every remote command (time, channel, sender, result) in the Console tab.
- Never accept raw host commands from a remote channel; only the parser's vocabulary.
- Nothing personal (addresses, PINs, tokens) in the repo; the repo is public.

### Testing
- Parser: plain unit tests against a sample device list.
- Session/service: the existing fake controller (`tools/fake_vantage.py`) plus the emulator, with the channel replaced by a local test sender.
- Each channel: a fake endpoint (local HTTP server for Telegram, a local Mosquitto for MQTT, `adb emu sms send` for SMS).

### Suggested order
1. `ControllerSession` refactor (no visible change).
2. Companion foreground service + command parser + Console log.
3. Telegram channel.
4. Tailscale relay route in RemoteVantage.
5. Others on demand (SMS, MQTT, voice button, WhatsApp).
