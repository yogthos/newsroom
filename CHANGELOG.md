# Changelog

## v0.17.0 — 30 December 2026

### Added

- **Kanti Tiny, a third speech engine.** `:podcast-engine :kanti` records
  podcasts with [Kanti Tiny](https://github.com/kantiai/kanti-tts), 254 KB
  of C built into newsroom, on the CPU and with nothing to download. It has
  one voice, which both hosts speak in.
- **The world model.** With `:world-model` on, once a briefing is filed
  its reports are coded into events, who did what to whom and where, and
  [bayesian-news-model](https://github.com/yogthos/bayesian-news-model)
  learns from them how cooperation, protest, coercion and violence between
  countries, within them, in each and in each region drive each other. It
  starts from a snapshot trained on decades of event data (`:world-seed`).
  One model serves every reader, kept in the database. A report is coded
  once, whichever run reads it first, and a `:coder` role can give the
  coding a model of its own. Off by default.
- **Its outlook in the briefings.** Once a week the model has learned, it
  simulates the next quarter (`:world-sims` times). The briefings and
  digests are told its likeliest escalations at every level, how its
  outlooks have held and what drives the places in the day's stories
  (`{{outlook}}`). `/world` shows them, with a page for each place.
- **Its outlook scored.** Each quarter's outlook is scored once the quarter
  is over, against the base rates, which recalibrates the model. Its
  likeliest escalations are recorded as its projections, judged by the
  retrospective like an outlet's.

### Fixed

- **Figures in a podcast are said with what they count.** Whatever figures
  the script left in lost their pounds and euros, and "$3bn", "the 1990s",
  "the 3rd", "7:30", "10 km" and "3-4 weeks" were read out garbled. Every
  speech engine now gets them in words.
- **Labels on the day's map no longer cover anything.** An edge's label was
  drawn at its middle, over whatever box or label was there. Each now has a
  place of its own on its edge, clear of the boxes, the arrowheads and the
  other labels, long ones wrap, and rows too tight for theirs move apart.
- **A briefing downloads as `.md` in Firefox.** It was saved as `.md.md`.
  Thanks to Kendall Sutton
  ([#58](https://github.com/yogthos/newsroom/pull/58)).

## v0.16.1 — 28 November 2026

### Fixed

- **A step cut short no longer takes the day page down.** A briefing whose
  step was left with a bare `**` where its hook should be made `/day/...`
  answer 500. A bold line with nothing in it is now read as nothing, and
  the step shows its title without a hook.
- **The speech engine builds again.** ONNX Runtime's GitHub releases are
  gone, so its small engine fetches the same 1.31.0 build from NuGet.

## v0.16.0 — 17 November 2026

### Added

- **A style check reads the briefing before it's filed.** It lists the
  sentences with a tell of machine writing that a pattern finds reliably:
  dashes and semicolons, not-X-but-Y contrasts, stock words like pivotal,
  staged openers and -ing tails. They go back to the analyst with the
  critic's problems in the same revision, and the check still runs when the
  critic fails. It runs under `:critique-briefing`.

### Changed

- **The briefing and the digest read less like a model wrote them.** The
  default prompts' style rules now cover the habits that give machine prose
  away, taken from the humanizer skill: contrast framing, one-line closers,
  staged openers, inflated significance, the words models overuse, -ing
  tails, vague links, unnamed experts and stacked hedges. A last read checks
  for the ones that most often survive a draft. A prompt that was never
  edited moves to the new default on the next start.

### Fixed

- **The server answers again on a current jolt.** jolt v0.8.27 changed
  `jolt.ffi/write-array`, so the HTTP server sent nothing back to any request,
  and jolt-lang/time v0.0.11 no longer loaded at all. lev moves to v0.3.6,
  which brings a ring-chez-adapter that writes the new way, and jolt-lang/time
  is pinned to v0.0.17.

## v0.15.0 — 5 November 2026

### Added

- **A day reads as a page built around its map.** A headline cover with the
  forces in play; what changed, the risks and the outlook; the day's events
  as cards scrolling over the map, each bringing its own piece on, with a
  press on a piece saying what it pushes on and the reports behind it; the
  analysis; and a footer of what held, the base case's odds with what would
  confirm or overturn it, and the calendar. Days written before the steps keep
  their one diagram in their analysis.
- **A provider's User-Agent can be set.** `:user-agent` on a provider, or
  the User-Agent field on the config page, is what its calls name
  themselves as, for an endpoint that wants a client of its own named.

### Changed

- **The briefing says each thing once.** The default prompt drops "The
  trends": what happened is told in the steps and the analysis keeps to why
  and where it leads. A prompt you've edited is left as it is, and draws the
  old page until it asks for steps; reset it on the config page to take this.

### Fixed

- **A citation whose address has spaces is still a link.** A feed can give
  one, and it showed on the page as raw markdown, in days already stored too.
- **The desk says when a briefing is filed.** It went on saying the briefing
  was being revised for the minutes spent on the notes and projections after.
- **A broken plugin says what broke.** The config page and the log gave only
  the syntax error wrapped around it, naming the file and not the cause.
- **A page's scripts can't go stale at a plain address.** A file asked for
  with no version in its address was cached for good too; now only a versioned
  one is.
- **Model calls name themselves.** A call sent no `User-Agent`, and some
  providers' CDNs refuse a request that names nothing: Nous Portal answered
  every call with a 403 challenge page. Every call, streamed or not, now
  goes out as `newsroom (+https://github.com/yogthos/newsroom)` unless its
  provider says otherwise, and the rest of newsroom's requests (feeds,
  search, pages) name jolt's client, from http-client v0.1.5.
- **A reader who can't run a newsroom isn't offered to.** `newsroom.ui/*may-run?*`,
  true unless an app built on newsroom binds it false for a reader who only
  reads, hides the desk's Gather, Cancel and Run-again buttons and the
  empty day's pointer to them; the desk still shows the runs. Those buttons
  used to show for such a reader and do nothing, the server refusing them.
- **A provider named with a space no longer breaks the settings.** Its
  name is kept as a keyword, and `GLM 5.3 Thinking` read back as `:GLM`,
  `5.3` and `Thinking`, which the jolt v0.14.0 is built with refuses as a
  duplicate key, so the server stopped at startup. A provider's name now
  has to be one word, like `glm-thinking`, and the config page says so.
  A setting that wouldn't read back as it is isn't saved at all, and one
  already stored that can't be read takes its default with a line on
  stderr, rather than stopping the server; it stays stored until that
  setting is saved again.
- **The screening's result reaches the server's log.** A run's own log
  keeps only its last 60 lines, which a day's later stages push the
  screening out of, so each run also prints how many reports it screened,
  how long it took and how many it left out, or why it couldn't, for
  `journalctl` and the like.

## v0.14.0 — 15 October 2026

### Added

- **Screening the soft news out before the desk sorts.** `:screen-threshold`
  has TinyDecide, a 6 MB model run in-process through lev, leave out the
  reports it reads as entertainment, lifestyle, sport or shopping rather
  than serious news, so the desk isn't paid to sort them. Off by default;
  0.3 is a careful start. A report continuing a storyline is always kept.
  The model is built into the binary, so nothing is downloaded. It needs
  lev's kernels, which `jolt lev` builds, and a BLAS (OpenBLAS on Linux);
  without them, as on Windows, every report goes to the desk.

- **A restart picks up where the server left off.** What the desk and the
  podcast worker do is kept in the database as it goes, the run's log
  included, so after a restart, a crash or a stop, each reader's sidebar
  says how their last run and podcast went rather than starting idle.
  - A day or digest is stored with the steps that follow from it (its
    mentions and trends, the notes, the projections, the retrospective,
    the podcast), and each is struck off once done, so a restart between
    the two finishes them, cheaply with the answers kept, rather than
    leaving the day without its notes.
  - Podcasts being made or waiting are queued again.
  - A run or digest cut short before it was stored is not run again
    unasked: the desk says it was cut short and offers a button to run it
    again. A scheduled run still catches up at start as before, after
    what is being finished.

  Signing out has no part in any of it; a reader's runs, podcasts and
  schedule carry on.

### Fixed

- **A bearer token another app was given no longer reads as its user.**
  Newsroom took any access token the sign-in server said was active, so
  any app a reader had signed in to with that server could send its own
  token here and act as them. Only a token issued to newsroom's client
  (or to one of `:oauth :token-clients`), and bound to no other audience,
  is taken now. Checking that needs introspection, so a public client
  takes no bearer tokens unless `:token-clients :any` restores the old
  rule.

- **YouTube channels whose feed fails.** YouTube's channel feeds answer
  404 or 500 for many channels, which failed them with "couldn't read the
  channel". Such a channel is now read from its videos tab instead, each
  video's date taken from the player API. That tab has no Shorts.
- **Each reader's topics are their own.** The topics pane kept the
  passages picked and the conversation with the analyst in the browser
  under one key, so with several readers whoever signed in next on the
  same browser saw the last reader's. They are kept under the reader's id
  now, and signing out forgets them. Topics kept before then can't be told
  apart, so with several readers they are dropped; running for one person
  they stay where they were.
- **A closed page no longer stays on the server.** A live page's stream
  stayed subscribed to what it showed after its tab closed, whenever its
  next render came out the same, as a past day's, a storyline's or a
  digest's does when another day is stored: each kept its request, and was
  drawn again at every new briefing, for as long as the server ran. Now a
  stream lets go of everything it watched when its tab closes, and one
  whose reader has signed out ends (glimmer-datastar v0.1.5).

### Changed

- **A run sends the desk, not the sidebar.** The live pages are rendered
  by glimmer-datastar's renderer rather than hiccup2, still from hiccup.
  The desk, the podcast's line and the podcast's place in the article are
  parts of their own, so while a run reports progress the stream sends the
  desk alone where it sent the whole sidebar, every day of the history
  included, on every tick; and the article's podcast changes
  without the briefing around it being sent again.
- **Live pages render in ticks.** glimmer-datastar v0.1.3 renders every
  open page at most once a tick (`:tick-ms`, 200 here), however many
  writes landed in it, where each write used to queue a render of its own.
  A run's sources report from several threads at once and the model's
  progress streams in, so a page keeps up with a run for a fraction of the
  rendering it took. A source's result and its line in the run's log are
  now one write, so no frame shows one without the other.
- **Dependencies updated:** ring-chez-adapter v0.7.14, http-client v0.1.3,
  time v0.0.11, glimmer v0.1.6, glimmer-datastar v0.1.7, db v0.4.2,
  malli 0.20.3 and ring-core 1.15.5; ring-chez-adapter, time and ruuter
  now come through lev. A request that times out is now reported as
  `HttpTimeoutException`, and a response body is read off the wire as it
  streams.

## v0.13.0 — 13 October 2026

### Added

- **Several readers.** With `:single-user false` in `config.edn`, readers
  sign in with an OpenID Connect server, TODAQ's central-auth by default,
  and each has a newsroom of their own: settings, schedule, runs,
  briefings, digests, storylines, track record, podcasts and search. A
  browser signs in with the code flow and PKCE; a program can send the
  server's access token as a bearer token instead. Running for one person
  stays the default and needs no sign-in, and what it held is the local
  reader's, a database from before given to them when it's opened.
- **Readers share the reading.** When two readers follow the same source,
  what one run read for a day serves the other's for
  `:shared-fetch-minutes`, and a run that finds the source being read
  waits for that read. The articles read in full and the items'
  embeddings are shared too.
- **`:shared-secrets`.** With several readers, a reader's settings read
  only these secrets, and a model's key only with its own provider.
- **A knowledge graph of the news.** The sorting names each story's
  people, organisations, countries, places and markets, and each day's
  are kept. The analyst is told which of them tie several of the day's
  stories together and what changed since the last briefing, and the
  digests get the period's most prominent ones against the period before.
  `{{web}}` places it in an edited prompt.
- **An editor looks over the day.** After the sorting, one call weighs the
  day's 150 heaviest stories together, merging the ones split between two
  sorting calls and re-rating importances against the whole day.
- **Must-cover stories.** A story rated `:must-cover-importance` (8) or
  more is never cut for space, and a briefing that leaves one out is asked
  to cover it, then lists what's still missing as Also today.
- **Analysis sources.** A source's `:kind` is `:news` or `:analysis`, a
  type's shape can set the default, and YouTube channels are analysis. At
  most `:max-analysis` (12) pieces go to the analyst, each under the story
  it argues about; dossiers record them as views, never as facts, and they
  count for no coverage. Each video is credited to its channel.
- **OpenRouter.** `:openrouter` reaches almost any model with
  `OPENROUTER_API_KEY`, each by its id there, deepseek/deepseek-v4-flash by
  default (#27).
- **Z.ai.** `:zai` serves GLM through Zhipu's international endpoint with
  `ZAI_API_KEY`, and `:zai-coding` through its coding plan's.
- **Providers are plugins' to add.** Every provider is a spec in one
  registry, the built-ins included, and `plugin/defprovider` adds one. The
  config page lists them with the key each reads and whether it's found,
  and each role is picked from a dropdown of them and the aliases declared.
- **A day can be analysed again without paying for it twice.** The
  models' answers are kept for `:reply-cache-hours` (48) under exactly
  what was asked, and so is the news each source gave. Analyse again, by
  the run button once the day has run, reads the news the last run read,
  its searches included, and asks only what came out different, so a run
  that failed late, or one after a prompt was edited, costs only the steps
  that changed. Gathering again reads the sources as before (#8).
- **A provider can be tried before it's saved.** A test button on each
  built-in and each entry under Your providers asks it a one-word question
  as a run would, and says which model answered, or why it couldn't, a
  key that isn't set named before anything is sent.
- **`:reports-per-story`**, the most reports one story brings to the
  analyst, 6 by default.

### Changed

- **The config page says which providers are ready to use.** The
  built-ins are listed as such, an entry of your own is explained as only
  needed to change one or add another, and a blank field in it shows what
  its type fills in. A role's dropdown lists yours, then the built-ins,
  each with the model it asks for and a built-in marked when its key isn't
  set.
- **The day is cut by story.** Every report in the window is sorted into
  its story before anything is cut, and `:max-items` is filled a story at
  a time, heaviest first. `:max-items-per-source` is gone: it kept the
  first 12 items of each feed before anything weighed them, which dropped
  most of a day's reports, a 7% fall in the Kospi among them. A stored
  value is passed over.
- **Importance counts for more than coverage.** A story's weight is its
  importance times one plus the log of its outlets, so a major event one
  outlet carried outranks a minor one several did.
- **The sorting goes 40 reports a call.** One call over every report came
  back cut off once the day held a few hundred, and the whole sorting was
  dropped without a word.

### Fixed

- **Running a day again builds on the notes as they were before it.** The
  notes keep only their latest state, so a rerun took the notes its first
  run had written for stories from earlier briefings: the briefing was told
  the day's own news was background the reader had, and the notes got the
  day's facts twice. An earlier day run again read notes from the days
  after it, and could put a storyline's note back to that day. Each note is
  now kept as of the day that wrote it, a run reads the ones from before its
  day, and a note a later day has updated isn't touched.
- **An answer a model thought its whole budget away on is asked for
  again** with less thinking, where the provider lets it be turned down.
  A dossier call lost its four stories' dossiers this way, and the notes
  call said the answer "held nothing new" when it had been cut off.
- **Emoji survive the trip to the model and back.** jolt's characters are
  code points, which clojure.data.json, written for UTF-16, escaped wrongly
  past U+FFFF, so a headline's emoji reached the model as another
  character and a letter, a streamed reply came back the same way, and a
  reply escaping one as a surrogate pair failed to parse.
- **GLM's thinking turns off** with `thinking: disabled`, as DeepSeek's
  does; it was sent `reasoning_effort: low` instead. llama.cpp's template
  toggle no longer goes to DeepSeek.
- **A feed with a raw `&` is read whole.** libxml2 stopped at the first
  one, so Rest of World's feed, which has them in its image URLs, gave a
  single item of its twelve.
- **HTML's accented letters are decoded**, so Thanh Nien's titles read
  "có", not "c&oacute;".
- **A source's timeout fires again.** jolt 0.8.21 moved its timers to the
  monotonic clock, which ebb 0.1.3 didn't know, so a slow feed held the
  run for as long as it took. ebb is now 0.1.4.

## v0.12.0 — 10 October 2026

### Added

- **A small speech engine, for modest machines.** `:podcast-engine
  :kitten-mini` records the podcast with KittenTTS mini 0.8 instead of
  KittenTTS 2: a small model on the CPU, many times faster, through ONNX
  Runtime with espeak-ng for its phonemes, in a plugin the macOS and Linux
  releases carry. It reads no emotion or emphasis, and a
  host whose voice it lacks speaks in its deepest of the same sex. Its
  first podcast downloads about 80 MB. Startup says which speech engines
  newsroom found.

### Changed

- **The speech engine's plugins live with the other plugins.** The GPU
  plugin and the small engine are looked for in the config directory's
  `plugins/speech/`, not beside the binary, and the release carries them
  in `plugins/speech/` for copying there, so nothing but `newsroom` goes
  in a place like `/usr/local/bin`. Move a `libnewsroom_tts_gpu.so` from
  beside the binary into `plugins/speech/`.

## v0.11.0 — 9 October 2026

### Added

- **A podcast of each briefing.** Once a day is filed, two hosts talk its
  briefing through, written by the model in the way open-notebook writes
  its podcasts, an outline of the episode's segments and then the dialogue
  of each in turn, and recorded by the speech engine. The day's page plays
  it, with its transcript, and can record one for any day. It is made on
  its own after the run, since recording takes minutes, and the sidebar
  shows how far it has got. The hosts, their voices and the prompts are on
  the config page, and a `:podcast` role can give the script its own
  model. `:podcast` turns it off.
- **A speech engine of its own.** The podcasts are spoken by KittenTTS 2,
  run on the CPU inside newsroom: its speech model through llama.cpp, the
  S3 decoder it writes for ported to ggml, and LAME for the MP3. The first
  podcast downloads the model, about 2 GB. `jolt tts` builds the engine
  from a checkout, and the macOS and Linux releases carry it.
- **The GPU, when there's one.** The engine records on Metal on a Mac, and
  on Linux through a Vulkan plugin beside the binary, for NVIDIA, AMD and
  Intel GPUs, falling back to the CPU when there's no GPU or driver, or
  when the GPU gets the decoder wrong. CUDA and ROCm plugins build from a
  checkout. `:podcast-device` keeps it to the CPU.
- `:podcast-auto` decides whether a podcast is recorded as each briefing
  is filed; off, one is recorded from the day's page.

### Changed

- The Linux release is built on Ubuntu 22.04, so it runs there and on
  anything newer.
- Newsroom is licensed under the AGPL 3.0.

## v0.10.1 — 9 October 2026

### Changed

- The topics pane shows how far the analyst has got, as the desk does for
  a briefing: the words of reasoning while it thinks, then the words
  written and the section it is in.

## v0.10.0 — 9 October 2026

### Added

- **Your topics.** A + beside any paragraph of a briefing, a digest or a
  storyline adds it to a pane on the right. The analyst writes a full
  report on the topics collected there, from the sources the passages
  cite, the rest of their storylines' reports and notes, and the main
  articles read in full, and you can ask it about them afterwards. The
  answers stream in and cite their sources.

### Changed

- **What changed, risks to watch and the outlook.** The top of a briefing
  gives the bird's-eye view a reader can act on: how the day moved the
  forces in play, then the risks to watch, each with how likely it is,
  what it would hit and which way, and the signpost that would show it
  starting, then the base case and what would confirm or overturn it. The
  analysis gives the reasoning behind them without listing them again.
- **A map of forces, not of stories.** The desk's map, and the graph drawn
  from it, no longer link stories that share a topic. It builds up from
  the day's stories through the trends they push on to the structural
  forces those feed, every link naming the mechanism, whether it
  strengthens or weakens its target, how soon and how surely, and it
  follows the chains to the consequences the news hasn't reported yet.
  The forces are kept and followed from day to day like the trends.

## v0.9.0 — 9 October 2026

### Added

- **A track record.** The projections each briefing and digest makes are
  recorded, and so are the expectations outlets put forward in the reports
  the dossiers read, credited to the outlet. After each weekly and monthly
  digest, a retrospective judges the ones that have fallen due against
  what happened since: held, partly or failed, how close they came and
  why. It keeps a list of lessons from the verdicts, which the next
  briefings and digests are given with newsroom's own record. Every outlet
  is ranked within each subject by how close its calls came, since an
  outlet can read one subject well and another badly, and the analyst sees
  an outlet's record on a subject next to what it expects. The rankings,
  lessons and verdicts are at `/record`. `:retrospective` turns it off, and
  a `:retrospective` role can give it its own model.

### Changed

- **A briefing built around its analysis.** The daily briefing has three
  parts in place of six: what changed since the last one and how it moves
  the forecasts, the analysis of why things are moving and where they lead,
  and the trends that bear it out. The domain sections retold the same
  stories the connections and outlook went over again. Each briefing is
  also given the forecasts still open, and says which way the day moved
  the ones it bears on.

### Fixed

- **Prompts stuck on an old default.** The prompts are copied into the
  database on first start, so an install kept whatever default it began
  with, and later improvements to the defaults never reached it. A stored
  prompt that is still an earlier default, unedited, is now brought up to
  the current one at start. An edited one is left alone.

## v0.8.5 — 8 October 2026

### Fixed

- **https on Windows.** Every https request failed with `TLS handshake
  failed (SSL_get_error=1)`, models and feeds alike. The OpenSSL in the
  Windows archive looked for CA certificates only where MSYS2 keeps them on
  the machine it was built on. It now reads the Windows certificate store
  (jolt-lang/http-client v0.1.1), and a failed handshake says why, like an
  expired certificate or a hostname mismatch. The release's smoke test now
  reads an https feed, so a build that can't is caught before it ships.

## v0.8.4 — 6 October 2026

### Added

- **Search.** The sidebar has a search box that looks through the
  briefings, the digests, every source gathered for a day, and the
  storylines' notes and facts. Words match by their stem and as a prefix,
  a quoted phrase matches in order, and a misspelt word also matches the
  words a letter or two off from it, with the page saying which. Results
  are ranked by bm25 or listed newest first, and can be narrowed to one
  kind. The index is sqlite's FTS5, kept up to date as days, digests and
  notes are saved and pruned, and built on the first start for an
  existing database.

### Changed

- **Briefings live only in the database.** Briefings and digests are no
  longer also written out to `briefings/`. On the first start the files
  there are moved into the database, any it doesn't already have
  included, and the folder is kept as `briefings.bak`. A day's markdown
  is still at `/day/YYYY-MM-DD.md`.

## v0.8.3 — 5 October 2026

### Changed

- **Each part of the briefing says something new.** The default prompt
  gives every part its own job: the overview names the day's main
  developments without their detail, the domain parts tell each story in
  full once and leave projections to the outlook, "How it all connects"
  points back to the events instead of retelling them, and the outlook
  starts from what comes next rather than recapping the day. The digest
  prompt gets the same rules. The critic has a new kind of problem,
  `repeated`, for a passage that retells what an earlier part already told,
  and the analyst cuts it or brings it down to a reference back. A prompt
  already saved keeps its text, so use "Reset to default" on the config
  page to pick up the new one.

## v0.8.2 — 5 October 2026

### Added

- **A critic checks each briefing.** Once the analyst has written the day's
  briefing, a critic reads it against the sources and against the material
  facts, and lists the claims that don't hold up: a plan an actor has no
  means to carry out, an interested claim taken at face value, a
  fact the sources don't carry, or reasoning that doesn't follow. When it
  finds any, the analyst rewrites the briefing with them fixed. A critic or
  a revision that fails leaves the draft as it was. `:critique-briefing`
  turns it off, a `:critic` role gives it its own model, and its prompt is
  `:critic-prompt`.

## v0.8.1 — 5 October 2026

### Added

- **Windows builds.** A release carries an x86_64 Windows archive, with the
  sqlite, libxml2, OpenSSL and zlib DLLs it loads beside `newsroom.exe`, and
  the test suite runs on Windows too. It needs Windows 10 or later, and jolt
  0.8.16 or later to build.

### Changed

- **Briefings say what's new.** The model gets the whole previous briefing
  rather than its overview, and the reports on stories that briefing cited
  are marked as already in it. It's told to give the room to what moved
  since then, keep a running story that didn't move to a line at most, and
  check yesterday's projections against what happened.
- **Digests build on what came before them.** A weekly digest reads the
  week's daily briefings and follows how events evolved across them, and a
  monthly digest reads the month's weekly digests, with the overviews of
  any days they don't cover. The digest prompt has a `{{briefings}}` place
  for them.

### Fixed

- **secrets.edn on Windows.** The check that only its owner can read the
  file is skipped where the file system has no POSIX permissions, which
  used to stop the start.

## v0.8.0 — 5 October 2026

### Added

- **A YouTube plugin.** `plugins/youtube` follows channels by handle,
  channel ID or address. When a channel has published in the last few days,
  its latest video is read for its transcript, through the same API
  YouTube's apps use, with no key. The video is an item like any other, and
  its transcript goes to the desk as its full text, so the dossier on its
  story is written from what was said rather than from the description.
- **An item's own text.** A plugin's item can carry `:text`, its full text,
  which the desk reads in place of fetching the page at its URL.
- **Plugins on the config page.** The Plugins section lists every plugin
  found at startup, the source types each adds, and why one failed to load,
  with a field for each setting a plugin declares, whether or not it has
  been set yet.
- **A source's own lookback.** `:lookback-days` on a source, or on a source
  type's shape, overrides the run's for that source's items, for a source
  that publishes every few days rather than every day.

## v0.7.0 — 4 October 2026

The briefing is no longer written from the raw reports in one pass. A desk
works the day over first, in stages, each a narrower model call: it sorts
the reports into stories, reads the main ones in full, writes a dossier on
each from its reports alone, and maps the trends running through the day
and how the stories drive one another. The analyst then writes from the
dossiers and the map, with the numbered sources to cite.

### Added

- **Stories.** `:group-stories` (on by default) has the model sort the
  day's reports into stories, the reports on one event from different sides
  together and related events apart, each with a neutral title, an
  importance from 1 to 10 and a status. A story's reports share a storyline
  and are ranked together: their outlets are summed and the weight scaled by
  the importance. Reports that aren't news at all, like index pages and
  adverts, are left out. The analyst sees a story's reports listed together
  under its title.
- **Full text.** `:read-articles` (default 3) reports of each dossier's
  story, one an outlet, are read from the outlet's page, its structured data
  or its paragraphs. A page behind a paywall keeps its feed summary.
- **Dossiers.** `:dossier-stories` (default 20) of the day's top stories get
  a dossier, written a few stories a call from their reports alone: the
  salient facts with their citations, a fact citing no report of its story
  dropped; the actors with their stated positions and their interests; the
  accounts that disagree; how outlets frame the story; what the reports
  leave out; the forces it is an instance of; and why it matters. A report a
  dossier covers comes to the analyst without its summary.
- **The map.** `:connect-stories` (on by default) has the model map, from
  the dossiers, the trends running through the day and the links of cause
  and effect between stories, each with its mechanism and how sure the
  evidence makes it. A trend continues one of the days before by name, so
  trends are followed from day to day. The briefing's graph is drawn from
  the links, a link the evidence is least sure of dashed, and put at the
  start of "How it all connects". A briefing whose prompt still asks it to
  draw its own keeps its own.
- **Trends in the research and the digests.** The researcher looking for
  precedents is given the day's trends, and the digests the trends followed
  through the period, how long each ran and which way it moved. `{{trends}}`
  places them in the precedent and digest prompts.
- **Gap searches.** The dossiers say what the reports leave out, with a
  search that could find it, and up to `:gap-searches` (default 6) of those
  searches are run. What they find joins the sources, marked with the gap it
  was found for.
- **A status on the notes.** A storyline's note says whether it is
  developing, escalating, de-escalating, concluding or static, and the notes
  are updated with the dossiers' facts.
- **A `:desk` role** gives the desk's work its own model; the analyst's when
  it's left out.
- **Resetting a prompt.** Each prompt on the config page has a button that
  fills in the default packaged with newsroom, and says whether the saved
  prompt is that default. Nothing changes until the form is saved, so a
  prompt can be looked over, or parts of an old one carried across, first.
- **secrets.edn.** Keys can be kept in `secrets.edn` in the config directory,
  a map from each key's name to its value, instead of being exported in the
  shell that starts newsroom. Whatever names a key, `:api-key-env`, a
  `${VAR}` in a provider or a plugin's settings, or a built-in name like
  `DEEPSEEK_API_KEY` or `EXA_API_KEY`, finds it there when the environment
  doesn't have it; the environment wins when both do. The first start
  writes an empty one, readable only by its owner; after that it is read
  once at startup and never reaches the database or the export. Newsroom
  won't start if users other than its owner can get at it, or if it isn't a
  map of strings, and the error doesn't repeat what's in it.

### Changed

- The default prompts ask the analyst to build on the desk's work. A prompt
  already saved in the settings is left alone: the dossiers and the map go
  just before its sources, through `{{analysis}}`, and it goes on drawing its
  own graph until it is reset to the default, or changed to use `{{graph}}`
  as the default does.
- **The item cap is per outlet.** `:max-items-per-source` now caps each
  outlet within a source, by the outlet its items are credited to, rather
  than the source as a whole. A source that reads one feed is unchanged; a
  search whose queries credit outlets, or a plugin that reads many feeds
  through one source, gives each outlet its own share instead of 12 between
  them.

## v0.6.0 — 3 October 2026

Before the analyst writes the briefing, a researcher grounds it in history.
It reads the day's stories together, with how long each has run and the
note on its storyline, to see the trends running through the day, and looks
first for past periods when a similar combination of trends came together
and how they resolved, then for earlier events like single stories. It
searches over a few rounds, reading what each round finds before it searches
again, then picks the results that show how today's situation may develop,
with a note on each: what happened, how long it took, how it resolved, and
how today differs. Its picks join the day's sources as precedents, numbered
after today's, tied to the stories they bear on, cited like any other and
stored with the day, notes and all. The analyst is told to build its
projections on them.

### Added

- **Historical precedents.** `:precedent-searches` (default 12) is the most
  searches the researcher may run, over at most four rounds; blank on the
  config page turns the research off. The precedents take no part in the
  storylines or their ranking: they are background, not stories that ran,
  and they don't count as told when the next day's stories are checked
  against the last briefings. A failed search or model call is logged and
  the day is analysed without precedents rather than lost.
- **The researcher's prompt**, `:precedent-prompt`, is edited on the config
  page with the others. Its default is `resources/defaults/precedents.md`.
- **A `:research` role** gives the research its own model; the analyst's
  when it's left out.
- **The day page** shows each precedent's note and links the stories it
  bears on.

### Changed

- **writ** is at v0.1.2 for the spec check.

- **The default prompts are stored in the database** the first time
  newsroom starts without them, so the config page holds each one to edit.
  A prompt already saved is left alone.
- **The briefing's prompt** tells the analyst to ground its projections in
  the precedents and cite them.

## v0.5.0 — 3 October 2026

Everything that can change while newsroom runs now lives in its database and
is edited on a config page, where it takes effect without a restart. Sources
are checked as they're added and read with timeouts and retries of their own.
`config.edn` keeps only where the page is served and the database kept; an
existing setup is moved over at the first start.

### Added

- **A config page.** `/config`, linked from the sidebar, shows every setting
  with a note on what it does and saves them to the database, where they take
  effect at once: the next run, the plugins and the schedule all pick them up
  without a restart. Sources, providers, roles, plugin settings and both
  prompts are edited there too.
- **Source and plugin shapes.** A source type declares the fields its sources
  take, which the config page shows as a form, a reddit source's subreddits as
  a list to add to, say. Plugins declare theirs with a map in `defsource`, and
  their settings with `defsettings`. Keys a shape leaves out can still be set
  as EDN.
- **Import and export.** The config page exports the settings as EDN in
  `config.edn`'s form, and imports them from a file or pasted text, checked as
  a save is. An old `config.edn` imports as it is; the keys it names replace
  the settings, and `:host`, `:port` and `:db` are passed over. An import is
  checked against a malli schema generated from the fields and shapes.
- **Timeouts and retries per source.** A request that fails for a passing
  reason (429, 408, 5xx, a dropped connection) is retried after the server's
  `Retry-After` or `x-ratelimit-reset`, else a doubling wait, while it still
  fits in the source's time. `:source-timeout-ms`, `:source-retries` and
  `:source-retry-wait-ms` set it for every source; a source's own
  `:timeout-ms`, `:retries` and `:retry-wait-ms` override them, and a plugin's
  shape can give its type a `:policy` in between. Reddit sources get 90s and
  a retry, enough to sit out reddit's once-a-minute limit. Web search's own
  one-off retry is folded into this.
- **Testing a source.** Every source on the config page has a test button
  that reads it as a run would, within the source timeout, and shows the
  headlines it found or why it failed, without saving anything.

### Changed

- **Prompts are Selmer templates.** `{{date}}`, `{{sources}}`, `{{previous}}`
  and the digest's variables work as before, and tags like `{% if previous %}`
  now work too. A template Selmer can't read is refused when it's saved.
- **Ring middleware and ruuter routes.** The handler is a ruuter route table
  under ring-core's params middleware, with the adapter's multipart middleware
  for uploads, in place of hand-matched paths and hand-parsed query strings
  and forms.

- **Settings live in the database.** `config.edn` keeps only `:host`, `:port`
  and `:db`. At startup, any other key in it is moved into the database, as are
  `prompt.md` and `digest.md`, with the old files kept as `.bak`, so an
  existing setup carries over by itself.

## v0.4.0 — 2 October 2026

Briefings now remember stories across days, rank them by how widely and how
long they've been covered, keep a running note on each storyline, and roll the
stored days up into weekly and monthly digests.

### Added

- **Near-duplicate collapsing.** Stories from different outlets whose headlines
  and summaries embed within `:dupe-threshold` (0.62) are folded into one
  source that credits the other outlets. The embeddings come from
  potion-mxbai-128d-v2, bundled in `resources/embed` and run in-process, with
  no model server.
- **Storylines and ranking.** Each day's items are linked by embedding to the
  storylines of the last `:trend-days` (7), within `:story-threshold` (0.6).
  An item's weight is the outlets carrying its story today plus those on
  earlier days, an earlier day counting half as much every `:half-life-days`
  (2). The heaviest stories come first in the prompt with a coverage line, and
  are the last cut by `:max-items`.
- **Story notes.** After each briefing, one more model call keeps a running
  note on every storyline the briefing cited: a stable title, where it stands,
  and up to `:story-notes` (12) dated facts, each tied to the report it came
  from. The next briefing gets the notes of the stories still running as
  background. A `:notes` role can give the job a cheaper model.
- **Weekly and monthly digests.** Once a week (Monday to Sunday) or a month is
  over, a digest is written from its days: the storylines ranked by coverage
  and labelled emerging, persistent, fading or steady against the four periods
  before, citing the facts in their notes, with each day's standfirst.
  `digest.md` is their prompt, `:digests` chooses which run, and
  `:digest-stories` (15) is how many storylines one is given. A missing digest
  can be written from its page.
- **New pages.** `/week/YYYY-Www` and `/month/YYYY-MM` for digests (with
  `.md` versions), `/stories` for every storyline, and `/story/DAY/N` for one
  storyline's summary, timeline of facts and coverage by day.
- **Sidebar.** Storylines, then Monthly, Weekly and Daily sections, a
  standfirst under each day, and feed health on the desk: each source's last
  success and how many times in a row it has failed.
- **Standfirsts.** The briefing opens with a one-sentence `>` blockquote,
  stored as the day's standfirst and shown in the archive.

### Changed

- A story told in any of the last `:seen-days` (3) briefings is left out of
  today's, not only one from yesterday's. Collapsed copies count as told too.
- Outlets are counted by publisher domain, so one publisher's several feeds
  count once, and a story whose dateline names a wire agency, like
  `WASHINGTON (AP) —`, counts as the agency's however many outlets reprint it.
- The daily prompt explains the coverage lines, and that a story many outlets
  carry or that keeps coming back deserves more weight.
- Each source's coverage, the story notes and the standfirsts are kept four
  months longer than `:keep-days`, so a month's digest can always be compared
  with the four months before it.
- The stylesheet and diagram script are files under `resources/public`.
- `dev/make-embed-model.clj` packages the embedding model with jolt, replacing
  the Python script.
- The user agent is `newsroom/0.4`.

### Upgrading

The database gains its new tables and columns on first start. Days stored
before this release get storylines worked out from their stored headlines the
first time a run or a digest reads them, which can take a few minutes once.
Story notes start with the first briefing after the upgrade, and the
Storylines section appears in the sidebar then. `config.edn` needs no
changes, since every new key has a default; `examples/config.edn` documents
them. `digest.md` is written to the config directory on first start.

## v0.3.0 — 1 October 2026

### Added

- `:run-every-hours` (24 by default) sets how far apart runs are after
  `:run-at`. Wake times come from the clock, so they don't drift. A wake
  missed while the machine slept is skipped, and a wake only gathers when the
  day's briefing is at least an interval old.
- Each briefing builds on the last. Stories that were in the previous briefing
  are left out, matched by canonical URL or by headline. The model gets that
  briefing's overview as what's already established, at `{{previous}}` in the
  prompt or just before the sources.

### Changed

- The user agent is `newsroom/0.3`.

## v0.2.1 — 30 September 2026

### Added

- The README documents `NEWSROOM_HOME` and a systemd unit for running
  newsroom as a service.

## v0.2.0 — 30 September 2026

### Added

- `:host` chooses the interface the server listens on. It defaults to
  loopback; `"0.0.0.0"` serves the page to other machines.
- Plugins are folders of namespaces under `plugins/<name>`, written against
  `newsroom.plugin` (`defsource`, `defname`, `config`, `get-json`/`post-json`,
  `fetch-text`, `parse-xml`, `page-meta`, `item`, `emit!`), with settings
  under `:plugins` in `config.edn` and `"${VAR}"` strings read from the
  environment. A single `plugins/*.clj` still loads.
- A reddit plugin that follows each post to the article it links, reading
  several subreddits in one request to stay within reddit's rate limit, and a
  Slack plugin that reads a channel. Both ship with the release, and the smoke
  test checks they load.

### Fixed

- A page read over plain http at a LAN address didn't update when a run
  finished, because the tab id needed a secure context.

## v0.1.0 — 30 September 2026

The first release: a daily news briefing on jolt.

- Gathers the day's items from RSS and Atom feeds, Exa web search and
  scraped front pages, dedupes them, and has an LLM write a cited briefing on
  politics, economics and science and technology and how they drive each
  other.
- Days are stored in sqlite and as markdown files, and served as a live page
  with an archive, a run log and zoomable mermaid diagrams.
- Providers for DeepSeek, GLM, OpenAI, Ollama and local OpenAI-compatible
  servers, with the config, prompt and plugins in `~/.config/newsroom`.
- `examples/config.edn` shows every source type and provider.
- Release builds for macOS and Linux.
