# Server-side voice recordings

Neoplay can optionally capture Simple Voice Chat audio in MCPR recordings and rolling clips, and play it back through its built-in server viewer. Watching players only need the Simple Voice Chat client they already use on the server. No Replay Voice Chat client add-on is required for this playback path.

## Enable

Install Simple Voice Chat **2.6.20 or later** on the server and set this in `config/Neoplay/config.json`:

```json
{ "record_voice_chat": true }
```

Recording is opt-in and defaults to false. Replays created without audio remain silent; voices cannot be recovered retroactively. Audio is included only while a player or chunk recorder is active, subject to the same rolling memory budget and clip retention as gameplay packets. Users should know that enabled recordings include voices.

## Playback

At normal speed, proximity speech is positional: the client's camera determines distance and direction. Voice is muted during fast-forward/rewind reconstruction and at speeds other than 1×. Pausing, seeking, muting, and leaving terminate the current audio streams. Live microphones and live incoming voices are isolated from the replay listener.

While viewing:

```mcfunction
/replay view voice off
/replay view voice on
```

Player POV archives contain the speech actually delivered to that player, plus their own uncanceled microphone. Chunk archives merge deliveries into one audio frame with a recipient audience, rather than replaying one duplicate per recipient. Room, group, radio and spectator audio is non-positional and is played from chunk archives only when `ReplayViewer.voicePerspective` is set to one of its recorded recipients; free camera does not broadcast all private channels. Camera-follow integrations should set this UUID when following a player and clear it for free camera.

## Format and limits

Audio remains Opus-compressed; recording and native playback do not decode or re-encode it. An archive-only `neoplay:voice_opus_v1` custom payload stores sender/channel IDs, sequence, position, distance, recipient audience and the Opus bytes. It never goes to the Minecraft client as a custom TCP payload. The native viewer uses the existing authenticated Simple Voice Chat UDP connection for each actual viewer, with independent playback channel IDs and monotonic sequence numbers. Archived Voice Chat control packets are filtered to avoid replaying someone else's connection handshake.

The callback queue holds at most 2,048 deliveries, frames at most 8,192 Opus bytes and 128 audience UUIDs, and playback at most 128 active channel mappings per viewer. If the recording queue fills, audio deliveries are dropped instead of allowing unbounded memory growth. Playback does not feed its audio back into recorders. If Simple Voice Chat is absent, visual replay recording/playback still works.

The audio payload is specific to Neoplay's native viewer. External ReplayMod/Flashback audio playback is not implemented by this integration; those tools can still read gameplay from compatible MCPR files.

## Validation

`./gradlew test shadowJar` covers frame validation and bounds, raw MCPR payload consumption, recipient filtering, duplicate recipient fanout, live handshake filtering, and public Voice Chat API playback, seek/reset, and exit. Audio output still requires a connected Voice Chat client and a working UDP route, just like live voice.

A separate dedicated NeoForge 21.1.268 instance with Simple Voice Chat 1.21.1-2.6.22 also validates real native Opus encoding, simultaneous full-event/rolling recording, MCPR export, and native reading of both audio payloads. This does not replace a listening test on a connected player's audio device.
