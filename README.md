# RouterLink

Android app to monitor and control a Zyxel NR5103EV2 (firmware V1.00(ACIR.0)C0) at `192.168.1.1`.

**Status: not yet tested against the router.** Login encryption and most API field names are unverified.

## First run
1. Connect the phone to the router's Wi-Fi.
2. Install `RouterLink-<version>.apk` from Releases.
3. Enter the router admin password. It is stored only on the phone, encrypted with an Android Keystore key.

## If HTTPS fails
**Use HTTP instead of HTTPS** on the login screen. It is never chosen automatically. The password stays encrypted with the router's key, which the app remembers after the first login; the session itself is not protected from others on the same network.

## Router log
The **Log** tab opens the router's own web page inside the app. After you open the Log page there, the app tries to show the same log natively. Only request paths are recorded, never passwords or request bodies.

## Cell lock
Not available yet. **Collect report** reads the router web page's script files and the cell-related objects (reads only) to find how this firmware controls it.

## Sending a Debug report
1. Tap the **RouterLink** title 5 times.
2. Tap **Collect report**, then **Share**.
Passwords, PIN, session key, IMEI, IMSI, ICCID and serial number fields are masked by name. Read the text before sending; other fields (WAN IP, cell ID) are included.

## Safety rules in the app
- A setting is changed only if the router itself returned that field, using values the router lists. Otherwise nothing is sent.
- Writes are never retried automatically, so a wrong SIM PIN is sent once.
- The router's self-signed certificate is accepted only for `192.168.1.1` and remembered after the first login.

## Signing
`app/routerlink.jks` and its password are in this repository so updates install over each other. In a public repository anyone can sign an APK with it: install only from this repository's Releases.
