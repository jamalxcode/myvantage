# Lessons learned

## Protocol

1. **Copy the reference implementation exactly. Don't guess.** Almost every protocol bug came from an assumption that wasn't checked against aiovantage's code or tests:
   - We assumed `R:ERROR` echoes the failed command. It doesn't: it's `R:ERROR:<code> <description>`, and it always answers the command in flight.
   - We assumed every `INVOKE` is answered with `R:INVOKE`. Older firmware answers some with legacy verbs (`Load.SetLevel` → `R:LOAD`), so a correct command looked like it had failed.
   - We sent XML fields in a different order than aiovantage. That may be harmless, but nothing proved it, so we matched the order.

   Rule: for every command and reply, find the line in aiovantage that sends or parses it, plus its test, and cite it in a comment.

2. **Match replies by verb, object id *and* method, and drop late replies.** Otherwise a reply that arrives after a timeout is taken as the answer to the next command. Matching by object id alone wasn't enough: thermostat reads send several `INVOKE`s to the same object, so the method name has to match too.

3. **Don't rely on one keepalive command.** If the firmware ignores `ECHO`, a quiet house looks like a dead link. Fall back to a command every firmware answers (`VERSION`).

4. **Some state has no status event.** For example, thermostat heating/cooling activity, and on 3.x firmware some temperatures that only arrive via child `Temperature` objects. Subscribe to what exists, and poll the rest at a modest rate.

5. **Old controllers mean old TLS and self-signed certificates.** Enable every TLS version the phone supports. Once TLS has worked for a host, never silently fall back to plain text: that would be a downgrade.

6. **When a newer interface may be missing, keep the classic command as a fallback.** Search the reference's *git history*, not just its current code. aiovantage's deleted host-command notes listed `GETTHERMTEMP` / `THERMOP` / `THERMTEMP` / `THERMFAN`, which current code no longer mentions. Remember per object and method which form works, so the fallback costs nothing after the first try.

## Robustness

7. **Blocking socket reads ignore coroutine cancellation.** Close the socket to unblock them. Store the socket *before* the connect call returns, so a cancel at that moment can't leak it.
8. **"Closed" must mean closed.** Keep an internal `reset()` (drop and reconnect later) separate from `close()` (never reconnect).
9. **Fail per category, not all at once.** One failing object type shouldn't lose the rest: fall back to the cached list for that category.
10. **Use optimistic UI with careful rollback.** Undo only if the value is still the optimistic one, so a real status update that arrived in between isn't overwritten.
11. **Keep the password out of saved UI state.** Android's saved-state bundles aren't encrypted.

12. **Polls must not starve the user.** Commands share one connection, so a background read that waits for timeouts delays every tap. Stop a poll at its first timeout.
13. **Don't read a change back instantly.** Give the device a moment, or the old value briefly reappears.
14. **Keep all known state across reconnects,** not just some of it. Thermostat values were dropped while light levels were kept.

15. **Look beyond the code.** The app icon, the app name in the launcher and the launch screen were all overlooked until a review deliberately looked at what a user sees *before* the first screen.
16. **Check whether the reference handles larger systems.** aiovantage queries every controller in a multi-controller system; we only asked the one we were connected to.
17. **A slow test is a clue.** One unit test took 30 s because its fake server never answered a new request; the fake needed fixing, not the timeout.

## Testing

18. **Prove a test catches the bug.** Remove the fix and watch the test fail before trusting it.

19. **A fake controller pays for itself many times over.**
    - [`tools/fake_vantage.py`](../tools/fake_vantage.py) let us test the whole app in an emulator: login failures, paging, dropped links, reconnects, TLS, missing `ECHO` and thermostats.
    - Add each new device type to it *before* writing the app code, with replies modelled on aiovantage's comments.
20. **Unit-test the protocol over real sockets.** The JVM tests use a scripted server, which catches framing, timeout and ordering bugs that mocks would hide.
21. **Have a reviewer read the code without seeing your conclusions.** The independent review found real bugs that two passes by the author had missed.
22. **A simulator is not the device.** Lights, shutters and curtains were confirmed only when the owner tried the real controller, and that test immediately showed the next gap (HVAC). Ship early, and ask for a Console-tab screenshot whenever something misbehaves.

## Process and tooling

23. **Plan CI around flaky infrastructure.**
    - The `android-actions/setup-android` step broke on an obsolete SDK package, so we use the runner's preinstalled SDK instead.
    - Maven Central sometimes rate-limits (HTTP 429), so re-run before debugging.
    - Bump GitHub Actions versions when deprecation warnings appear.
24. **Make releases idempotent and safe.**
    - Release only from `main`.
    - Fail if the signing secrets are missing; never publish a debug-signed APK as "latest".
    - Let a re-run re-upload its assets.
25. **Never put personal details in commands or URLs.** Commit with git's configured identity instead of passing an email on the command line.
26. **UI automation:** on-screen keyboards hide buttons. Press Back to close the keyboard first, then tap by coordinates when the accessibility dump can't see an element.
27. **Write the spec from the code, then check it against the code.** Writing from memory produced three wrong error-code descriptions; a second pass against the source caught them.
28. **Refresh every doc when one changes.** Adding the spec showed the README had drifted: its architecture list, session order and test command still described older versions.
29. **A pasted image is not a file.** Images pasted into the chat can't be saved into the repo. Anything that must ship (an icon, a screenshot) has to be given as a file on disk.
30. **Make the simulator answer everything the real device answers.** The fake controller ignored `GetSysInfo`, so every first connection waited 30 s for a timeout. It looked like an app bug until the log showed the unanswered request.
31. **Build a variant as a product flavor, not a copy.** RemoteVantage is the same code with a flag, so every fix lands in both apps. MyVantage keeps its original app id, so it still updates in place.
32. **Trust on first use needs an escape hatch.** Remembering the controller's certificate stops impersonation, but a replaced controller would lock the app out forever without a "Forget certificates" button.
33. **Remote access is a router problem first.** Forwarding only some ports gives an app that can list devices but not control them, while still exposing the system. Forward the encrypted pair (2010 and 3010) or use a VPN.
34. **Nothing personal in a public build.** A preset home address ends up in the public repo and in every downloadable APK. Settings that identify a home (addresses, names, credentials) belong in the app's encrypted settings, entered once.
35. **A "fall back to plain" rule needs to know what it already knows.** Remembering TLS per address let a new address (remote, or a stranger's Wi-Fi) fall back to plain text even though the controller's certificate proved it speaks TLS. Any remembered certificate now means TLS-only.
36. **Network changes can happen mid-connect.** Closing the live socket isn't enough when there isn't one yet; a generation counter lets the session notice and start over.
37. **Split a review by area and give each reviewer the whole picture.** Two parallel reviewers (connection logic; UI, storage, build and docs) found 20+ real issues the earlier, diff-only reviews missed: a password lost on rotation, a release tag that could point at the wrong commit, a login error code treated as a wrong password.
38. **Prove a regression test catches its bug.** Temporarily undoing three fixes made exactly three new tests fail, which shows they test the right thing.
39. **"Stop retrying" must survive the app lifecycle.** Going to the background reset the error to "Paused", hiding the Retry button, and reopening the app quietly retried a bad password. A blocked flag, cleared only by the user, fixes both.
40. **An error should say what to do, not which exception fired.** "SocketTimeoutException" told the owner nothing. Checking whether the config port answers turns it into "the address is right; forward port 3010 on your router".
41. **Watch the screen over time, not once.** The error was correct but lived only in the 1–2 s backoff pause; a single check after the failure looked fine. Sampling every few seconds showed users mostly saw "Connecting…".
42. **Test against the real network when it's safe.** Connecting to the owner's real address (no username, so nothing secret sent) reproduced the report exactly; a simulator that answers "refused" instead of silently dropping hides timeouts. The simulator now has `--silent=` ports for this.
43. **A keepalive that isn't answered must count.** It was sent, its timeout swallowed, and the link kept for another minute and a half. A silent mobile network is the common case, not the rare one.
44. **Retry by what the command does, not by the error.** Resending a level is harmless; resending "start scene" may run it twice. Knowing whether a command was *sent* (NotSent vs NoReply) is what makes a safe retry possible.
45. **A fair lock isn't a priority queue.** Polls already waiting on the lock still go before a later tap. Background work has to stay out of the queue, not just yield at the door; the test proved the first version didn't help.
46. **The system DNS lookup has no timeout.** Anything that resolves a name in the connect path needs its own limit.
47. **"No reply in time" isn't "dead".** On a slow link replies queue behind each other; judging liveness by one reply killed a healthy connection. Any byte received is proof of life.
48. **Every connection a phone abandons is still open on the server.** A flapping network strands one per blip; with a connection limit that locks the app out. Debounce reconnects, and explain the lockout rather than show "Socket closed".
49. **A fault-injecting simulator finds what reading code doesn't.** The 8 s-latency and network-flapping bugs only showed up under injected faults.
50. **Cancelling a coroutine blocked in socket IO doesn't throw CancellationException.** Closing the socket turns into an ordinary IOException, which the error handlers then treat as a real failure of the current session. Check `ensureActive()` before acting on any error.
51. **A second reader finds what the author can't.** An independent review of code I had just hardened still found nine real bugs, several in the code added for robustness itself.

50. **When the vendor's app works and yours doesn't, find out which door it uses.** The "router can't be changed" dead end was really "the router forwards a different port": the vendor's install guide named it (41101), and the vendor's own app showed how to talk through it.
51. **A Qt app carries its protocol in plain sight.** Exported C++ symbols, moc class info (`IID_1 = Client`, `MID_1 = challenge(...)`) and `MethodID` enums gave interface and method numbers directly; only framing and the passcode handshake needed reading the machine code.
52. **Translate, don't fork.** Making the new link accept the same host commands as the old one kept every screen, retry and optimistic update working unchanged.
53. **Tests on Dispatchers.IO hide main-thread network calls.** The session's scope runs on the main thread on a phone; a `scope.launch` that wrote to the socket crashed with NetworkOnMainThreadException on the first real try. Every coroutine that touches a socket names `Dispatchers.IO`.

## Next time / ideas

- Confirm RemoteVantage from outside the house through the Equinox port (41101): sign-in, license, control, and which reply field carries getter values.
- Confirm the thermostat on the real CC-STAT. If any value stays "—", the Console tab shows which `Thermostat.Get…` call returned `R:ERROR`.
- Possible features:
  - Fan speeds on HVAC gateway zones (aiovantage's `FanInterface`)
  - Keypad button events
  - Ramp / fade times
  - RGB and color-temperature loads
  - Sensors
  - Home-screen widgets or quick-settings tiles
