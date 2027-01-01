# Lolflix

An **Android TV app** for watching your **Jellyfin** library and managing downloads on **Li'Server**, all with the TV remote.

It has three parts that work together:

1. **A Jellyfin client.** Browse movies and shows the way you do in a streaming app: a big banner, rows of new titles, previews that start by themselves, a page for every film and show.
2. **A built-in player.** ExoPlayer and VLC in one player that you can switch between while watching, with subtitles you can download straight from the internet.
3. **Li'Server, the torrent part.** Search, download and follow your torrents on the Li'Server download server. New films and episodes go straight into the right Jellyfin library folder.

It is set up for the Lolish server (`http://lolish.no-ip.com:8096`), but works with any Jellyfin server.

![Home with the big banner](docs/screenshots/home.png)

## Screenshots

<table>
<tr>
<td width="50%"><img src="docs/screenshots/home-rows.png" alt="Home rows"><br><sub><b>Home:</b> Continue watching, Next up and more</sub></td>
<td width="50%"><img src="docs/screenshots/movies.png" alt="Movies library"><br><sub><b>Library:</b> newest added first, sort and filter</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/title-page.png" alt="Title page"><br><sub><b>Title page:</b> play, player choice, watched, favorite, Track, seasons</sub></td>
<td><img src="docs/screenshots/liserver-search.png" alt="Li'Server search"><br><sub><b>Li'Server search:</b> ★ Best Choice, seeds, private trackers</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/liserver-downloads.png" alt="Li'Server downloads"><br><sub><b>Li'Server downloads:</b> progress and speeds</sub></td>
<td><img src="docs/screenshots/liserver-trending.png" alt="Li'Server trending"><br><sub><b>Li'Server trending:</b> airing today and trending movies</sub></td>
</tr>
</table>

**Three themes:** Lolish amber, Glass and Li'Server purple.

<table>
<tr>
<td width="33%"><img src="docs/screenshots/theme-amber.png" alt="Lolish amber theme"><br><sub>Lolish amber</sub></td>
<td width="33%"><img src="docs/screenshots/theme-glass.png" alt="Glass theme"><br><sub>Glass</sub></td>
<td width="33%"><img src="docs/screenshots/theme-purple.png" alt="Li'Server purple theme"><br><sub>Li'Server purple</sub></td>
</tr>
</table>

<sub>The screenshots come from the real app on an Android TV emulator, connected to a test server with made-up titles and artwork.</sub>

---

## Getting started

### Install

1. Open **Releases** on this page and download the newest APK:
   - `…-jellyfin-release.apk`: **the one to use.** The official Jellyfin app can also pick it as its *external player*.
   - `…-standalone-release.apk`: the same app under its own name, so it can sit next to the other one.
2. Install it on the TV with a file manager, *Downloader* or `adb install`. Allow *Install unknown apps* when Android asks.

### Sign in

- **Servers:** the Lolish server is already filled in. Use **Servers** to switch to another server or add one.
  - Typing just the address is enough, for example `lolish.no-ip.com`. The app tries https and http on the usual Jellyfin ports and uses the one that answers.
- **Cast from your phone:** choose this TV with the Cast button of Lolflix on the phone. The film plays here, in Lolflix itself, and the phone is the remote: pause, seek, next episode, subtitles, language, volume. Lolflix has to be open, or LolHome on the TV (it opens Lolflix by itself). Only on your own network; off: *Settings › Playback › Play from the phone*.
- **Who's watching?** Pick your profile, use **Quick Connect** (approve the code from your phone or computer), or type your username and password.
- **Several people on one TV:** everyone signed in on the TV gets a profile picture on the start screen. Each profile keeps its own:
  - theme, menu, icons and sizes
  - tracked shows
  - Li'Server login

### Updates

- The app checks this GitHub page for new versions and shows what changed before you update.
- **Older versions** (Settings › Updates & about) reinstalls one of the two previous versions if a new one doesn't suit you.
- **Lolish's Manager** (Settings › Updates & about) installs and updates our other apps straight from their GitHub releases. For now that's [LolTube](https://github.com/specula-news/loltube), YouTube for the TV without ads. It shows the version you have and the newest one; OK installs, updates or opens it.
- **LolHome**, our home screen for the TV without ads, is in Lolish's Manager too (from your Li'Server). Lolflix tells it what you were watching and which episode is next; OK there goes straight on.

---

## The Jellyfin part

### Menu and looks

- **Menu on top or on the left side.** Hold **OK** on a menu item to:
  - move it
  - rename it (e.g. *Films* instead of *Movies*)
  - hide it
  - give it another icon (every library gets its own icon automatically)
  - show hidden items again
- **Only what you keep in the menu shows up.** Hide a library and it also disappears from Home.
- **Three themes:**
  - Lolish amber
  - Glass (a frosted pane over the artwork)
  - Li'Server purple
- **Sizes you can change:**
  - posters
  - wide tiles
  - icons
  - text
  - menu size
  - how much the selected card grows
- **A clock** in the top corner of the menus (never while you watch).
- **BACK always goes back to Home first.** On Home it asks before closing the app.

### Home

- **Banner:** 10 new titles from your libraries, picked at random and changed every day.
  - Move between them with ◀ ▶. They also turn by themselves every 10 seconds.
  - Stay on one and its trailer starts inside the banner.
- **Rows:**
  - **New episodes for you:** shows you follow that got a new episode
  - **Continue watching**
  - **Next up**
  - **Latest** for each library
  - **Upcoming**
  - **Favorites**
- **Welcome card:** when a new episode of a show you follow arrives, Home greets you with *Welcome back, Name* and the new episodes. OK plays one.
- **Previews:**
  - Stay on any movie or show for a few seconds (8 by default) and it starts playing in a big window, in the film's own shape, with its name and description.
  - After a while (20 seconds by default) it carries on in the real player from the same spot.
  - Settings let you choose both times, turn previews off or keep them as previews only, with or without sound.
- **Info window:** a small window with what a film or show is about slides out above or below the card you're on (or left / right, or off, in Settings).

### Libraries, search and title pages

- **Libraries:** poster grids with sort (newest added first by default, newest release, name and more) and filters. The choice is remembered for each library.
- **Search, Favorites and Upcoming** have their own pages. Search can send the same words to Li'Server when something isn't on the server.
- **Hold OK on any movie, show or episode** for a quick menu: Play / Resume, Play from the start, Show details, Add to favorites, Mark as watched, Track the show, *Animation…* (what a card does when you come to it: try them on the one you held), and *Search on Li'Server* for episodes that aren't on the server yet.
- **Live TV:** your own channel lists (M3U playlists, as many as you like) with their TV guides (EPG / XMLTV, also .gz), and Jellyfin's Live TV channels, on one page:
  - groups on the left (All, ★ Favourites, one per playlist, the playlists' own groups, Jellyfin), the channels with what's on now and a progress bar, and the focused channel's now / next on the right
  - **playlists for everyone on this TV** (the default: nobody has to add them again) or **only for one user**; every user can add their own
  - OK watches; in the player ▲ ▼ (or CH+ / CH−) change channel, and a banner shows what's on now and next
  - hold OK on a channel to add it to your favourites or see today's guide
  - **easy set-up:** scan a QR code and paste the playlist and guide links on your phone (or type them with the remote). Many playlists name their guide themselves
  - the playlist and the guide are downloaded again **every day** by themselves (Settings › Live TV: every 6 / 12 hours, a week or only by hand)
  - **Settings › Live TV › (a playlist) › Share with every Jellyfin user** adds that playlist and its guide to the Jellyfin server, with a daily guide update (admin account), so every user gets the channels on all TVs and in other Jellyfin apps. The same channel is only shown once.
- **Trending:** three rows: *Trending movies* (from Li'Server), *Trending TV shows* (the most followed shows with new episodes these days, from TVmaze) and *Airing today*. Titles on your server are marked ✓, get the preview and info window like everywhere else, and play with OK; the rest show **Request**, which opens Li'Server's search for them. The movies need a Li'Server sign-in; the shows don't.
- **Title pages:**
  - poster art, logo, rating, runtime and genres
  - Play / Resume, Start over and which player to use
  - Watched, Favorite, **Track** and a link to the show
  - seasons and episodes, cast, and *More like this*

### Following shows

- **Track** a show on its page, and its new episodes come first on Home.
- **Shows you watch a lot are tracked automatically.** You can switch that off for any show with the same button.
- **Last episode:** about a minute before the end of the newest episode you have, the player shows *Last episode*.
  - It also says when the next one airs, from TVmaze, a free TV schedule site.
  - If the show has ended, it says so.

---

## The player

### Players

- **Switch players while watching**, without losing your place:
  - **ExoPlayer · Direct:** original quality, HDR / Dolby Vision, audio passthrough
  - **VLC · Direct:** plays unusual formats such as AVI and WMV
  - **Converted by the server** at 20, 10 or 4 Mbps, for when the network or the file is the problem
- **Stutter detection:** if the video keeps stopping or dropping frames, the player offers a better choice.
- **It remembers the player that worked** for each film and each show.

### Subtitles and audio

- Every subtitle and audio track shows its real name (Swedish, English…), in both ExoPlayer and VLC.
- **Download subtitles** from the Subtitles menu:
  - Pick a language. 17 are offered and your last choice comes first.
  - Pick a file found on **OpenSubtitles**, **Addic7ed** (TV episodes) or by your Jellyfin server's own subtitle plugins.
  - It turns on straight away, and it's **saved next to the video** on the server (in the video's folder), so it's there next time and for every user. That needs an account that may manage subtitles (an admin can); otherwise it's only used while you watch.
- **Auto-translate** (experimental): subtitles in **English**, **Swedish** or **Bosnian** when the film has none in that language.
  - Turn it on in the Subtitles menu or in Settings › Subtitles & audio; it stays on for everything you watch.
  - Li'Server makes them from the film's own subtitles with small language models that run on the server itself: nothing is sent anywhere. The part you are watching comes first, so they start after a few seconds, with exactly the same timing.
  - A film with no subtitles at all: English ones are looked for online. Chosen English, they are shown as they are; Swedish and Bosnian are made from them.
  - None online either: Li'Server (1.7.0 or newer) listens to the film and writes down what is said, from where you are watching. The first lines come after some seconds, the whole film takes a while. Works best with clear speech.
  - The film's own subtitles stay as they are. The finished file is saved in the film's folder (`<film>.Auto-translated.sv.srt`), so it is made once, for everybody.
  - Needs Li'Server 1.6.0 or newer, and being signed in to it.
- Subtitle and audio delay, subtitle size, colour and style.

### Watching

- **Seeking:** ◀ ▶ shows just the timeline, the times and a small picture of where you will land, so you still see the film. Press **OK** for the buttons.
- **Picture:**
  - **Auto** fills the screen from side to side without stretching. 4:3 and other narrow pictures keep their shape.
  - Fit, Zoom and Stretch are there too.
- **Skip intro and credits:**
  - Li'Server finds them by comparing the sound of the season's episodes, no plugin in Jellyfin needed. The first episode of a season takes it a moment (the button comes when it is ready), then the next ones are ready when you start them.
  - Chapters called "Intro" or "Credits" in the file are used too, also for films.
  - **Settings › Playback › Skip intros** and **Skip credits**: show a button, by itself, or off. Credits that skip by themselves count down first; **Back** keeps them. The end of a film is never skipped by itself.
  - Needs Li'Server 1.9.0 or newer, being signed in to it, and at least two episodes of the season.
- Chapters.
- **Up next** at the end of an episode.
- Switches the TV to the film's frame rate (23.976 / 24 / 25 / 50 / 60 Hz).
- Watched status and resume points are saved to Jellyfin.

The `jellyfin` APK also works as the *external player* of the official Jellyfin Android TV app: in that app choose **Settings › Playback › Video player › External app**.

---

## Li'Server: the torrent part

Li'Server is the Lolish download server: a torrent client with a search engine, seeding rules and folders that match the Jellyfin libraries. Open it from **Li'Server** in the menu.

**Settings › Li'Server › Open Li'Server as** chooses between two ways of using it:

- **TV screen** (made for the remote): Search, Downloads and Trending, described below.
- **Website:** the full Li'Server website inside the app.
  - The remote moves a pointer, as smooth as the one in Loltab: the arrows move it, **OK** clicks, and pushing against an edge scrolls. Up or Down twice, quickly: straight to that edge.
  - **Hold OK** for a bar with the page's size (smaller, bigger, at once), pointer or links, reload and leave.

**Sign in:** once, and it counts for the TV screen and the website both. When your user name and password in Lolflix are the same on Li'Server you aren't asked at all (only when both are on the same server). The login is saved for that profile only, encrypted on the TV, and nobody else on the TV sees it.

### Search

- Type a title, optionally with a season (`S01`) or a quality tag. Public and private trackers are always searched together.
- **Quality chips** add common tags to the search: x265, HEVC, ELiTE, MeGusta, BONE.
- **Sort results** by Best, Seeds, Size, Newest or Name.
- **★ Best Choice** marks 1080p x265 / HEVC / AV1 releases that have seeders.
- **🔒** marks private-tracker results.
- **Download:**
  1. Pick a result. Li'Server works out where it belongs, for example *TV Shows › Show › Season 2*.
  2. The app shows that folder before you confirm.
  3. After you confirm, it opens Downloads with the new file selected.

### Downloads

- Three tabs:
  - **Downloading**
  - **Seeding**
  - **History**
- Each download shows progress, size, download and upload speed, and seeding progress. Sort by progress, speed or name.
- The total download and upload speed is shown at the top.
- Press OK on a download to:
  - **Pause / Resume / Force start**
  - **Seed longer** or **Stop seeding now**. Private trackers may count stopping early as a hit-and-run, and the app warns you.
  - **Search for other copies** if a download is stuck
  - **Delete**, with its files
- When seeding is done, the file moves into the Jellyfin library by itself.
- **Small speed window:** leave the Li'Server page while something downloads and a small window in the bottom corner shows its progress and speed. Press DOWN at the bottom of any page to reach it; OK switches it between the full card and just the speed.

### Trending

What airs today and what is trending, as tiles. Pick one to search for it straight away.

---

## Settings at a glance

| Section | What's there |
|---|---|
| Users & server | Switch user, add a user, ask *Who's watching?* at start, remove a user, **Server** |
| Look | Theme, menu on top or left, **font** (Lolish or one of ten popular fonts), text size, clock, animations, **card animation** and its speed |
| Home & previews | Previews on / off / then play, **seconds before a preview starts** and **before the player takes over**, preview sound, info window (above or below, left, right, off; slide in), the big banner, Home rows as wide cards or posters, which Home rows to show |
| Cards & sizes | Poster size, wide tile size, selected card zoom, titles and ratings on cards, A–Z letters (left, right, off) |
| Menu & icons | Icon size, sidebar size and mode, reset the menu items |
| Playback | Default player, **Picture** (Auto / Fit / Zoom / Stretch), stutter detection, remember the player that works, play the next episode automatically, match frame rate, tunneled playback, seek step, remember subtitle and audio delay per video, VLC passthrough, engine used as external player |
| Live TV | Playlists (several; for everyone on this TV or only you): add from your phone (QR) or the remote, rename, change the playlist and guide links, share with every Jellyfin user, remove; channels from playlists / Jellyfin / both, **update the guide every day** (or 6 / 12 hours, a week, by hand), Update now, player for Live TV, start with the last channel |
| Subtitles & audio | Show subtitles, preferred subtitle language, auto-translate (experimental), full ASS / SSA styling, size, position, style, colour, preferred audio language |
| Li'Server | Open as TV screen or website, address, username, password (stored encrypted), sign in automatically, page zoom, forget the login |
| Updates & about | **Check for updates**, check automatically, **Older versions**, **Lolish's Manager** (install / update / open LolTube) |

---

## Building

Every push to `main` builds the app with GitHub Actions and publishes a release named `3.0.<build number>`. Each release contains:

- the `jellyfin` and `standalone` APKs
- the two previous versions, rebuilt so that **Older versions** in the app can go back to them
- a `_back` APK the app uses to return to the newest version

The five newest releases are kept.

To build it yourself, open the project in Android Studio, or run `./gradlew assembleJellyfinRelease`.

## Licences

Media3 (Apache 2.0) · Jellyfin media3-ffmpeg-decoder (GPL-3.0) · ass-media (MIT) / libass (ISC) · libVLC (LGPL-2.1) · Fraunces and DM Sans fonts (SIL OFL 1.1, see `FONTS_OFL_*.txt`).

The extra fonts in **Settings › Look › Font** (Roboto, Open Sans, Montserrat, Lato, Poppins, Inter, Oswald, Raleway, Nunito, Playfair Display) come from Google Fonts under the SIL Open Font License 1.1 (see `licenses/fonts/`). `tools/fonts/make_fonts.py` makes the small files the app uses.

Subtitles are found on OpenSubtitles.org and Addic7ed (through Gestdown); air dates come from TVmaze.
