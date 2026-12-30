(ns newsroom.ui
  "The pages. A day is a wiki-style article: its briefing, the sources it
  cites, and everything gathered for it. A digest is the same for a week or
  a month. The sidebar walks the history and the digests, jumps to a date,
  and shows the run in progress.

  `fragment` is what the SSE stream re-renders: it reads the pipeline's
  ratoms, so a page updates as a run progresses and when a day is stored.

  The pages are hiccup, rendered by jolt.datastar.html. The parts that change
  while the rest stays put, the desk, the podcast's line and the podcast's
  place in the article, are components with ids, [desk uid today may-run?], so a
  stream sends only them. A component's HTML is cached and shared by every
  reader's stream, keyed by its arguments, so it takes what it shows as
  arguments and reads nothing else but ratoms: not the store, *config* or
  *reader*."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jolt.datastar.html :as h]
            [newsroom.config-page :as config-page]
            [jolt.datastar.core :as ds]
            [newsroom.markdown :as md]
            [newsroom.narration :as narration]
            [newsroom.news :as news]
            [newsroom.pipeline :as pipeline]
            [newsroom.podcast :as podcast]
            [newsroom.progress :as progress]
            [newsroom.retrospective :as retrospective]
            [newsroom.search :as search]
            [newsroom.sources :as sources]
            [newsroom.store :as store]
            [newsroom.trends :as trends]
            [newsroom.tts :as tts]
            [newsroom.walkthrough :as walkthrough]
            [newsroom.world :as world]))

(defonce ^{:doc "The settings the pages are drawn with, which core keeps to the ones
  it runs with: what a page offers, like recording a podcast, follows them."}
  config (atom {}))

(def ^:dynamic *config*
  "The settings of the reader a page is drawn for, when newsroom has
  several; `config`, the local reader's, when it is unbound."
  nil)

(def ^:dynamic *reader*
  "The reader a page is drawn for, {:name :email}, when newsroom has
  several, for the sidebar to say who is signed in; nil with one."
  nil)

(def ^:dynamic *may-run?*
  "Whether the reader a page is drawn for may run the newsroom it shows:
  start, cancel and repeat its runs. One who only reads it, as an app
  built on newsroom can let a reader do, sees its runs but no buttons."
  true)

(defn- current-config [] (or *config* @config))

;; --- sidebar -----------------------------------------------------------------------

(def ^:private asset-version
  (memoize
   (fn [path]
     (some-> (io/resource (str "public" path)) slurp hash (Integer/toHexString)))))

(defn asset
  "The address of a file under resources/public, with a version from its
  content, so a browser that cached the last one is sent the new one."
  [path]
  (if-let [v (asset-version path)] (str path "?v=" v) path))

(defn- month-of [{:keys [day]}] (subs day 0 7))

(defn- month-label [ym]
  (let [[_ date] (str/split (sources/long-date (str ym "-01")) #" " 2)]
    date))

(defn digest-href [kind period] (str "/" (name kind) "/" period))

(defn- digest-title
  "The week of 28 September 2026, as a title."
  [kind period]
  (let [label (pipeline/period-label kind period)]
    (str (str/upper-case (subs label 0 1)) (subs label 1))))

(def ^:private listed
  "How many of each kind of digest the sidebar lists, latest first; the
  stepper on a digest's page walks back past them."
  {:month 12 :week 8})

(defn- digest-label
  "A digest's name in the sidebar, under its kind's heading."
  [kind period]
  (let [[from _] (trends/period-range kind period)]
    (case kind
      :week (str "Week of " (sources/long-date from))
      :month (pipeline/period-label kind period))))

(defn- digest-list
  "The latest digests of `kind`, under their own heading."
  [kind heading digests current]
  (when-let [ds (seq (take (listed kind)
                           (sort-by :period #(compare %2 %1) (filter #(= kind (:kind %)) digests))))]
    [:nav.history.digests
     [:h2 heading]
     [:ul
      (for [{:keys [period tldr]} ds]
        [:li [:a {:href (digest-href kind period)
                  :class (when (= current {:kind kind :period period}) "current")}
              (digest-label kind period)]
         (when-not (str/blank? tldr) [:p.tldr tldr])])]]))

(defn- history [days current]
  [:nav.history
   [:h2 "Daily"]
   (if (empty? days)
     [:p.muted "No briefings yet."]
     (for [ds (partition-by month-of days)
           :let [ym (month-of (first ds))]]
       [:section
        [:h3 (month-label ym)]
        [:ul
         (for [{:keys [day tldr]} ds]
           [:li [:a {:href (str "/day/" day) :class (when (= day (:day current)) "current")}
                 (sources/long-date day)]
            (when-not (str/blank? tldr)
              [:p.tldr tldr])])]]))])

(defn- source-state [{:keys [state count error]}]
  (case state
    :ok [:span.ok (str count " items")]
    :failed [:span.bad {:title error} "failed"]
    [:span.muted "…"]))

(defn- clock [ms]
  (let [t (.toLocalTime (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))]
    (format "%02d:%02d:%02d" (.getHour t) (.getMinute t) (.getSecond t))))

(defn- wire
  "The run's events, newest first."
  [events]
  (when (seq events)
    [:ol.wire
     (for [{:keys [at text url level]} (take 14 (reverse events))]
       [:li {:class (some-> level name)}
        [:time (clock at)]
        (if url [:a {:href url :target "_blank" :rel "noopener"} text] [:span text])])]))

(defn- writing [{:keys [tail] :as w}]
  [:div.writing
   [:p (progress/summary w)]
   (when-not (str/blank? tail) [:blockquote tail])])

(defn- digest-panel
  "What the desk says about a digest being written or just written."
  [{:keys [state error items cited provider model nothing]} {:keys [kind period]}]
  (let [label (pipeline/period-label kind period)]
    (case (if nothing :nothing state)
      :nothing [:p.muted "Nothing to digest for " label ": " nothing "."]
      :starting [:p "Reading the briefings for " label "…"]
      :analysing [:p "Writing the digest for " label " from " items " storylines with " provider
                  (when model [:span.muted " (" model ")"]) "…"]
      :checking [:p "Checking how " items " projections turned out by the end of " label " with " provider
                 (when model [:span.muted " (" model ")"]) "…"]
      :done [:p "Filed the digest for " [:a {:href (digest-href kind period)} label]
             ": " items " sources, " cited " cited."]
      :failed [:p.bad "The digest for " label " failed: " error]
      :cancelled [:p.muted "The digest for " label " was cancelled."]
      :interrupted [:p.muted "Writing the digest for " label " was cut short when the server restarted."]
      [:p.muted "Idle."])))

(defn- finishing-panel
  "What the desk says while it finishes, after a restart, the steps that
  followed from the days and digests stored before it."
  [{:keys [state finishing error]}]
  (let [what (fn [{:keys [kind ref]}]
               (if (= "day" kind)
                 [:a {:href (str "/day/" ref)} (sources/long-date ref)]
                 [:a {:href (digest-href (keyword kind) ref)} (pipeline/period-label (keyword kind) ref)]))
        named (interpose ", " (map what finishing))]
    (case state
      :done (into [:p "Finished, after the restart, the notes and projections for "] named)
      :failed [:p.bad "Finishing what the restart left undone failed: " error]
      :cancelled [:p.muted "Finishing what the restart left undone was cancelled."]
      (into [:p "Finishing, after the restart, the notes and projections for "] (concat named ["…"])))))

(defn- with-spinner
  "The status line `p` led by a spinner, saying the desk is at work."
  [[tag & body]]
  (into [tag [:span.spinner {:aria-hidden "true"}]] body))

(defn- run-panel [{:keys [state day error items cited provider model sources events digest] :as st} today may-run?]
  (let [busy? (contains? #{:starting :gathering :sorting :preparing :analysing :researching
                           :reviewing :revising :checking :finishing} state)]
    [:section#desk.run
     [:h2 "Desk"]
     (cond-> (cond
               (:finishing st) (finishing-panel st)
               digest (digest-panel st digest)
               :else
               (case state
               :starting [:p "Starting the run for " (sources/long-date day) "…"]
               :gathering [:p "Gathering the news for " (sources/long-date day) "…"]
               :sorting [:p "Sorting " items " reports into stories for " (sources/long-date day) "…"]
               :preparing [:p "Reading and writing dossiers on " items " stories for " (sources/long-date day) "…"]
               :researching [:p "Looking for precedents to " items " stories for " (sources/long-date day) "…"]
               :analysing [:p "Analysing " items " items with " provider
                           (when model [:span.muted " (" model ")"]) "…"]
               :reviewing [:p "Checking the briefing for claims that don't hold up with " provider
                           (when model [:span.muted " (" model ")"]) "…"]
               :revising [:p "Revising the briefing with the critic's problems fixed with " provider
                          (when model [:span.muted " (" model ")"]) "…"]
               :finishing [:p "Filed " [:a {:href (str "/day/" day)} (sources/long-date day)]
                           ", updating the notes and projections…"]
               :done [:p "Filed " [:a {:href (str "/day/" day)} (sources/long-date day)]
                      ": " items " sources, " cited " cited."]
               :failed [:p.bad "The run for " (sources/long-date day) " failed: " error]
               :cancelled [:p.muted "The run for " (sources/long-date day) " was cancelled."]
               :interrupted [:p.muted "The run for " (sources/long-date day)
                             " was cut short when the server restarted."]
               [:p.muted "Idle."]))
       busy? with-spinner)
     (when (and (#{:analysing :revising} state) (:writing st))
       (writing (:writing st)))
     (when (and busy? (seq sources))
       [:ul.sources-progress
        (for [[name s] (sort-by key sources)]
          [:li [:span name] (source-state s)])])
     (wire events)
     (cond
       (not may-run?) nil
       busy?
       [:button {"data-on:click" "@post('/cancel')"} "Cancel run"]
       :else
       (list
        ;; a run cut short by a restart before it was stored is offered
        ;; again rather than started again unasked
        (when (= :interrupted state)
          (if digest
            [:button {"data-on:click" (str "@post('/digest?kind=" (name (:kind digest)) "&period=" (:period digest) "')")}
             "Write the digest again"]
            [:button {"data-on:click" (str "@post('/run?day=" day "')")}
             "Run " (sources/long-date day) " again"]))
        [:button {"data-on:click" (str "@post('/run?day=" today "')")}
         "Gather today’s news"]
        (when (= today (:day st))
          [:button.secondary {"data-on:click" (str "@post('/run?day=" today "&again=true')")
                              :title "Analyse the news the last run read again, reusing its answers where the questions are the same"}
           "Analyse again"])))]))

(defn- narration-panel
  "What the desk says about the podcast being made or made last, a line
  under the run's, nothing before the first."
  [{:keys [state day done total error pending note device]}]
  (let [line (case state
               :writing (if total
                          [:p "Writing the podcast of " (sources/long-date day) ", segment "
                           (min total (inc done)) " of " total "…"]
                          [:p "Planning the podcast of " (sources/long-date day) "…"])
               :speaking (if note
                           [:p "Recording the podcast of " (sources/long-date day) ": " note "…"]
                           [:p "Recording the podcast of " (sources/long-date day) ": " done " of " total " lines"
                            (when device (str ", on " (tts/device-name device))) "…"])
               :done [:p "Recorded the podcast of " [:a {:href (str "/day/" day)} (sources/long-date day)] "."]
               :failed [:p.bad "The podcast of " (sources/long-date day) " failed: " error]
               :cancelled [:p.muted "The podcast of " (sources/long-date day) " was cancelled."]
               :interrupted [:p.muted "The podcast of " (sources/long-date day)
                             " was cut short when the server restarted."]
               nil)]
    (when line
      [:div#narration.narration
       (cond-> line (#{:writing :speaking} state) with-spinner)
       (when pending [:p.muted "The podcast of " (sources/long-date pending) " is next."])])))

(defn- desk
  "The run desk for the reader `uid`, a part of the sidebar: it changes
  several times a second during a run, and is all a stream sends then.
  With `may-run?` false it shows the runs without the buttons."
  [uid today may-run?]
  (run-panel @(:status (pipeline/lane uid)) today may-run?))

(defn- narration-line
  "The podcast's line under the desk, for the reader `uid`."
  [uid]
  (narration-panel @(:status (narration/lane uid))))

(defn- feed-health
  "The run desk's long view of which feeds have been failing: each source's
  last success and how many times in a row it has failed since."
  [health]
  (when (seq health)
    [:details.health
     [:summary "Feed health (" (count health) ")"]
     [:ul
      (for [{:keys [name last-ok consecutive-failures last-error]} health]
        [:li
         (if (zero? consecutive-failures)
           [:span.ok name]
           [:span.bad {:title last-error}
            name " · " consecutive-failures " failed in a row"])
         (when last-ok
           [:span.muted " · last ok " (subs last-ok 0 (min 10 (count last-ok)))])])]]))

(defn story-href [story] (str "/story/" story))

(defn- story-list
  "The storylines with the latest notes, for the sidebar."
  [stories current]
  (when (seq stories)
    [:nav.history.stories
     [:h2 "Storylines"]
     [:ul
      (for [{:keys [story title]} stories]
        [:li [:a {:href (story-href story) :class (when (= story (:story current)) "current")} title]])]
     [:p [:a {:href "/stories" :class (when (:stories current) "current")} "Every storyline →"]]]))

(defn- stepper
  "Links to the day or the digest of the same kind before and after
  `current`; nothing on a page that is neither."
  [archive digests {:keys [day kind period]}]
  (when (or day kind)
    (let [[prev next href] (if day
                             (conj (news/adjacent-days (map :day archive) day) #(str "/day/" %))
                             (conj (news/adjacent-days (map :period (filter #(= kind (:kind %)) digests)) period)
                                   #(digest-href kind %)))]
      [:div.stepper
       (if prev [:a {:href (href prev)} "← Earlier"] [:span.muted "← Earlier"])
       (if next [:a {:href (href next)} "Later →"] [:span.muted "Later →"])])))

(defn- topics-key
  "Where the browser keeps the reader `uid`'s topics: under their id with
  several readers, so a browser that changes hands doesn't show one
  reader's to the next, and under the key from before readers for one."
  [uid]
  (cond-> "newsroom.topics.v1" uid (str ".reader-" uid)))

(defn- reader-line
  "Who is signed in, and a button to sign out, when newsroom has several
  readers. Signing out forgets the reader's topics in this browser."
  [uid]
  (when-let [{:keys [name email]} *reader*]
    [:form.reader {:method "post" :action "/logout"
                   :data-topics-key (topics-key uid)
                   :onsubmit "try { localStorage.removeItem(this.dataset.topicsKey) } catch (_) {}"}
     [:span (or (not-empty name) (not-empty email) "Signed in")]
     " · "
     [:button.link {:type "submit"} "Sign out"]]))

(defn- sidebar
  "What goes inside the sidebar. `current` is the page's {:day}, {:kind
  :period}, {:story}, {:stories true}, {:record true} or {:search}; `uid`
  the reader it is drawn for, whose runs and podcasts it shows."
  [archive digests stories current health uid]
  (list
   [:header.masthead
    [:a {:href "/"} [:h1 "The Newsroom"]]
    [:p.tagline "Daily briefing & analysis"]
    (reader-line uid)]
   [:p.config-link [:a {:href "/config" :class (when (:config current) "current")} "Config"]
    " · " [:a {:href "/record" :class (when (:record current) "current")} "Track record"]
    (when (:world-model (current-config))
      (list " · " [:a {:href "/world" :class (when (:world current) "current")} "World outlook"]))]
   [:form.search-box {:action "/search" :method "get" :role "search"}
    [:input {:type "search" :name "q" :value (get-in current [:search :q])
             :placeholder "Search the briefings" :aria-label "Search the briefings"}]]
   [:label.jump
    [:span "Go to date"]
    [:input {:type "date" :value (:day current)
             "data-on:change" "evt.target.value && (window.location = '/day/' + evt.target.value)"}]]
   (stepper archive digests current)
   [desk uid (pipeline/today) *may-run?*]
   [narration-line uid]
   (feed-health health)
   (story-list stories current)
   (digest-list :month "Monthly" digests current)
   (digest-list :week "Weekly" digests current)
   (history archive current)))

;; --- the track record -------------------------------------------------------------

(def ^:private verdict-names
  {"held" "Held" "partly" "Partly" "failed" "Failed" "open" "Still open" "unresolved" "Unresolved"})

(defn- projection-item
  "A judged projection: what was claimed, by whom and when, the verdict,
  and why it held or missed."
  [{:keys [claim source by made-on due status closeness reason story url subject]}]
  [:li {:class (str "verdict " status)}
   [:p.result-meta
    [:span.kind (verdict-names status status)]
    (when closeness (str " · closeness " closeness))
    " · " subject]
   [:p.claim claim]
   [:p.muted
    (if source (list (if url [:a {:href url :rel "noopener" :target "_blank"} source] source)
                     (when by (str ", " by)))
        retrospective/own-name)
    ", " (sources/long-date made-on) ", due " (sources/long-date due)
    (when story (list " · " [:a {:href (story-href story)} "storyline"]))]
   (when-not (str/blank? reason) [:p reason])])

(defn- lessons-list [lessons]
  [:ul.lessons
   (for [{:keys [subject lesson]} lessons]
     [:li [:span.kind subject] " " lesson])])

(defn- retrospective-section
  "A digest's retrospective, when it had one: how the projections that
  fell due held, and the lessons kept from them."
  [st kind period]
  (when-let [{:keys [summary lessons]} (store/retrospective st kind period)]
    (let [checked (store/projections-checked st kind period)]
      [:section.retrospective
       [:h2 "How the projections held"]
       (when-not (str/blank? summary) [:p summary])
       (when (seq lessons)
         (list [:h3 "Lessons kept"] (lessons-list lessons)))
       (when (seq checked)
         [:details.gathered
          [:summary "The projections judged (" (count checked) ")"]
          [:ol.judged (map projection-item checked)]])])))

(defn- standings-table [recs]
  [:table.standings
   [:thead [:tr [:th "Source"] [:th "Judged"] [:th "Held"] [:th "Partly"] [:th "Failed"]
            [:th {:title "How near the outcomes came, from 0 to 1"} "Closeness"]
            [:th {:title "The closeness, held toward the middle until the record is long"} "Score"]]]
   [:tbody
    (for [{:keys [outlet name judged held partly failed closeness score]} recs]
      [:tr {:class (when (nil? outlet) "own")}
       [:td name] [:td judged] [:td held] [:td partly] [:td failed] [:td closeness] [:td score]])]])

(def ^:private judged-shown
  "How many of the latest judged projections the track record lists."
  40)

(defn- record-article [st]
  (let [judged (store/judged-projections st)
        latest (store/latest-retrospective st)
        standings (retrospective/standings judged)]
    [:article.briefing.track-record
     [:p.dateline "Track record"]
     [:h1 "How the projections have held"]
     [:p.standfirst "The briefings and digests make projections, and the outlets put forward their own "
      "expectations. Once a week or a month is over, the ones that have fallen due are checked against what "
      "happened, and every source is ranked within each subject by how close its calls came."]
     (if (and (empty? judged) (nil? latest))
       [:p.muted "Nothing has been judged yet. Projections are recorded with each briefing and checked by the "
        "retrospective after each weekly and monthly digest, once they fall due."]
       (list
        (when (seq (:lessons latest))
          (list [:h2 "Lessons"]
                [:p.muted "Kept by the retrospective of "
                 [:a {:href (digest-href (:kind latest) (:period latest))}
                  (pipeline/period-label (:kind latest) (:period latest))]
                 ", and given to the analyst with every briefing."]
                (lessons-list (:lessons latest))))
        (when (seq standings)
          (list [:h2 "By subject"]
                [:p.muted "A source's record on one subject says nothing about another. The score is the "
                 "closeness held toward the middle until the record is long, so one lucky call doesn't top "
                 "the table."]
                (for [subject retrospective/subjects
                      :let [recs (get standings subject)]
                      :when (seq recs)]
                  (list [:h3 subject] (standings-table recs)))))
        (when (seq judged)
          (list [:h2 "Judged"]
                [:ol.judged (map projection-item (take judged-shown judged))]))))]))

;; --- the world model ----------------------------------------------------------------

(defn world-href [node] (str "/world?node=" (java.net.URLEncoder/encode (str node) "UTF-8")))

(defn- pct [p] (when p (str (Math/round (* 100.0 (double p))) "%")))

(defn- against [x base]
  (when (and x base (pos? base)) (format "%.1f×" (/ (double x) base))))

(defn- outlook-table [rows linked?]
  [:table.standings.outlook
   [:thead [:tr [:th "Place"] [:th "Channel"]
            [:th {:title (str "The model's chance of a material escalation from the quarter before ("
                                    (world/escalation-bar world/horizon)
                                    " in its units), calibrated by its record")}
             "Chance"]
            [:th {:title "The chance the base rate of such places gives"} "Base rate"]
            [:th {:title "The quarter's expected level against the quarter before"} "Expected"]
            [:th {:title "Eight times in ten it falls in this range"} "80% range"]]]
   [:tbody
    (for [{:keys [node channel p-cal p-escalate p-clim expected low high recent] :as r} rows
          :let [base (or (:last r) recent)]]
      [:tr
       [:td (if linked? [:a {:href (world-href node)} (world/label node)] (world/label node))]
       [:td (world/channel-name channel)] [:td (pct (or p-cal p-escalate))] [:td (pct p-clim)]
       [:td (against expected base)] [:td (against low base) "–" (against high base)]])]])

(def ^:private world-risks-shown
  "How many of each group's likeliest escalations the world outlook lists."
  10)

(defn- latest-outlook [st]
  (when-let [{:keys [made]} (store/latest-world-forecast st "9999-12-31")]
    [made (store/world-forecast st made)]))

(def ^:private kind-names
  {:dyad "Between countries" :pair "Between a country's actors" :actor "A country's actors"
   :province "Provinces" :country "Countries" :subregion "Subregions" :region "Regions"})

(defn- world-record [st]
  (let [record (world/record st)
        rows (for [[[kind channel] r] record
                   :when (and (kind-names kind) (some #{channel} world/escalation-channels))]
               [kind channel r])]
    (when (seq rows)
      (list [:h2 "How its outlooks have held"]
            [:p.muted "On the eve of each quarter its outlook is kept, and once the quarter is over, scored "
             "against what happened, beside the base rate of escalation for such places and each place's own "
             "history. The outcomes recalibrate its probabilities. A Brier score is lower the better; skill is "
             "how much lower the model's is than the base rate's. Its likeliest escalations are also judged as "
             "projections on the " [:a {:href "/record"} "track record"] ", like an outlet's."]
            [:table.standings
             [:thead [:tr [:th "Places"] [:th "Channel"] [:th "Forecasts"] [:th "Escalated"]
                      [:th "Brier"] [:th "Base rate's"] [:th "History's"] [:th "Skill"]]]
             [:tbody (for [[kind channel {:keys [n positives brier-cal brier-clim brier-hist] :as r}] rows]
                       [:tr [:td (kind-names kind)] [:td (world/channel-name channel)] [:td n] [:td positives]
                        [:td (some->> brier-cal (format "%.3f"))] [:td (some->> brier-clim (format "%.3f"))]
                        [:td (some->> brier-hist (format "%.3f"))] [:td (pct (world/skill r))]])]]))))

(defn- world-article [st node]
  (let [[made rows] (latest-outlook st)
        mine (when node (filterv #(= node (:node %)) rows))]
    [:article.briefing.world-outlook
     [:p.dateline (if node [:a {:href "/world"} "World outlook"] "World outlook")]
     [:h1 (if node (world/label node) "What the world model expects")]
     [:p.standfirst "A statistical model of the world's events, learned from decades of coded events and from "
      "the events coded from each day's reports since, gives its view of the next " world/horizon " weeks: how "
      "likely the violence, coercion, protest and verbal conflict between countries, within them, in each "
      "country and in each region is to rise well above the quarter before. It counts who did what to whom and "
      "how places drive each other; it knows nothing of the reasons."]
     (cond
       (nil? made)
       [:p.muted "There is no outlook yet. The model gives one once it has learned a whole week of coded "
        "events, after a briefing is filed with the world model on."]

       node
       (list
        (if (empty? mine)
          [:p.muted "The outlook of " (sources/long-date made) " has nothing on " (world/label node)
           ", which is quiet or not in the model."]
          (list [:p.muted "As of " (sources/long-date made) "."]
                (outlook-table (sort-by #(- (or (:p-cal %) 0.0)) mine) false)))
        (let [channels (or (seq (distinct (map :channel (sort-by #(- (or (:p-cal %) 0.0)) mine))))
                           world/escalation-channels)
              drivers (for [c channels
                            :let [ds (filter #(<= 0.02 (:share %)) (world/drivers st node c 6))]
                            :when (seq ds)]
                        [c ds])]
          (when (seq drivers)
            (list [:h2 "What drives it"]
                  [:p.muted "The strongest influences the model has learned on each channel, by the share of "
                   "its usual activity each accounts for, at the fast and the slow time scale."]
                  (for [[c ds] drivers]
                    (list [:h3 (str/capitalize (world/channel-name c))]
                          [:ul.drivers (for [{:keys [source] :as d} ds]
                                         [:li (if (= source node)
                                                (world/driver-line d)
                                                [:a {:href (world-href source)} (world/driver-line d)])])]))))))

       :else
       (list
        [:p.muted "As of " (sources/long-date made) ". Pick a place to see what drives it."]
        (for [{:keys [title kinds]} world/groups
              :let [top (world/risks rows kinds world-risks-shown (world/min-rise *config*))]
              :when (seq top)]
          (list [:h2 title] (outlook-table top true)))
        (world-record st)))]))

;; --- the day -----------------------------------------------------------------------

(defn- gathered [sources noted]
  [:details.gathered
   [:summary "Everything gathered for the day (" (count sources) ")"]
   [:ol
    (for [{:keys [n title url source summary also story informs note gap]} sources]
      [:li {:id (str "source-" n) :value n}
       [:a {:href url :rel "noopener" :target "_blank"} title]
       (when-not (str/blank? source) [:span.muted " — " source])
       (when (seq informs)
         [:span.muted " · precedent for "
          (interpose ", " (for [i informs] [:a {:href (str "#source-" i)} (str "[" i "]")]))])
       (when-not (str/blank? note) [:p.summary.note [:strong "What it teaches: "] note])
       (when-not (str/blank? gap) [:p.summary.note [:strong "Found for what the reporting left out: "] gap])
       (when-let [note (get noted story)]
         [:span.muted " · storyline: " [:a {:href (story-href story)} (:title note)]])
       (when (seq also)
         [:span.muted " · also "
          (interpose ", " (for [{:keys [source url]} also]
                            (if url [:a {:href url :rel "noopener" :target "_blank"} source] source)))])
       (when-not (str/blank? summary) [:p.summary summary])])]])

(defn- duration
  "A podcast's length, 12:34, or 1:02:03 past an hour."
  [seconds]
  (let [s (long (Math/round (double seconds)))
        h (quot s 3600)
        m (quot (rem s 3600) 60)]
    (if (pos? h)
      (format "%d:%02d:%02d" h m (rem s 60))
      (format "%d:%02d" m (rem s 60)))))

(defn- podcast-slot
  "The day's podcast, a player with its transcript, under the dateline.
  The player keeps its id, so the article drawn again while it plays
  leaves it playing. With no podcast yet (`recorded` nil), what the
  narration of the reader `uid` is doing on the day, or a button to record
  one when `offer?`; how far it has got is the desk's to show, since the
  article is drawn again only as the work moves on (see `fragment`)."
  [uid day recorded offer?]
  (if-let [{:keys [created-at seconds transcript]} recorded]
    [:section#podcast.podcast
     [:p.podcast-label "Podcast" (when seconds [:span.muted " · " (duration seconds)])]
     [:audio#podcast-player {:controls true :preload "none"
                             :src (str "/day/" day ".mp3?v=" (java.net.URLEncoder/encode (str created-at) "UTF-8"))}]
     (when (seq transcript)
       [:details.transcript
        [:summary "Transcript"]
        (for [{:keys [speaker text]} transcript]
          [:p [:strong speaker] " " (podcast/readable text)])])]
    (let [{:keys [state pending] :as now} @(:phase (narration/lane uid))]
      (cond
        (and (= day (:day now)) (= :writing state))
        [:p#podcast.podcast.muted "The podcast of this briefing is being written…"]
        (and (= day (:day now)) (= :speaking state))
        [:p#podcast.podcast.muted "The podcast of this briefing is being recorded…"]
        (= day pending)
        [:p#podcast.podcast.muted "The podcast of this briefing will be recorded next."]
        offer?
        [:p#podcast.podcast
         [:button.quiet {"data-on:click" (str "@post('/podcast?day=" day "')")} "Record a podcast of this briefing"]]))))

(defn- podcast-player
  "The podcast's place in the article for `day`: a part of its own, with
  what it shows read here, since the part is shared between readers."
  [st day]
  (let [recorded (store/narration st day)]
    [podcast-slot (store/user-id st) day recorded
     (boolean (and (nil? recorded)
                   (not (false? (:podcast (current-config))))
                   (tts/available? (:podcast-engine (current-config) :kitten-2))))]))

(defn- article [st day]
  (if-let [{:keys [markdown sources model provider created-at]} (store/day st day)]
    [:article.briefing
     [:p.dateline (sources/long-date day)]
     (podcast-player st day)
     (walkthrough/walkthrough markdown sources)
     [:footer.meta
      "Written by " provider (when model (str " / " model))
      (when created-at (str " at " (subs created-at 0 (min 16 (count created-at)))))
      " · " [:a {:href (str "/day/" day ".md")} "markdown"]]
     (gathered sources (store/notes st (keep :story sources)))]
    [:article.briefing.empty
     [:p.dateline (sources/long-date day)]
     [:h1 "No briefing for this day"]
     (if (= day (pipeline/today))
       [:p "Today’s news hasn’t been gathered yet."
        (if *may-run?*
          " Use the button in the sidebar to gather and analyse it now."
          " It is gathered and analysed on the newsroom’s schedule.")]
       [:p "Nothing was gathered on this day."])]))

(defn- digest-article [st kind period]
  (if-let [{:keys [markdown sources model provider created-at]} (store/digest st kind period)]
    [:article.briefing
     [:p.dateline (digest-title kind period)]
     [:div.prose (h/raw (md/html markdown))]
     [:footer.meta
      "Written by " provider (when model (str " / " model))
      (when created-at (str " at " (subs created-at 0 (min 16 (count created-at)))))
      " · " [:a {:href (str (digest-href kind period) ".md")} "markdown"]]
     (retrospective-section st kind period)
     [:details.gathered
      [:summary "Every source the digest was given (" (count sources) ")"]
      [:ol
       (for [{:keys [n day title url source]} sources]
         [:li {:id (str "source-" n) :value n}
          [:a {:href url :rel "noopener" :target "_blank"} title]
          [:span.muted " — " (when-not (str/blank? source) (str source ", ")) (sources/long-date day)]])]]]
    (let [[from to] (trends/period-range kind period)
          ended? (neg? (compare to (pipeline/today)))]
      [:article.briefing.empty
       [:p.dateline (digest-title kind period)]
       [:h1 "No digest for this " (name kind)]
       (cond
         (not ended?) [:p "The " (name kind) " isn’t over yet. Its digest is written once it is."]
         (empty? (store/coverage-between st from to)) [:p "There are no briefings for this " (name kind) "."]
         :else (list [:p "The digest is written from the briefings of " (pipeline/period-label kind period) "."]
                     [:button {"data-on:click" (str "@post('/digest?kind=" (name kind) "&period=" period "')")}
                      "Write this digest"]))])))

;; --- storylines --------------------------------------------------------------------

(defn- span-of
  "When a note's storyline ran: 3 September 2026, or from one day to another."
  [{:keys [first-day last-day]}]
  (if (or (nil? first-day) (= first-day last-day))
    (sources/long-date last-day)
    (str (sources/long-date first-day) " to " (sources/long-date last-day))))

(defn- stories-article [st]
  (let [all (store/all-notes st)]
    [:article.briefing.storylines
     [:p.dateline "Storylines"]
     [:h1 "The stories the briefings follow"]
     (if (empty? all)
       [:p.muted "No storylines yet. A note is kept on every story a briefing cites, from the next run on."]
       (list
        [:p.muted "Each one keeps a running note: where it stands and the facts that moved it, "
         "compacted from the reports after every briefing. The latest updated come first."]
        [:ul.story-index
         (for [{:keys [story title summary facts] :as note} all]
           [:li
            [:h3 [:a {:href (story-href story)} title]]
            [:p.muted (span-of note) " · " (count facts) (if (= 1 (count facts)) " fact" " facts")]
            (when-not (str/blank? summary) [:p summary])])]))]))

(defn- coverage-chart
  "A storyline's coverage, a bar a day as wide as the outlets carrying it."
  [coverage briefed]
  (let [top (reduce max 1 (map :outlets coverage))]
    [:ol.coverage
     (for [{:keys [day outlets cited?]} coverage]
       [:li
        [:span.day (if (contains? briefed day)
                     [:a {:href (str "/day/" day)} (sources/long-date day)]
                     (sources/long-date day))]
        [:span.bar [:span {:style (str "width:" (long (* 100 (/ outlets top))) "%")}]]
        [:span.count outlets (if (= 1 outlets) " outlet" " outlets") (when cited? " · cited")]])]))

(defn- story-article [st story]
  (if-let [{:keys [title summary facts] :as note} (get (store/notes st [story]) story)]
    (let [coverage (store/story-coverage st story)]
      [:article.briefing.storyline
       [:p.dateline "Storyline · " (span-of note)]
       [:h1 title]
       (when-not (str/blank? summary) [:p.standfirst summary])
       [:h2 "How it went"]
       [:ol.facts
        (for [{:keys [day text url source headline]} facts]
          [:li
           [:span.day (sources/long-date day)]
           [:p text
            (when url
              [:span.muted " — " [:a {:href url :rel "noopener" :target "_blank"} (or headline url)]
               (when-not (str/blank? source) (str ", " source))])]])]
       (when (seq coverage)
         (list [:h2 "Coverage"]
               [:p.muted "The outlets carrying it each day it was in the news."]
               (coverage-chart coverage (set (store/days st)))))])
    [:article.briefing.empty
     [:p.dateline "Storyline"]
     [:h1 "No notes on this storyline"]
     [:p "It may never have been cited by a briefing, or its notes were dropped with its days. "
      [:a {:href "/stories"} "Every storyline"]]]))

;; --- search ------------------------------------------------------------------------

(def ^:private kind-names
  {:day ["Briefing" "Briefings"] :digest ["Digest" "Digests"] :source ["Source" "Sources"]
   :story ["Storyline" "Storylines"] :fact ["Fact" "Facts"]})

(def ^:private per-page 30)

(defn- search-href [{:keys [q kind sort page]}]
  (str "/search?q=" (java.net.URLEncoder/encode (str q) "UTF-8")
       (when kind (str "&kind=" (name kind)))
       (when (= :newest sort) "&sort=newest")
       (when (and page (> page 1)) (str "&page=" page))))

(defn- found-when
  "When a result is from: its day, or a digest's period."
  [{:keys [kind ref day]}]
  (if (= :digest kind)
    (let [[k period] (str/split ref #"/" 2)
          label (pipeline/period-label (keyword k) period)]
      (str (str/upper-case (subs label 0 1)) (subs label 1)))
    (when day (sources/long-date day))))

(defn- result [{:keys [kind title href url cited? snippet] :as r}]
  [:li
   [:p.result-meta
    [:span.kind (first (kind-names kind))]
    (when-let [w (found-when r)] (list " · " w))
    (when (and (= :source kind) cited?) " · cited")]
   [:h3 [:a {:href href} title]]
   (when (seq snippet)
     [:p.snippet (for [[text mark?] snippet] (if mark? [:mark text] text))])
   (when url
     [:p.result-link [:a {:href url :rel "noopener" :target "_blank"} url]])])

(defn- search-article [st {:keys [q kind sort page] :as query}]
  (let [page (max 1 (or page 1))
        {:keys [results counts corrections]}
        (search/search st q {:kind kind :sort sort :limit (inc per-page) :offset (* per-page (dec page))})
        more? (> (count results) per-page)
        total (reduce + 0 (vals counts))]
    [:article.briefing.search
     [:p.dateline "Search"]
     [:form.search-form {:action "/search" :method "get" :role "search"}
      [:input {:type "search" :name "q" :value q :placeholder "Words, or a \"quoted phrase\""
               :aria-label "Search"}]
      (when kind [:input {:type "hidden" :name "kind" :value (name kind)}])
      [:select {:name "sort" :aria-label "Order" "data-on:change" "evt.target.form.submit()"}
       [:option {:value "best" :selected (not= :newest sort)} "Best match"]
       [:option {:value "newest" :selected (= :newest sort)} "Newest first"]]
      [:button {:type "submit"} "Search"]]
     (cond
       (str/blank? q)
       [:p.muted "Search every briefing and digest, the sources gathered for each day, and the "
        "storylines' notes and facts. Every word must match, a misspelt one by its near spellings; "
        "put words in quotes to match them as a phrase."]

       :else
       (list
        (when (seq corrections)
          [:p.corrections "Including near spellings: "
           (interpose "; " (for [[w near] corrections]
                             (list [:em w] " → " (str/join ", " near))))])
        [:nav.kinds
         [:a {:href (search-href (assoc query :kind nil :page nil)) :class (when-not kind "current")}
          "All " [:span.count total]]
         (for [k search/kinds :when (or (pos? (get counts k 0)) (= k kind))]
           [:a {:href (search-href (assoc query :kind k :page nil)) :class (when (= k kind) "current")}
            (second (kind-names k)) " " [:span.count (get counts k 0)]])]
        (if (empty? results)
          [:p "Nothing matches “" q "”."]
          [:ol.results (map result (take per-page results))])
        (when (or more? (> page 1))
          [:div.stepper
           (if (> page 1) [:a {:href (search-href (assoc query :page (dec page)))} "← Better matches"] [:span])
           (if more? [:a {:href (search-href (assoc query :page (inc page)))} "More →"] [:span])])))]))

(defn fragment
  "The content of one live part of a page, by the selector its stream
  patches: \"#sidebar\" or \"#article\". `current` is the page's {:day},
  {:kind :period} for a digest's, {:story} for a storyline's, {:stories
  true} for the list of them, {:record true} for the track record,
  {:world true} for the world model's outlook, {:world node} for one
  place's, or
  {:search {:q :kind :sort :page}} for a search's results.

  The two stream apart because each re-renders only when a ratom it read
  changes. The sidebar reads the run's status, which changes several times a
  second during a run, and the podcast's; the article reads only `stored`,
  and the podcast's phase, which changes as its work moves on rather than
  at every line, so it, the diagram in it and the podcast playing in it
  stay still until a day or a podcast is written."
  [st current selector]
  ;; stored changes when a day is written, so both re-read the store
  @(:stored (pipeline/lane (store/user-id st)))
  (let [current (if (string? current) {:day current} current)]
    (cond
      (not= "#article" selector) (sidebar (store/archive st) (store/digests st) (store/recent-stories st 6)
                                          current (store/source-health st) (store/user-id st))
      (:day current) (article st (:day current))
      (:story current) (story-article st (:story current))
      (:stories current) (stories-article st)
      (:record current) (record-article st)
      (:world current) (world-article st (when (string? (:world current)) (:world current)))
      (:search current) (search-article st (:search current))
      :else (digest-article st (:kind current) (:period current)))))

(defn- topics-pane
  "The reader's topics, a pane on the right that topics.js fills from what
  the reader picked: the passages, a report on them, and a conversation
  about them. It sits outside the live parts of the page, so a re-render
  doesn't touch it. The browser keeps them, under `topics-key`, until
  the reader signs out."
  [uid]
  (list
   [:button.topics-toggle {:type "button" :data-topics "toggle" :aria-controls "topics" :aria-expanded "false"}
    "Topics " [:span.count {:data-topics-count ""} "0"]]
   [:aside#topics.topics (cond-> {:hidden true :aria-label "Your topics"}
                           uid (assoc :data-reader uid :data-topics-key (topics-key uid)))
    [:header
     [:h2 "Your topics"]
     [:button.quiet {:type "button" :data-topics "wide" :title "Widen the pane"} "⤢"]
     [:button.quiet {:type "button" :data-topics "close" :title "Close"} "✕"]]
    [:p.muted.topics-hint "Point at a paragraph of a briefing and press + to add it here. Then ask for a "
     "report on your topics, or ask the analyst about them."]
    [:ol.topics-list]
    [:div.topics-actions
     [:input {:type "text" :name "focus" :data-topics-focus "" :placeholder "What the report should focus on, if anything"
              :aria-label "What the report should focus on"}]
     [:button {:type "button" :data-topics "report"} "Write a report"]
     [:button.quiet {:type "button" :data-topics "clear"} "Clear topics"]]
    [:div.topics-chat {:aria-live "polite"}]
    [:form.topics-ask {:data-topics "ask"}
     [:textarea {:name "question" :rows 3 :placeholder "Ask about your topics" :aria-label "Ask about your topics"}]
     [:div.topics-ask-actions
      [:button.quiet {:type "button" :data-topics "forget"} "New conversation"]
      [:button {:type "submit"} "Ask"]]]]))

(defn page
  "The whole document for a day, or for any other `current` fragment takes,
  or for the config page, {:config {:tree :errors ...}} (see
  newsroom.config-page). The config page's article isn't live, since
  re-drawing it would lose what is being typed into it."
  [st current]
  (let [current (if (string? current) {:day current} current)
        title (cond
                (:config current) "Config"
                (:day current) (sources/long-date (:day current))
                (:story current) (or (:title (get (store/notes st [(:story current)]) (:story current)))
                                     "Storyline")
                (:stories current) "Storylines"
                (:record current) "Track record"
                (:world current) (if (string? (:world current)) (world/label (:world current)) "World outlook")
                (:search current) (if (str/blank? (get-in current [:search :q]))
                                    "Search"
                                    (str "“" (get-in current [:search :q]) "” · Search"))
                :else (digest-title (:kind current) (:period current)))]
    (str "<!DOCTYPE html>"
         (h/html
          [:html {:lang "en"}
           [:head
            [:meta {:charset "utf-8"}]
            [:meta {:name "viewport" :content "width=device-width,initial-scale=1"}]
            ;; a module's own imports can't carry a version, so they are mapped
            ;; to it here, ahead of every module, or a browser keeps the last
            [:script {:type "importmap"}
             (walkthrough/script-json {:imports (into {} (map (juxt identity asset))
                                                      ["/js/story-graph.js" "/js/story-layout.js" "/js/two.module.js"])})]
            [:title (str title " · The Newsroom")]
            [:script {:type "module" :src (asset "/js/datastar.js")}]
            [:link {:rel "stylesheet" :href (asset "/css/style.css")}]
            (when (:day current)
              (list [:link {:rel "modulepreload" :href (asset "/js/two.module.js")}]
                    [:link {:rel "modulepreload" :href (asset "/js/story-layout.js")}]
                    [:link {:rel "modulepreload" :href (asset "/js/story-graph.js")}]))]
           [:body
            [:div.layout
             [:aside#sidebar.sidebar (ds/init-opts {:selector "#sidebar"})
              (fragment st current "#sidebar")]
             (if-let [cfg (:config current)]
              [:main#article (config-page/article (assoc cfg :config (current-config)))]
              [:main#article (dissoc (ds/init-opts {:selector "#article"}) :data-signals)
               (fragment st current "#article")])]
            (when-not (:config current) (topics-pane (when *reader* (store/user-id st))))
            (if (:config current)
              [:script {:type "module" :src (asset "/js/config.js")}]
              (list [:script {:type "module" :src (asset "/js/diagrams.js")}]
                    [:script {:type "module" :src (asset "/js/walkthrough.js")}]
                    [:script {:type "module" :src (asset "/js/topics.js")}]))]]))))
