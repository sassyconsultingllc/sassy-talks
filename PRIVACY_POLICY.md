<!--
   Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
   Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
-->
# Sassy-Talk Privacy Policy

**Version 3.0.0. Effective December 20, 2026.**
Sassy Consulting LLC, Prairie du Sac, Wisconsin, USA. Contact: info@sassyconsultingllc.com

This policy covers the Sassy-Talk apps for Android, iOS and desktop, and the Sassy-Talk relay service. It describes what the apps actually do, as of version 3.2.18. If a later version changes any data flow below, this policy is updated before that version ships.

## Summary

- Sassy-Talk has no user accounts and shows no ads. We do not sell or share personal data for advertising.
- Voice audio is encrypted on your device with a session key that only the members of your session hold. Our relay forwards that ciphertext and cannot decrypt it.
- Some data does reach servers: our relay on Cloudflare (to carry encrypted audio and wake sleeping phones), Google and Apple push services (to wake a sleeping phone), and, if you buy or redeem a license, our license service. Each is listed below with what it holds and for how long.

## 1. How Sassy-Talk carries your voice

| Path | What leaves your device | Who can read the audio |
|---|---|---|
| Bluetooth / Wi-Fi Direct / local Wi-Fi | Encrypted audio frames, sent directly to nearby devices | Only session members |
| Cellular relay (`relay.sassyconsultingllc.com`, run on Cloudflare) | Encrypted audio and control frames | Only session members. The relay sees ciphertext. |

Audio is encrypted with AES-256-GCM. Session keys are created on a device and shared by QR code or invite link. Key exchanges use X25519, and the post-quantum hybrid mode adds ML-KEM-768.

## 2. Data processed by our servers

| Data | Why | Where | Retention |
|---|---|---|---|
| IP address, request time, request URL (which includes the relay room identifier) | Routing and abuse prevention | Cloudflare | Cloudflare's short-term request logs |
| Relay room identifier and a random per-install peer identifier | Delivering frames to the right session | Relay memory | While the room is active |
| Encrypted audio and control frames | Forwarding to session members. When a member's phone is asleep, up to about 30 seconds of ciphertext is held so it can catch up after waking. | Relay memory | Up to about 30 seconds, never written to disk |
| Push token (Firebase Cloud Messaging on Android, Apple Push Notification service on iOS), with the room and peer identifiers | Waking a sleeping phone when a teammate transmits or raises an emergency | Cloudflare KV | 30 days from your last registration, or until you leave the session |
| Encrypted share-link payload | Sending a session invite as a link | Cloudflare KV | Deleted when first opened, or after its expiry (at most 30 days) |
| License key (as a keyed hash), purchase email, a hashed device identifier, device model name, app version | Verifying a license or promo code and enforcing its device limit (direct-download and promo licenses only) | Cloudflare D1 | While the license exists; deleted on request (section 9) |

Wake pushes carry the room identifier and, for an emergency, a flag that says it is an emergency. They never carry audio, text, names or location.

## 3. Data shared with other members of your session

Members of a session receive your display name, emoji and color (from the Profile screen), a random sender identifier, and your encrypted audio. When you raise an emergency, they receive your display name and the emergency type, sealed under the session key whenever one is available. On iOS and desktop, the device name is also shown to session members as a label.

## 4. Data stored on your device

| Data | Notes |
|---|---|
| Session keys and invite secrets | Encrypted at rest with the Android Keystore, iOS Keychain or the desktop OS vault |
| Profile (name, emoji, color) and settings | Removed when you clear app data or uninstall |
| Recent audio for replay, captions and an activity timeline | Kept on the device for instant replay; removed when you clear app data or uninstall |
| Session history (session names and participant display names) | Shown under My Cohorts; you can clear it there |
| Emergency audit log | A tamper-evident local record of emergencies raised and received. It leaves the device only if you export it. |
| Diagnostics | Generated on the device; shared only if you copy or share it yourself |

## 5. Third-party services

| Service | Used for | What it receives |
|---|---|---|
| Cloudflare | Relay, KV, D1 | Section 2 |
| Google Firebase Cloud Messaging (Android) | Waking a sleeping phone | Push token, room identifier, emergency flag |
| Apple Push Notification service (iOS) | Waking a sleeping phone | Push token, room identifier, emergency flag |
| Google Play Billing (Android, Play version) | Purchases | Handled by Google under Google's privacy policy. We receive only whether a purchase is valid. |
| Apple App Store / StoreKit (iOS) | Purchases | Handled by Apple. We receive only whether a purchase is valid. |
| Google ML Kit (Android) | QR scanning and live translation | QR scanning runs on the device. Translation runs on the device after a one-time language-model download from Google. |
| Speech recognition (Android, live captions only) | Turning your speech into captions | Uses the device's speech service, which Google provides on most phones. Where the device offers on-device recognition, Sassy-Talk uses it. Otherwise the speech service may process audio on its provider's servers. Captions are off until you turn them on. |

Sassy-Talk contains no analytics, advertising or crash-reporting SDKs.

## 6. Permissions (Android)

| Permission | Why |
|---|---|
| Microphone | Capturing your voice while you hold push-to-talk, and captions when you turn them on |
| Camera | Scanning session QR codes |
| Bluetooth (connect, scan, advertise) | Finding and talking to nearby devices. Scanning is flagged as not used for location. |
| Location (Android 11 and earlier only) | Required by those Android versions for Bluetooth scanning. Sassy-Talk does not read your location. |
| Internet, network and Wi-Fi state, Wi-Fi multicast | Relay and local Wi-Fi paths |
| Notifications | Radio status, incoming emergencies and wake alerts |
| Foreground service, wake lock, battery-optimization exemption | Keeping the radio reachable with the screen off |

## 7. Location

Sassy-Talk does not collect your location in this version. The emergency format can carry coordinates, but only if they are sealed under the session key. The Android app does not attach them yet.

## 8. Children

Sassy-Talk is not directed at children under 13, and we do not knowingly collect their personal data. Contact us if you believe a child's data reached our services, and we will delete it.

## 9. Your rights

Wherever you live, you can ask us to tell you what data our services hold about you, or to correct or delete it. Write to info@sassyconsultingllc.com with your license key or purchase email, or with the room you used. Leaving a session in the app deletes your push registration for that room. Residents of the EU, EEA and UK (GDPR), California (CCPA/CPRA), Canada (PIPEDA), Brazil (LGPD) and South Africa (POPIA) have these rights by law, and may also complain to their data protection authority. Our legal basis under GDPR is the performance of the service you asked for and, for abuse prevention, our legitimate interest.

## 10. Security

All voice is end-to-end encrypted. Release builds block screenshots of the radio screens. Relay connections use TLS with certificate pinning. Report a security issue to info@sassyconsultingllc.com.

## 11. Changes

We post changes here and update the version and effective date. Material changes are also noted in the app's release notes.
