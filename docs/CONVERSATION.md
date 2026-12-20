# How MyVantage was built

This app was built in one conversation between the owner and Claude (Claude Code). This file records what was asked, what was decided and why, and what each release changed. For the protocol details, see the [README](../README.md). For mistakes and what we learned from them, see [LESSONS-LEARNED.md](LESSONS-LEARNED.md).

## 1. The ask

> Control my Vantage system from my own Android app. If anything isn't known, research it; if there's a decision to make, use best practice. I expect an APK at the end.

**Starting facts**
- The home has a Vantage InFusion controller on firmware **3.6.0.7**. Vantage's own apps need 4.x.
- The references given were [aiovantage](https://github.com/loopj/aiovantage), [home-assistant-vantage](https://github.com/loopj/home-assistant-vantage), and a note that 3.x works with the Home Assistant integration over the local network.

**Decisions**
- **Native Kotlin and Jetpack Compose, talking straight to the controller.** No Home Assistant, server or cloud in between. aiovantage is the protocol reference: its object types, commands, reply formats and error codes were re-implemented rather than guessed.
- **Two controller services**, as aiovantage uses them:
  - the XML "ACI" config service, to list areas, loads, blinds and tasks;
  - the line-based host-command service, for control and live status.
- **Single lights** use `LOAD` / `GETLOAD`, which every firmware supports. **Groups, blinds and scenes** use `INVOKE`.
- **TLS on Auto** (try 2010/3010, then fall back to 2001/3001). Certificates aren't checked, because controllers use self-signed ones; aiovantage does the same.
- **Credentials** go in EncryptedSharedPreferences and are excluded from backups.
- **Sessions run only while the app is visible**, which saves battery and avoids stale sockets.
- **targetSdk 35.** Android 17's local-network permission only applies from targetSdk 37.

The tools weren't installed on the Mac, so the JDK, Android SDK and an emulator were set up from scratch. A Python **fake controller** was written so the app could be tested end to end without the real hardware.

## 2. "Review it for any bugs or issues"

A first review pass found and fixed protocol and lifecycle bugs before anything was published.

## 3. "Save it to the repo with a README… download link for the latest APK"

**What was set up**
- The repo [jamalxcode/myvantage](https://github.com/jamalxcode/myvantage).
- A GitHub Actions workflow. On every push to `main` it runs the tests, builds a **signed** release APK and publishes release `v1.0.<run>`.
- The README link `releases/latest/download/VantageControl.apk`, which therefore always points at the newest build.

**Signing**
- A release keystore was created locally and stored as repo secrets.
- Every build uses the same key, so updates install over each other.
- CI refuses to publish an unsigned release.

## 4. "Make it robust and fault tolerant" (v1.0.5)

- Automatic reconnect with backoff (1–30 s), woken early when the network comes back.
- Bad credentials stop the retrying and show a clear message.
- Keepalive: `ECHO` every 60 s, and 120 s of silence counts as a dead link.
- The device list is cached, so the app opens instantly and still works for browsing offline.
- Each config category is fetched separately, so one failure doesn't lose everything else.
- Optimistic UI with rollback when a command fails.
- Readable messages for controller error codes and socket errors.

**Mid-step input:** a Gemini conversation the owner shared. From it we took:
- the non-admin user permissions (Read State, Write State, Read Config);
- **mDNS "Find controllers"**;
- the advice to give the controller a fixed IP.

## 5. "Review for missed bugs and issues" (v1.0.6)

An independent reviewer read the code without seeing our conclusions. Its findings were checked and fixed:
- **Replies:** legacy replies to `INVOKE` (`R:LOAD` for `Load.SetLevel`); blinds moved to `INVOKE Blind.*`.
- **Crashes and lost messages:** a discovery crash on interrupt; snackbar messages that were dropped.
- **Security:**
  - TLS is pinned once it has worked, so an outage can't downgrade the connection to plain text;
  - the password no longer goes into the saved UI state;
  - IPv6 `[addr]:port` addresses are parsed.
- **CI:** releases only from `main`; reruns re-upload the release instead of failing.

## 6. "Review the code again: is it working? Is it functional?" (v1.0.7)

A fresh full read found:
- **Config request order:** the config request's XML fields were in a different order from aiovantage's.
- **ECHO keepalive:** firmware that doesn't answer `ECHO` would cause a reconnect every 2 minutes. The app now switches to `VERSION`.
- **TLS 1.0/1.1:** turned on for older firmware.
- **Socket leak:** a socket could leak when a session was cancelled mid-connect.
- **Closed config client:** a closed config client could reconnect.

The fake controller gained TLS (self-signed) and "no ECHO" modes to test these.

## 7. First real-world test: "HVAC not detected. Everything else works: lights, shutters, curtains"

This was the first confirmation on the real controller (3.6.0.7): **lights, shutters and curtains all work.**

The thermostat is a Vantage **CC-STAT**, identified from the owner's photos. Thermostats weren't supported yet; that was listed as a known limitation. Support was added following aiovantage and the Home Assistant climate entity:

- **Discovery:** the app fetches `Thermostat` and the HVAC-gateway zone types, plus each thermostat's child `Temperature` objects. The parent position says which reading a child is: 1 = indoor, 3 = cool set point, 4 = heat set point.
- **Live updates:**
  - `STATUS THERMOP` / `THERMFAN` / `TEMP` give live changes;
  - `INVOKE <vid> Thermostat.Get…` reads every value on connect, after each change, and every 30 s.
  - The heating/cooling activity has no status event, which is why the app polls.
- **Controls:** mode (Off / Cool / Heat / Auto), heat and cool set points in 0.5 °C steps, and fan (Auto / On).
  - Rapid taps on − / + are merged into one command.
  - A refused change is rolled back.
- **New Climate tab.** Tested against the fake controller, set up to match the owner's thermostat: 23 °C inside, heat 5°, cool 25°. Not yet confirmed on the real unit.

The owner then asked for the repo, README, this conversation log and the lessons learned to be updated (v1.0.8).

## 8. "Review it, especially the HVAC part" (v1.0.9)

A focused review of the thermostat code found:
- **Replies matched to the wrong method.** A late reply to a timed-out `INVOKE` could be taken as the answer to a *different method on the same object*. Thermostat reads send six `INVOKE`s in a row to one object, so a slow heat-set-point reply could show up as the cool set point. Replies are now also matched by method name. A unit test reproduces the bug and fails without the fix.
- **Values blanked on reconnect.** Every reconnect blanked the thermostat values until the next read.
- **Silent thermostat could block commands.** An unresponsive thermostat could hold up the command channel for up to 18 s per poll, delaying taps on lights. Reading now stops at the first timeout.
- **Change read back too soon.** After a change, the thermostat was read back immediately and could show the old value for 30 s. The app now waits 1.5 s.
- **Unnecessary "partial configuration" warning.** A failure to list the thermostat's child sensors showed "couldn't read the full configuration". It's optional, so the warning is gone.
- **No fallback for older firmware.** If the controller doesn't support the newer `INVOKE Thermostat.*` interface, the app now falls back to the classic `GETTHERMTEMP` / `THERMOP` / `THERMTEMP` / `THERMFAN` commands, found in aiovantage's history. This mirrors how lights use the classic `LOAD` command.
- **Small fixes:**
  - temperatures in fixed-point form ("23000") are accepted, and impossible values rejected;
  - heating-only thermostats hide the cool row;
  - the label reads "Room temperature" when heating/cooling activity is unknown.

Tested in the emulator in both modes: the newer interface, and a controller that refuses it and only answers classic commands.

## 9. "Review overall for anything overlooked" (v1.0.10)

An independent reviewer compared the whole app with aiovantage. Each finding was checked before fixing:
- **Multi-controller systems.** Only the connected controller's objects were listed. aiovantage asks every controller: it gets the peer list from `GetSysInfo` and adds the `<?Master n?>` prefix to each request. The app now does the same and drops duplicates.
- **A late `R:ERROR` answered the next command.** After a timeout, the error that arrives late (which doesn't say what it's for) was taken as the answer to the next command. This could, for example, switch a thermostat to the classic commands for no reason. Timed-out commands are now tracked, and late errors are attributed to them.
- **A thermostat poll could undo a tap.** A poll that started before the user's change could briefly put the old value back. Polls now discard their results if a change was made meanwhile.
- **A set-point tap could be lost.** A tap was dropped if the user left the screen within 0.7 s. It's now sent when the card goes away.
- **A missing password could look like an outage.** A controller that hangs up instead of answering is now reported as "requires a username and password", rather than retried forever.
- **Relay detection** now uses aiovantage's exact list (plus motors).
- **Faster start.** Settings and the device cache load off the main thread, and the app logs in for commands first, so controls work as soon as it's connected; the device list refreshes in the background.
- **Network changes.** Switching networks (e.g. Wi-Fi to mobile data) reconnects at once. Only the network the app is on is watched.
- **Docs:** the README now says correctly that CI refuses to publish an unsigned release.

**Other things found by looking beyond the code:**
- The app used Android's built-in compass icon. It now has its own adaptive launcher icon, a house with a light bulb, which also appears on the Android 12+ splash screen.
- It was renamed to "MyVantage", because "Vantage Control" was cut off in the launcher.
- The launch window no longer flashes dark in light mode.

The owner asked for a personal photo as the app icon and agreed to it being published. But a photo pasted into the chat can't be turned into a file, so it never became one, and the owner decided to keep the house icon.

## 10. "Update the repo with the design conversation and specs"

[SPEC.md](SPEC.md) was written as the single reference for how the app behaves. It covers:
- the scope;
- both controller protocols, message by message, with matching rules, timeouts and error codes;
- the connection lifecycle;
- caching and optimistic updates;
- the UI;
- data and security;
- tests;
- the release process.

Every value in it was taken from the code, then checked against it. That check caught three wrong error-code descriptions in the first draft. The README links to it alongside this log and the lessons learned.

## 11. "Update and refresh the README, specs, conversation and design docs"

All the docs were re-read against the current code and each other:
- **README:** added a Status table (latest code, what's confirmed on the real controller, test count). Brought the design section up to date: the Climate tab in the architecture list, the current session order (commands first, config refreshed in the background), optimistic thermostat changes, and three robustness rows (late replies, network switches, the thermostat fallback). The tests section now lists all 37 tests' coverage and the command CI actually runs.
- **SPEC:** notes that releases after v1.0.10 are documentation-only.
- **Lessons learned:** three new lessons (27–29) about keeping docs in step with the code, and about pasted images.

(A screenshot from a different app was sent by mistake during this step and set aside.)

## 12. "I want to connect remotely" (RemoteVantage)

The owner asked for a second app, **remotevantage.apk**, to control the house from outside, using the home's public address.

**Before building**, the options were laid out:
- a VPN (safest; nothing exposed);
- forwarding the controller's ports on the router (only the encrypted ones, 2010 and 3010);
- what the app itself needs.

A check of the address from the internet showed the router didn't yet forward the ports the app needs for control. Port details are not recorded here because this repo is public.

**What the owner chose:** a separate app, a remembered controller certificate, encrypted connections with an unencrypted fallback ("check if it works, otherwise use unencrypted"), the remote address preset (later removed, see below), automatic home/away switching, tuning for mobile data, and automatic publishing.

**What was built:**
- **Two apps from one code base** (product flavors). MyVantage keeps its app id, so it updates as before. RemoteVantage installs alongside, with a green icon.
- **Remembered certificate** in both apps: the first certificate is saved, and a different one is refused, never downgraded to plain text. **Forget certificates** in Settings handles a replaced controller.
- **Home or away:** on Wi-Fi the home address is tried first for 3 s, otherwise the remote address. Network changes re-pick the route.
- **Mobile tuning:** longer timeouts, and keepalives every 30 s.
- **CI** publishes `remotevantage.apk` next to `VantageControl.apk`.

**Testing.** 41 unit tests, including 4 new ones for the certificate check. On the emulator, against the simulated controller: remote on mobile data, at home on Wi-Fi, fallback when the home address doesn't answer, a changed certificate refused, Forget certificates, the unencrypted fallback, and MyVantage unchanged. The simulator was also fixed to answer `GetSysInfo`; without that, every first connection waited 30 s.

**Still needed for real remote use:** the router must forward 2010 and 3010 (or 2001 and 3001 for unencrypted) to the controller.

**Follow-up: the address was taken out of the build.** Because this repo and its releases are public, a preset address would publish the home's internet address to anyone. It is now typed in once in RemoteVantage's Settings and stored encrypted on the phone, like the password.

## 13. "Remove the address from the repo" and "delete both"

The preset remote address was public in three places:
1. the code;
2. release v1.0.14's `remotevantage.apk`;
3. the repo's history.

The owner asked for all three to be removed:
- **Code (v1.0.15).** The remote address field now starts empty. RemoteVantage opens Settings on first launch, and the address is entered once and stored encrypted with the password. The published APK was checked and doesn't contain the address.
- **Release v1.0.14** and its tag were deleted. It was the only build with the address inside.
- **History.** The two RemoteVantage commits were rewritten so the address never appears:
  - each file's final contents stayed exactly the same;
  - the original authors and dates were kept;
  - `main` was force-pushed and the v1.0.15 tag moved onto the rewritten commit;
  - a full backup was taken first;
  - every branch and tag on GitHub was then scanned, and none reach the address;
  - the push built v1.0.16 as normal.

**What can't be undone from here:**
- GitHub keeps an orphaned commit readable by its exact ID until it cleans up, and only GitHub Support can purge it sooner.
- Anything public for a day may already have been copied.

So the real protection stays on the router: forward only the encrypted ports, and use a strong controller password.

**Lesson (also in LESSONS-LEARNED #34):** nothing that identifies a home goes into a public build.

## 14. "Test recent remotevantage.apk for any issues and bugs"

Two checks ran side by side:
- **An independent code review** of the RemoteVantage changes, by a reviewer who hadn't seen the author's reasoning.
- **Emulator tests of the published APK** against the simulated controller:
  - first launch (Settings opens with an empty remote address, and Save does nothing until an address is entered);
  - connecting remotely;
  - every control (lights, group, blind, scene, thermostat mode and set point);
  - restart with saved settings;
  - background and foreground;
  - switching from mobile data to Wi-Fi.

  All passed.

The review found real issues, which were fixed:
1. **Plain-text fallback when TLS was already known** (high/medium). On someone else's Wi-Fi, the home address could answer in plain text. Over the internet, a blocked encrypted port could do the same. Either way, the password would have been sent unencrypted. Now any remembered certificate means TLS-only. Retested: with only unencrypted ports open, no password was sent, and the app reconnected once TLS came back.
2. **A certificate mismatch on the config port** was reported as "couldn't refresh". It now stops the session like the command port does.
3. **A network change during connecting** could leave the app on the wrong route. The session now notices and starts over.
4. **The "Forget certificates" button** could stay hidden after a certificate was first remembered. Fixed.
5. **RemoteVantage could be saved without a remote address.** It's now required.

One limit remains, inherent to trust on first use: the very first connection is trusted. So set the app up at home.

**"Is there such a thing as a logout?"** It isn't needed. The app closes its connection whenever it leaves the screen, and the controller keeps no session. The stored password is protected by the phone's screen lock. If the phone is lost, change the controller password.

## 15. "Review it for bugs and issues" (v1.0.19)

Two independent reviewers read the whole app in parallel, one per area:
- connection, encryption and protocol;
- screens, saved settings, build, release and the docs.

Each finding was checked against the code before fixing. **Privacy check:** no personal data is left in the repo.

**Connection and protocol fixes:**
- **Network change mid-login or mid-configuration:** the whole session now restarts at once, with no 30 s backoff wait.
- **Login errors:** only "login failed" or "login required" count as a wrong password. A controller still booting is retried.
- **Thermostats:**
  - a poll no longer overwrites a newer status from the wall unit;
  - a refused change is rolled back field by field, so a room-temperature update in between no longer blocks the undo.
- **Device list:**
  - a page of only malformed objects no longer cuts the list short;
  - one misbehaving controller no longer loses the others' devices.
- **Certificates:**
  - any remembered certificate (not only port 3010's) means encrypted-only;
  - pointing the app at a different controller forgets the old certificates.
- **TLS error message:** it no longer suggests turning encryption off.
- **Late-reply timing** now uses a clock that can't jump when the phone's time changes.

**Screens, storage, build and docs fixes:**
- **Settings screen:**
  - the password being typed is no longer lost when the phone rotates; it's kept in memory, never written to unencrypted storage;
  - "Forget certificates" asks for confirmation.
- **Login and errors:**
  - a wrong password stops retrying for good, until Retry, Save or Forget. Reopening the app no longer retries it quietly, and the error and its Retry button stay on screen;
  - unreadable saved settings are retried once, then reset together with their key, and the user is told.
- **Controls and lists:**
  - every switch, slider and button is named for screen readers;
  - the console no longer jumps to the bottom while you read older lines, and its keyboard Send respects the offline state;
  - the keyboard no longer leaves a gap;
  - a slider can't get stuck after a disconnect mid-drag;
  - discovery prefers the encrypted service;
  - an empty list says "Not connected" instead of "Nothing here".
- **Release workflow:**
  - the release tag now points at the commit the APKs were built from;
  - the write token is no longer left where build tools could read it.
- **Network config:** cleartext HTTP is now forbidden; the app never needs it.
- **Docs:** they no longer say certificates "aren't verified" (they're remembered on first use).

**Testing:**
- 46 unit tests, 5 of them new. Undoing three of the fixes made exactly three tests fail, so the tests do catch these bugs.
- On the emulator:
  - the password survives two rotations;
  - Forget certificates asks first;
  - switching to Wi-Fi logs in again within 4 s;
  - a wrong password isn't retried on reopening, and Retry works.

That last check found one more bug, now fixed: backgrounding had hidden the Retry button.

**Not changed:**
- Fahrenheit-configured controllers using the classic thermostat commands. This is unconfirmed; the app assumes Celsius, as aiovantage does for `INVOKE`.
- The README screenshot still shows the old title.

## 16. "Update the README and conversation log"

The README was refreshed for v1.0.19:
- **Status table:** it now names the latest release, and notes that remote access still needs the router set up.
- **New Version history table:** the milestones from v1.0.7 to v1.0.19.
- **Features:**
  - added that a wrong password isn't retried;
  - added that thermostat values roll back if a change is refused;
  - added Forget certificates with its confirmation;
  - added screen-reader labels;
  - the Auto encryption line now says it never falls back once TLS is known.
- **Setup:** a tip to set RemoteVantage up at home, so the first trusted certificate is your controller's.
- **Known limitations:** the unconfirmed Fahrenheit case.
- **Screenshot:** the Climate tab screenshot was retaken from the current build, so it shows the MyVantage title.

## 17. "It timed out before the controller was found" (RemoteVantage)

The owner entered the home's internet address in RemoteVantage and got *"Can't reach the controller … on port 3010 or 3001 (SocketTimeoutException)"*.

**Cause:** a check from the internet showed that the router forwards only the controller's unencrypted config port. Neither command port (3010 encrypted, 3001 plain) is forwarded, and control needs one of them. No app change can open a router port, so the real fix is on the router: forward port **3010** (and 2010) to the controller.

**App changes:**
- **When the command ports don't answer,** the app now checks whether a config port does.
  - If one does, it says so: the address is right, and the router needs to forward port 3010 too.
  - If none does, it says to check the address and the router.
- **The reason** reads "timed out" instead of a Java exception name.
- **Three new tests** (49 in all): the shortened timeout text, the "only the config port answers" message, and the "nothing answers" message.

## 18. "Title MyVantage and Remote MyVantage on the interface"

So the owner can always tell which app is open, each now shows its own title inside the app, on the top bar and at the top of Settings:
- MyVantage shows **MyVantage**;
- RemoteVantage shows **Remote MyVantage**.

The home screen labels stay *MyVantage* and *RemoteVantage*, which are short enough not to be cut off under the icon.

## 19. "Check remotevantage.apk for issues, especially connectivity"

**How it was tested:**
- The published v1.0.23 RemoteVantage was checked: it is signed with the release key and labelled correctly.
- It was then run on an emulator on mobile data, against the owner's real internet address. No username was entered, so nothing secret was sent.
- The simulated controller gained a `--silent=` option. It makes a port accept connections but never answer, which is what a router that drops a port looks like to the app.

**Found and fixed:**
1. **The reason for a failure only flashed on screen.** Each attempt over the internet takes about 20 s, but the error showed only during the 1–2 s pause before the next retry, so the screen mostly said "Connecting remotely…". This is what the owner saw. Now the last error stays on screen, with *Retry now*, until a connection works.
2. **The first answer was slow.** Encrypted and unencrypted ports were tried one after the other. They are now tried at the same time. Against the real address the reason now appears after about 19 s.
3. **Router forwarding 3010 but not 2010:** the app logged in, then spent about 100 s on "Reading configuration…" before a bare "Timed out talking to …:2010". It now stops after the first timeout (about 20 s) and says to forward port 2010.
4. **At home on Wi-Fi with only the remote address set:** many routers can't reach their own internet address from inside. The error now says so, and suggests entering the home address too.

**Rechecked on the emulator:**
- the real address;
- a router forwarding only 3010;
- home Wi-Fi with no home address;
- a normal encrypted connection, including a Wi-Fi to mobile data switch (reconnected in 5 s);
- the unencrypted fallback on first setup.

There are 50 automated tests: one is new and one was updated.

**Still to do on the owner's router:** forward 3010 and 2010 to the controller, and remove the 2001 forward.

## 20. "I can't do anything with the router, see what you can do"

v1.0.24 showed the owner: *"The controller answers … on port 2001, but not on its command port 3010 or 3001."* The owner can't change the router.

**Can the app work through port 2001 alone?** Read-only requests were sent to the real controller, with no login and nothing switched:
- Port 2001 lists all the controller's interfaces (Load, Blind, Task, Thermostat, …).
- But every device call on it returns an empty `<return/>`, exactly the same reply as a made-up interface (`<INothing><Foo>`).
- Only the configuration services work there, for example `IConfiguration.GetObject`.

So port 2001 can read the device list but can't switch anything. No app change can get around this.

**What works without the router: Tailscale.**
- An always-on device at home (an old Android phone, an Android TV, an Apple TV or a computer) runs Tailscale as a *subnet router*, and the owner's phone runs Tailscale too.
- RemoteVantage's remote address is then the controller's home IP.
- No ports are forwarded, and the connection is encrypted.

**Changes:**
- The README has a step-by-step guide.
- The "only 2001 answers" error now also says: *"Can't change the router? Use a VPN app such as Tailscale…"*.

**Security note to the owner:** port 2001 answered configuration requests from the internet without a login, so the house's device list is readable by anyone who finds it. It can't be used to control anything. Removing that forward, or turning on authentication in Design Center, closes this.

## 21. "Make this the icon for both"

The owner's photo became the launcher icon of both apps (v1.0.26), cropped so the face stays inside round, squircle and square icon shapes. Both apps now share the icon; the name under it and the in-app title still tell them apart.

## 22. "Review RemoteVantage, especially communication: make it more robust and self-recovering"

Review of the connection code found these weak spots, all fixed in v1.0.27:

| Problem | Fix |
|---|---|
| A dead mobile link (no reset, just silence) was only noticed by the 90 s read timeout; a missed keepalive was ignored | Two unanswered keepalives close the link; the second check comes 5 s after the first miss |
| A tap just as the link dropped failed with "Not connected" | The command waits up to 20 s for the reconnect, then goes out |
| A command with no reply just failed, even when the link was dead | A quick `VERSION` checks the link; if dead, reconnect and resend level/blind/thermostat commands (scenes are never resent) |
| A tap could wait behind several queued status reads (up to 6 s each remotely) | Background reads step aside for user commands |
| With no network at all, attempts kept failing every 30 s with socket errors | "No network connection", wait for the network callback |
| The system DNS lookup has no time limit; only the first address of a name was tried | 10 s limit; IPv4 first, then the other addresses |
| A link that dropped right after connecting reset the backoff to 1 s every time | Reset only after 30 s connected |
| A half-answering device list service cost a timeout per category | Stop after two failures; use the saved list |

**Tested on the emulator** with the fake controller, using RemoteVantage over the "remote" route:
- Controller frozen (connection open, nothing answers): noticed after about 35 s (before: 90–120 s). After unfreezing, reconnected within 2 s.
- Light tapped while frozen: after the controller came back it was reconnected and the command resent; the light ended on, no error shown.
- Wi-Fi and mobile data off: "No network connection…" at once; reconnected 2 s after the network came back.
- 54 unit tests; the new priority test fails when the old queueing is put back.

## 23. "Retest again, I want max robustness"

The fake controller gained fault modes (`--drop-after`, `--latency`, `--junk`, `--max-conns`, `--idle-timeout`) and RemoteVantage was put through each on the emulator:

| Test | Result before fixing | After |
|---|---|---|
| Controller restarted after 10 s down | Connected 2 s after it came back | same |
| Link drops 5 s after every login | Kept backing off, no hammering; but up to 30 s to notice it was healthy again (16 s here) | Retries at most 15 s apart |
| Junk lines (blank, unknown, garbage bytes) mixed into replies, 10 quick toggles | All 10 delivered, final state right, no reconnect, no crash | same |
| 2 s per reply | Stable | same |
| 8 s per reply | Wrongly declared dead after a minute: keepalive replies were queued behind slow reads | Any data received counts as alive: stable for 3 min, 1 login, tap delivered |
| Controller frozen (regression check) | — | Noticed in 35 s, recovered 2 s after |
| 10 fast background/foreground cycles, controller without ECHO, 2-connection limit | No leaks, never over the limit, switched to VERSION | same |
| Network off/on 5 times in 15 s, 2-connection limit | Stranded connections filled the controller's slots: never reconnected, error "Socket closed" | Waits 2 s for the network to settle (fewer stranded connections); error explains the controller may be out of connection slots; reconnects by itself once the controller frees them (30 s with a 45 s idle cleanup) |
| Same, 4-connection limit | — | Reconnected 4 s after the flapping stopped |
| MyVantage smoke test | — | Set up and connected |

Also added: a 2-minute connecting watchdog, a 1 MB limit on a status line, and each status line handled on its own so one odd line can't end the session. 57 unit tests.

**Limit that remains:** a connection from a phone that suddenly lost its network stays open on the controller until the controller notices. If the controller allows few connections, that can block a reconnect for a while; the app explains it and keeps trying.


## 24. "The official app works with no router changes; see how it does it and do the same"

The owner can't change the router, which forwards only 2001 and, as it turned out, the Equinox app's port. Vantage's Equinox setup guide says remote Equinox access needs **port 41101** forwarded to the controller; the Equinox app has no cloud service.

The owner sent the Equinox app (1.6.13). Its native library was disassembled to learn the protocol on 41101 (§2.4 of the spec): text envelopes, a passcode challenge (AES-128 + HMAC-SHA1), a per-device license request, and numeric method ids for Load, Blind, Task and Thermostat.

**Changes (RemoteVantage):**
- `EquinoxLink`: signs in like the Equinox app and translates the app's host commands, so the rest of the app is unchanged (`HostLink` interface shared with `CommandClient`).
- Settings: an **Equinox passcode** field.
- Route: if 3010/3001 don't answer but 41101 does, control goes through it; the device list still comes from 2001/2010. The top bar says *"· Equinox port"*.
- Lights and blinds are re-read every 45 s (no status events on this port).

**Tested** against a simulated Equinox controller: sign-in, wrong passcode, a controller that waits for the phone to announce itself, a silent controller, commands and replies. The real controller hasn't been tried yet; every bus message shows in the Console tab.

**Licensing:** the controller sees the phone as one more Equinox device, which needs its own license. The app requests one the normal way and doesn't reuse another device's identity.

### 24a. First tries

- v1.0.30: *NetworkOnMainThreadException*. The self-announcement after 3 s of silence ran on the session's (main-thread) scope. Fixed in v1.0.31.
- v1.0.31: connected to 41101, but no sign-in within 25 s. No Console log was available, so v1.0.32 follows the Equinox app more closely: interface lookups right after connecting (which the Equinox app sends first), announcing after 1 s, and going ahead without sign-in when the controller answers but never sends a passcode challenge.
- v1.0.32 Console (real controller): `<0:0-0:1.1([…])>` challenge → answered → `<0:0:1.11(0)>` (accepted, as a one-way alert) → `1.5()` getSerialNumber → `1.4(&0,&0,&0)` getInfo; no setId. The link ignored the alert and waited for setId. v1.0.33 handles Client alerts, treats acceptance as signed in, and keeps `&` on out-arguments.

## 25. "Review and look for bugs, issues, unexpected problems, and fix them all"

The screens, settings storage and discovery were read again (no bugs found), and an independent reviewer read the connection code. Nine findings, all checked and fixed in v1.0.36 (merged on top of the Equinox work in §24):

| # | Problem | Fix |
|---|---|---|
| 1 | A connection attempt cancelled while blocked in a socket call (Retry, Save, backgrounding) got a socket error, not a cancellation, so it wrote "Socket closed" over the new session's screen, and could even replace the device list with the previous controller's | Every error handler checks the session is still active first |
| 2 | The 2 s "let the network settle" wait was bypassed: closing the old socket made the session retry after 1 s anyway | A hold-until time that the session loop waits for |
| 3 | Without a username, a hang-up on the device-list port (e.g. no free connection) was reported as "requires a username and password" and stopped retrying | Retried; the command port already decides whether a login is needed |
| 4 | A failed controller in a multi-controller system was asked again for every object type (a 30 s timeout each), so a first load could exceed the watchdog and restart forever | Failed controllers are skipped for the rest of the load; the watchdog ends at login |
| 5 | Every room-temperature report invalidated the 30 s thermostat poll, so heating/cooling status could never update | Only mode, fan and set-point events invalidate it |
| 6 | A reply arriving exactly at the timeout could be both delivered and counted as late, so the next command's error was swallowed | Reader and timeout decide under one lock; harmless commands get one more try |
| 7 | A write blocked on a dead link held the command lock until the 90–120 s read timeout | The socket is closed if a write takes longer than the reply timeout |
| 8 | On someone else's Wi-Fi, a device answering at the home address could have its certificate remembered, so the real controller was later refused | Certificates are remembered only after a successful login |
| 9 | Device-cache JSON was read and written on the UI thread | Moved off it |

**Emulator checks:** TLS setup remembers the certificate after login; a changed certificate is still refused and the original works again after Retry; Reconnect tapped during a stuck login shows no stale error and connects 2 s after the controller answers; network flapping with a 2-connection limit still strands connections (the test network stays up a little over 2 s each time), and recovery then depends on the controller freeing them, as tested in §23. 59 unit tests (71 after the merge, with a readable "unknown host" reason added).

**Merge:** while this review ran, another session pushed the Equinox work (§24, v1.0.30–v1.0.35). The fixes were rebased on top of it, keeping both: the Equinox route and the new pins/settle logic now share one connect path. The merged build was checked on the emulator: it connects, a tap is delivered, a dead link is noticed in about 30 s and recovery takes 2 s.

**Released as v1.0.36** (both APKs). Install the newest release.

**Remaining limit:** connections stranded by a phone that lost its network stay open on the controller until it times them out. With a harsh on/off network and a 2-connection limit they can block a reconnect for a while; the app explains this and reconnects by itself once they're freed. The real controller's limit is unknown.

## 26. Other ways to send commands: voice, calls, SMS, WhatsApp, a companion phone

The owner asked a series of "is it possible" questions (no code), because reaching the house from outside with the controller's credentials doesn't always work:

- **"Can the app answer the phone and use AI to hear my voice and do the settings?"** Not on a normal phone: an app can pick up a call but, since Android 10, can't hear the call audio. Alternatives: a mic button in the app (speech recognition plus AI mapping to devices), a phone number run by a telephony service with an AI voice agent forwarding to a device at home, or "Hey Google" through Home Assistant.
- **"Can the app answer SMS and do the commands?"** Yes: a spare phone with its own SIM at home receives texts, acts and replies. Allow-list of numbers plus a PIN, because sender numbers can be faked.
- **"Can it read WhatsApp and do the commands?"** Yes, indirectly: read WhatsApp's notifications and reply through their Reply button. Free and hard to fake, but fragile across WhatsApp updates. The official WhatsApp Business service works too but needs a server; unofficial WhatsApp Web tools risk a ban.
- **"Can a companion app on an Android at home take my commands? Give me 10 suggestions."** Yes. The companion stays on the house Wi-Fi with one local connection to the controller and receives commands through channels that need only outgoing connections: no router changes, no credentials from outside, no stranded connection slots. Ten channels were ranked; the recommendation is **Tailscale** (keeps the full RemoteVantage app) plus a **Telegram bot** as backup, with remote screen control of a home tablet as a no-code stopgap.

Everything, including implementation notes (extracting the session from the ViewModel into a service, a shared command parser, per-channel notes, security rules, test plan and build order), is in [IDEAS.md](IDEAS.md). Nothing is built yet.

### 26a. A failed build while publishing the ideas

The documentation-only push failed CI: two tests depended on timing and failed on a busy machine (reproduced locally by running both flavors' tests at once).

- `EquinoxLinkTest.realControllerSequence` gave the link a fixed 200 ms to ask for its license; it now waits up to 3 s.
- `controllerHangingUpAtOnceIsExplained` sometimes saw "connection reset" instead of a clean close: the app's first command crossed the controller's close. A real controller can do the same, so this was an app gap, not only a test one: a reset before the controller has sent anything is now explained as a hang-up (possibly no free connection slots), like a clean close. New test `controllerResettingAtOnceIsExplained` forces a reset; it fails on the old code and passes now.

72 tests; six back-to-back runs of both flavors passed. Released as v1.0.39.
