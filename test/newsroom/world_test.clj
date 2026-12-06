(ns newsroom.world-test
  (:require [bnm.core :as bnm]
            [bnm.store :as bnm-store]
            [bnm.time]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [newsroom.store :as store]
            [newsroom.ui]
            [newsroom.world :as world]))

(def ^:private sources
  [{:n 1 :title "Strikes on Beirut" :url "https://e.com/1" :summary "Israel struck." :published "2026-10-14"}
   {:n 2 :title "Protests in Kyiv" :url "https://e.com/2" :summary "Crowds gathered." :published nil}
   {:n 3 :title "Why it won't hold" :url "https://e.com/3" :summary "An argument." :kind :analysis}
   {:n 4 :title "The 1982 invasion" :url "https://e.com/4" :summary "History." :precedent true}])

(deftest the-coder-reads-the-days-reports-in-full-where-they-were-read
  (let [as (world/articles sources {"https://e.com/1" (str "Israeli jets struck Beirut. " (str/join (repeat 4000 "x")))}
                           "2026-10-15")]
    (is (= [1 2] (map :n as)) "neither the analysis nor the precedents")
    (is (= ["https://e.com/1" "https://e.com/2"] (map :url as)))
    (is (str/starts-with? (:text (first as)) "Israeli jets struck Beirut."))
    (is (<= (count (:text (first as))) 3001) "clipped")
    (is (= "Crowds gathered." (:text (second as))) "the summary of one not read")
    (is (= "2026-10-15" (:published (second as))) "undated, the day's")))

(deftest the-coders-answer-is-read-into-events-by-article
  (let [as (world/articles sources {} "2026-10-15")
        answer (str "```json\n{\"events\": ["
                    "{\"article\": 1, \"date\": \"2026-10-14\", \"actor\": \"ISR\", \"actor_sector\": \"MIL\","
                    " \"target\": \"LBN\", \"where\": \"LBN\", \"type\": \"assault\", \"mode\": \"did\", \"quote\": \"struck\"},"
                    "{\"article\": \"2\", \"actor\": \"Ukraine\", \"type\": \"protest\", \"mode\": \"did\"},"
                    "{\"article\": 9, \"actor\": \"RUS\", \"target\": \"UKR\", \"type\": \"consult\"},"
                    "{\"article\": 1, \"actor\": \"ISR\", \"type\": \"assault\", \"retrospective\": true},"
                    "{\"article\": 1, \"actor\": \"ISR\", \"type\": \"gossip\"}]}\n```")
        es (world/coded answer as "2026-10-15")]
    (is (= [["https://e.com/1" "20261014" "ISR" "MIL" "LBN" :assault]
            ["https://e.com/2" "20261015" "UKR" nil nil :protest]
            ["https://e.com/1" "20261015" "RUS" nil "UKR" :consult]]
           (map (juxt :url :date :a1 :s1 :a2 :type) es))
        "an article out of the batch is credited to its first; the history and the unknown type are dropped")
    (is (not-any? #(contains? % :article) es))
    (is (empty? (world/coded "not json" as "2026-10-15")))))

(defn- days-of-events
  "`n` days of events from `from`: fighting between RUS and UKR that flares
  in its last weeks, protests in FRA, talks between USA and CHN."
  [from n]
  (for [d (range n)
        :let [date (str/replace (str (.plusDays (java.time.LocalDate/parse from) d)) "-" "")
              flare (if (< (- n 60) d) 5 1)]
        e (concat (repeat (* 3 flare) {:a1 "RUS" :a2 "UKR" :type :assault :mode :did})
                  (repeat 3 {:a1 "FRA" :type :protest :mode :did})
                  (repeat 5 {:a1 "USA" :a2 "CHN" :type :consult :mode :did}))]
    (assoc e :date date)))

(deftest the-model-scores-its-quarterly-outlooks-and-recalibrates
  (let [db (store/open "sqlite::memory:")]
    (try
      (is (nil? (world/outlook! db 10)) "nothing before a week is learned")
      (doseq [day (partition-by :date (days-of-events "2026-01-05" 300))]
        (world/learn! db day))
      (is (< 2 (get-in (world/record db) [[:country :violence] :periods]))
          "learning registers an outlook on each quarter's eve, and scores it once the quarter is over")
      (is (seq (world/outlook! db 10)) "the briefing's outlook is simulated apart from the registered one")
      (let [record (world/record db)]
        (is (pos? (get-in record [[:country :violence] :n])) "the quarters over were scored")
        (is (number? (world/skill (get record [:country :violence])))))
      (testing "what it learned is in the database, the history and record with it"
        (let [back (bnm/load (store/world-model-store db))]
          (is (= (:bin (world/model db)) (:bin back)))
          (is (= (world/record db) (bnm/record back)))
          (is (seq (:calibration back)))))
      (testing "a place's drivers are read from the database"
        (is (seq (world/drivers db "UKR" :violence 3))))
      (finally (store/close db)))))

(deftest the-model-starts-from-the-pretrained-snapshot
  (let [trained (reduce #(bnm/add-events %1 "gdelt" %2) (bnm/create)
                        (partition-by :date (days-of-events "2025-01-06" 120)))
        file (java.io.File/createTempFile "seed" ".bnm")
        db (store/open "sqlite::memory:")
        said (atom [])]
    (try
      (.delete file)
      (bnm-store/write-file trained (str file))
      (world/seed! db nil #(swap! said conj %))
      (is (store/world-model-empty? db) "no seed, no model")
      (world/seed! db (str file) #(swap! said conj %))
      (is (= (:bin trained) (world/learned-bin db)) "the snapshot, as trained")
      (is (= ["Loaded the world model's pretrained snapshot"] @said))
      (world/learn! db (days-of-events "2025-05-12" 3))
      (world/seed! db (str file) #(swap! said conj %))
      (is (= 1 (count @said)) "only into an empty database")
      (finally (store/close db) (.delete file)))))

(def ^:private stored
  [{:made "2026-10-15" :horizon 13 :node "SDN" :channel :violence :kind :country :recent 10.0 :last 10.0
    :expected 15.0 :low 8.0 :high 24.0 :p-escalate 0.6 :p-cal 0.55}
   {:made "2026-10-15" :horizon 13 :node "FRA" :channel :protest :kind :country :recent 30.0 :last 20.0
    :expected 33.0 :low 25.0 :high 45.0 :p-escalate 0.2 :p-cal 0.25}
   {:made "2026-10-15" :horizon 13 :node "RUS|UKR" :channel :violence :kind :dyad :recent 50.0 :last 40.0
    :expected 70.0 :low 40.0 :high 90.0 :p-escalate 0.7 :p-cal 0.65}
   {:made "2026-10-15" :horizon 13 :node "UKR:OPP" :channel :protest :kind :actor :recent 5.0 :last 4.0
    :expected 7.0 :low 3.0 :high 12.0 :p-escalate 0.4 :p-cal 0.45}
   {:made "2026-10-15" :horizon 13 :node "s/eastern-africa" :channel :violence :kind :subregion :recent 50.0
    :last 50.0 :expected 70.0 :low 40.0 :high 90.0 :p-escalate 0.9 :p-cal 0.9}
   {:made "2026-10-15" :horizon 13 :node "USA" :channel :verbal-coop :kind :country :recent 90.0 :last 90.0
    :expected 95.0 :low 80.0 :high 110.0 :p-escalate 0.9 :p-cal 0.9}])

(deftest the-analyst-is-told-the-likeliest-escalations-at-every-level
  (let [record {[:country :violence] {:n 40 :periods 3 :positives 6 :brier-cal 0.08 :brier-clim 0.1}}
        block (world/outlook-block "2026-10-15" stored record
                                   [[["UKR" :violence] [{:source "UKR" :kind :self :scale :slow :channel :violence
                                                         :share 0.45}
                                                        {:source "RUS|UKR" :kind :parent :scale :fast
                                                         :channel :violence :share 0.2}]]]
                                   identity 1.0)]
    (is (str/starts-with? block "## The world model's outlook"))
    (is (str/includes? block "Between countries, the likeliest escalations:\n- Russia – Ukraine: violence, P(material escalation from last quarter) = 0.65; expected 1.8×, 80% range 1.0×–2.3×"))
    (is (str/includes? block "Within countries, the likeliest escalations:\n- Ukraine: opposition: protest"))
    (is (str/includes? block "- Sudan: violence, P(material escalation from its usual quarter) = 0.55;"))
    (is (< (str/index-of block "Sudan") (str/index-of block "France")) "the likeliest first")
    (is (str/includes? block "Regions, the likeliest escalations:\n- Eastern africa: violence"))
    (is (not (str/includes? block "United States")) "only the channels that escalate")
    (is (str/includes? block "- Violence: 40 forecasts over 3 quarters, 6 escalations; 20% better than the base rate"))
    (is (str/includes? block "- Ukraine's violence: its own violence (slow, 45%); Russia – Ukraine's violence (fast, 20%)"))
    (is (str/includes? block "at least 1.5× the quarter it is measured from and at least 0.52 more")
        "what a material escalation is, as bnm.eval scores it")
    (is (nil? (world/outlook-block "2026-10-15" [] {} [] identity 1.0)) "nothing to tell")))

(deftest the-likeliest-escalations-between-and-of-countries-are-the-models-projections
  (let [ps (world/projections stored "2026-10-15" 5 (fn [d n] (str d "+" n)) 1.0)]
    (is (= ["Russia – Ukraine" "Sudan"] (map #(first (str/split (:claim %) #"'s ")) ps))
        "those it gives at least even odds, not the regions'")
    (is (= {:made-on "2026-10-15" :subject "conflict" :source "World model" :outlet "World model" :due "2026-10-15+91"}
           (dissoc (first ps) :claim)))
    (is (str/includes? (:claim (first ps)) "escalates materially from last quarter (at least 1.5× and 0.52 more, in the model's units) over the 13 weeks"))))

(deftest the-places-of-the-days-stories-are-its-countries-and-their-pairs
  (is (= ["UKR" "RUS" "RUS|UKR" "FRA" "FRA|UKR"]
         (world/story-places [{:story "a" :name "Ukraine" :kind "country"}
                              {:story "a" :name "Russia" :kind "country"}
                              {:story "a" :name "Kyiv" :kind "place"}
                              {:story "b" :name "Ukraine" :kind "country"}
                              {:story "b" :name "Russia" :kind "country"}
                              {:story "c" :name "France" :kind "country"}
                              {:story "c" :name "Ukraine" :kind "country"}]))))

(deftest places-are-named-as-a-reader-knows-them
  (is (= ["Ukraine" "Russia – Ukraine" "Eastern africa" "the world" "Ukraine (the rest)" "Ukraine: opposition"]
         (map world/label ["UKR" "RUS|UKR" "s/eastern-africa" "world" "UKR:*" "UKR:OPP"])))
  (is (= "UKR" (world/place "Ukraine")))
  (is (= "UKR" (world/place "ukr")))
  (is (nil? (world/place "Atlantis"))))

(defn- coded-day!
  "Store `events` as coded from one article for `day`, as the coding step
  does before learning from them."
  [db day url events]
  (store/save-world-events! db day "test-coder@plover-2" [url] (map #(assoc % :url url) events)))

(deftest events-coded-but-not-learned-are-learned-on-the-next-run
  (let [db (store/open "sqlite::memory:")
        day1 (days-of-events "2026-01-05" 3)
        day2 (days-of-events "2026-01-12" 3)]
    (try
      (coded-day! db "2026-01-07" "https://e.com/a" day1)
      (is (= ["https://e.com/a"] (store/unlearned-urls db)) "a crash after coding leaves them waiting")
      (world/learn-pending! db)
      (is (empty? (store/unlearned-urls db)) "learned, and marked so with the model's save")
      (let [pending (:pending (world/model db))]
        (is (seq pending))
        (world/learn-pending! db)
        (is (= pending (:pending (world/model db))) "nothing is learned twice"))
      (testing "a save that fails leaves its articles to learn again"
        (coded-day! db "2026-01-14" "https://e.com/b" day2)
        (with-redefs [bnm/save! (fn [_ _] (throw (ex-info "disk full" {})))]
          (is (thrown? Exception (world/learn-pending! db))))
        (is (= ["https://e.com/b"] (store/unlearned-urls db)))
        (world/learn-pending! db)
        (is (empty? (store/unlearned-urls db))))
      (testing "and the marks are kept in the database with the model"
        (let [back (bnm/load (store/world-model-store db))]
          (is (= (:pending (world/model db)) (:pending back)))))
      (finally (store/close db)))))

(deftest the-snapshot-is-checked-against-its-checksum
  (let [trained (reduce #(bnm/add-events %1 "gdelt" %2) (bnm/create)
                        (partition-by :date (days-of-events "2025-01-06" 60)))
        file (java.io.File/createTempFile "seed" ".bnm")
        db (store/open "sqlite::memory:")]
    (try
      (.delete file)
      (bnm-store/write-file trained (str file))
      (is (thrown-with-msg? Exception #"checksum"
                            (world/seed! db {:seed (str file) :sha256 (apply str (repeat 64 "0"))} identity)))
      (is (store/world-model-empty? db) "a snapshot that doesn't match isn't loaded")
      (world/seed! db {:seed (str file) :sha256 (world/sha256-file (str file))} identity)
      (is (= (:bin trained) (world/learned-bin db)))
      (finally (store/close db) (.delete file)))))

(def ^:private finland
  "A quiet place whose last quarter was unusually quiet: the model expects
  it back near its usual level, a fractional rise in its units."
  {:made "2026-10-15" :horizon 13 :node "FIN" :channel :violence :kind :country :recent 1.03 :last 0.6
   :expected 1.17 :low 0.48 :high 2.04 :p-escalate 0.46 :p-cal 0.95})

(deftest only-material-rises-are-escalations-worth-telling
  (testing "the rise is the expected total above the baseline, in the model's normalized units"
    (is (< (Math/abs (- 0.57 (world/rise finland))) 1e-9))
    (is (= 5.0 (world/rise (assoc finland :last 10.0 :expected 15.0))))
    (is (= 2.0 (world/rise (dissoc (assoc finland :recent 3.0 :expected 5.0) :last))) "its usual quarter without a last"))
  (testing "a Finland-like fractional rise is left out, larger ones kept"
    (let [rows (conj stored finland)]
      (is (= "FIN" (:node (first (world/risks rows #{:country} 3 0.0)))) "with no threshold it leads")
      (is (= ["SDN" "FRA"] (map :node (world/risks rows #{:country} 3 1.0))))))
  (testing "the boundary: a rise of exactly the threshold counts"
    (let [at (assoc finland :last 1.0 :expected 2.0)
          under (assoc finland :last 1.0 :expected 1.999)]
      (is (= ["FIN"] (map :node (world/risks [at] #{:country} 3 1.0))))
      (is (empty? (world/risks [under] #{:country} 3 1.0)))))
  (testing "the threshold is the setting's, the same one everywhere"
    (is (= 1.0 (world/min-rise {})))
    (is (= 0.25 (world/min-rise {:world-min-expected-rise 0.25})))))

(deftest the-briefing-the-page-and-the-projections-agree-on-what-is-material
  (let [rows (conj stored finland)
        block (fn [t] (world/outlook-block "2026-10-15" rows {} [] identity t))
        projected (fn [t] (set (map #(first (str/split (:claim %) #"'s ")) (world/projections rows "2026-10-15" 5 str t))))]
    (is (not (str/includes? (block 1.0) "Finland")))
    (is (not (contains? (projected 1.0) "Finland")))
    (is (str/includes? (block 0.0) "Finland"))
    (is (contains? (projected 0.0) "Finland"))
    (let [st (store/open "sqlite::memory:")]
      (try
        (store/save-world-forecast! st "2026-10-15" rows)
        (binding [newsroom.ui/*config* {:world-model true}]
          (is (not (str/includes? (newsroom.ui/page st {:world true}) "Finland"))))
        (binding [newsroom.ui/*config* {:world-model true :world-min-expected-rise 0.0}]
          (is (str/includes? (newsroom.ui/page st {:world true}) "Finland")))
        (finally (store/close st))))))

(deftest reports-read-before-coverage-was-kept-keep-their-weeks-legacy-reading
  ;; an upgrade: a day coded before coverage was kept, not yet learned, in the
  ;; same week as the first covered days. Its events go to the model first, so
  ;; the week is read as before rather than scaled by its covered days
  (let [db (store/open "sqlite::memory:")
        days (vec (partition-by :date (days-of-events "2026-01-08" 7)))
        d #(str (.plusDays (java.time.LocalDate/parse "2026-01-08") %))]
    (try
      (coded-day! db (d 0) "https://e.com/old" (days 0))
      (doseq [i [1 2 3]]
        (store/cover-day! db (d i))
        (coded-day! db (d i) (str "https://e.com/n" i) (days i)))
      (world/learn-pending! db)
      (is (empty? (store/unlearned-urls db)) "all four days learned")
      (is (nil? (get-in (world/model db) [:pending (quot (bnm.time/day (str/replace (d 0) "-" "")) 7) :coverage "newsroom"]))
          "the week keeps the legacy reading")
      (finally (store/close db)))))

(deftest a-day-is-covered-only-when-all-its-reports-were-coded
  ;; the model reads a week's counts per day covered: a day whose coding
  ;; failed in part is not a quiet day, and its events wait until it is covered
  (let [db (store/open "sqlite::memory:")
        week (fn [from] (partition-by :date (days-of-events from 7)))]
    (try
      (doseq [[i day] (map-indexed vector (week "2026-01-08"))
              :let [d (str (.plusDays (java.time.LocalDate/parse "2026-01-08") i))]]
        (coded-day! db d (str "https://e.com/w1-" i) day)
        (when (< i 4) (store/cover-day! db d)))
      (world/learn-pending! db)
      (let [m (world/model db)
            bin (fn [day] (quot (bnm.time/day (str/replace day "-" "")) 7))]
        (is (= 4 (count (get-in m [:pending (bin "2026-01-08") :coverage "newsroom"]))) "four covered days")
        (is (= 3 (count (store/unlearned-urls db))) "the three uncovered days' reports wait")
        (testing "covered days with nothing coded still move the model's weeks on"
          (doseq [i (range 7 21)]
            (store/cover-day! db (str (.plusDays (java.time.LocalDate/parse "2026-01-08") i))))
          (world/learn-pending! db)
          (is (= (bin "2026-01-15") (:bin (world/model db))) "two later quiet weeks close the first two")
          (is (empty? (store/unlearned-urls db)) "reports of a week already learned are cleared, as late")
          (is (empty? (store/unlearned-coverage db)) "and every coverage is marked learned")))
      (finally (store/close db)))))
