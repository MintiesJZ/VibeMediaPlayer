## VibeMediaPlayer

> [!WARNING]
> This app is entirely AI-written. All of its code was written by Claude Code, an AI. It replaces a system app on the car's head unit, so use it at your own risk.

A replacement for the stock media player in my MG4 Excite 51, for streaming from a Navidrome (Subsonic) server.

Installs over the stock media player and maintains the correct requirements for the launcher and system to still interact with it.

Credit to lkernan for the initial idea.

Tested on an Australian 2025 MG4 Excite 51 with firmware 1100 SWI131 R27 09.08.24.

Other models, regions or firmware versions may not work.

## Features

- Stream from a Navidrome server.
- Scrobbles plays, and saves them to send later when there's no signal.
- Works with the stock launcher and all steering wheel controls.
- Autoplay when the car starts: resume where you left off, shuffle your library, or stay quiet.
- Pre-caches the next 10 songs and their covers.
- Browse albums, artists and genres, plus search as you type.
- Search by voice: speech is worked out in the car, with no internet needed.
- Lyrics that follow the song, for songs the server has them for.
- Day and night themes that follow the car's theme.
- Updates from Settings, installed when you say so.

To uninstall, remove the app update.

Voice search uses [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and OpenAI's [Whisper](https://github.com/openai/whisper) base.en model, both under the MIT licence.

![Home, night skin](docs/screenshots/home-night.png)
![Album page, day skin](docs/screenshots/album-day.png)
![Lyrics](docs/screenshots/lyrics-night.png)
![Library](docs/screenshots/library-night.png)
![Settings](docs/screenshots/settings-day.png)
