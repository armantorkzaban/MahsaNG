# Nearby: Wi-Fi Direct sharing and a signed-config Bluetooth relay

Module `:mesh` plus a small integration in the app (`com.v2ray.ang.nearby`). Three features, each
off until the user turns it on:

1. **Share my connection (Wi-Fi Direct).** The phone creates a Wi-Fi Direct group and the core
   gets two extra inbounds (SOCKS 10848 with UDP, HTTP 10849) that listen **only on the group
   owner's address**. Phones nearby join and route through it. The group's WPA2 password is the
   gate, and Android asks the sharing user to accept each phone that joins by Wi-Fi Direct.
   Phones without the app can join by QR as ordinary Wi-Fi and set the HTTP proxy by hand.
   Option "share directly": shared traffic leaves through this phone's own internet (for example
   Starlink) instead of the selected server.
2. **Use a nearby phone's connection.** Discover a sharing phone (DNS-SD), join it, and the app
   makes and selects a SOCKS profile for it. Leaving restores the previous selection.
3. **Config updates over Bluetooth.** A store-and-forward flood over BLE that carries **only
   bundles signed by a server key pinned in the app**. Phones verify, apply and pass bundles on;
   they never sign anything. Anything unsigned, signed by another key, expired, or older than the
   bundle already applied is dropped and not relayed.

## Trust model for config updates

- The server holds a P-256 private key, offline. `tools/mesh_sign.py` signs a list of share links
  (or opaque bytes, e.g. an encrypted config format) into a bundle with a creation date and a
  validity of at most 30 days.
- The public key is pinned in the app (`mesh_trusted_keys`). Several keys may be pinned for
  rotation. With no key pinned, the relay is off.
- Online phones fetch the bundle from `mesh_bundle_url` (through the app's own local proxy while
  connected) and seed it into the flood. Offline phones receive it over Bluetooth.
- A verified bundle replaces the configs in the "Nearby (signed)" group, like a subscription
  update. A bundle older than the one applied is never applied or relayed, so old bundles cannot
  be replayed to roll phones back.
- What the signature does **not** do: it does not make a server safe, and it does not hide that
  a phone runs the relay (the BLE advert carries a fixed service UUID).
- If the private key leaks, whoever has it can push configs to every phone that runs the relay.
  Keep it on a machine that serves nothing, sign there, publish only the bundle.

Wire formats are documented in `MeshPacket.kt`, `Fragmenter.kt` and `SignedBundle.kt`.

## Setting it up (server operator)

```sh
python3 tools/mesh_sign.py keygen --key mesh-signing.pem      # once, on the offline machine
python3 tools/mesh_sign.py pubkey --key mesh-signing.pem      # paste the base64 into mesh_trusted_keys
python3 tools/mesh_sign.py sign --key mesh-signing.pem --links links.txt --valid-days 7 --out bundle.b64
python3 tools/mesh_sign.py inspect --bundle bundle.b64
```

Publish `bundle.b64` at the URL set in `mesh_bundle_url`. In the app, override
`mesh_trusted_keys` and `mesh_bundle_url` in `app/src/main/res/values/`.

## Privacy choices

- The Wi-Fi Direct network gets a neutral name and a fresh random password on Android 10+
  (Android's default names it after the phone). The phone's own Wi-Fi Direct device name is still
  visible during discovery; the screen tells users how to change it.
- Removing a Wi-Fi Direct group is device-wide, so the app removes only groups it created (it
  remembers its own random network name). If something else on the phone is using Wi-Fi Direct,
  sharing says so and leaves it alone.
- The BLE advert has no device name. The DNS-SD service type (`_lshare._tcp`) does not name the app.
- Nothing about the flood is written to disk, except the last applied bundle (so the phone can keep
  relaying it after a restart) and the configs it applies.
- Phones broadcasting Wi-Fi Direct or Bluetooth can be detected and located with a scanner. The
  screen keeps each feature off until it is needed.

## Known limits

- One hop only. A phone cannot both join a share and share onward yet: Android allows one
  Wi-Fi Direct group per phone and every group uses 192.168.49.1. Multi-hop (a joined phone joins
  the upstream group as plain Wi-Fi and shares onward, "GOGO" in Teófilo et al., MobiQuitous 2017;
  also Li et al., IEEE IoT Journal 2020) is a possible next step. Measured throughput there drops
  to a few Mbps over three groups.
- Bluetooth carries signed config updates only, not internet traffic.
- Android caps a Wi-Fi Direct group at roughly 8 clients, depending on the phone.

## Tests

`./gradlew :mesh:testDebugUnitTest` covers packet encoding, the gossip store (dedupe, ttl,
expiry, rejection, supersession), fragmentation and reassembly, ShareDescriptor, and signed
bundles, including fixtures signed by `tools/mesh_sign.py` (so the tool and the app agree on the
format) and a byte-by-byte tamper test.

Not yet tested on devices. Plan:

1. Two phones: share on A (VPN connected), join from B, browse; check that A's inbounds bind only
   to the group address (`ss -ltn` over adb shows 192.168.49.1:10848/10849, not 0.0.0.0).
2. "Share directly" on A with Wi-Fi to an unfiltered network; B browses without A's server.
3. A phone without the app joins by QR and uses the HTTP proxy.
4. Three phones in a line (A–B in range, B–C in range, A–C not): a bundle fetched on A reaches C.
   A bundle signed with a different key is not relayed by B.
5. Leaving and stopping: B returns to its previous profile; turning sharing off restarts A's core
   without the extra inbounds.
