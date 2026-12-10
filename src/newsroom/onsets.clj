(ns newsroom.onsets
  "The onset world, as the monthly and yearly digests read it: bnm's
  governed world store (bnm.world-store), which a separate monthly job
  steps and newsroom only reads.

  Only the country-year rows are read, the :year scale, whose window is
  the 24 months after its origin (bnm.lattice-banking/scales), and only
  for the kinds the caller says are eligible: those that passed the
  usability gate. Regions, the quarter and half-decade scales and the
  research kinds stay out until their own gates pass. A row's change is
  against the same kind, scale and place at the scale's previous origin,
  no more than a year back. A world whose files don't check out is refused whole."
  (:require [bnm.world-store :as ws]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def scale
  "The scale read: the country-year forecast."
  :year)

(def cadence-months
  "How often the :year scale's origin moves (bnm.lattice-banking/scales :per):
  a change is taken only against a forecast made at most this long before."
  12)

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

(defn- earlier-forecasts
  "[t file sha256] of each earlier world's forecast for `kind`, newest
  first: the store's manifests and the forecast history (worlds pruned
  since), less `current`'s and any file no longer there."
  [root current kind]
  (let [read-edn #(try (read-string (slurp (io/file root %))) (catch Throwable _ nil))
        from-manifests (for [p (ws/manifests root) :when (not= p current)
                             :let [m (read-edn p) e (get-in m [:kinds kind :forecast])] :when e]
                         [(:t m) (:file e) (:sha256 e)])
        from-history (for [h (ws/forecast-history root) :when (and (= kind (:kind h)) (not= current (:manifest h)))]
                       [(:t h) (:file h) (:sha256 h)])]
    (->> (concat from-manifests from-history)
         (filter #(.exists (io/file root (second %))))
         (sort-by first >)
         (reduce (fn [acc x] (if (some #(= (second %) (second x)) acc) acc (conj acc x))) []))))

(defn- read-checked [root [_ file sha256]]
  (when-not (= sha256 (ws/sha256 (io/file root file)))
    (throw (ex-info (str "newsroom.onsets: " file " doesn't match its hash") {:file file})))
  (read-string (slurp (io/file root file))))

(defn- with-before
  "`rows` each with :before {:origin :p}, the same place's year row in the
  latest earlier forecast at an earlier origin no more than a cadence back,
  when there is one: anything older is no change since the last forecast."
  [root current kind rows]
  (let [earlier (delay (mapv #(year-rows (read-checked root %)) (earlier-forecasts root current kind)))]
    (vec (for [{:keys [place origin p]} rows
               :let [b (some (fn [rs] (some #(when (and (= place (:place %)) (<= (- origin cadence-months) (:origin %)) (< (:origin %) origin)) %) rs))
                             @earlier)]]
           (cond-> {:place place :origin origin :p p}
             b (assoc :before {:origin (:origin b) :p (:p b)}))))))

(defn outlook
  "The current world under `root`, checked, as {:t :manifest :kinds {kind
  [{:place :origin :p :before}]}} for the `eligible` kinds it holds, or nil
  when nothing was committed. Throws when a file doesn't check out."
  [root eligible]
  (when-let [path (ws/current-path root)]
    (let [m (ws/manifest root path)]
      {:t (:t m)
       :manifest path
       :kinds (into (sorted-map)
                    (for [kind (sort (keys (:kinds m)))
                          :when (and (contains? eligible kind) (get-in m [:kinds kind :forecast]))]
                      [kind (with-before root path kind (sort-by :place (year-rows (ws/read-forecast root m kind))))]))})))

(defn stale?
  "Whether the world `o` is older than the last month of a period ending on
  `period-end`."
  [o period-end]
  (< (long (:t o)) (month-index period-end)))

(defn- pct [p] (format "%.1f%%" (* 100.0 (double p))))

(defn- kind-name [kind] (str/replace kind "_" " "))

(defn block
  "What a digest is told of the world `o`: for each kind its `top` likeliest
  countries, each against its earlier forecast, with the window, the
  world's origin and manifest, and whether it is older than the period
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
               (str/join "\n" (for [{:keys [place p before]} (take top (sort-by (comp - :p) rows))]
                                (str "- " place " " (pct p)
                                     (if before
                                       (str " (" (pct (:p before)) " at " (month-name (:origin before)) ")")
                                       " (no earlier forecast)")))))))
       "\n"))
