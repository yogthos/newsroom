(ns newsroom.onsets
  "The onset world, as the monthly and yearly digests read it: bnm's
  governed world store (bnm.world-store), which a separate monthly job
  steps and newsroom only reads.

  Only the country-year rows are read, the :year scale, whose window is
  the 24 months after its origin (bnm.lattice-banking/scales), and only
  for the kinds the caller says are eligible: those that passed the
  usability gate. Regions, the quarter and half-decade scales and the
  research kinds stay out until their own gates pass. A row's change is
  against the same kind, scale and place in the exact world the previous
  digest read (its manifest), or none when that world is gone. A world
  whose files don't check out is refused whole."
  (:require [bnm.world-store :as ws]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def scale
  "The scale read: the country-year forecast."
  :year)

(def horizon-months
  "The :year scale's window: (origin, origin + 24 months]."
  24)

(defn month-index
  "bnm's month index (12 × year + month − 1) of a yyyy-mm or yyyy-mm-dd day."
  [day]
  (+ (* 12 (parse-long (subs day 0 4))) (dec (parse-long (subs day 5 7)))))

(defn month-str
  "The yyyy-mm of bnm's month index `t`."
  [t]
  (format "%04d-%02d" (quot (long t) 12) (inc (mod (long t) 12))))

(defn- month-name [t]
  (let [d (java.time.LocalDate/of (int (quot (long t) 12)) (int (inc (mod (long t) 12))) 1)]
    (str (str/capitalize (str/lower-case (str (.getMonth d)))) " " (.getYear d))))

(defn- country? [place] (boolean (re-matches #"[A-Z]{3}" (str place))))

(defn- year-rows [rows]
  (filter #(and (= scale (:scale %)) (country? (:place %))) rows))

(defn- previous-forecast
  "[file sha256] of `kind`'s forecast in the world at manifest `previous`:
  from that manifest while it is kept, else from the forecast history,
  which keeps a pruned world's entries; nil when neither has it."
  [root previous kind]
  (when previous
    (let [f (io/file root previous)
          m (when (.exists f) (try (read-string (slurp f)) (catch Throwable _ nil)))]
      (if-let [e (get-in m [:kinds kind :forecast])]
        [(:file e) (:sha256 e)]
        (some (fn [h] (when (and (= previous (:manifest h)) (= kind (:kind h))) [(:file h) (:sha256 h)]))
              (ws/forecast-history root))))))

(defn- read-checked [root [file sha256]]
  (when-not (= sha256 (ws/sha256 (io/file root file)))
    (throw (ex-info (str "newsroom.onsets: " file " doesn't match its hash") {:file file})))
  (read-string (slurp (io/file root file))))

(defn- with-before
  "`rows` each with :before {:origin :p}, the same place's year row in the
  world at manifest `previous`, the one the previous digest read, when that
  world's forecast is still on disk and has the place at a different origin.
  At the same origin there is no earlier forecast to compare with: the row
  is marked :same-origin? instead."
  [root previous kind rows]
  (let [e (previous-forecast root previous kind)
        before (when (and e (.exists (io/file root (first e))))
                 (into {} (for [r (year-rows (read-checked root e))] [(:place r) r])))]
    (vec (for [{:keys [place origin p]} rows
               :let [b (get before place)]]
           (cond-> {:place place :origin origin :p p}
             (and b (= origin (:origin b))) (assoc :same-origin? true)
             (and b (not= origin (:origin b))) (assoc :before {:origin (:origin b) :p (:p b)}))))))

(defn outlook
  "The current world under `root`, checked, as {:t :manifest :kinds {kind
  [{:place :origin :p :before}]}} for the `eligible` kinds it holds, each
  row against the world at manifest `previous` (the one the previous digest
  read, nil for none), or nil when nothing was committed. Throws when a
  file doesn't check out."
  [root eligible previous]
  (when-let [path (ws/current-path root)]
    (let [m (ws/manifest root path)]
      {:t (:t m)
       :manifest path
       :kinds (into (sorted-map)
                    (for [kind (sort (keys (:kinds m)))
                          :when (and (contains? eligible kind) (get-in m [:kinds kind :forecast]))]
                      [kind (with-before root previous kind
                              (sort-by :place (year-rows (ws/read-forecast root m kind))))]))})))

;; --- the world's status ------------------------------------------------------------
;; The governed job writes, beside each world, root/status/<t>-<sha256>.edn,
;; named by its content: {:t :manifest :eligible [{:kind :scale :level
;; :status}] :freshness [{:source :edition :through ...}] :forward {...}}.
;; It alone says what may be shown: the store has hashes, not grades.

(def ^:private cleared
  "The one eligibility the digests show: the country-year forecast of a
  development-eligible kind."
  {:scale :year :level :country :status :development-eligible})

(defn status
  "The status written for the world at manifest `current`, or nil when
  there is none, or none whose content matches the hash in its name."
  [root current]
  (let [d (io/file root "status")]
    (some (fn [f]
            (let [[_ h] (re-matches #"\d+-([0-9a-f]{64})\.edn" (.getName f))
                  s (when (and h (= h (ws/sha256 f))) (try (read-string (slurp f)) (catch Throwable _ nil)))]
              (when (and (map? s) (= current (:manifest s))) s)))
          (sort-by #(.getName %) (or (seq (.listFiles d)) [])))))

(defn eligible
  "The kinds the status `s` clears for the digests: development-eligible
  at the country-year scale, and nothing else."
  [s]
  (set (for [e (:eligible s) :when (= cleared (select-keys e (keys cleared)))] (:kind e))))

(defn stale?
  "Whether the world `o` is older than the last month of a period ending on
  `period-end`."
  [o period-end]
  (< (long (:t o)) (month-index period-end)))

(defn- pct [p] (format "%.1f%%" (* 100.0 (double p))))

(defn- kind-name [kind] (str/replace kind "_" " "))

(defn block
  "What a digest is told of the world `o`: for each kind its `top` likeliest
  countries, each against the previous digest's world, with the window,
  the world's origin and manifest, and whether it is older than the period
  ending on `period-end`."
  [o {:keys [period-end top]}]
  (str "## The onset world\n\n"
       "Probabilities from bnm's governed onset world, a statistical model fitted to decades of "
       "open data, stepped monthly. World of " (month-name (:t o)) " (" (:manifest o) ")."
       (when (stale? o period-end)
         (str " This world is older than this period: it doesn't know the period's last months."))
       " Weigh these against the reporting, don't repeat them; a probability is not a prediction "
       "that the event happens.\n\n"
       (str/join
        "\n\n"
        (for [[kind rows] (:kinds o) :when (seq rows)
              :let [origin (:origin (first rows))]]
          (str "### " (kind-name kind) ": probability of an onset within the " horizon-months
               " months after " (month-name origin) "\n\n"
               (str/join "\n" (for [{:keys [place p before same-origin?]} (take top (sort-by (comp - :p) rows))]
                                (str "- " place " " (pct p)
                                     (cond
                                       before (str " (" (pct (:p before)) " in the previous digest's world, origin "
                                                   (month-name (:origin before)) ")")
                                       same-origin? " (same forecast origin as the previous digest's world)"
                                       :else " (no earlier forecast)")))))))
       "\n"))

(def ^:private source-names
  {"vdem" "V-Dem" "pwt" "the Penn World Table" "maddison" "Maddison" "cow-nmc" "COW's NMC"
   "laeven-valencia" "Laeven-Valencia" "ucdp-acd" "UCDP/PRIO"})

(defn- through-str
  "A YYYY-MM month as \"January 2026\"; a year or anything else as it is."
  [s]
  (if (re-matches #"\d{4}-\d{2}" (str s)) (month-name (month-index s)) s))

(defn- freshness-line
  "The status's :freshness, as bnm.world-status writes it: each edition with
  its last data year, then each kind's catalogue coverage."
  [entries]
  (when (seq entries)
    (str "Its inputs, as of their latest editions: "
         (str/join "; " (for [{:keys [source edition through kind]} entries]
                          (if kind
                            (str "the " (kind-name kind) " catalogue" (when through (str ", through " (through-str through))))
                            (str (get source-names source source) (when edition (str " " edition))
                                 (when through (str ", through " through))))))
         ".")))

(defn- forward-line [{:keys [scored-origins since]}]
  (if (and scored-origins (pos? (long scored-origins)))
    (str "Scored on outcomes at " scored-origins " origins since " (month-name since) ".")
    "Its forecasts are not yet scored on outcomes after it was made, only on the past it was fitted and tested on."))

(defn section
  "The onset world's section for a digest of the period ending on
  `period-end`, from the store at `root`: {:block :manifest}, the manifest
  read for the digest to record, compared with `previous`, the one the
  previous digest read; or {:omitted reason} when there is nothing it may
  show."
  ([root previous period-end] (section root previous period-end {}))
  ([root previous period-end {:keys [top] :or {top 10}}]
   (try
     (if-let [path (and root (ws/current-path root))]
       (if-let [s (status root path)]
         (let [o (outlook root (eligible s) previous)]
           (if (seq (filter (comp seq val) (:kinds o)))
             {:manifest path
              :block (str (block o {:period-end period-end :top top})
                          "\n" (str/join " " (remove nil? [(freshness-line (:freshness s)) (forward-line (:forward s))]))
                          "\n")}
             {:omitted "no kind in the onset world is cleared to show"}))
         {:omitted "the onset world has no status, so nothing in it is cleared to show"})
       {:omitted "no onset world has been committed"})
     (catch Exception e
       {:omitted (str "the onset world was refused: " (ex-message e))}))))
