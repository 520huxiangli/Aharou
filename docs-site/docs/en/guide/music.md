# Music Player & Lyric Danmaku

No need for another music app: ask AI to play a song and Aharou plays it with its built-in player. A player bar appears above the chat input; tap it for a full-screen lyrics page.

## Ask AI to Play

Tell AI a song name or give it an audio address, for example:

- "Play a song and bring the lyrics."
- "Play https://…/song.mp3"

AI calls the built-in music tool, which accepts:

- `http` / `https` audio links;
- `content://` URIs or absolute local file paths.

AI passes the lyrics along: LRC text with timestamps, or an LRC file URL for the tool to download. To pause, resume, stop or jump, just tell AI.

## Player in Chat

You can pause while a track buffers, from either the chat bar or the lyrics page. It will stay paused when loading finishes until you press play.

Once playback starts, a player bar appears above the input box with the title, artist and the current lyric line:

- Left: song title and current lyric (the artist or "Now playing" when there are no lyrics);
- Right: pause / resume and a close button that stops playback;
- Tap the bar itself to open the full-screen page.

The player is built into Aharou and does not depend on plugins. There is no separate menu entry: it shows up on playback and disappears when stopped.

## Lyrics and Danmaku

The middle of the full-screen page is the lyrics area; the button at the top right switches between two views:

- **Lyrics**: regular scrolling lyrics, the current line highlighted and scrolled to the center; tap any line to seek.
- **Danmaku**: lyric lines drift from right to left on time, the current line in the accent color, frozen while paused.

At the bottom are a progress bar (drag to seek) and previous / play-pause / next controls. "No lyrics" is shown when none were provided; plain text without timestamps also works, with lines spread evenly across the track duration.

## Notes and Limits

- Playback stays inside the app and does not take over other music apps. There is no notification control yet; background survival depends on whether the system reclaims the process.
- Independent of plugin-provided music capabilities; if both start, audio focus pauses one of them.
- Lyrics are not fetched automatically: AI passes them with the song.
