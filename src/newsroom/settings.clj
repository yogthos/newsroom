(ns newsroom.settings
  "The settings: everything about newsroom that can change while it runs,
  kept in the database and edited on the config page. config.edn keeps only
  the static keys (see newsroom.config).

  Each setting is described by a field, as a source's are (see
  newsroom.sources/shape): its :key, :type, what it does in :doc, and
  whether it may be nil, :nullable?, which turns a feature off. A setting
  left blank on the page is left out, and so takes its default.

  The page is a plain form. A field's name is the path to its value, its
  parts joined by dots, so sources.3.subreddit.0 is the first subreddit of
  the fourth source. A list's indices only order its entries, which lets
  the page add one under any fresh number. `from-form` reads the form back
  into settings, every value its field's type, and says what is wrong with
  any that isn't.

  Settings can also be exported as EDN, in config.edn's form, and imported
  from it. An import is checked against `schema`, a malli schema made from
  the same fields the page shows, then read through the form, so it is
  checked as a save is too."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [newsroom.config :as config]
            [newsroom.llm.provider :as provider]
            [newsroom.llm.providers :as providers]
            [newsroom.plugin :as plugin]
            [newsroom.sources :as sources]
            [newsroom.store :as store]
            [newsroom.template :as template]
            [newsroom.tts :as tts]))

;; --- what there is to set ----------------------------------------------------------

(def sections
  "The settings, in the order the page shows them, under their headings.
  A section with a :kind instead of :fields is one of the structured ones:
  :sources, :models or :plugins."
  [{:title "Schedule"
    :fields [{:key :run-at :type :string :nullable? true :pattern #"([01]?\d|2[0-3]):[0-5]\d" :default "07:00"
              :doc (str "The local time, as HH:MM, the briefing is gathered at while the server is up. "
                        "Blank turns the schedule off, leaving the button in the sidebar.")}
             {:key :run-every-hours :type :number :min 0.01 :default 24
              :doc (str "How many hours apart the runs are after the first. A run re-gathers the day only "
                        "when its briefing is that old, so 24 gives one a day and 6 refreshes it through the day.")}]}
   {:title "Gathering"
    :fields [{:key :lookback-days :type :int :min 0 :default 1
              :doc (str "Items dated more than this many days before the briefing's day are skipped. "
                        "Undated items are always kept, and so are items dated the day after.")}
             {:key :max-items :type :int :min 1 :default 180
              :doc (str "The most reports the analyst is given. Every report of the day is sorted into its "
                        "story first, and the day is cut a story at a time, the heaviest kept: the most "
                        "important and most widely carried.")}
             {:key :reports-per-story :type :int :min 1 :default 6
              :doc (str "The most reports one story brings to the analyst. The rest are credited to it, so "
                        "they count as told and their outlets as carrying it.")}
             {:key :max-analysis :type :int :min 0 :default 12
              :doc (str "The most pieces of analysis, from the sources whose kind is analysis, the analyst is "
                        "given: each under the story it argues about, two a story at most, the most important "
                        "stories' first. They frame the facts the reporting carries and aren't counted as "
                        "coverage. 0 gives none.")}
             {:key :must-cover-importance :type :int :nullable? true :min 1 :max 10 :default 8
              :doc (str "A story the desk rates this important, 1 to 10, is never cut for space, and a "
                        "briefing that leaves one out is asked to cover it. Blank lets every story be cut.")}
             {:key :seen-days :type :int :min 0 :default 3
              :doc (str "A story told in any of this many past briefings is left out of today's, so one "
                        "dropped for space yesterday is not retold today.")}
             {:key :source-timeout-ms :type :int :min 1000 :default 30000
              :doc (str "How long one source may take, in milliseconds, retries and all, before the run goes "
                        "on without it. A source, or its type, can set its own.")}
             {:key :source-retries :type :int :min 0 :default 1
              :doc (str "How many times a request that failed for a passing reason, like a rate limit, an "
                        "overloaded server or a dropped connection, is tried again. A source, or its type, "
                        "can set its own.")}
             {:key :source-retry-wait-ms :type :int :min 0 :default 2000
              :doc (str "How long to wait before trying again, in milliseconds, doubling each time, when the "
                        "server doesn't say how long it wants. A wait that wouldn't fit in the source's "
                        "time isn't waited out.")}]}
   {:title "Storylines"
    :fields [{:key :dupe-threshold :type :number :nullable? true :min 0 :max 1 :default 0.62
              :doc (str "Stories from different outlets whose titles and summaries embed this close (cosine "
                        "similarity) are collapsed into one source, the other outlets noted on it. "
                        "Blank turns collapsing off.")}
             {:key :story-threshold :type :number :nullable? true :min 0 :max 1 :default 0.6
              :doc (str "An item this close to the sources of a story from the last trend days continues "
                        "that story, and stories are ranked by how widely and how long they've run. "
                        "Blank stops the following.")}
             {:key :trend-days :type :int :min 1 :default 7
              :doc "How many days back a story is followed."}
             {:key :half-life-days :type :number :min 0.01 :default 2
              :doc "An earlier day's coverage counts half as much every this many days."}
             {:key :story-notes :type :int :nullable? true :min 1 :default 12
              :doc (str "The most dated facts kept in the running note on each storyline a briefing cites. "
                        "The notes cost a model call a day; blank turns them off.")}
             {:key :precedent-searches :type :int :nullable? true :min 1 :default 12
              :doc (str "Before the briefing is written, a researcher searches the web for earlier events "
                        "like the day's stories, in a few rounds, reading what each round finds before the "
                        "next, and picks the ones that show how today's may develop. They join the sources "
                        "as precedents, for the analyst to ground its projections in and cite. This is the "
                        "most searches it may run; blank turns the research off.")}]}
   {:title "Analysis"
    :fields [{:key :reply-cache-hours :type :int :min 0 :default 48
              :doc (str "How long the models' answers are kept to reuse, in hours: a run that asks what an earlier "
                        "one asked, as running a day again does for every step whose reports and notes came out "
                        "the same, takes the answer it got rather than paying for it again, and Analyse again "
                        "reads the news the day's last run read, kept as long, so only what changed is asked. "
                        "0 asks every time.")}
             {:key :screen-threshold :type :number :nullable? true :min 0 :max 1 :default nil
              :doc (str "Before the desk sorts the reports, a small model on this machine, TinyDecide, asks of "
                        "each whether it's serious news about world affairs or the economy, or entertainment, "
                        "lifestyle, sport or shopping, and one it gives less than this chance of the first is "
                        "left out, so the desk isn't paid to sort it. 0.3 leaves out about a fifth of the soft "
                        "reports and lost none of the news when it was tried; 0.4 about half, and one report "
                        "of news in forty. A report following a storyline is always kept. It runs on the CPU, "
                        "about 40 ms a report, its 6 MB model built into newsroom, and on Linux needs OpenBLAS; on "
                        "Windows it can't run. Blank turns it off.")}
             {:key :group-stories :type :boolean :default true
              :doc (str "Before the briefing, the model sorts the day's reports into stories, the reports on one "
                        "event from different sides together, and gives each an importance, a status and the people, "
                        "organisations, countries, places and markets it's about, kept as a knowledge graph. A "
                        "story's reports share its storyline and are ranked together, by its importance and its "
                        "coverage, and reports that aren't news are left out. A call for every 40 reports, the "
                        "reports on one subject together, and one more for an editor to weigh the day's heaviest "
                        "stories together.")}
             {:key :dossier-stories :type :int :nullable? true :min 1 :default 20
              :doc (str "How many of the day's top stories get a dossier, written from their reports alone: "
                        "the salient facts with their citations, the actors' positions and interests, where "
                        "accounts disagree, how outlets frame it, what's missing, the forces it shows and why "
                        "it matters. The briefing is written from the dossiers. A call for every four stories; "
                        "blank turns the dossiers off, and the map and the gap searches with them.")}
             {:key :read-articles :type :int :min 0 :default 3
              :doc (str "How many reports of each dossier's story are read in full from the outlet's page, "
                        "one an outlet, rather than from the feed's summary. A page behind a paywall keeps "
                        "its summary. 0 reads none.")}
             {:key :connect-stories :type :boolean :default true
              :doc (str "From the dossiers, the model maps the trends running through the day, following each "
                        "from the days before, and the links of cause and effect between the stories. The "
                        "briefing builds on the map and its steps draw their pieces of it, and the trends "
                        "guide the precedent research and the digests. One model call.")}
             {:key :gap-searches :type :int :nullable? true :min 1 :default 6
              :doc (str "The dossiers note what the reports leave out, with a search that could find it. This "
                        "is how many of those searches are run; what they find joins the sources. Blank "
                        "turns them off.")}
             {:key :critique-briefing :type :boolean :default true
              :doc (str "Once the briefing is written, a critic reads it against the sources and the material "
                        "facts, and lists the claims that don't hold up: plans an actor has no means to carry "
                        "out, interested claims taken at face value, facts the sources don't carry and "
                        "reasoning that doesn't follow. A style check also lists the sentences that read as "
                        "machine-written, such as dashes, not-X-but-Y contrasts and stock words like pivotal. "
                        "When either finds any, the analyst rewrites the briefing with them fixed. One model "
                        "call, two when there is something to fix.")}]}
   {:title "Digests"
    :fields [{:key :digests :type :keywords :options [:week :month :year] :default [:week :month :year]
              :doc (str "The digests written once a week (Monday to Sunday), a month or a year is over, ranking "
                        "its storylines and saying which are emerging, persistent or fading.")}
             {:key :digest-stories :type :int :min 1 :default 15
              :doc "How many storylines a digest is given."}
             {:key :retrospective :type :boolean :default true
              :doc (str "Each briefing's and digest's projections are recorded, and so are the expectations the "
                        "outlets put forward in the reports the dossiers are written from. After each digest, the "
                        "ones that have fallen due are checked against what happened, with how close they came "
                        "and why, and lessons are kept from them. The briefings and digests are told the lessons, "
                        "and every outlet is ranked within each subject by how its calls went, shown on the track "
                        "record page. A model call a briefing, and a few a digest.")}]}
   {:title "World model"
    :fields [{:key :world-model :type :boolean :default false
              :doc (str "Once a briefing is filed, the model codes its reports into events, who did what to "
                        "whom and where, and a statistical model of the world's events learns from them how "
                        "cooperation, protest, coercion and violence between countries, within them, in each and "
                        "in each region drive each other. Every reader's runs feed the one model, and a report "
                        "is coded once, whichever run reads it first. A model call for every ten reports. Once "
                        "a week it has learned, its outlook for the next quarter is simulated, which the "
                        "briefings weigh against the reporting and the World outlook page shows. Each quarter's "
                        "outlook is scored once the quarter is over, which recalibrates it, and its likeliest "
                        "escalations are recorded as its projections, for the track record to judge like an "
                        "outlet's.")}
             {:key :world-seed :type :string :nullable? true
              :default "https://github.com/yogthos/bayesian-news-model/releases/download/v0.1.0/bnm-event-seed-v0.1.0.bnm"
              :doc (str "Where the model starts from: bayesian-news-model's pretrained snapshot, a model trained "
                        "on decades of GDELT, ICEWS and POLECAT, as a URL, fetched once, or a path. It's loaded "
                        "into the database the first time the model learns, when there is no model yet. Blank "
                        "starts it empty, to learn from the news alone.")}
             {:key :world-seed-sha256 :type :string :nullable? true
              :default "24954337c5a524d6d75ed44d2949bf8791b39c2b3370627d1f3a33e6762f3bc7"
              :doc (str "The snapshot's SHA-256, as its release lists it. A snapshot that doesn't match isn't "
                        "loaded, and a download that doesn't match is deleted. Blank skips the check.")}
             {:key :world-min-expected-rise :type :number :min 0 :default 1.0
              :doc (str "How much the model must expect a place's activity to rise, in its normalized units, "
                        "for an escalation to be listed in the briefings, the World outlook page or its "
                        "projections. Its units scale the counts by how much each source reports, so one is "
                        "not one event. 1 leaves out a quiet place drifting back from an unusually quiet "
                        "quarter; 0 lists every escalation.")}
             {:key :world-sims :type :int :min 10 :max 2000 :default 200
              :doc (str "How many times the outlook is simulated. 200 takes a few minutes over the whole world, "
                        "on its own once the briefing is filed; 50 is enough for a rough ranking.")}
             {:key :onset-world :type :string :nullable? true :default nil
              :doc (str "The directory of a governed onset world (a bnm world store), which a separate monthly "
                        "job steps; newsroom only reads it. The monthly and yearly digests are told its "
                        "country-year forecasts for the kinds its status clears, against the world the "
                        "previous digest read. Blank leaves it out.")}]}
   {:title "Podcast"
    :fields [{:key :podcast :type :boolean :default true
              :doc (str "The model writes a podcast of a briefing, the two hosts below talking it through, "
                        "and the speech engine records it, for the day's page to play. It needs the speech "
                        "engine, and runs on its own, since recording takes minutes. Two model calls and one "
                        "for each segment. Off, there are no podcasts.")}
             {:key :podcast-auto :type :boolean :default true
              :doc (str "Record the podcast as soon as each briefing is filed, so it's ready by the time "
                        "you read it. Off, a podcast is recorded only from the day's page.")}
             {:key :podcast-engine :type :keyword :options [:kitten-2 :kitten-mini] :default :kitten-2
              :doc (str "The speech engine that records it. kitten-2 is KittenTTS 2, the most natural, "
                        "which wants a GPU or a fast CPU and fetches about 2 GB the first time. kitten-mini "
                        "is KittenTTS mini, smaller and much faster, on the CPU only, for a modest machine; "
                        "it fetches about 80 MB, reads no emotion or emphasis, and speaks a host whose voice "
                        "it lacks in its deepest of the same sex, Luna or Bruno.")}
             {:key :podcast-device :type :keyword :options [:auto :cpu] :default :auto
              :doc (str "What the speech engine records on. auto is the GPU when the engine was built for "
                        "one and it comes up, Metal on a Mac, or the CUDA, ROCm or Vulkan plugin in "
                        "plugins/speech/, and the CPU otherwise. cpu keeps it to the CPU.")}
             {:key :podcast-segments :type :int :min 2 :max 12 :default 5
              :doc (str "How many segments an episode is planned in, an introduction and a wrap-up among "
                        "them. Each is written with a model call of its own.")}
             {:key :podcast-hosts :type :records
              :fields [{:key :name :type :string :required? true :doc "What the other host calls them."}
                       {:key :voice :type :string :required? true
                        :doc (str "The speech engine's voice they speak in, one of "
                                  (str/join ", " (tts/voices)) ".")}
                       {:key :backstory :type :text :rows 2 :doc "Who they are, which the script plays to."}
                       {:key :personality :type :text :rows 2 :doc "How they talk."}]
              :doc "The podcast's hosts. The first two with a name and a voice the engine has are used."}]}
   {:title "Archive"
    :fields [{:key :keep-days :type :int :min -1 :default 100
              :doc (str "How many days of briefings to keep; older ones go with their sources and markdown "
                        "files. -1 keeps them all. What the digests need is kept four months longer.")}]}
   {:title "Sources" :kind :sources}
   {:title "Models" :kind :models}
   {:title "Plugins" :kind :plugins}
   {:title "Prompts"
    :fields [{:key :prompt :type :text :rows 18 :template? true
              :doc (str "What the model is told to write the briefing, a Selmer template: {{date}} is the day, "
                        "{{sources}} the numbered sources, {{previous}} the last briefing, {{analysis}} the "
                        "desk's dossiers and map, {{record}} how earlier projections turned out, {{graph}} true "
                        "when the graph is drawn for the analyst, and "
                        "{% if previous %}...{% endif %} shows text only when there is one. Without a place for "
                        "them, the sources are appended and the last briefing, the record and the analysis go just "
                        "before them. "
                        "Blank is the default.")}
             {:key :digest-prompt :type :text :rows 12 :template? true
              :doc (str "The weekly and monthly digests' prompt, a Selmer template: {{period}}, {{days}}, "
                        "{{stories}}, {{previous}}, the last digest's overview, {{briefings}}, the week's daily "
                        "briefings or the month's weekly digests, {{trends}}, the trends the desk followed "
                        "through the period, and {{record}}, how earlier projections turned out, are filled in. "
                        "Blank is the default.")}
             {:key :precedent-prompt :type :text :rows 12 :template? true
              :doc (str "What the researcher is told when it looks for precedents, a Selmer template: {{date}} "
                        "is the day, {{stories}} the day's numbered stories, {{trends}} the trends the desk found in "
                        "them, {{searches}} and {{rounds}} what "
                        "it may spend. Its answers are read as JSON, {\"queries\": [...]} to search and "
                        "{\"precedents\": [...]} to pick, so keep the default's shapes in it. "
                        "Blank is the default.")}
             {:key :critic-prompt :type :text :rows 12 :template? true
              :doc (str "What the critic is told when it checks the briefing, a Selmer template: {{date}} is "
                        "the day, {{briefing}} the analyst's draft, {{sources}} the numbered sources and "
                        "{{analysis}} the desk's dossiers and map. Its answer is read as JSON, "
                        "{\"issues\": [{\"quote\", \"kind\", \"problem\", \"fix\"}]}, so keep the "
                        "default's shape in it. Blank is the default.")}
             {:key :podcast-outline-prompt :type :text :rows 12 :template? true
              :doc (str "What the model is told when it plans the podcast, a Selmer template: {{date}} is the "
                        "day, {{briefing}} the briefing's text, {{hosts}} the hosts, each with its name, "
                        "backstory and personality, and {{segments}} how many segments to plan. Its answer is "
                        "read as JSON, {\"segments\": [{\"name\", \"description\", \"size\"}]}, so keep the "
                        "default's shape in it. Blank is the default.")}
             {:key :podcast-transcript-prompt :type :text :rows 12 :template? true
              :doc (str "What the model is told when it writes a segment of the podcast, a Selmer template: "
                        "{{date}}, {{briefing}} and {{hosts}} as for the outline, {{names}} the hosts' names, "
                        "{{first}} and {{second}} each as a JSON string, {{outline}} the episode's segments, "
                        "{{transcript}} the conversation so far, {{segment}} the one to write, {{final}} true "
                        "for the last, and {{turns}} how many turns it should have at least. Its answer is "
                        "read as JSON, {\"transcript\": [{\"speaker\", \"dialogue\"}]}, so keep the "
                        "default's shape in it. Blank is the default.")}]}])

(def source-name-field
  {:key :name :type :string
   :doc "What its items are credited to, and its name in the sidebar. Two sources need different names."})

(defn provider-fields
  "What a provider entry takes: its :type one of the providers there are,
  a plugin's among them."
  []
  [{:key :type :type :keyword :options (vec (provider/ids))
    :doc "The built-in it works like. Needed unless the alias names a built-in."}
   {:key :model :type :string :doc "The model to ask for."}
   {:key :base-url :type :string :doc "The endpoint, when not the built-in's."}
   {:key :api-key-env :type :string
    :doc "The name the key is under, in the environment or secrets.edn, when not the built-in's usual one."}
   {:key :api-key :type :string :doc "The key itself, or ${VAR} to read it from the environment or secrets.edn."}
   {:key :user-agent :type :string
    :doc "What the calls name themselves as (User-Agent), when not newsroom's own; some endpoints refuse one they don't know."}
   {:key :max-tokens :type :int :min 1 :default 32768
    :doc "The reply's budget; a thinking model spends part of it reasoning before it writes."}
   {:key :temperature :type :number :min 0 :default 0.4 :doc "How freely the model writes."}
   {:key :timeout-ms :type :int :min 1000 :default 600000 :doc "How long a read may wait on the model."}
   {:key :thinking? :type :boolean :doc "Let a reasoning model think; off by default for local servers."}
   {:key :reasoning-effort :type :string :doc "low, high and so on, where the model has it."}])

(def role-fields
  "The jobs a provider is given."
  [{:key :analyst :type :keyword :doc "Writes the briefing and the digests."}
   {:key :notes :type :keyword
    :doc "Keeps the story notes, routine extraction a cheaper model does well; the analyst when blank."}
   {:key :research :type :keyword
    :doc "Searches for the precedents and picks them; the analyst when blank."}
   {:key :desk :type :keyword
    :doc (str "Sorts the day's reports into stories, writes the dossiers and maps the trends and links "
              "between them; the analyst when blank.")}
   {:key :critic :type :keyword
    :doc (str "Checks the written briefing for claims that don't hold up; the analyst when blank. A "
              "different model from the analyst's sees past its blind spots.")}
   {:key :retrospective :type :keyword
    :doc (str "Records the projections, checks how they turned out and keeps the lessons; the analyst "
              "when blank.")}
   {:key :coder :type :keyword
    :doc (str "Codes the day's reports into events for the world model, routine extraction a cheaper model "
              "does well; the desk when blank.")}
   {:key :podcast :type :keyword :doc "Writes the podcast's script; the analyst when blank."}
   {:key :default :type :keyword :doc "Any role that names no provider of its own."}])

(def scalar-keys
  "Every setting in a section of plain fields."
  (set (for [s sections, f (:fields s)] (:key f))))

(def setting-keys
  "Every key the settings have."
  (into scalar-keys [:sources :providers :roles :plugins]))

(def retired-keys
  "Settings newsroom no longer has, passed over where they are still found:
  :max-items-per-source cut an outlet's items by their place in its feed,
  before anything weighed them."
  #{:max-items-per-source})

;; --- form names --------------------------------------------------------------------

(defn field-name
  "The form name of the value at `path`, its parts joined by dots."
  [& path]
  (str/join "." (map #(if (keyword? %) (name %) (str %)) (remove nil? path))))

(def extra-key
  "The part of a name holding a map's keys that no field shows, as EDN."
  "_extra")

(defn- one-value
  "A form value: the last when a name came more than once."
  [v]
  (if (vector? v) (peek v) v))

(defn form-tree
  "The form's flat {name value} as nested maps, by the dots in each name."
  [params]
  (reduce-kv (fn [m k v] (assoc-in m (str/split k #"\.") (one-value v))) {} params))

(defn indexed
  "A list's entries in the order of their indices."
  [m]
  (when (map? m)
    (->> m
         (keep (fn [[k v]] (when-let [i (parse-long k)] [i k v])))
         (sort-by first)
         (map rest))))

;; --- reading values ----------------------------------------------------------------

(defn- blank? [x] (or (nil? x) (and (string? x) (str/blank? x))))

(defn- in-range [field n]
  (let [{:keys [min max]} field]
    (cond
      (and min (< n min)) (str "has to be at least " min)
      (and max (> n max)) (str "has to be at most " max))))

(defn- regex-error [s]
  (try (re-pattern s) nil
       (catch Exception e (str "isn't a regex: " (ex-message e)))))

(declare read-map)

(defmulti ^:private read-value
  "The value of `field` from the form's `raw`, as {:value v}, nil when it's
  left blank, or {:error \"...\"} when it can't be read. `name` is its form
  name, which errors deeper in are reported under, into `errors`."
  (fn [field _raw _name _errors] (:type field)))

(defmethod read-value :default [_ raw _ _]
  (when-not (blank? raw) {:value (str/trim raw)}))

(defmethod read-value :string [field raw _ _]
  (when-not (blank? raw)
    (let [s (str/trim raw)]
      (cond
        (and (:pattern field) (not (re-matches (:pattern field) s))) {:error "isn't in the right form"}
        (and (:regex? field) (regex-error s)) {:error (regex-error s)}
        :else {:value s}))))

(defmethod read-value :text [field raw _ _]
  (when-not (blank? raw)
    (let [s (str/replace raw "\r\n" "\n")]
      (if-let [e (and (:template? field) (template/error s))]
        {:error (str "isn't a template Selmer can read: " e)}
        {:value s}))))

(defmethod read-value :int [field raw _ _]
  (when-not (blank? raw)
    (if-let [n (parse-long (str/trim raw))]
      (if-let [e (in-range field n)] {:error e} {:value n})
      {:error "has to be a whole number"})))

(defmethod read-value :number [field raw _ _]
  (when-not (blank? raw)
    (let [s (str/trim raw)]
      (if-let [n (or (parse-long s) (parse-double s))]
        (if-let [e (in-range field n)] {:error e} {:value n})
        {:error "has to be a number"}))))

(defmethod read-value :boolean [_ raw _ _]
  (case (some-> raw str/trim)
    "true" {:value true}
    "false" {:value false}
    nil))

(defmethod read-value :keyword [_ raw _ _]
  (when-not (blank? raw)
    {:value (keyword (str/replace (str/trim raw) #"^:" ""))}))

(defmethod read-value :keywords [field raw _ _]
  ;; a hidden marker comes with the checkboxes, so none ticked is []
  (when (map? raw)
    {:value (vec (filter #(= "true" (get raw (name %))) (:options field)))}))

(defmethod read-value :strings [_ raw _ _]
  (let [vs (vec (for [[_ v] (indexed raw) :when (not (blank? v))] (str/trim v)))]
    (when (seq vs) {:value vs})))

(defmethod read-value :records [field raw name errors]
  (let [first-key (:key (first (:fields field)))
        rs (vec (for [[i r] (indexed raw)
                      ;; an entry added and left blank is no entry
                      :when (and (map? r) (not-every? blank? (vals r)))
                      :let [m (read-map (:fields field) r (field-name name i) errors)]
                      :when (seq m)]
                  (if (and (:shorthand? field) (= [first-key] (keys m))) (get m first-key) m)))]
    (when (seq rs) {:value rs})))

(defn- read-extra
  "The keys of a map no field shows, from the EDN under `extra-key`."
  [raw name errors]
  (let [s (get raw extra-key)]
    (when-not (blank? s)
      (let [v (try (edn/read-string s) (catch Exception e {::error (ex-message e)}))]
        (cond
          (::error v) (do (swap! errors assoc (field-name name extra-key) (str "isn't EDN: " (::error v))) nil)
          (map? v) v
          :else (do (swap! errors assoc (field-name name extra-key) "has to be a map, {:key value ...}") nil))))))

(defn- read-map
  "The map `fields` read from `raw`, with the keys no field shows from
  its extra EDN; a required field left blank is an error."
  [fields raw name errors]
  (let [raw (if (map? raw) raw {})]
    (reduce (fn [m {:keys [key required?] :as field}]
              (let [n (field-name name key)
                    {:keys [value error] :as r} (read-value field (get raw (clojure.core/name key)) n errors)]
                (cond
                  error (do (swap! errors assoc n error) m)
                  r (assoc m key value)
                  required? (do (swap! errors assoc n "is needed") m)
                  :else (dissoc m key))))
            (or (read-extra raw name errors) {})
            fields)))

;; --- the structured sections -------------------------------------------------------

(defn source-types
  "Every source type there is an adapter for, built-in or from a plugin."
  []
  (sort (remove #{:default} (keys (methods sources/fetch-items)))))

(defn policy-fields
  "How a source of `type` is read, the same for every type, its type's
  :policy shown as the default."
  [type]
  (let [typed (:policy (sources/shape type))
        default (fn [k] (when-let [v (get typed k)] (str v " for this type")))]
    [{:key :timeout-ms :type :int :min 1000 :default (default :timeout-ms)
      :doc "How long this source may take, retries and all, in milliseconds. Blank: its type's, else the source timeout."}
     {:key :retries :type :int :min 0 :default (default :retries)
      :doc "How many times a request failing for a passing reason is tried again. Blank: its type's, else the setting."}
     {:key :retry-wait-ms :type :int :min 0 :default (default :retry-wait-ms)
      :doc "The wait before trying again when the server doesn't say. Blank: its type's, else the setting."}]))

(defn kind-field
  "Whether a source of `type` reports or argues, its type's kind shown as
  the default."
  [type]
  {:key :kind :type :keyword :options sources/kinds
   :default (str (name (sources/kind {:type type})) " for this type")
   :doc (str "news for reporting, which the briefing takes its facts from; analysis for commentary, like "
             "a commentator's channel or an opinion feed, which frames the facts and argues about them, "
             "credited to whoever makes the argument. Blank: its type's.")})

(defn source-fields
  "The fields a source of `type` shows: its name and kind, its shape's,
  then how it is read."
  [type]
  (-> [source-name-field (kind-field type)]
      (into (:fields (sources/shape type)))
      (into (policy-fields type))))

(defn read-source
  "A source as the form holds it, read as well as it can be: what the page
  names it by while it's being edited."
  [raw]
  (let [type (some-> (get raw "type") str/trim (str/replace #"^:" "") not-empty keyword)]
    (assoc (read-map (source-fields type) raw "source" (atom {})) :type type)))

(defn source-at
  "The source the form `params` holds at `prefix`, sources.3 say, read and
  checked as a save reads it: {:source :errors}, :errors by form name."
  [params prefix]
  (let [raw (get-in (form-tree params) (str/split prefix #"\."))
        type (some-> (get raw "type") str/trim (str/replace #"^:" "") not-empty keyword)
        errors (atom {})
        source (when type (assoc (read-map (source-fields type) raw prefix errors) :type type))]
    {:source source
     :errors (if type @errors {(field-name prefix "type") "is needed"})}))

(defn- read-sources [raw errors]
  (let [read (vec (for [[i r] (indexed raw)
                        :let [type (some-> (get r "type") str/trim (str/replace #"^:" "") not-empty keyword)]
                        :when type]
                    [i (assoc (read-map (source-fields type) r (field-name :sources i) errors) :type type)]))]
    ;; the run keeps each source's status by name, so a name is one source's
    (doseq [[i s] (second (reduce (fn [[seen dupes] [i s]]
                                  (let [n (sources/source-name s)]
                                    [(conj seen n) (if (seen n) (conj dupes [i s]) dupes)]))
                                [#{} []]
                                read))]
      (swap! errors assoc (field-name :sources i :name)
             (str "is " (sources/source-name s) ", which another source is called too")))
    (mapv second read)))

(defn- provider-alias [raw]
  (some-> (get raw "_alias") str/trim (str/replace #"^:" "") not-empty keyword))

(defn- alias-error
  "Why `alias` can't name a provider, or nil when it can. It's kept as a
  keyword, so it has to read back as one: a name with a space in it, like
  GLM 5.3 Thinking, would come back as several things."
  [alias]
  (when-not (re-matches #"[A-Za-z][A-Za-z0-9._-]*" (name alias))
    "should be one word, of letters, digits, dots, dashes and underscores, like glm-thinking"))

(defn provider-at
  "The provider entry the form `params` holds at `prefix`, providers.3 say,
  read and checked as a save reads it: {:alias :entry :errors}, :errors by
  form name."
  [params prefix]
  (let [raw (get-in (form-tree params) (str/split prefix #"\."))
        errors (atom {})
        alias (provider-alias raw)
        entry (read-map (provider-fields) raw prefix errors)]
    {:alias alias
     :entry entry
     :errors (cond-> @errors
               (nil? alias) (assoc (field-name prefix "_alias") "is needed")
               (and alias (alias-error alias)) (assoc (field-name prefix "_alias") (alias-error alias)))}))

(defn- read-providers
  "The providers, by alias; `index` gets the form index of each alias."
  [raw errors index]
  (reduce (fn [m [i r]]
            (let [n (field-name :providers i)
                  alias (provider-alias r)
                  entry (read-map (provider-fields) r n errors)]
              (cond
                (and (nil? alias) (empty? entry)) m
                (nil? alias) (do (swap! errors assoc (field-name n "_alias") "is needed") m)
                (alias-error alias) (do (swap! errors assoc (field-name n "_alias") (alias-error alias)) m)
                (some #(= (providers/as-key alias) (providers/as-key %)) (keys m)) (do (swap! errors assoc (field-name n "_alias") "is given twice") m)
                :else (do (swap! index assoc alias i)
                          (assoc m alias entry)))))
          {}
          (indexed raw)))

(defn plugin-names
  "The plugins the page shows, by name: those found at startup, those that
  declared settings and those with settings already."
  [settings]
  (sort (distinct (concat (map :plugin (:plugins (plugin/loaded)))
                          (plugin/declared-settings)
                          (map name (keys (:plugins settings)))))))

(defn plugin-fields [plugin] (:fields (plugin/settings-shape plugin)))

(defn- read-plugins [raw errors]
  (into {}
        (for [[plugin r] raw
              :let [m (read-map (plugin-fields plugin) r (field-name :plugins plugin) errors)]
              :when (seq m)]
          [(keyword plugin) m])))

(defn- check-models
  "Errors for providers that can't resolve and roles naming no provider;
  `index` is each provider's form index."
  [settings errors index]
  (let [cfg (select-keys settings [:providers :roles])
        names (set (providers/provider-names cfg))]
    (doseq [[alias _] (:providers settings)]
      (try (providers/resolve-provider cfg alias)
           (catch Exception e
             ;; an unset ${VAR} is the environment's business, not the form's
             (when-not (:var (ex-data e))
               (swap! errors assoc (field-name :providers (index alias) :type) (ex-message e))))))
    (doseq [[role alias] (:roles settings)
            :when (not (names (providers/as-key alias)))]
      (swap! errors assoc (field-name :roles role)
             (str "names " (name alias) ", which no provider is")))))

(defn from-form
  "The settings the config page's form `params`, {name value}, says, and
  what is wrong with it: {:settings :errors}, :errors {name message} for
  the fields that couldn't be read, empty when they all could. A list left
  empty is kept empty rather than taking its default."
  [params]
  (let [tree (form-tree params)
        errors (atom {})
        index (atom {})
        scalars (read-map (for [s sections, f (:fields s)] f) (select-keys tree (map name scalar-keys)) nil errors)
        ;; blank turns a nullable setting off, rather than leaving it to its default
        nulls (into {} (for [s sections, f (:fields s)
                             :when (and (:nullable? f) (not (contains? scalars (:key f))))]
                         [(:key f) nil]))
        settings (merge nulls scalars
                        {:sources (read-sources (get tree "sources") errors)
                         :providers (read-providers (get tree "providers") errors index)
                         :roles (read-map role-fields (get tree "roles") "roles" errors)
                         :plugins (read-plugins (get tree "plugins") errors)})]
    (check-models settings errors @index)
    {:settings settings :errors @errors}))

;; --- writing values back -----------------------------------------------------------
;; The page is drawn from the form's own shape, the nested maps `from-form`
;; reads, so that a form sent back with errors in it is drawn again as it was
;; sent. `to-form` puts settings in that shape.

(declare map-form)

(defn- value-form
  "A value of `field` as the form holds it."
  [field v]
  (case (:type field)
    (:strings) (into {} (map-indexed (fn [i x] [(str i) (str x)])) (if (coll? v) v (when v [v])))
    (:records) (into {} (map-indexed (fn [i x]
                                       [(str i) (map-form (:fields field)
                                                          (if (map? x) x {(:key (first (:fields field))) x}))]))
                     v)
    (:keywords) (into {"__" "1"} (for [k v] [(name k) "true"]))
    (:keyword) (if (keyword? v) (name v) (str v))
    (:boolean) (case v true "true" false "false" "")
    (if (nil? v) "" (str v))))

(defn- map-form
  "A map of `fields` as the form holds it, the keys no field shows as EDN."
  [fields m]
  (let [extra (apply dissoc m :type (map :key fields))]
    (cond-> (into {} (for [{:keys [key] :as f} fields
                           :when (contains? m key)]
                       [(name key) (value-form f (get m key))]))
      (seq extra) (assoc extra-key (pr-str extra)))))

(defn to-form
  "`settings` as the form holds them, the shape `from-form` reads."
  [settings]
  (merge (map-form (for [s sections, f (:fields s)] f) (select-keys settings scalar-keys))
         {"sources" (into {} (map-indexed (fn [i {:keys [type] :as s}]
                                            [(str i) (assoc (map-form (source-fields type) s)
                                                            "type" (some-> type name))]))
                          (:sources settings))
          "providers" (into {} (map-indexed (fn [i [alias entry]]
                                              [(str i) (assoc (map-form (provider-fields) entry)
                                                              "_alias" (name alias))]))
                            (:providers settings))
          "roles" (map-form role-fields (:roles settings))
          "plugins" (into {} (for [p (plugin-names settings)]
                               [p (map-form (plugin-fields p) (get-in settings [:plugins (keyword p)]))]))}))

;; --- EDN ---------------------------------------------------------------------------

(defn form-params
  "A form tree as the flat {name value} a browser sends."
  ([tree] (form-params tree nil))
  ([tree prefix]
   (into {} (mapcat (fn [[k v]]
                      (let [n (if prefix (str prefix "." k) k)]
                        (if (map? v) (form-params v n) [[n v]])))
                    tree))))

(defn export-edn
  "`settings` as EDN in config.edn's own form, every key sorted, to be
  imported again with `from-edn`."
  [settings]
  (str ";; newsroom's settings, as config.edn writes them. Import this on the\n"
       ";; config page, or put it in config.edn, where it's moved into the\n"
       ";; database at startup.\n"
       (with-out-str
         (pp/pprint (into (sorted-map) (select-keys settings setting-keys))))))

;; --- the schema --------------------------------------------------------------------

(defn- message [text pred] [:fn {:error/message text} pred])

(defn- valid-regex? [s] (nil? (regex-error s)))

(declare map-schema)

(defn- field-schema
  "The malli schema of a field's value, as config.edn writes it."
  [{:keys [type options fields min max pattern regex? template? nullable? shorthand?]}]
  (let [bounded (fn [pred] (cond-> [:and pred]
                             min (conj [:>= min])
                             max (conj [:<= max])))
        base (case type
               :string (cond
                         pattern [:and string? (message "isn't in the right form" #(boolean (re-matches pattern %)))]
                         regex? [:and string? (message "should be a regex" valid-regex?)]
                         :else string?)
               :text (if template?
                       [:and string? (message "should be a Selmer template" #(nil? (template/error %)))]
                       string?)
               :int (bounded int?)
               :number (bounded number?)
               :boolean boolean?
               :keyword (if (seq options) (into [:enum] options) keyword?)
               :keywords [:sequential (into [:enum] options)]
               :strings [:or string? [:sequential string?]]
               :records [:sequential (let [record (map-schema fields)]
                                       (if shorthand?
                                         [:or (field-schema (first fields)) record]
                                         record))]
               any?)]
    (if nullable? [:maybe base] base)))

(defn- map-schema
  "An open map of `fields`: keys no field shows are let through, as on the
  page."
  [fields]
  (into [:map] (for [{:keys [key required?] :as f} fields]
                 [key {:optional (not required?)} (field-schema f)])))

(defn schema
  "The malli schema of the settings as config.edn writes them, made from the
  fields the page shows, so each source type is checked by its shape and
  each plugin's settings by what it declared. config.edn's static keys are
  let through, since a whole config.edn can be imported."
  []
  (let [scalars (for [s sections, f (:fields s)] f)
        source (into [:multi {:dispatch :type}]
                     (concat (for [t (source-types)]
                               [t (map-schema (into [{:key :type :type :keyword :required? true}]
                                                    (source-fields t)))])
                             [[::m/default [:map [:type keyword?]]]]))
        plugins (into [:map] (for [p (plugin/declared-settings)]
                               [(keyword p) {:optional true} (map-schema (plugin-fields p))]))]
    (-> [:map {:closed true}]
        (into (for [f scalars] [(:key f) {:optional true} (field-schema f)]))
        (into [[:sources {:optional true} [:sequential source]]
               [:providers {:optional true} [:map-of keyword? (map-schema (provider-fields))]]
               [:roles {:optional true} (map-schema role-fields)]
               [:plugins {:optional true} [:and [:map-of keyword? map?] plugins]]])
        (into (for [k (sort config/static-keys)] [k {:optional true} any?])))))

(defn schema-errors
  "What is wrong with `m` by `schema`, {where message}, where being the path
  to the value as config.edn writes it, like :sources 3 :url. Empty when
  nothing is."
  [m]
  (if-let [explained (m/explain (schema) m)]
    (reduce (fn [errors {:keys [in] :as e}]
              (let [where (if (seq in) (str/join " " (map pr-str in)) "EDN")
                    text (me/error-message e)]
                ;; the first check a value fails says enough
                (update errors where #(or % text))))
            {}
            (:errors explained))
    {}))

(defn from-edn
  "The settings EDN `text` says, in config.edn's form: {:settings :errors},
  :settings only the keys `text` has, :errors {where message}, empty when
  they could all be read. It is checked against `schema` first, then read
  through the form, which finds what a schema doesn't, like two sources of
  one name. A whole config.edn will do: its static keys, which only
  config.edn can change, are passed over."
  [text]
  (let [m (try (edn/read-string (str text)) (catch Exception e {::error (ex-message e)}))]
    (cond
      (::error m) {:settings {} :errors {"EDN" (str "can't be read: " (::error m))}}
      (not (map? m)) {:settings {} :errors {"EDN" "has to be a map of settings, {:key value ...}"}}
      :else
      (let [m (apply dissoc m retired-keys)
            errors (schema-errors m)]
        (if (seq errors)
          {:settings {} :errors errors}
          (let [known (select-keys m setting-keys)
                {:keys [settings errors]} (from-form (form-params (to-form known)))]
            {:settings (select-keys settings (keys known))
             :errors errors}))))))

;; --- the store ---------------------------------------------------------------------

(defn- move-aside!
  "Keep `f` as f.bak, replacing an older one."
  [f]
  (let [bak (io/file (str (.getPath f) ".bak"))]
    (when (.exists bak) (io/delete-file bak))
    (.renameTo f bak)))

(defn- static-text [static]
  (str ";; newsroom's static configuration: where the page is served and the\n"
       ";; database kept. Everything else is edited on the config page, /config.\n"
       "{"
       (str/join "\n " (for [[k v] (sort-by key static)] (str (pr-str k) " " (pr-str v))))
       "}\n"))

(defn import!
  "Bring what the files still say into the stored settings: config.edn's
  keys beyond the static ones, and prompt.md and digest.md when they are
  there and differ from the defaults. config.edn is rewritten with the
  static keys only and the prompts are moved aside, each kept as .bak.
  Returns the keys imported."
  [store file]
  (let [moved (apply dissoc file config/static-keys)
        prompts (for [[k f default] [[:prompt "prompt.md" "prompt.md"] [:digest-prompt "digest.md" "digest.md"]]
                      :let [f (io/file (config/path f))]
                      :when (.exists f)]
                  [k f (when-not (= (slurp f) (config/default-text default)) (slurp f))])
        imported (merge moved (into {} (for [[k _ text] prompts :when text] [k text])))]
    (when (seq imported)
      (store/save-settings! store (merge (store/settings store) imported)))
    (when (seq moved)
      (let [f (io/file (config/path "config.edn"))]
        (when (.exists f)
          (move-aside! f)
          (spit f (static-text (select-keys file config/static-keys))))))
    (doseq [[_ f] prompts] (move-aside! f))
    (vec (keys imported))))

(defn seed-prompts!
  "Store the default of each prompt the database has none of, so a new
  database, or one from before a prompt was added, holds every prompt to
  edit, and bring one still as an earlier default shipped it up to the
  current default. One the user has edited is left alone. Returns the keys
  stored."
  [store]
  (let [stored (store/settings store)
        shipped (config/shipped-prompts)
        stale? (fn [k v] (and (string? (get stored k))
                              (not= v (get stored k))
                              (contains? (get shipped k) (config/sha-256 (get stored k)))))
        missing (into {} (filter (fn [[k v]] (or (not (contains? stored k)) (stale? k v))))
                      (config/default-prompts))]
    (when (seq missing)
      (store/save-settings! store (merge stored missing)))
    (vec (keys missing))))

(defn stored
  "The stored settings, those of `setting-keys`."
  [store]
  (select-keys (store/settings store) setting-keys))

(defn save!
  "Store `settings`, replacing what was stored."
  [store settings]
  (store/save-settings! store (select-keys settings setting-keys)))
