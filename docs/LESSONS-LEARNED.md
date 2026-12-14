# Lessons learned

## Protocol

1. **Copy the reference implementation exactly. Don't guess.** Almost every protocol bug came from an assumption that wasn't checked against aiovantage's code or tests:
   - We assumed `R:ERROR` echoes the failed command. It doesn't: it's `R:ERROR:<code> <description>`, and it always answers the command in flight.
   - We assumed every `INVOKE` is answered with `R:INVOKE`. Older firmware answers some with legacy verbs (`Load.SetLevel` → `R:LOAD`), so a correct command looked like it had failed.
   - We sent XML fields in a different order than aiovantage. That may be harmless, but nothing proved it, so we matched the order.

   Rule: for every command and reply, find the line in aiovantage that sends or parses it, plus its test, and cite it in a comment.

2. **Match replies by verb *and* object id, and drop late replies.** Otherwise a reply that arrives after a timeout is taken as the answer to the next command.

3. **Don't rely on one keepalive command.** If the firmware ignores `ECHO`, a quiet house looks like a dead link. Fall back to a command every firmware answers (`VERSION`).

4. **Some state has no status event.** For example, thermostat heating/cooling activity, and on 3.x firmware some temperatures that only arrive via child `Temperature` objects. Subscribe to what exists, and poll the rest at a modest rate.

5. **Old controllers mean old TLS and self-signed certificates.** Enable every TLS version the phone supports. Once TLS has worked for a host, never silently fall back to plain text: that would be a downgrade.

## Robustness

6. **Blocking socket reads ignore coroutine cancellation.** Close the socket to unblock them. Store the socket *before* the connect call returns, so a cancel at that moment can't leak it.
7. **"Closed" must mean closed.** Keep an internal `reset()` (drop and reconnect later) separate from `close()` (never reconnect).
8. **Fail per category, not all at once.** One failing object type shouldn't lose the rest: fall back to the cached list for that category.
9. **Use optimistic UI with careful rollback.** Undo only if the value is still the optimistic one, so a real status update that arrived in between isn't overwritten.
10. **Keep the password out of saved UI state.** Android's saved-state bundles aren't encrypted.

## Testing

11. **A fake controller pays for itself many times over.**
    - [`tools/fake_vantage.py`](../tools/fake_vantage.py) let us test the whole app in an emulator: login failures, paging, dropped links, reconnects, TLS, missing `ECHO` and thermostats.
    - Add each new device type to it *before* writing the app code, with replies modelled on aiovantage's comments.
12. **Unit-test the protocol over real sockets.** The JVM tests use a scripted server, which catches framing, timeout and ordering bugs that mocks would hide.
13. **Have a reviewer read the code without seeing your conclusions.** The independent review found real bugs that two passes by the author had missed.
14. **A simulator is not the device.** Lights, shutters and curtains were confirmed only when the owner tried the real controller, and that test immediately showed the next gap (HVAC). Ship early, and ask for a Console-tab screenshot whenever something misbehaves.

## Process and tooling

15. **Plan CI around flaky infrastructure.**
    - The `android-actions/setup-android` step broke on an obsolete SDK package, so we use the runner's preinstalled SDK instead.
    - Maven Central sometimes rate-limits (HTTP 429), so re-run before debugging.
    - Bump GitHub Actions versions when deprecation warnings appear.
16. **Make releases idempotent and safe.**
    - Release only from `main`.
    - Fail if the signing secrets are missing; never publish a debug-signed APK as "latest".
    - Let a re-run re-upload its assets.
17. **Never put personal details in commands or URLs.** Commit with git's configured identity instead of passing an email on the command line.
18. **UI automation:** on-screen keyboards hide buttons. Press Back to close the keyboard first, then tap by coordinates when the accessibility dump can't see an element.

## Next time / ideas

- Confirm the thermostat on the real CC-STAT. If any value stays "—", the Console tab shows which `Thermostat.Get…` call returned `R:ERROR`.
- Possible features:
  - Fan speeds on HVAC gateway zones (aiovantage's `FanInterface`)
  - Keypad button events
  - Ramp / fade times
  - RGB and color-temperature loads
  - Sensors
  - Home-screen widgets or quick-settings tiles
