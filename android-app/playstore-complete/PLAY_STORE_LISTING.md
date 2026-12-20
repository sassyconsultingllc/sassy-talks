<!--
   Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
   Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
   CodeMark: SCLLC1-sassytalkie-LJWBX6NEYQ6L
-->
# Google Play Store Listing - Sassy-Talk

## App Name
Sassy-Talk: Encrypted Walkie-Talkie

## Short Description (80 chars max)
Encrypted push-to-talk walkie-talkie over Bluetooth, Wi-Fi or cellular. No accounts.

## Full Description (4000 chars max)

Sassy-Talk is a secure push-to-talk walkie-talkie for teams and families. It talks directly over Bluetooth and Wi-Fi when you are close, and through an encrypted relay over cellular when you are not. All voice is end-to-end encrypted with AES-256-GCM; the relay forwards ciphertext it cannot read. No accounts required.

FEATURES:

- AES-256-GCM Encryption: Military-grade encryption for all voice transmissions
- Push-to-Talk: Hold to talk, release to listen -- just like a real walkie-talkie
- 99 Channels: Separate encrypted channels for different teams or groups
- WiFi Direct: Connect directly to nearby Android devices without a WiFi router
- WiFi Multicast: Works across Android, iOS, and Windows on the same WiFi network
- Bluetooth Fallback: Legacy Bluetooth RFCOMM support when WiFi is unavailable
- QR Code Key Exchange: Secure key pairing via QR code scan -- no passwords to remember
- No accounts, no analytics, no ads, no tracking SDKs
- Works without internet on Bluetooth and local Wi-Fi; cellular relay when you need range
- Built in Rust: Memory-safe native code for reliability and performance

HOW IT WORKS:

1. Open Sassy-Talk on two or more devices on the same WiFi network
2. Scan the QR code to exchange encryption keys
3. Select a channel (1-99)
4. Hold the PTT button to talk, release to listen

PERFECT FOR:

- Construction sites and job sites
- Events and conventions
- Security teams
- Outdoor activities (camping, hiking)
- Warehouses and large facilities
- Any situation where you need quick, private voice communication without relying on cell service or internet

PRIVACY:

Sassy-Talk has no accounts, no registration, and no analytics. Your voice is end-to-end encrypted (AES-256-GCM) and we are never able to listen to it. On local transports (Bluetooth, Wi-Fi) your audio never leaves your local network. When you choose the internet relay to reach peers across networks, audio is forwarded as end-to-end-encrypted ciphertext through a blind relay that cannot decrypt it and stores no audio. Encryption keys are exchanged directly between devices via QR code and are never transmitted to any server. Push wake-ups for sleeping phones go through Google Firebase Cloud Messaging. See our full privacy policy at https://sassyconsultingllc.com/privacy/sassytalk/

TECHNICAL SPECS:

- Encryption: AES-256-GCM (Galois/Counter Mode)
- Key Exchange: ECDH with X25519 curve
- Transport: Bluetooth LE + UDP multicast over local WiFi (239.255.42.42:5555); optional end-to-end-encrypted internet relay for cross-network reach
- Language: Pure Rust with Android JNI
- Minimum Android: 8.0 (API 24)
- Install Size: ~28 MB

Built by Sassy Consulting LLC -- Veteran-Owned, Wisconsin-Made.

## Category
Communication

## Content Rating
Everyone

## Tags/Keywords
walkie-talkie, push-to-talk, PTT, encrypted, AES-256, secure communication, offline, local WiFi, privacy, encryption, two-way radio

## Contact Email
info@sassyconsultingllc.com

## Website
https://sassyconsultingllc.com/sassy-talk.html

## Privacy Policy URL
https://sassyconsultingllc.com/privacy-policy.html

## Pricing
$2.00 (one-time purchase)

---

## Assets Checklist

- [x] App Icon (512x512): android-icons/ic_launcher_foreground.png
- [x] Feature Graphic (1024x500): playstore-graphics/feature-graphic.png
- [x] Screenshot 1: playstore-graphics/screenshot-1-main.png
- [x] Screenshot 2: playstore-graphics/screenshot-2-transmitting.png
- [x] Screenshot 3: playstore-graphics/screenshot-3-encryption.png
- [x] APK: android-app/app/build/outputs/apk/debug/app-debug.apk

## Publishing Steps

1. Go to https://play.google.com/console
2. Create new app -> "Sassy-Talk: Encrypted Walkie-Talkie"
3. Fill in store listing using text above
4. Upload screenshots and feature graphic
5. Set content rating (Everyone)
6. Set pricing ($2.00)
7. Upload APK/AAB
8. Set privacy policy URL: https://sassyconsultingllc.com/privacy-policy.html
9. Set target audience: All ages
10. Submit for review
