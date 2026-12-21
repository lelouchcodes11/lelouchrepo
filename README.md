# Lelouch CloudStream Extensions

CloudStream extension repository featuring **TMPlayer** — a Telegram video player extension inspired by [dracu-lah/TMPlayer](https://github.com/dracu-lah/TMPlayer) that streams videos directly from your own Telegram chats, channels, groups, and Saved Messages.

Works on **Android CloudStream** (phone & Android TV) and **CloudStream Desktop (CS3D)** — including inside CS3D's Windows AppContainer sandbox — with zero native binaries required.

## Repository URL

Add this URL in **CloudStream -> Extensions -> Add Repository**:

```
https://raw.githubusercontent.com/lelouchcodes11/lelouchrepo/main/repo.json
```

## Extensions

### TMPlayer
- **Seamless Telegram Login:** Sign in via **QR Code** (scan with Telegram mobile under *Settings -> Devices -> Link Desktop Device*, just like TMPlayer) or **Phone Number + Telegram Code**, with full **2FA Cloud Password (SRP)** support.
- **Per-Chat Catalog Rows:** Pick any combination of your Telegram channels, groups, private chats, or Saved Messages in the extension's Settings screen. Every selected chat appears as its own horizontal catalog row on CloudStream's Home screen.
- **Instant Seeking & Direct Streaming:** Streams video chunks on demand directly from Telegram's MTProto servers (`upload.getFile`) via CloudStream's `getVideoInterceptor` (ExoPlayer on Android, `RangeProxy` + `mpv` on CloudStream Desktop) with automatic cross-DC authorization (`FILE_MIGRATE_X`) and `FILE_REFERENCE_EXPIRED` refresh.

## Building & Publishing Locally (No GitHub Actions Required)

1. Get your free Telegram API credentials once from [my.telegram.org/apps](https://my.telegram.org/apps) and put them in `local.properties` (gitignored, never pushed to source):

```properties
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
TG_API_ID=1234567
TG_API_HASH=your_32_char_api_hash
```

2. Build and publish `.cs3` files + `plugins.json` directly to the `builds` branch:

```powershell
.\publish.ps1
```
