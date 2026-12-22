# SightLine: build specification

Offline, live-camera FPS for Android phones. Players wear printed markers, aim with the camera and shoot with an on-screen or volume-button trigger. No internet, no server, no laptop.

## 0. Rules for the builder
- Build one milestone (section 13) at a time. Stop after each and ask for a test on real phones.
- Write complete code, no placeholders or TODOs.
- Keep game logic in pure Kotlin (no Android imports) with unit tests.
- Keep all balance numbers in `assets/balance.json`.
- Use the latest stable version of each library and check its current docs.

## 1. Scope
- Android only, `minSdk 26`, Kotlin.
- 2 to 8 players (design IDs and packets for 16).
- Modes: Free for All, Team Deathmatch (friendly fire off).
- Match length: 3, 5 or 10 minutes.
- No accounts, no real-money purchases, no ads.

## 2. Tech stack
| Need | Choice |
|---|---|
| UI, menus, HUD | Jetpack Compose |
| Camera | CameraX (Preview + ImageAnalysis) |
| Marker detection | OpenCV `ArucoDetector` (`org.opencv:opencv`) |
| Match network | UDP `DatagramSocket`, custom binary protocol |
| Out-of-range hits | Bluetooth LE advertise + scan |
| Join code | QR code (ZXing) |
| Concurrency | Coroutines + Flow |

## 3. Project layout
```
app/src/main/java/.../sightline/
  game/    rules, weapons, economy, state (pure Kotlin)
  vision/  camera, detector, distance, aim test
  net/     codec, UDP host/client, reliability
  ble/     advertiser, scanner
  ui/      home, lobby, shop, hud, scoreboard, settings
  fx/      sound, vibration
```

## 4. Screens
1. **Home:** name, Host, Join, Print markers, Settings.
2. **Lobby:** QR code, player list, marker number, team, mode, length, Ready, Start.
3. **HUD:** camera, crosshair, HP and armor, ammo, credits, timer, weapon switcher, fire, reload, shop, connection dot.
4. **Shop:** weapons and items with price, stats, Owned or Buy.
5. **Scoreboard:** kills, deaths, credits earned, winner, Rematch.

## 5. Vision
- Markers: `DICT_4X4_50` (few bits, so longer range). Player ID = marker ID.
- "Print markers" creates and shares a PDF: A4 (16 cm black square) and A3 (25 cm), with a white margin. Wear on chest and back.
- Analyze 1920x1080 grayscale (Y plane), `STRATEGY_KEEP_ONLY_LATEST`, off the main thread, reusing buffers.
- Process a central crop every frame and the full frame every 5th frame (for health bars).
- Accept a marker only after 2 consecutive detections.
- Distance: `d = fx * markerSizeMeters / markerSizePixels`, with `fx` from Camera2 intrinsics (fallback: focal length and sensor width). Marker size is a lobby setting.
- Aim test: hit if `|dx| <= k*s` and `|dy| <= k*s`, where `dx, dy` is the offset from marker center to crosshair, `s` is marker pixel size and `k` is the weapon's aim box. Pick the closest target.
- Judge each shot on the newest detection, ignored if older than 200 ms.
- Draw name, HP bar and distance above each detected player. Map image to screen coordinates correctly for any aspect ratio and zoom.

## 6. Weapons
| Weapon | Price | Damage | Interval ms | Mag | Reload s | Range m | Aim box k | Fire |
|---|---|---|---|---|---|---|---|---|
| Pistol | 0 | 25 | 350 | 12 | 1.2 | 10 | 1.0 | semi |
| SMG | 600 | 13 | 100 | 30 | 1.8 | 8 | 1.1 | auto |
| Shotgun | 800 | 70 | 900 | 6 | 2.5 | 5 | 2.0 | semi |
| Rifle | 1500 | 22 | 150 | 30 | 2.2 | 15 | 0.9 | auto |
| LMG | 2000 | 18 | 130 | 75 | 5.0 | 12 | 1.1 | auto |
| Sniper | 2500 | 100 | 1800 | 4 | 3.0 | detection limit | 0.6 | semi, 2.5x zoom |

Each weapon has its own sound, recoil animation, crosshair and icon (all original). Ammo is unlimited, limited only by magazine and reload. Zoom helps aiming; it does not promise longer detection.

## 7. Items and economy
- Armor: 400 credits, absorbs 50 damage, lost on death.
- Medkit: 300 credits, restores 50 HP after standing still 3 s.
- Start: 500 credits. Hit: +15 (SMG and LMG +8). Kill: +200. Death: +100. Every 30 s: +50.
- Credits and bought weapons last for one match.
- The shop is open in a 30 s buy phase, while respawning, and any time while alive (the game does not pause).

## 8. Game rules
- 100 HP. At 0: "You are out", no shooting or taking damage, respawn in 8 s with 3 s protection.
- FFA winner: most kills, then fewest deaths. Team: most team kills.
- State machine: Lobby, Buy phase, Live, Sync (10 s), Results.

## 9. Authority
- **Each phone owns its own HP and armor.** This lets hits work without the host.
- **The host owns** timer, credits, inventory, kills and deaths.
- Attacker sends `HIT` straight to the victim over UDP and BLE.
- `HIT` carries the attacker's **cumulative** damage on that victim. The victim applies only the increase, so duplicates and lost packets are harmless. Ignore increases while dead or protected. Reset the counter if the attacker rejoins.
- The victim confirms with `HIT_ACK` (shows the hit marker) and reports `DAMAGED` to the host, queued until acknowledged.

## 10. Network
- The host phone turns on its hotspot (or all phones share a router).
- Host QR: all its private IPv4 addresses, port 47800, match ID, random match key. The client tries each address.
- Packet: `version u8 | matchId u16 | type u8 | sender u8 | seq u16 | payload | mac 4 bytes` (truncated HMAC-SHA256). Drop invalid packets.

| Type | Direction | Payload |
|---|---|---|
| JOIN / WELCOME | client, host | name, marker ID / player ID, settings |
| PEERS | host to all | ID and address of each player |
| HIT / HIT_ACK | phone to phone | total damage, weapon / HP left, killed |
| DAMAGED | victim to host | attacker, amount, killed, event number |
| BUY / BUY_RESULT | client, host | item / accepted, credits |
| STATE | host to each, 2 Hz | time, per player: HP, armor, weapon, K, D; own credits and inventory |
| ACK | both | seq |

- Reliable messages (all except STATE): resend every 150 ms. HIT stops after 1 s; others persist until acknowledged.
- Send STATE by unicast, not broadcast.
- Clients must bind the socket to the Wi-Fi network (`Network.bindSocket`), or Android may route around a hotspot that has no internet. The hotspot host does not bind.
- Show "Out of range" after 3 s without STATE and rejoin automatically with the same player ID.

## 11. Bluetooth direct hits
- Manufacturer data (test company ID `0xFFFF`): `type u8 | matchId u16 | attacker u8 | victim u8 | weapon u8 | totalDamage u16 | mac 4`. Same totals as UDP.
- Advertise for 600 ms per update; merge rapid fire into the newest total.
- Scan continuously in low-latency mode while the match is live (never restart the scan repeatedly).
- If a phone cannot advertise, warn in the lobby and continue on Wi-Fi only.

## 12. Permissions, performance, safety
- Permissions: `CAMERA`, `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `VIBRATE`, `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`; `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` for Android 11 and lower; `ACCESS_LOCAL_NETWORK` (runtime) when targeting SDK 37+.
- Targets on a mid-range phone: 20+ detections per second, shot feedback under 100 ms, direct hit under 300 ms, 30 minutes of play without overheating. Lower the analysis rate when the phone reports thermal stress.
- Keep the screen on. Handle calls, app switching and denied permissions without crashing.
- Camera frames are never saved or sent.
- Before each match show: play away from roads and water, watch your step, use brightly colored toy grips that cannot be mistaken for real weapons.

## 13. Milestones
| # | Build | Passes when |
|---|---|---|
| 1 | Camera, detection, distance, marker PDF | Distance is within 20% at 5 m; record the max range |
| 2 | Weapons, aim test, HUD, sounds, dummy target | All six guns behave as in the table |
| 3 | Host/join, QR, protocol, HP sync | 2 phones finish a match on a hotspot with no internet |
| 4 | Economy, shop, items, scoreboard | Credits match on host and client after 20 purchases and kills |
| 5 | BLE direct hits, offline queue | A hit counts with the host out of range and syncs later |
| 6 | Teams, settings, polish, signed release APK | 4 to 8 phones play 3 matches without a crash |

Unit-test the codec, damage totals, economy, state machine and aim math.
