(ns newsroom.pipeline-test
  (:require [bnm.core :as bnm]
            [bnm.world-store :as ws]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ebb.core :as m]
            [newsroom.analysis :as analysis]
            [newsroom.embed :as embed]
            [newsroom.pipeline :as pipeline]
            [newsroom.plugin :as plugin]
            [newsroom.screen :as screen]
            [newsroom.sources :as sources]
            [newsroom.store :as store]
            [newsroom.ui :as ui]
            [newsroom.world :as world]))

(defn- item [n day]
  {:title (str "Story " n) :url (str "https://e.com/" n) :source "Fixture"
   :summary (str "About " n) :published (str day "T08:00:00Z")})

(defmethod sources/fetch-items ::fixture [{:keys [ns name]} {:keys [day] :as ctx}]
  (sources/emit! ctx (str "Reading fixture " name) {:url (str "https://e.com/feed/" name)})
  (mapv #(item % day) ns))

(defmethod sources/fetch-items ::transcribed [_ {:keys [day]}]
  [(assoc (item 7 day) :text "Transcript of the video: what was said, in full.")
   (item 8 day)])

(defmethod sources/fetch-items ::slow [_ _]
  (Thread/sleep 5000)
  [(item 99 "2026-09-30")])

(defmethod sources/fetch-items ::broken [_ _]
  (throw (ex-info "feed is down" {})))

(defmethod sources/fetch-items ::distinct [{:keys [name]} {:keys [day]}]
  ;; two genuinely different stories in the same broad area: a rate decision
  ;; and an election, both "economics-flavoured" words
  (case name
    "Fed watcher" [{:title "Federal Reserve holds rates steady at September meeting"
                    :url "https://fed.example.com/rates-held"
                    :source name
                    :summary "The Federal Reserve left its policy rate unchanged, citing steady inflation progress."
                    :published (str day "T08:00:00Z")}]
    "Pollster" [{:title "Opposition party widens lead in national polling average"
                 :url "https://polls.example.com/average"
                 :source name
                 :summary "The opposition widened its polling lead, weeks before the general election."
                 :published (str day "T08:00:00Z")}]))

(defmethod sources/fetch-items ::dupe [{:keys [name suffix]} {:keys [day]}]
  ;; the same wire story, word for word, at another outlet's address
  [{:title "Central banks warn of rising sovereign debt"
    :url (str "https://" suffix ".example.com/debt-warning")
    :source name
    :summary "Finance ministers from the G7 met to discuss rising sovereign debt levels."
    :published (str day "T08:00:00Z")}])

(def ^:private reads (atom 0))

(defmethod sources/fetch-items ::changing [{:keys [name]} {:keys [day]}]
  ;; a feed that has one more update each time it's read
  (let [n (swap! reads inc)]
    [{:title "Federal Reserve holds rates steady as inflation cools"
      :url "https://desk.example.com/fed" :source name
      :summary "The central bank kept its benchmark rate unchanged." :published (str day "T08:00:00Z")}
     {:title (str "Live: the summit, update " n)
      :url (str "https://desk.example.com/summit/" n) :source name
      :summary "Leaders met for a second day." :published (str day "T09:00:00Z")}]))

(defmethod sources/fetch-items ::running [{:keys [name]} {:keys [day]}]
  ;; the outlet's headlines for the day: listed first is a one-off, then a
  ;; story that has been running all week
  (case name
    "Desk" [{:title "Local bakery wins regional bread award"
             :url "https://desk.example.com/bread" :source name
             :summary "A family bakery took first prize at the county fair."
             :published (str day "T08:00:00Z")}
            {:title "Federal Reserve signals it will hold interest rates steady again"
             :url "https://desk.example.com/fed" :source name
             :summary "The central bank kept its benchmark rate unchanged and pointed to inflation."
             :published (str day "T08:00:00Z")}]))

(defn- ctx [sources chat]
  {:config {:sources sources :source-timeout-ms 500 :lookback-days 1
            :max-items 10
            ;; the fixture stories are all near-alike text, so embedding
            ;; must stay off unless a test turns it on
            :dupe-threshold nil
            :providers {} :roles {:analyst :local}}
   :store (store/open "sqlite::memory:")
   :template "Brief {{date}}.\n\n{{sources}}"
   :chat chat})

(deftest a-run-gathers-analyses-and-stores-the-day
  (let [prompts (atom [])
        c (ctx [{:type ::fixture :name "A" :ns [1 2 3]}
                {:type ::fixture :name "B" :ns [2 4]}
                {:type ::slow :name "Slow"}
                {:type ::broken :name "Broken"}]
               (fn [llm req]
                 (swap! prompts conj (-> req :messages first :content))
                 (doseq [d [{:reasoning "Let me "} {:reasoning "think."}
                            {:text "# Today\n\n"} {:text "## The mechanics\n\nOne [1], "}
                            {:text "two [2, 3], unknown [9]."}]]
                   ((:on-delta req) d))
                 {:content "# Today\n\n## The mechanics\n\nOne [1], two [2, 3], unknown [9]."
                  :model "fake"}))
        summary (m/? (pipeline/run-task c "2026-09-30"))
        day (store/day (:store c) "2026-09-30")]
    (testing "every report is kept, and a story two sources carry is kept once"
      (is (= ["https://e.com/1" "https://e.com/2" "https://e.com/4" "https://e.com/3"] (map :url (:sources day)))))
    (testing "a slow and a broken source cost only their own items"
      (is (= :failed (get-in @pipeline/status [:sources "Slow" :state])))
      (is (str/includes? (get-in @pipeline/status [:sources "Slow" :error]) "timed out"))
      (is (= "feed is down" (get-in @pipeline/status [:sources "Broken" :error]))))
    (testing "the prompt numbers the sources"
      (is (str/starts-with? (first @prompts) "Brief 30 September 2026 (2026-09-30)."))
      (is (str/includes? (first @prompts) "[3] Story 4 (Fixture)")))
    (testing "the briefing links its citations and lists what it cited"
      (is (str/includes? (:markdown day) "One [[1]](https://e.com/1)"))
      (is (str/includes? (:markdown day) "unknown [9]"))
      (is (= [1 2 3] (map :n (:cited day))))
      (is (= "fake" (:model day)))
      (is (= "local" (:provider day))))
    (testing "the run tells the page what it is doing"
      (let [events (:events @pipeline/status)
            texts (map :text events)
            has? (fn [s] (some #(str/includes? % s) texts))]
        (is (has? "Reading fixture A"))
        (is (some #(= "https://e.com/feed/A" (:url %)) events) "a fetch links to what it reads")
        (is (has? "A: 3 items"))
        (is (has? "Broken failed: feed is down"))
        (is (has? "Slow timed out"))
        (is (has? "4 reports to analyse"))
        (is (has? "Asking local (local-model) to write the briefing"))
        (is (has? "The model is thinking"))
        (is (has? "The model is writing"))
        (is (has? "Filed the briefing: 3 of 4 sources cited"))
        (is (every? :at events))
        (is (= 1 (count (filter #(str/includes? % "is writing") texts))) "said once, not per delta"))
      (let [w (:writing @pipeline/status)]
        (is (= 6 (:words w)) "words of prose, not markup or citations")
        (is (= "The mechanics" (:section w)))
        (is (str/ends-with? (:tail w) "unknown [9]."))))
    (is (= {:day "2026-09-30" :items 4 :cited 3} (select-keys summary [:day :items :cited])))))

(deftest a-run-with-nothing-gathered-fails-and-stores-nothing
  (let [c (ctx [{:type ::broken :name "Broken"}] (fn [_ _] (throw (ex-info "not called" {}))))]
    (is (thrown-with-msg? Exception #"no items were gathered"
                          (m/? (pipeline/run-task c "2026-09-30"))))
    (is (nil? (store/day (:store c) "2026-09-30")))))

(deftest a-failed-model-call-stores-nothing
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}]
               (fn [_ _] (throw (ex-info "DeepSeek 401: bad key" {}))))]
    (is (thrown-with-msg? Exception #"401" (m/? (pipeline/run-task c "2026-09-30"))))
    (is (nil? (store/day (:store c) "2026-09-30")))))

(deftest only-one-run-at-a-time-and-a-cancel-stops-it
  (let [c (ctx [{:type ::slow :name "Slow"}] (fn [_ _] {:content "x [1]"}))]
    (is (pipeline/start-run! c "2026-09-30"))
    (is (not (pipeline/start-run! c "2026-09-30")) "a second run is refused")
    (is (pipeline/cancel-run!))
    (loop [i 0] (when (and (pipeline/running?) (< i 50)) (Thread/sleep 20) (recur (inc i))))
    (is (not (pipeline/running?)))
    (is (= :cancelled (:state @pipeline/status)) (pr-str (select-keys @pipeline/status [:error :state])))
    (is (nil? (store/day (:store c) "2026-09-30")))))

(deftest every-item-in-the-window-is-kept
  (let [results [{:items (mapv #(item % "2026-09-30") (range 1 31))}
                 {:items (mapv #(item % "2026-09-30") [40 41])}
                 {:items []}]]
    (testing "an outlet's thirtieth item is as much the day's as its first"
      (is (= 32 (count (pipeline/day-items results {} "2026-09-30")))))
    (testing "the outlets are taken in turn"
      (is (= ["https://e.com/1" "https://e.com/40" "https://e.com/2" "https://e.com/41" "https://e.com/3"]
             (take 5 (map :url (pipeline/day-items results {} "2026-09-30"))))))))

(defmethod sources/fetch-items ::busy [_ {:keys [day]}]
  ;; a busy outlet's day, the one report that matters well down its feed
  (assoc (mapv #(assoc (item % day) :title (str "Routine report " %)) (range 1 41))
         27 (assoc (item 28 day) :title "S Korea's Kospi plunges over 7% as chip stocks tumble")))

(defn- sorting-answer
  "The desk's sorting of the reports in prompt `p`, each a story of its
  own, as important as `importance` says of its title."
  [p importance]
  (str "{\"stories\": ["
       (str/join ", " (for [[_ n title] (re-seq #"(?m)^\[(\d+)\] (.*?) \(" p)]
                        (str "{\"title\": \"" title "\", \"reports\": [" n "], \"importance\": "
                             (importance title) ", \"status\": \"developing\"}")))
       "], \"junk\": []}"))

(deftest a-big-story-deep-in-a-busy-feed-reaches-the-briefing
  (let [prompts (atom [])
        c (-> (ctx [{:type ::busy :name "Economic Times"}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       {:content (if (str/includes? p "You sort the reports")
                                   (sorting-answer p #(if (str/includes? % "Kospi") 9 2))
                                   "# Today\n\nMarkets [1].")
                        :model "fake"})))
              (update :config merge {:group-stories true :max-items 10}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [brief (last @prompts)]
      (is (str/includes? brief "Kospi plunges") "the crash is in what the analyst reads")
      (is (< (str/index-of brief "Kospi plunges") (str/index-of brief "Routine report"))
          "ahead of the routine reports")
      (is (>= 10 (count (re-seq #"(?m)^\[\d+\] " brief))) "and the day is still cut to :max-items"))))

(defn- sorting-run
  "Run the busy day with the desk sorting through `sort`, a fn of the
  sorting prompt and how many times the desk has been asked; the prompts
  sent, in order."
  [sort]
  (let [prompts (atom [])
        asked (atom 0)
        c (-> (ctx [{:type ::busy :name "Economic Times"}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       {:content (if (str/includes? p "You sort the reports")
                                   (sort p (swap! asked inc))
                                   "# Today\n\nMarkets [1].")
                        :model "fake"})))
              (update :config merge {:group-stories true :max-items 50}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    @prompts))

(defn- sorts [prompts] (filter #(str/includes? % "You sort the reports") prompts))

(defn- kospi-first? [prompts]
  (let [brief (last prompts)]
    (< (str/index-of brief "Kospi plunges") (str/index-of brief "Routine report"))))

(deftest the-sorting-goes-a-batch-at-a-time
  (with-redefs [analysis/sorting-batch 15]
    (let [prompts (sorting-run (fn [p _] (sorting-answer p #(if (str/includes? % "Kospi") 9 2))))]
      (is (= 3 (count (sorts prompts))) "40 reports, 15 a call")
      (is (every? #(<= (count (re-seq #"(?m)^\[\d+\] " %)) 15) (sorts prompts)))
      (is (= 40 (count (re-seq #"(?m)^\[\d+\] " (last prompts)))) "every report reaches the analyst")
      (is (kospi-first? prompts)))))

(deftest a-cut-off-sorting-is-asked-again
  (with-redefs [analysis/sorting-batch 15]
    (let [prompts (sorting-run (fn [p n]
                                 (if (= 1 n)
                                   "{\"stories\": [{\"title\": \"Rou"
                                   (sorting-answer p #(if (str/includes? % "Kospi") 9 2)))))]
      (is (= 4 (count (sorts prompts))) "the batch whose answer was cut off is asked once more")
      (is (kospi-first? prompts))
      (is (some #(str/includes? (:text %) "asked again") (:events @pipeline/status))))))

(deftest reports-a-sorting-leaves-out-are-asked-about-again
  (let [prompts (sorting-run (fn [p n]
                               (if (= 1 n)
                                 (sorting-answer (str/replace p #"(?m)^\[\d+\] S Korea.*$" "") (constantly 2))
                                 (sorting-answer p #(if (str/includes? % "Kospi") 9 2)))))
        [_ again] (sorts prompts)]
    (is (= 1 (count (re-seq #"(?m)^\[\d+\] " again))) "only the report left out is asked about")
    (is (str/includes? again "Kospi plunges"))
    (is (kospi-first? prompts))))

(defn- screened-run
  "Run the busy day with :screen-threshold 0.3, the screening model
  scoring the crash as news and the routine reports as soft, and
  `available?` saying whether it can run; the sorting prompts sent."
  [available?]
  (with-redefs [screen/available? (constantly available?)
                screen/serious #(if (str/includes? (:title %) "Kospi") 0.9 0.1)]
    (let [prompts (atom [])
          c (-> (ctx [{:type ::busy :name "Economic Times"}]
                     (fn [_ req]
                       (let [p (-> req :messages first :content)]
                         (swap! prompts conj p)
                         {:content (if (str/includes? p "You sort the reports")
                                     (sorting-answer p (constantly 5))
                                     "# Today\n\nMarkets [1].")
                          :model "fake"})))
                (update :config merge {:group-stories true :max-items 50 :screen-threshold 0.3}))]
      (m/? (pipeline/run-task c "2026-09-30"))
      (sorts @prompts))))

(deftest the-screening-leaves-the-soft-news-out-of-the-sorting
  (let [[sorting] (screened-run true)]
    (is (= 1 (count (re-seq #"(?m)^\[\d+\] " sorting))) "only the news is sorted")
    (is (str/includes? sorting "Kospi plunges"))
    (is (some #(str/includes? (:text %) "Left out 39 reports the screening read as") (:events @pipeline/status))))
  (testing "where the model can't run, every report is sorted"
    (is (= 40 (count (re-seq #"(?m)^\[\d+\] " (first (screened-run false))))))
    (is (some #(str/includes? (:text %) "can't run here") (:events @pipeline/status)))))

(deftest the-editor-raises-a-story-the-batches-underrated
  (with-redefs [analysis/sorting-batch 15]
    (let [prompts (atom [])
          c (-> (ctx [{:type ::busy :name "Economic Times"}]
                     (fn [_ req]
                       (let [p (-> req :messages first :content)]
                         (swap! prompts conj p)
                         {:content (cond
                                     (str/includes? p "You sort the reports") (sorting-answer p (constantly 3))
                                     (str/includes? p "You edit the day's")
                                     (let [k (second (re-find #"(?m)^(G\d+) \(.*Kospi" p))]
                                       (str "{\"same\": [], \"importance\": {\"" k "\": 9}}"))
                                     :else "# Today\n\nMarkets [1].")
                          :model "fake"})))
                (update :config merge {:group-stories true :max-items 10}))]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 1 (count (filter #(str/includes? % "You edit the day's") @prompts))) "one call over the whole day")
      (is (str/includes? (last @prompts) "Kospi plunges"))
      (is (some #(str/includes? (:text %) "The editor re-rated 1 story") (:events @pipeline/status))))))

(deftest the-window-runs-from-the-lookback-to-the-next-day
  (let [dated (fn [n day] (assoc (item n day) :published (str day "T08:00:00Z")))
        results [{:items [(dated 1 "2026-09-28") (dated 2 "2026-09-29") (dated 3 "2026-09-30")
                          (dated 4 "2026-10-01") (dated 5 "2026-10-02")]}]]
    (is (= ["https://e.com/2" "https://e.com/3" "https://e.com/4"]
           (map :url (pipeline/day-items results {:lookback-days 1 }
                                         "2026-09-30"))))))

(deftest a-source-can-look-further-back-than-the-run
  (let [dated (fn [n day] (assoc (item n day) :published (str day "T08:00:00Z")))
        items [(dated 1 "2026-09-26") (dated 2 "2026-09-27") (dated 3 "2026-09-30")]]
    (is (= ["https://e.com/3" "https://e.com/2/b"]
           (map :url (pipeline/day-items [{:items items} {:items (mapv #(update % :url str "/b") (take 2 items))
                                                         :lookback-days 3}]
                                         {:lookback-days 1 } "2026-09-30")))
        "the second result's own lookback reaches the 27th, the config's doesn't")
    (is (= [(dated 3 "2026-09-30")]
           (pipeline/day-items [{:items items :lookback-days nil}] {:lookback-days 1} "2026-09-30")))))

(deftest a-report-that-brings-its-text-is-not-read-again
  (let [prompts (atom [])
        fetched (atom [])
        c (-> (ctx [{:type ::transcribed :name "T"}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       {:content (if (str/includes? p "prepares the dossiers") "{\"dossiers\": []}" "# Today\n\nOne [1].")
                        :model "fake"})))
              (update :config merge {:dossier-stories 5 :read-articles 3}))]
    (with-redefs [sources/fetch-text (fn [url _] (swap! fetched conj url) (throw (ex-info "no" {})))]
      (m/? (pipeline/run-task c "2026-09-30")))
    (is (= ["https://e.com/8"] @fetched) "only the report without its text is read")
    (is (some #(str/includes? % "Full text:\nTranscript of the video: what was said, in full.") @prompts)
        "the dossier is written from the text the source brought")))

(deftest a-model-that-runs-out-of-tokens-says-so
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}]
                (fn [_ _] {:content "" :reasoning "lots" :finish-reason "length"}))]
    (is (thrown-with-msg? Exception #"whole token budget \(32768\) for local before writing .* raise :max-tokens"
                          (m/? (pipeline/run-task c "2026-09-30"))))))

(deftest a-run-drops-the-days-past-the-limit
  (let [c (-> (ctx [{:type ::fixture :name "A" :ns [1]}] (fn [_ _] {:content "x [1]"}))
              (assoc-in [:config :keep-days] 2))]
    (doseq [d ["2026-09-27" "2026-09-28" "2026-09-29"]]
      (store/save-day! (:store c) {:day d :sources [] :cited [] :markdown d :model "m" :provider "p"}))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= ["2026-09-30" "2026-09-29"] (store/days (:store c))))
    (is (some #(str/includes? (:text %) "Dropped 2 old days past the limit of 2")
              (:events @pipeline/status)))))

(deftest no-limit-keeps-every-day
  (let [c (-> (ctx [{:type ::fixture :name "A" :ns [1]}] (fn [_ _] {:content "x [1]"}))
              (assoc-in [:config :keep-days] -1))]
    (doseq [d ["2026-09-27" "2026-09-28" "2026-09-29"]]
      (store/save-day! (:store c) {:day d :sources [] :cited [] :markdown d :model "m" :provider "p"}))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= 4 (count (store/days (:store c)))))))

(deftest a-cancel-during-the-model-call-reads-as-cancelled
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}]
               (fn [_ _] (Thread/sleep 5000) {:content "x [1]"}))]
    (is (pipeline/start-run! c "2026-09-30"))
    (loop [i 0] (when (and (not= :analysing (:state @pipeline/status)) (< i 100)) (Thread/sleep 20) (recur (inc i))))
    (is (pipeline/cancel-run!))
    (loop [i 0] (when (and (pipeline/running?) (< i 100)) (Thread/sleep 20) (recur (inc i))))
    (is (not (pipeline/running?)))
    (is (= :cancelled (:state @pipeline/status)) (pr-str (select-keys @pipeline/status [:error :state])))
    (is (nil? (store/day (:store c) "2026-09-30")))))

(deftest stories-in-the-last-briefing-are-left-out
  (let [c (ctx [{:type ::fixture :name "A" :ns [1 2 3]}]
               (fn [_ _] {:content "# Today\n\nTwo [1]." :model "fake"}))
        st (:store c)
        source (fn [n url] {:n n :title (str "Old " n) :url url :source "Fixture" :summary "" :published nil})]
    ;; the latest briefing before the day, however far back
    (store/save-day! st {:day "2026-09-27" :sources [(source 1 "https://e.com/1?utm_source=rss")
                                                     (source 2 "https://e.com/3/")]
                         :cited [] :markdown "old" :model "m" :provider "p"})
    ;; a later day is not the last briefing
    (store/save-day! st {:day "2026-10-02" :sources [(source 1 "https://e.com/2")]
                         :cited [] :markdown "later" :model "m" :provider "p"})
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= ["https://e.com/2"] (map :url (:sources (store/day st "2026-09-30")))))
    (is (some #(str/includes? (:text %) "Left out 2 stories already in the briefings up to 27 September 2026")
              (:events @pipeline/status)))))

(deftest a-day-of-nothing-new-says-so
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}] (fn [_ _] {:content "x" :model "fake"}))]
    (store/save-day! (:store c) {:day "2026-09-29" :sources [{:n 1 :title "Story 1" :url "https://e.com/1"
                                                              :source "Fixture" :summary "" :published nil}]
                                 :cited [] :markdown "old" :model "m" :provider "p"})
    (let [e (try (m/? (pipeline/run-task c "2026-09-30")) nil (catch Exception e e))]
      (is (str/includes? (ex-message e) "already in the briefings up to 29 September 2026")))))

;; --- storylines and digests ----------------------------------------------------

(def ^:private model (delay (embed/load-model)))

(defn- stored-source
  "A source as an earlier day stored it, with its embedding and storyline."
  [n title story]
  {:n n :title title :url (str "https://old.example.com/" n) :source "Wire" :summary "" :published nil
   :story story :vector (embed/embed @model title)})

(deftest a-story-that-keeps-running-comes-first-with-its-coverage
  (let [prompts (atom [])
        c (-> (ctx [{:type ::running :name "Desk"}]
                   (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                     {:content "# Today\n\nRates [1]." :model "fake"}))
              (assoc-in [:config :story-threshold] 0.5))
        st (:store c)]
    (doseq [[d n] [["2026-09-27" 1] ["2026-09-28" 1] ["2026-09-29" 2]]]
      (store/save-day! st {:day d
                           :sources [(stored-source n "Federal Reserve holds rates steady as inflation cools"
                                                    "2026-09-27/1")]
                           :cited [] :markdown d :model "m" :provider "p"}))
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [[first-source second-source] (:sources (store/day st "2026-09-30"))]
      (is (= "https://desk.example.com/fed" (:url first-source)) "the running story outranks the one-off")
      (is (= "2026-09-27/1" (:story first-source)) "and continues its storyline")
      (is (> (:weight first-source) (:weight second-source)))
      (is (= "2026-09-30/2" (:story second-source)) "a story new today is named by its day and number"))
    (is (str/includes? (first @prompts) "Coverage: in the news on 4 days"))
    (is (some #(str/includes? (:text %) "Followed 1 stories from earlier days")
              (:events @pipeline/status)))))

(defn- digest-ctx [chat]
  (-> (ctx [] chat)
      (assoc :digest-template "Digest of {{period}}.\n\n{{days}}\n\n{{stories}}")))

(defn- store-week!
  "A week of briefings in which one story runs every day and another once."
  [st]
  (doseq [[i d] (map-indexed vector ["2026-09-28" "2026-09-29" "2026-09-30" "2026-10-01"])]
    (store/save-day! st {:day d
                         :sources [(assoc (stored-source 1 "Federal Reserve holds rates steady" "2026-09-28/1")
                                          :also [{:source "Other" :url (str "https://other.example.com/" i)}])
                                   (stored-source 2 (str "One-off story " i) (str d "/2"))]
                         :cited [1] :tldr (str "Day " i ".") :markdown d :model "m" :provider "p"})))

(deftest a-weekly-digest-is-written-from-the-stored-days
  (let [prompts (atom [])
        c (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                        {:content "# The week\n\n> Rates held all week [1].\n\n## Overview\n\nSteady [1, 2]." :model "fake"}))
        st (:store c)]
    (store-week! st)
    (is (= {:digest {:kind :week :period "2026-W40"} :items 4 :cited 2}
           (m/? (pipeline/digest-task c :week "2026-W40"))))
    (let [prompt (first @prompts)
          d (store/digest st :week "2026-W40")]
      (is (str/starts-with? prompt "Digest of the week of 28 September 2026."))
      (is (str/includes? prompt "- 28 September 2026: Day 0."))
      (is (str/includes? prompt "### Federal Reserve holds rates steady\nTrend: persistent"))
      (is (not (str/includes? prompt "One-off story")) "a one-outlet one-off isn't a storyline")
      (is (= "Rates held all week." (:tldr d)))
      (is (= 4 (count (:sources d))))
      (is (str/includes? (:markdown d) "## Sources")))
    (testing "the next week's digest builds on it"
      (store/save-day! st {:day "2026-10-05" :sources [(stored-source 1 "Federal Reserve holds rates steady" "2026-09-28/1")
                                                       (assoc (stored-source 2 "Fed again" "2026-09-28/1") :source "Other")]
                           :cited [] :markdown "x" :model "m" :provider "p"})
      (m/? (pipeline/digest-task c :week "2026-W41"))
      (is (str/includes? (second @prompts) "Digest of the week of 5 October 2026."))
      (is (str/includes? (second @prompts) "in the periods before")))))

(deftest a-weekly-digest-builds-on-the-daily-briefings
  (let [prompts (atom [])
        c (-> (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                            {:content "# The week\n\n## Overview\n\nHeld [1]." :model "fake"}))
              (assoc :digest-template "Digest of {{period}}.\n\n{{stories}}"))
        st (:store c)]
    (store-week! st)
    (store/save-day! st {:day "2026-09-29"
                         :sources [(assoc (stored-source 1 "Federal Reserve holds rates steady" "2026-09-28/1")
                                          :also [{:source "Other" :url "https://other.example.com/1"}])]
                         :cited [1] :tldr "Day 1." :model "m" :provider "p"
                         :markdown "# Tuesday\n\n## Overview\n\nThe Fed held again [[1]](https://cited.org/1)."})
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (let [p (first @prompts)]
      (is (str/includes? p "## The week's briefings"))
      (is (str/includes? p "### 29 September 2026\n\n#### Tuesday\n\n##### Overview\n\nThe Fed held again."))
      (is (not (str/includes? p "cited.org")))
      (is (< (str/index-of p "The week's briefings") (str/index-of p "### Federal Reserve holds rates steady"))
          "before the storylines when the template has no place for them"))))

(deftest a-monthly-digest-builds-on-the-weekly-ones
  (let [prompts (atom [])
        c (-> (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                            {:content "# W\n\n## Overview\n\nThe week's reading [1]." :model "fake"}))
              (assoc :digest-template "Digest of {{period}}.\n\n{{briefings}}\n\n{{stories}}"))
        st (:store c)]
    (store-week! st)
    (store/save-day! st {:day "2026-09-24" :sources [] :cited [] :model "m" :provider "p"
                         :markdown "# Thursday\n\n## Overview\n\nA day no week covers.\n\n## Politics\n\nNot this."})
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (m/? (pipeline/digest-task c :month "2026-09"))
    (let [p (second @prompts)]
      (is (str/includes? p "## The month's weekly digests"))
      (is (str/includes? p "### The week of 28 September 2026\n\n#### W\n\n##### Overview\n\nThe week's reading."))
      (is (str/includes? p "### 24 September 2026\n\nA day no week covers.") "a day without a weekly digest gives its overview")
      (is (not (str/includes? p "Not this.")))
      (is (not (str/includes? p "### 29 September 2026")) "a day its week's digest covers isn't repeated"))))

(deftest a-yearly-digest-builds-on-the-monthly-ones
  (let [prompts (atom [])
        c (-> (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                            {:content "# M\n\n## Overview\n\nThe month's reading [1]." :model "fake"}))
              (assoc :digest-template "Digest of {{period}}.\n\n{{briefings}}\n\n{{stories}}"))
        st (:store c)]
    (store-week! st)
    (store/save-day! st {:day "2026-10-06" :sources [] :cited [] :model "m" :provider "p"
                         :markdown "# Tuesday\n\n## Overview\n\nA day no month covers.\n\n## Politics\n\nNot this."})
    (m/? (pipeline/digest-task c :month "2026-09"))
    (m/? (pipeline/digest-task c :year "2026"))
    (let [p (second @prompts)]
      (is (str/includes? p "Digest of 2026."))
      (is (str/includes? p "## The year's monthly digests"))
      (is (str/includes? p "### September 2026\n\n#### M\n\n##### Overview\n\nThe month's reading."))
      (is (str/includes? p "### 6 October 2026\n\nA day no month covers.") "a day without a monthly digest gives its overview")
      (is (not (str/includes? p "Not this.")))
      (is (not (str/includes? p "### 29 September 2026")) "a day its month's digest covers isn't repeated"))
    (is (some? (store/digest st :year "2026")))))

(defn- onset-world!
  "A governed onset world at `t` under a fresh root, its coup country-year
  row at `p`, with a status clearing coup (unless `status?` is false)."
  ([root t p] (onset-world! root t p true))
  ([root t p status?]
   (let [rows [{:scale :year :place "KEN" :origin (dec t) :p p :y nil}]
         m (ws/commit! root {:t t :code "abc"}
                       {"coup" (assoc (ws/put-kind! root "coup" {:t t :st {:book (sorted-map t {:p 0.1})} :forecasts []})
                                      :forecast (ws/put-forecast! root "coup" rows))})
         current (ws/current-path root)]
     (when status?
       (let [d (io/file root "status") tmp (io/file d "x")]
         (.mkdirs d)
         (spit tmp (pr-str {:t t :manifest current :forward {}
                            :eligible [{:kind "coup" :scale :year :level :country :status :development-eligible}]}))
         (.renameTo tmp (io/file d (str t "-" (ws/sha256 tmp) ".edn")))))
     m)))

(deftest a-monthly-digest-is-told-the-onset-world-and-records-which
  (let [prompts (atom [])
        root (let [f (java.io.File/createTempFile "world" "")] (.delete f) (.mkdirs f) (str f))
        c (-> (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                            {:content "# M\n\n## Overview\n\nThe month [1]." :model "fake"}))
              (assoc-in [:config :onset-world] root))
        st (:store c)]
    (store-week! st)
    (store/save-day! st {:day "2026-10-06" :sources [(stored-source 1 "Federal Reserve holds rates steady" "2026-09-28/1")]
                         :cited [1] :markdown "d" :model "m" :provider "p"})
    (testing "with no world the digest goes out without it, and says so"
      (m/? (pipeline/digest-task c :month "2026-09"))
      (is (not (str/includes? (last @prompts) "The onset world")))
      (is (str/includes? (:markdown (store/digest st :month "2026-09")) "no onset world has been committed"))
      (is (nil? (:world-manifest (store/digest st :month "2026-09")))))
    (onset-world! root (+ (* 12 2026) 8) 0.03)
    (m/? (pipeline/digest-task c :month "2026-09"))
    (let [first-read (:world-manifest (store/digest st :month "2026-09"))]
      (is (= (ws/current-path root) first-read))
      (is (str/includes? (last @prompts) "## The onset world"))
      (is (str/includes? (last @prompts) "KEN 3.0% (no earlier forecast)"))
      (onset-world! root (+ (* 12 2026) 9) 0.05)
      (m/? (pipeline/digest-task c :month "2026-10"))
      (is (str/includes? (last @prompts) "KEN 5.0% (3.0% in the previous digest's world")
          "against the world September's digest read"))
    (testing "a weekly digest isn't told it"
      (m/? (pipeline/digest-task c :week "2026-W40"))
      (is (not (str/includes? (last @prompts) "The onset world"))))))

(deftest a-digest-reads-days-stored-before-storylines-were-kept
  ;; sources from before storylines and notes: no :story, no vector
  (let [c (digest-ctx (fn [_ _] {:content "# September\n\n## Overview\n\nRates [1]." :model "fake"}))
        st (:store c)]
    (doseq [d ["2026-09-28" "2026-09-29"]]
      (store/save-day! st {:day d
                           :sources [{:n 1 :title (str "Fed holds, " d) :url (str "https://wire.org/" d) :source "Wire"
                                      :summary "" :published nil :also [{:source "Other"}]}]
                           :cited [1] :markdown d :model "m" :provider "p"}))
    (is (= {:digest {:kind :month :period "2026-09"} :items 2 :cited 1}
           (m/? (pipeline/digest-task c :month "2026-09"))))))

(deftest days-stored-before-storylines-are-followed-for-a-digest
  ;; as the main branch stored them: no storylines, no embeddings, and
  ;; every outlet's copy a source of its own
  (let [prompts (atom [])
        c (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                        {:content "# September\n\n## Overview\n\nRates [1]." :model "fake"}))
        st (:store c)
        source (fn [n outlet title] {:n n :title title :url (str "https://" outlet ".org/" n) :source outlet
                                     :summary "The central bank left its benchmark rate unchanged." :published nil})]
    (doseq [[d fed] [["2026-09-28" "Federal Reserve holds interest rates steady"]
                     ["2026-09-29" "Federal Reserve keeps interest rates on hold again"]]]
      (store/save-day! st {:day d
                           :sources (cond-> [(source 1 "wire" fed)
                                             (source 2 "paper" (str fed ", citing inflation"))]
                                      (= d "2026-09-28")
                                      (conj (assoc (source 3 "blog" "Local bakery wins a bread award")
                                                   :summary "A family bakery took first prize at the fair.")))
                           :cited [] :markdown d :model "m" :provider "p"}))
    (m/? (pipeline/digest-task c :month "2026-09"))
    (let [prompt (first @prompts)]
      (is (str/includes? prompt "4 outlet reports over 2 days") "both outlets' copies on both days, as one storyline")
      (is (not (str/includes? prompt "bakery")) "a one-off stays out"))
    (is (empty? (store/days-without-storylines st "2026-09-01" "2026-09-30")) "and the days keep their storylines")
    (is (some #(str/includes? (:text %) "Followed the stories through 2 days stored before storylines were kept")
              (:events @pipeline/status)))))

(deftest a-period-with-nothing-to-digest-is-not-a-failure
  (let [c (digest-ctx (fn [_ _] {:content "x" :model "fake"}))]
    (store/save-day! (:store c) {:day "2026-09-28" :cited [] :markdown "x" :model "m" :provider "p"
                                 :sources [{:n 1 :title "Lone story" :url "https://one.org/1" :source "One"
                                            :summary "" :published nil :story "2026-09-28/1"}]})
    (is (pipeline/start-digest! c :month "2026-09"))
    (loop [i 0] (when (and (pipeline/running?) (< i 100)) (Thread/sleep 50) (recur (inc i))))
    (is (= :done (:state @pipeline/status)))
    (is (str/includes? (:nothing @pipeline/status) "no story in September 2026"))
    (is (str/includes? (ui/page (:store c) "2026-09-28") "Nothing to digest for September 2026"))))

(deftest a-period-with-no-briefings-has-no-digest
  (let [c (digest-ctx (fn [_ _] {:content "x" :model "fake"}))
        e (try (m/? (pipeline/digest-task c :month "2026-01")) nil (catch Exception e e))]
    (is (str/includes? (ex-message e) "there are no briefings for January 2026"))
    (is (nil? (store/digest (:store c) :month "2026-01")))))

(deftest digests-fall-due-once-their-period-is-over
  (let [c (digest-ctx (fn [_ _] {:content "# W\n\n## O\n\nx [1]" :model "fake"}))
        st (:store c)]
    (store-week! st)
    (let [weekly (assoc (:config c) :digests [:week])]
      (is (= [] (pipeline/due-digests st (:config c) "2026-09-30")) "no period with briefings is over")
      (is (= [] (pipeline/due-digests st weekly "2026-10-04")) "the week isn't over")
      (is (= [[:week "2026-W40"]] (pipeline/due-digests st weekly "2026-10-05")))
      (is (= [[:week "2026-W40"] [:month "2026-09"]] (pipeline/due-digests st (:config c) "2026-10-05"))
          "and September's, which ended the week before")
      (m/? (pipeline/digest-task c :week "2026-W40"))
      (is (= [] (pipeline/due-digests st weekly "2026-10-05")) "a written digest isn't due again")
      (is (= [] (pipeline/due-digests st (assoc (:config c) :digests []) "2026-10-05")) "[] turns them off")
      (let [yearly (assoc (:config c) :digests [:year])]
        (is (= [] (pipeline/due-digests st yearly "2026-12-31")) "the year isn't over")
        (is (= [[:year "2026"]] (pipeline/due-digests st yearly "2027-01-01")))))))

;; --- story notes -----------------------------------------------------------------

(defn- notes-chat
  "A model that writes the briefing, and answers a notes prompt by noting
  every storyline it is asked about with a fact from its first report."
  [prompts]
  (fn [_ req]
    (let [prompt (-> req :messages first :content)]
      (swap! prompts conj prompt)
      (if (str/starts-with? prompt "You keep the running notes")
        {:content (str "{\"storylines\": ["
                       (str/join ", " (for [[_ id n] (re-seq #"### id: (\S+)\n[\s\S]*?\[(\d+)\]" prompt)]
                                        (str "{\"id\": \"" id "\", \"title\": \"Noted " id "\", "
                                             "\"summary\": \"Where " id " stands.\", \"facts\": "
                                             "[{\"day\": \"2026-09-30\", \"fact\": \"Fact from " n ".\", "
                                             "\"cite\": \"" n "\"}]}")))
                       "]}")
         :model "fake"}
        {:content "# Today\n\n> Steady.\n\n## Overview\n\nRates [1]." :model "fake"}))))

(deftest a-run-keeps-notes-and-the-next-day-hears-them
  (let [prompts (atom [])
        c (-> (ctx [{:type ::running :name "Desk"}] (notes-chat prompts))
              (assoc-in [:config :story-threshold] 0.5)
              (assoc-in [:config :story-notes] 12))
        st (:store c)]
    (store/save-day! st {:day "2026-09-29"
                         :sources [(stored-source 1 "Federal Reserve holds rates steady as inflation cools" "2026-09-29/1")]
                         :cited [] :markdown "x" :model "m" :provider "p"})
    (store/save-notes! st {"2026-09-29/1" {:title "The Fed's pause" :summary "The Fed keeps holding."
                                           :first-day "2026-09-29" :last-day "2026-09-29"
                                           :facts [{:day "2026-09-29" :text "The Fed held." :url "https://old.example.com/1"
                                                    :source "Wire" :headline "Fed holds"}]}})
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [[briefing compaction] @prompts]
      (is (str/includes? briefing "## The stories still running") "the briefing gets the running story's notes")
      (is (str/includes? briefing "The Fed keeps holding."))
      (is (str/includes? compaction "Notes so far:\nTitle: The Fed's pause"))
      (is (not (str/includes? compaction "bread")) "a one-off the briefing didn't cite gets no note"))
    (let [note (get (store/notes st ["2026-09-29/1"]) "2026-09-29/1")]
      (is (= "Where 2026-09-29/1 stands." (:summary note)))
      (is (= "https://desk.example.com/fed" (:url (first (:facts note)))) "the fact keeps its report")
      (is (= "2026-09-29" (:first-day note))))
    (testing "running the day again hears the notes as they were before it, not as it left them"
      (reset! prompts [])
      (m/? (pipeline/run-task c "2026-09-30"))
      (let [[briefing compaction] @prompts]
        (is (str/includes? briefing "The Fed keeps holding."))
        (is (not (str/includes? briefing "Where 2026-09-29/1 stands.")) "the first run's note isn't background")
        (is (str/includes? compaction "Notes so far:\nTitle: The Fed's pause"))
        (is (not (str/includes? compaction "desk.example.com/fed")) "nor are its facts kept from before"))
      (let [note (get (store/notes st ["2026-09-29/1"]) "2026-09-29/1")]
        (is (= 1 (count (filter #(= "https://desk.example.com/fed" (:url %)) (:facts note))))
            "and the day's facts aren't added twice")))))

(deftest running-a-day-again-reuses-the-answers-it-was-given
  (let [prompts (atom [])
        c (-> (ctx [{:type ::running :name "Desk"}] (notes-chat prompts))
              (assoc-in [:config :story-threshold] 0.5)
              (assoc-in [:config :story-notes] 12)
              (assoc-in [:config :reply-cache-hours] 48))
        _ (m/? (pipeline/run-task c "2026-09-30"))
        asked (count @prompts)]
    (is (pos? asked))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= asked (count @prompts)) "nothing that came out the same is asked again")
    (is (some #(re-find #"Reused \d+ answers? saved from an earlier run" (:text %)) (:events @pipeline/status)))
    (testing "unless the run is asked to start afresh"
      (m/? (pipeline/run-task (assoc c :fresh? true) "2026-09-30"))
      (is (= (* 2 asked) (count @prompts))))))

(deftest analysing-a-day-again-reads-the-news-its-last-run-read
  (reset! reads 0)
  (let [prompts (atom [])
        c (-> (ctx [{:type ::changing :name "Desk"}] (notes-chat prompts))
              (assoc-in [:config :reply-cache-hours] 48))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= 2 @reads) "gathering again reads the sources again")
    (let [asked (count @prompts)]
      (m/? (pipeline/run-task (assoc c :reread? true) "2026-09-30"))
      (is (= 2 @reads) "analysing again doesn't")
      (is (= asked (count @prompts)) "and, the news being the same, asks nothing it asked before")
      (is (some #(str/includes? (:text %) "Desk: 2 items, as read by a run") (:events @pipeline/status))))
    (testing "with nothing kept to read again, the sources are read"
      (m/? (pipeline/run-task (assoc c :reread? true) "2026-10-01"))
      (is (= 3 @reads)))))

(deftest a-failed-compaction-leaves-the-briefing-filed
  (let [c (-> (ctx [{:type ::fixture :name "A" :ns [1]}]
                   (fn [_ req] (if (str/starts-with? (-> req :messages first :content) "You keep")
                                 (throw (ex-info "rate limited" {}))
                                 {:content "x [1]" :model "fake"})))
              (assoc-in [:config :story-notes] 12))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (some? (store/day (:store c) "2026-09-30")))
    (is (some #(str/includes? (:text %) "The notes weren't updated: rate limited") (:events @pipeline/status)))))

(deftest a-digest-is-written-from-the-notes-once-the-days-are-gone
  (let [prompts (atom [])
        c (-> (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                            {:content "# The week\n\n## Overview\n\nHeld [1]." :model "fake"}))
              (assoc-in [:config :keep-days] 1))
        st (:store c)]
    (store-week! st)
    (store/save-notes! st {"2026-09-28/1" {:title "The Fed's long pause" :summary "Held all week."
                                           :first-day "2026-09-28" :last-day "2026-10-01"
                                           :facts [{:day "2026-09-20" :text "Before the week." :url "https://e.com/0"
                                                    :source "Wire" :headline "Earlier"}
                                                   {:day "2026-09-29" :text "The Fed held." :url "https://e.com/1"
                                                    :source "Wire" :headline "Fed holds"}]}})
    (pipeline/prune-days! c)
    (is (= ["2026-10-01"] (store/days st)) "only the last day's sources are left")
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (let [prompt (first @prompts)]
      (is (str/includes? prompt "### The Fed's long pause\nTrend: persistent"))
      (is (str/includes? prompt "Where it stands: Held all week."))
      (is (str/includes? prompt "[1] 29 September 2026: The Fed held.\nFed holds (Wire), https://e.com/1"))
      (is (not (str/includes? prompt "Before the week.")) "only the period's facts")
      (is (str/includes? prompt "- 28 September 2026: Day 0.") "the standfirsts outlive the days"))
    (is (= ["https://e.com/1"] (map :url (:sources (store/digest st :week "2026-W40")))))))

;; --- the schedule ----------------------------------------------------------------

(deftest a-scheduled-job-writes-its-digests-even-when-the-day-fails
  (let [token (Object.)
        c (-> (digest-ctx (fn [_ _] {:content "# The week\n\n## Overview\n\nSteady [1]." :model "fake"}))
              ;; as start-job! runs it, reporting to a status of its own
              (assoc :run-id token))
        _ (reset! pipeline/status {:run token :state :starting})
        st (:store c)
        ;; nothing to gather, so the day's run fails
        e (do (store-week! st)
              (try (m/? (#'pipeline/scheduled-task c "2026-10-05" true [[:month "2026-08"] [:week "2026-W40"]]))
                   nil
                   (catch Exception e e)))]
    (is (str/includes? (ex-message e) "no items were gathered") "the job ends as the day's run did")
    (is (some? (store/digest st :week "2026-W40")) "the week's digest was written all the same")
    (is (some #(str/includes? (:text %) "The digest for August 2026 failed: there are no briefings")
              (:events @pipeline/status))
        "and a digest that failed is logged, without stopping the next")))

(deftest a-story-older-than-the-seen-days-window-is-new-again
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}] (fn [_ _] {:content "x [1]" :model "fake"}))
        st (:store c)
        source (fn [n url] {:n n :title (str "Old " n) :url url :source "S" :summary "" :published nil})]
    ;; seen-days is 3: a story that ran only four briefings back, was left
    ;; out of the three since, and returns today is told again
    (store/save-day! st {:day "2026-09-23" :sources [(source 1 "https://e.com/1")] :cited []
                         :markdown "old" :model "m" :provider "p"})
    (doseq [d ["2026-09-25" "2026-09-27" "2026-09-29"]]
      (store/save-day! st {:day d :sources [(source 2 "https://e.com/other")] :cited []
                           :markdown d :model "m" :provider "p"}))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= ["https://e.com/1"] (map :url (:sources (store/day st "2026-09-30"))))
        "four briefings back is past the seen window, so the story is told again")))

(deftest near-duplicate-wire-stories-across-outlets-are-collapsed
  (let [dupe-src (fn [name suffix]
                   {:type ::dupe :name name :suffix suffix})
        prompts (atom [])
        c (-> (ctx [(dupe-src "Reuters" "reuters")
                    (dupe-src "BBC" "bbc")]
                   (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                     {:content "# Today\n\nStory [1]." :model "fake"}))
              (assoc-in [:config :dupe-threshold] 0.55))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [day (store/day (:store c) "2026-09-30")]
      (is (= 1 (count (:sources day))) "one wire story, not one copy per outlet")
      (is (= ["BBC"] (map :source (:also (first (:sources day))))) "the other outlet is credited")
      (is (= "https://bbc.example.com/debt-warning" (:url (first (:also (first (:sources day))))))
          "with the copy's address, so it counts as told tomorrow")
      (is (str/includes? (first @prompts) "[1] Central banks warn of rising sovereign debt (Reuters)"))
      (is (some #(str/includes? (:text %) "Collapsed 1 near-duplicate")
                (:events @pipeline/status))))))

(deftest the-standfirst-under-the-title-is-saved-as-the-tldr
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}]
               (fn [_ _] {:content "# 30 September 2026\n\n> Markets calm after a quiet week.\n\n## Story\n\nText [1]." :model "fake"}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= "Markets calm after a quiet week."
           (:tldr (store/day (:store c) "2026-09-30"))))))

(deftest distinct-stories-from-different-outlets-stay-apart
  (let [c (-> (ctx [{:type ::distinct :name "Fed watcher"}
                    {:type ::distinct :name "Pollster"}]
                   (fn [_ _] {:content "x [1]" :model "fake"}))
              (assoc-in [:config :dupe-threshold] 0.55))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= 2 (count (:sources (store/day (:store c) "2026-09-30"))))
        "a rate decision and an election are two stories, not one")
    (is (nil? (:also (first (:sources (store/day (:store c) "2026-09-30"))))))))

(defn- researching
  "A ctx whose researcher answers with `answers` in turn, a string each or a
  fn of the messages so far, and whose search finds `found`, the queries of
  each round going to `searches`. The briefing is `briefing`."
  [answers found searches briefing]
  (let [answers (atom answers)]
    (-> (ctx [{:type ::fixture :name "A" :ns [1 2]}]
             (fn [_ {:keys [messages]}]
               (if (str/starts-with? (:content (first messages)) "Research")
                 (let [a (first @answers)]
                   (swap! answers rest)
                   {:content (if (fn? a) (a messages) a) :model "fake"})
                 {:content briefing :model "fake"})))
        (assoc-in [:config :precedent-searches] 4)
        (assoc-in [:config :precedent-prompt] "Research {{date}}, {{searches}} searches.\n\n{{stories}}")
        (assoc :search (fn [source _]
                         (swap! searches conj (:queries source))
                         (m/sp {:items (found (:queries source)) :source "Precedent search"}))))))

(def ^:private fed-2019
  {:title "The Fed's pause of 2019 and the cuts that followed"
   :url "https://reuters.com/2019-fed-pause"
   :source "Precedent search"
   :summary "The Fed paused in January 2019 and cut three times by October."
   :published "2019-10-30"})

(deftest a-researcher-grounds-the-day-in-history
  (let [searches (atom [])
        seen (atom nil)
        c (researching ["{\"queries\": [\"Fed pause 2019\"]}"
                        (fn [messages]
                          (reset! seen messages)
                          "{\"precedents\": [{\"id\": \"R1\", \"stories\": [2], \"note\": \"Paused, then cut within seven months.\"}]}")]
                       (fn [_] [fed-2019 (item 1 "2026-09-30")])
                       searches
                       "# Today\n\n## Outlook\n\nToday [2] echoes 2019 [3], when cuts followed within months.")
        st (:store c)]
    (m/? (pipeline/run-task c "2026-09-30"))
    (testing "it is shown the day's stories and its budget"
      (is (str/includes? (:content (first @seen)) "4 searches"))
      (is (str/includes? (:content (first @seen)) "[2] Story 2 (Fixture)")))
    (testing "its queries are searched and it reads what they found before it picks"
      (is (= [["Fed pause 2019"]] @searches))
      (let [results (:content (nth @seen 2))]
        (is (str/includes? results "R1. The Fed's pause of 2019"))
        (is (not (str/includes? results "Story 1")) "today's own story is not offered as its past")
        (is (str/includes? results "3 searches left"))))
    (testing "what it picked joins the day's sources, after today's, with its note"
      (let [day (store/day st "2026-09-30")]
        (is (= 3 (count (:sources day))))
        (is (= "https://reuters.com/2019-fed-pause" (:url (nth (:sources day) 2))))
        (is (:precedent (nth (:sources day) 2)))
        (is (= [2] (:informs (nth (:sources day) 2))) "the stories it bears on are kept")
        (is (= "Paused, then cut within seven months." (:note (nth (:sources day) 2)))
            "and what the researcher found it teaches")
        (is (nil? (:note (first (:sources day)))))
        (is (nil? (:story (nth (:sources day) 2))) "a precedent starts no storyline")
        (is (= "2026-09-30/1" (:story (first (:sources day)))) "today's stories keep their storylines")
        (is (= [2 3] (map :n (:cited day))))
        (is (str/includes? (:markdown day) "[[3]](https://reuters.com/2019-fed-pause)"))))
    (is (some #(str/includes? (:text %) "Kept 1 precedent of the 1 results read")
              (:events @pipeline/status)))))

(deftest the-analyst-is-told-what-each-precedent-teaches
  (let [prompts (atom [])
        c (-> (researching ["{\"queries\": [\"q\"]}"
                            "{\"precedents\": [{\"id\": \"r1\", \"stories\": [2, 9], \"note\": \"Cuts followed.\"}]}"]
                           (fn [_] [fed-2019]) (atom []) "x [1]")
              (update :chat (fn [chat] (fn [llm req] (swap! prompts conj (-> req :messages first :content)) (chat llm req)))))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [prompt (last @prompts)]
      (is (< (str/index-of prompt "[2] Story 2") (str/index-of prompt "Historical precedents")
             (str/index-of prompt "[3] The Fed's pause of 2019"))
          "a note introduces them between today's sources and theirs")
      (is (str/includes? prompt "Precedent for [2]\nWhat it teaches: Cuts followed.")
          "the story it informs, and not one that isn't the day's"))))

(deftest the-researcher-searches-within-its-budget
  (let [searches (atom [])
        c (researching ["{\"queries\": [\"a\", \"b\", \"c\"]}"
                        "{\"queries\": [\"d\", \"e\", \"f\"]}"
                        "{\"queries\": [\"g\"]}"
                        "{\"precedents\": []}"]
                       (fn [qs] [(assoc fed-2019 :url (str "https://e.org/" (first qs)) :title (str "Past " (first qs) " episode of note"))])
                       searches "x [1]")]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= [["a" "b" "c"] ["d"]] @searches) "four searches in all, then it is told to pick")
    (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))) "it picked nothing")
    (is (some #(str/includes? (:text %) "No precedents kept from the 2 results read")
              (:events @pipeline/status)))))

(deftest precedent-research-off-or-empty-costs-nothing
  (testing "nil turns the research off"
    (let [searches (atom [])
          calls (atom 0)
          c (-> (researching [] (fn [_] []) searches "x [1]")
                (assoc-in [:config :precedent-searches] nil)
                (update :chat (fn [chat] (fn [llm req] (swap! calls inc) (chat llm req)))))]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 1 @calls) "only the briefing's call")
      (is (empty? @searches))))
  (testing "an answer with no queries in it searches nothing"
    (let [searches (atom [])
          c (researching ["I see no instructive past here."] (fn [_] [fed-2019]) searches "x [1]")]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (empty? @searches))
      (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))))))
  (testing "a pick of a result it wasn't shown is dropped"
    (let [c (researching ["{\"queries\": [\"q\"]}" "{\"precedents\": [{\"id\": \"R7\", \"stories\": [1]}]}"]
                         (fn [_] [fed-2019]) (atom []) "x [1]")]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))))))
  (testing "a failed search is logged and the day is filed without precedents"
    (let [c (-> (researching ["{\"queries\": [\"q\"]}"] (fn [_] []) (atom []) "x [1]")
                (assoc :search (fn [_ _] (m/sp {:error "web search answered 429"}))))]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))))
      (is (some #(str/includes? (:text %) "research for precedents failed: web search answered 429")
                (filter #(= :error (:level %)) (:events @pipeline/status))))))
  (testing "a failed call is logged and the day is still filed"
    (let [c (researching [(fn [_] (throw (ex-info "DeepSeek 429: rate limited" {})))] (fn [_] []) (atom []) "x [1]")]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))))
      (is (some #(str/includes? (:text %) "research for precedents failed: DeepSeek 429")
                (filter #(= :error (:level %)) (:events @pipeline/status)))))))

(deftest source-health-survives-the-run
  (let [c (ctx [{:type ::fixture :name "A" :ns [1]}
                {:type ::broken :name "Broken"}]
               (fn [_ _] {:content "x [1]" :model "fake"}))
        health (fn [] (into {} (map (juxt :name identity)) (store/source-health (:store c))))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [h (health)]
      (is (= 0 (:consecutive-failures (h "A"))))
      (is (string? (:last-ok (h "A"))))
      (is (= 1 (:consecutive-failures (h "Broken"))))
      (is (= "feed is down" (:last-error (h "Broken")))))))

(def ^:private hour (* 60 60 1000))

(deftest the-schedule-wakes-at-run-at-then-every-interval
  (let [seven 1000000000000]               ; today's :run-at, as an instant
    (testing "a day apart: the next run-at"
      (is (= seven (pipeline/next-wake seven (* 24 hour) (- seven (* 5 hour)))))
      (is (= (+ seven (* 24 hour)) (pipeline/next-wake seven (* 24 hour) (+ seven 1)))))
    (testing "six hours apart, counted from run-at either way"
      (is (= (- seven (* 6 hour)) (pipeline/next-wake seven (* 6 hour) (- seven (* 7 hour)))))
      (is (= (+ seven (* 12 hour)) (pipeline/next-wake seven (* 6 hour) (+ seven (* 7 hour))))))
    (testing "a wake exactly at a slot looks for the next one"
      (is (= (+ seven (* 6 hour)) (pipeline/next-wake seven (* 6 hour) seven))))))

(deftest a-wake-gathers-unless-the-briefing-is-fresh
  (is (pipeline/due? nil (* 24 hour)) "no briefing yet")
  (is (not (pipeline/due? hour (* 24 hour))) "run by hand an hour before")
  (is (pipeline/due? (* 6 hour) (* 6 hour)) "a whole interval old")
  (is (pipeline/due? (- (* 6 hour) 1000) (* 6 hour)) "a timer firing a moment early still counts"))

(deftest the-interval-comes-from-the-config
  (is (= (* 24 hour) (pipeline/interval-ms {})) "a day by default")
  (is (= (* 6 hour) (pipeline/interval-ms {:run-every-hours 6})))
  (is (= (* 90 60 1000) (pipeline/interval-ms {:run-every-hours 1.5})))
  (is (thrown? Exception (pipeline/interval-ms {:run-every-hours 0})))
  (is (thrown? Exception (pipeline/interval-ms {:run-every-hours "6"}))))

(deftest the-model-builds-on-the-last-briefing
  (let [prompts (atom [])
        c (ctx [{:type ::fixture :name "A" :ns [5]}]
               (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                 {:content "# Today\n\nNew [1]." :model "fake"}))]
    (store/save-day! (:store c) {:day "2026-09-29" :sources []
                                 :cited [] :model "m" :provider "p"
                                 :markdown (str "# Yesterday\n\n## Overview\n\nTariffs went up [[3]](https://e.com/3)."
                                                "\n\n## Politics\n\nDetail that comes along too."
                                                "\n\n## Sources\n\n- [3] [Tariffs](https://e.com/3)")})
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [p (first @prompts)]
      (is (str/includes? p "29 September 2026"))
      (is (str/includes? p "Tariffs went up."))
      (is (str/includes? p "#### Politics\n\nDetail that comes along too.") "the whole briefing, not only its overview")
      (is (not (str/includes? p "e.com/3")) "yesterday's citations don't come along")
      (is (< (str/index-of p "Tariffs went up") (str/index-of p "[1] Story 5"))
          "the context comes before today's sources"))
    (is (some #(str/includes? (:text %) "Building on the briefing for 29 September 2026")
              (:events @pipeline/status)))))

(deftest the-desk-sorts-reads-and-maps-before-the-briefing
  (let [prompts (atom {})
        answer (fn [p]
                 (cond
                   (str/includes? p "You sort the reports")
                   (str "{\"stories\": [{\"title\": \"One event\", \"reports\": [1, 2], \"importance\": 9,"
                        " \"status\": \"escalating\"}, {\"title\": \"Another\", \"reports\": [3]}]}")
                   (str/includes? p "prepares the dossiers")
                   (str "{\"dossiers\": [{\"story\": \"G1\", \"summary\": \"It happened.\", \"label\": \"One event\","
                        " \"domain\": \"economics\", \"facts\": [{\"fact\": \"Both reports agree.\", \"cites\": [1, 2]}]},"
                        " {\"story\": \"G2\", \"summary\": \"Then this.\", \"label\": \"Another\", \"domain\": \"politics\","
                        " \"facts\": [{\"fact\": \"It followed.\", \"cites\": [3]}]}]}")
                   (str/includes? p "You map how the day's news")
                   (str "{\"forces\": [{\"id\": \"F1\", \"name\": \"Blocs harden\", \"direction\": \"strengthening\"}],"
                        " \"trends\": [{\"id\": \"T1\", \"name\": \"A squeeze\", \"direction\": \"strengthening\","
                        " \"stories\": [\"G1\", \"G2\"], \"summary\": \"Both.\"}],"
                        " \"links\": [{\"from\": \"G1\", \"to\": \"T1\", \"mechanism\": \"drives\", \"confidence\": \"medium\"},"
                        " {\"from\": \"T1\", \"to\": \"F1\", \"mechanism\": \"splits trade\", \"confidence\": \"medium\"}],"
                        " \"risks\": [{\"risk\": \"Prices jump\", \"likelihood\": \"possible\"}]}")
                   (str/includes? p "You keep the running notes")
                   (str "{\"storylines\": [{\"id\": \"2026-09-30/1\", \"title\": \"One event\", \"summary\": \"S.\","
                        " \"status\": \"escalating\", \"facts\": [{\"day\": \"2026-09-30\", \"fact\": \"Both agree.\", \"cite\": 1}]}]}")
                   :else "# Today\n\n## Overview\n\nOne [1].\n\n## How it all connects\n\nChains [2, 3]."))
        c (-> (ctx [{:type ::fixture :name "A" :ns [1 2]} {:type ::fixture :name "B" :ns [2 4]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)
                           kind (re-find #"You sort|prepares the dossiers|You map|running notes|Brief" p)]
                       (swap! prompts assoc kind p)
                       {:content (answer p) :model "fake"})))
              (update :config merge {:group-stories true :dossier-stories 5 :read-articles 0
                                     :connect-stories true :story-notes 12 :story-threshold 0.6}))
        _ (m/? (pipeline/run-task c "2026-09-30"))
        day (store/day (:store c) "2026-09-30")
        brief (get @prompts "Brief")]
    (testing "a story's reports are ranked together and share a storyline"
      (is (= ["https://e.com/1" "https://e.com/2" "https://e.com/4"] (map :url (:sources day))))
      (is (= ["2026-09-30/1" "2026-09-30/1" "2026-09-30/3"] (map :story (:sources day)))))
    (testing "the analyst gets the dossiers and the map, and the reports under their story"
      (is (str/includes? brief "## The desk's analysis"))
      (is (str/includes? brief "- **A squeeze** (strengthening), in One event [1, 2], Another [3]: Both."))
      (is (str/includes? brief "Facts:\n- Both reports agree. [1, 2]"))
      (is (str/includes? brief "Story: One event\nStatus: escalating"))
      (is (not (str/includes? brief "About 1")) "a report the dossier covers comes without its summary"))
    (testing "the analyst is told the forces and the risks"
      (is (str/includes? brief "- **Blocs harden** (strengthening)"))
      (is (str/includes? brief "- Prices jump (possible).")))
    (testing "the graph is drawn from the map"
      (is (str/includes? (:markdown day) "## How it all connects\n\n```mermaid\nflowchart BT\n"))
      (is (str/includes? (:markdown day) "g1 --> t1"))
      (is (str/includes? (:markdown day) "t1 -->|\"splits trade\"| f1")))
    (testing "the forces and trends are kept for the days after, and the note keeps the story's status"
      (is (= [["2026-09-30/F1" "force" "Blocs harden" ["2026-09-30/1" "2026-09-30/3"]]
              ["2026-09-30/T1" "trend" "A squeeze" ["2026-09-30/1" "2026-09-30/3"]]]
             (map (juxt :thread :level :name :stories) (store/trends-between (:store c) "2026-09-30" "2026-09-30"))))
      (is (str/includes? (get @prompts "running notes") "The desk's facts from today's reports:\n- Both reports agree. [1, 2]"))
      (is (= "escalating" (:status (get (store/notes (:store c) ["2026-09-30/1"]) "2026-09-30/1")))))))

(deftest a-desk-that-fails-leaves-the-briefing-to-be-written
  (let [c (-> (ctx [{:type ::fixture :name "A" :ns [1 2]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (if (str/starts-with? p "Brief")
                         {:content "# Today\n\nOne [1]." :model "fake"}
                         (throw (ex-info "the desk's model is down" {}))))))
              (update :config merge {:group-stories true :dossier-stories 5 :connect-stories true}))
        _ (m/? (pipeline/run-task c "2026-09-30"))
        texts (map :text (:events @pipeline/status))]
    (is (= 2 (count (:sources (store/day (:store c) "2026-09-30")))))
    (is (some #(str/includes? % "Sorting the reports into stories failed: the desk's model is down") texts))))

(defn- critiqued
  "A run's ctx whose critic answers `critic`, a string or a fn of its
  prompt, and whose analyst answers a revision request with `revision`.
  Every request is kept in `calls`."
  ([calls critic revision]
   (critiqued calls critic revision "# Today\n\n> A day.\n\n## Overview\n\nKyiv will launch its own Starlink [1]."))
  ([calls critic revision draft]
  (-> (ctx [{:type ::fixture :name "A" :ns [1 2]}]
           (fn [_ req]
             (swap! calls conj req)
             (let [p (-> req :messages first :content)]
               (cond
                 (str/includes? p "You are the critic")
                 {:content (if (fn? critic) (critic p) critic) :model "fake"}
                 (= 3 (count (:messages req))) {:content revision :model "fake"}
                 :else {:content draft :model "fake"}))))
      (update :config merge {:critique-briefing true}))))

(def ^:private starlink-issue
  (str "{\"issues\": [{\"quote\": \"Kyiv will launch its own Starlink\", \"kind\": \"implausible\","
       " \"problem\": \"Ukraine has no launch capability or satellite industry.\","
       " \"fix\": \"Say what the announcement is for.\"}]}"))

(deftest a-critic-checks-the-briefing-and-the-analyst-fixes-it
  (let [calls (atom [])
        revised "# Today\n\n> A day.\n\n## Overview\n\nKyiv announced a satellite plan it has no means to build [1]."
        c (critiqued calls starlink-issue revised)
        summary (m/? (pipeline/run-task c "2026-09-30"))
        day (store/day (:store c) "2026-09-30")
        texts (map :text (:events @pipeline/status))
        critic (some #(when (str/includes? (-> % :messages first :content) "You are the critic") %) @calls)
        revision (some #(when (= 3 (count (:messages %))) %) @calls)]
    (testing "the critic reads the draft and the sources"
      (is (str/includes? (-> critic :messages first :content) "Kyiv will launch its own Starlink [1]."))
      (is (str/includes? (-> critic :messages first :content) "[1] Story 1 (Fixture)")))
    (testing "the analyst revises in the conversation that wrote the draft"
      (is (= ["user" "assistant" "user"] (map :role (:messages revision))))
      (is (str/starts-with? (-> revision :messages first :content) "Brief 30 September"))
      (is (str/includes? (-> revision :messages second :content) "its own Starlink"))
      (is (str/includes? (-> revision :messages last :content)
                         "\"Kyiv will launch its own Starlink\"\n   (implausible) Ukraine has no launch capability")))
    (testing "the revision is filed in place of the draft"
      (is (str/includes? (:markdown day) "a satellite plan it has no means to build [[1]](https://e.com/1)"))
      (is (not (str/includes? (:markdown day) "its own Starlink")))
      (is (= [1] (map :n (:cited day))))
      (is (= 1 (:cited summary))))
    (testing "the log says what the critic found"
      (is (some #(= "The critic found 1 problem" %) texts))
      (is (some #(str/starts-with? % "Critic, implausible: Ukraine has no launch capability") texts))
      (is (some #(= "Revised the briefing" %) texts)))))

(deftest the-style-check-sends-the-tells-back-with-the-critics-problems
  (let [calls (atom [])
        draft "# Today\n\n> A day.\n\n## Overview\n\nKyiv will launch its own Starlink — moreover, a pivotal one [1]."
        revised "# Today\n\n> A day.\n\n## Overview\n\nKyiv says it will build a satellite network [1]."
        c (critiqued calls "{\"issues\": []}" revised draft)
        _ (m/? (pipeline/run-task c "2026-09-30"))
        revision (some #(when (= 3 (count (:messages %))) %) @calls)
        texts (map :text (:events @pipeline/status))]
    (is (str/includes? (-> revision :messages last :content) "(style)"))
    (is (str/includes? (-> revision :messages last :content) "\"pivotal\""))
    (is (str/includes? (:markdown (store/day (:store c) "2026-09-30")) "build a satellite network"))
    (is (some #(= "The style check found 1 sentence with tells of machine writing" %) texts))))

(deftest the-style-check-runs-when-the-critic-fails
  (let [calls (atom [])
        draft "# Today\n\n> A day.\n\n## Overview\n\nKyiv will launch its own Starlink; it is pivotal [1]."
        revised "# Today\n\n> A day.\n\n## Overview\n\nKyiv says it will build a satellite network [1]."
        c (critiqued calls (fn [_] (throw (ex-info "critic down" {}))) revised draft)
        _ (m/? (pipeline/run-task c "2026-09-30"))]
    (is (str/includes? (:markdown (store/day (:store c) "2026-09-30")) "build a satellite network"))))

(deftest a-sound-briefing-is-filed-as-written
  (let [calls (atom [])
        c (critiqued calls "{\"issues\": []}" "not asked for")
        _ (m/? (pipeline/run-task c "2026-09-30"))]
    (is (str/includes? (:markdown (store/day (:store c) "2026-09-30")) "its own Starlink"))
    (is (not-any? #(= 3 (count (:messages %))) @calls) "nothing to fix, no revision")
    (is (some #(= "The critic found nothing that doesn't hold up" (:text %)) (:events @pipeline/status)))))

(deftest a-critic-or-revision-that-fails-leaves-the-draft
  (doseq [[why critic revision log] [["the critic fails" (fn [_] (throw (ex-info "critic down" {}))) "unused"
                                      "The critic's check failed: critic down"]
                                     ["the critic answers with no list" "Looks fine." "unused"
                                      "The critic's answer held no list of problems"]
                                     ["the revision is only a note" starlink-issue "I fixed the Starlink claim."
                                      "The revision wasn't a whole briefing, so the draft stands"]]]
    (testing why
      (let [c (critiqued (atom []) critic revision)
            _ (m/? (pipeline/run-task c "2026-09-30"))]
        (is (str/includes? (:markdown (store/day (:store c) "2026-09-30")) "its own Starlink"))
        (is (some #(= log (:text %)) (:events @pipeline/status)))))))

(deftest the-check-is-off-unless-the-config-turns-it-on
  (let [calls (atom [])
        c (update (critiqued calls starlink-issue "unused") :config dissoc :critique-briefing)
        _ (m/? (pipeline/run-task c "2026-09-30"))]
    (is (= 1 (count @calls)))
    (is (str/includes? (:markdown (store/day (:store c) "2026-09-30")) "its own Starlink"))))

;; --- the retrospective ------------------------------------------------------------

(defn- retro-answer
  "What the fake model answers each of the retrospective's prompts with, or
  nil for a prompt that isn't one of them."
  [p]
  (cond
    (str/starts-with? p "You list the projections")
    (str "{\"projections\": [{\"claim\": \"The Fed cuts by December.\", \"subject\": \"economy\","
         " \"by\": \"2026-12-15\", \"cites\": [1]}]}")
    (str/starts-with? p "You check how projections turned out")
    (str "{\"verdicts\": [" (str/join ", " (for [[_ id] (re-seq #"(?m)^### (P\d+)" p)]
                                            (str "{\"id\": \"" id "\", \"verdict\": \"failed\", \"closeness\": 0.2,"
                                                 " \"reason\": \"The Fed held all week.\"}")))
         "]}")
    (str/starts-with? p "You keep the track record")
    (str "{\"summary\": \"The cut didn't come.\","
         " \"lessons\": [{\"subject\": \"economy\", \"lesson\": \"The Fed moves later than markets price.\"}]}")))

(deftest a-run-records-the-projections-it-makes-and-the-outlets-expect
  (let [prompts (atom {})
        answer (fn [p]
                 (or (retro-answer p)
                     (cond
                       (str/includes? p "You sort the reports")
                       "{\"stories\": [{\"title\": \"The Fed\", \"reports\": [1, 2]}]}"
                       (str/includes? p "prepares the dossiers")
                       (str "{\"dossiers\": [{\"story\": \"G1\", \"summary\": \"It held.\","
                            " \"facts\": [{\"fact\": \"Held.\", \"cites\": [1]}],"
                            " \"expectations\": [{\"claim\": \"A cut comes in December.\", \"subject\": \"economy\","
                            " \"due\": \"2026-12-31\", \"by\": \"its economists\", \"cites\": [2]}]}]}")
                       :else "# Today\n\n## Outlook\n\nThe Fed cuts by December [1].")))
        c (-> (ctx [{:type ::fixture :name "A" :ns [1 2]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts assoc (subs p 0 (min 24 (count p))) p)
                       {:content (answer p) :model "fake"})))
              (update :config merge {:group-stories true :dossier-stories 5 :read-articles 0
                                     :retrospective true}))
        _ (m/? (pipeline/run-task c "2026-09-30"))
        st (:store c)
        recorded (store/projections-due st "2027-06-01" :month "2027-05")]
    (is (str/includes? (get @prompts "You list the projections") "The Fed cuts by December [1].")
        "the projections are read from the briefing as written, its citations and all")
    (is (= #{["The Fed cuts by December." nil "2026-12-15"]
             ["A cut comes in December." "Fixture" "2026-12-31"]}
           (set (map (juxt :claim :source :due) recorded)))
        "newsroom's own projection and the one the outlet put forward")
    (is (every? #(= "2026-09-30/1" (:story %)) recorded) "each tied to its story's storyline")
    (is (= "e.com" (:outlet (first (filter :source recorded)))))
    (is (some #(= "Recorded 1 projection and 1 expectation the outlets put forward" (:text %))
              (:events @pipeline/status)))))

(deftest the-briefing-is-told-the-forecasts-still-open
  (let [prompts (atom [])
        c (-> (ctx [{:type ::fixture :name "A" :ns [1 2]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       {:content (or (retro-answer p) "# Today\n\n## What changed\n\nRates [1].") :model "fake"})))
              (assoc-in [:config :retrospective] true))]
    (store/save-projections! (:store c) "day" "2026-09-28"
                             [{:made-on "2026-09-28" :claim "The Fed cuts by December." :subject "economy"
                               :due "2026-12-15"}
                              {:made-on "2026-09-28" :claim "Chips fall." :subject "technology" :due "2026-12-15"
                               :source "Tech" :outlet "tech.org"}])
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [briefing (first (filter #(str/includes? % "## The track record") @prompts))]
      (is (str/includes? briefing "- (economy, made 2026-09-28, due 2026-12-15) The Fed cuts by December."))
      (is (not (str/includes? briefing "Chips fall.")) "an outlet's expectation is not newsroom's forecast"))))

(deftest a-failed-extraction-leaves-the-briefing-filed
  (let [c (-> (ctx [{:type ::fixture :name "A" :ns [1]}]
                   (fn [_ req] (if (str/starts-with? (-> req :messages first :content) "You list")
                                 (throw (ex-info "rate limited" {}))
                                 {:content "x [1]" :model "fake"})))
              (assoc-in [:config :retrospective] true))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (some? (store/day (:store c) "2026-09-30")))
    (is (some #(= "Recording the projections failed: rate limited" (:text %)) (:events @pipeline/status)))))

(def ^:private coded-answer
  (str "{\"events\": [{\"article\": 1, \"date\": \"2026-09-30\", \"actor\": \"ISR\", \"target\": \"LBN\","
       " \"where\": \"LBN\", \"type\": \"assault\", \"mode\": \"did\", \"quote\": \"struck\"},"
       " {\"article\": 2, \"actor\": \"UKR\", \"type\": \"protest\", \"mode\": \"did\"}]}"))

(defn- coding-run [answer]
  (let [prompts (atom [])
        c (-> (ctx [{:type ::fixture :name "A" :ns [1 2 3]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       (if (str/starts-with? p "You code news")
                         (answer)
                         {:content "# Today\n\nStrikes [1]." :model "fake"}))))
              (assoc-in [:config :world-model] true)
              (assoc-in [:config :providers] {:local {:model "coder-model"}}))]
    {:c c :prompts prompts :codings #(filter (fn [p] (str/starts-with? p "You code news")) @prompts)}))

(deftest a-run-codes-the-days-events-for-the-world-model
  (let [{:keys [c codings]} (coding-run (fn [] {:content coded-answer :model "fake"}))
        st (:store c)]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= 1 (count (codings))) "the day's three reports in one call")
    (is (str/includes? (first (codings)) "[3] Story 3"))
    (is (= [["https://e.com/1" "20260930" "ISR" "LBN" :assault "coder-model/plover-2"]
            ["https://e.com/2" "20260930" "UKR" nil :protest "coder-model/plover-2"]]
           (map (juxt :url :date :a1 :a2 :type :coder) (store/world-events st "2026-09-30" "2026-09-30")))
        "kept with the article and the coder that read it")
    (is (= #{"https://e.com/1" "https://e.com/2" "https://e.com/3"}
           (store/coded-urls st ["https://e.com/1" "https://e.com/2" "https://e.com/3"]))
        "every article read, the one with no events too")
    (is (seq (:pending (bnm/load (store/world-model-store st)))) "the model holds them until their week is over")
    (is (some #(= "Coded 2 events for the world model from 1 call of 1" (:text %)) (:events @pipeline/status)))
    (is (= #{"2026-09-30"} (store/covered-days st ["2026-09-30"])) "every report coded: the day is covered")
    (m/? (pipeline/run-task (assoc c :fresh? true) "2026-09-30"))
    (is (= 1 (count (codings))) "an article coded already isn't coded again")
    (is (some #(= "Every report of the day was coded for the world model already" (:text %))
              (:events @pipeline/status)))
    (is (= 2 (count (store/world-events st "2026-09-30" "2026-09-30"))))
    (testing "another reader's run codes only what no run has"
      (let [theirs (store/for-user st (store/ensure-user! st {:issuer "i" :subject "t"}))]
        (m/? (pipeline/run-task (-> c (assoc :store theirs)
                                    (assoc-in [:config :sources] [{:type ::fixture :name "A" :ns [1 2 3 4]}]))
                                "2026-09-30"))
        (is (= 2 (count (codings))))
        (is (str/includes? (last (codings)) "[4] Story 4"))
        (is (not (str/includes? (last (codings)) "Story 1")))))))

(deftest a-failed-coding-leaves-the-briefing-filed
  (let [{:keys [c]} (coding-run (fn [] (throw (ex-info "rate limited" {}))))
        st (:store c)]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (some? (store/day st "2026-09-30")))
    (is (empty? (store/world-events st "2026-09-30" "2026-09-30")))
    (is (store/world-model-empty? st) "nothing learned, nothing saved")
    (is (empty? (store/coded-urls st ["https://e.com/1"])) "its articles are left for a later run to code")
    (is (empty? (store/covered-days st ["2026-09-30"])) "a day whose coding failed is not a quiet day")
    (is (some #(= "A call coding events failed: rate limited" (:text %)) (:events @pipeline/status)))))

(deftest an-answer-that-cannot-be-read-is-not-a-quiet-day
  (let [{:keys [c]} (coding-run (fn [] {:content "I could not find any events." :model "fake"}))
        st (:store c)]
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (empty? (store/coded-urls st ["https://e.com/1" "https://e.com/2" "https://e.com/3"]))
        "its articles are left for a later run to code")
    (is (empty? (store/covered-days st ["2026-09-30"])) "and the day is not covered"))
  (testing "an answer with no events is a reading"
    (let [{:keys [c]} (coding-run (fn [] {:content "{\"events\": []}" :model "fake"}))
          st (:store c)]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= 3 (count (store/coded-urls st ["https://e.com/1" "https://e.com/2" "https://e.com/3"]))))
      (is (= #{"2026-09-30"} (store/covered-days st ["2026-09-30"]))))))

(deftest the-world-model-is-off-unless-the-config-turns-it-on
  (let [{:keys [c codings]} (coding-run (fn [] {:content coded-answer :model "fake"}))]
    (m/? (pipeline/run-task (update c :config dissoc :world-model) "2026-09-30"))
    (is (empty? (codings)))))

(deftest a-run-keeps-the-world-models-outlook-and-the-next-day-hears-it
  (let [{:keys [c prompts]} (coding-run (fn [] {:content coded-answer :model "fake"}))
        c (assoc-in c [:config :world-sims] 10)
        st (:store c)
        start (java.time.LocalDate/parse "2026-07-01")]
    ;; a quarter of fighting already learned
    (doseq [d (range 85)
            :let [date (str/replace (str (.plusDays start d)) "-" "")]]
      (world/learn! st (concat (repeat 4 {:date date :a1 "SDN" :type :assault :mode :did})
                               (repeat 2 {:date date :a1 "FRA" :type :protest :mode :did}))))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= "2026-09-30" (:made (store/latest-world-forecast st "2026-09-30"))) "kept once the day is filed")
    (is (seq (store/world-forecast st "2026-09-30")))
    (is (some #(= "The world model's outlook is kept" (:text %)) (:events @pipeline/status)))
    (m/? (pipeline/run-task (assoc c :fresh? true) "2026-09-30"))
    (is (some #(str/starts-with? (:text %) "The world model has learned no week since its outlook")
              (:events @pipeline/status))
        "run again, it stands")
    (reset! prompts [])
    (m/? (pipeline/run-task (assoc-in c [:config :sources] [{:type ::fixture :name "B" :ns [4 5]}]) "2026-10-01"))
    (let [briefing (first (filter #(str/starts-with? % "Brief ") @prompts))]
      (is (str/includes? briefing "## The world model's outlook"))
      (is (str/includes? briefing "- Sudan: violence, P(") "its likeliest escalations")
      (is (< (str/index-of briefing "## The world model's outlook") (str/index-of briefing "Story 4"))
          "before the sources, which the template has no place for it before"))))

(deftest the-briefing-hears-no-outlook-with-the-world-model-off
  (let [{:keys [c prompts]} (coding-run (fn [] {:content coded-answer :model "fake"}))
        st (:store c)]
    (store/save-world-forecast! st "2026-09-29" [{:node "SDN" :channel :violence :level :country :bin 1 :horizon 13
                                                 :recent 1.0 :expected 2.0 :low 1.0 :high 3.0 :p-escalate 0.6
                                                 :p-cal 0.6}])
    (m/? (pipeline/run-task (update c :config dissoc :world-model) "2026-09-30"))
    (is (not-any? #(str/includes? % "## The world model's outlook") @prompts))))

(deftest a-digest-checks-the-projections-that-fell-due
  (let [prompts (atom [])
        chat (fn [_ req]
               (let [p (-> req :messages first :content)]
                 (swap! prompts conj p)
                 {:content (or (retro-answer p) "# The week\n\n> Rates held.\n\n## Outlook\n\nCuts by December [1].")
                  :model "fake"}))
        c (-> (digest-ctx chat) (assoc-in [:config :retrospective] true))
        st (:store c)]
    (store-week! st)
    (store/save-notes! st {"2026-09-28/1" {:title "The Fed's pause" :summary "Held all week."
                                           :first-day "2026-09-28" :last-day "2026-10-01"
                                           :facts [{:day "2026-09-29" :text "The Fed held again." :url "https://e.com/1"
                                                    :source "Wire" :headline "Fed holds"}]}})
    (store/save-projections! st "day" "2026-09-28"
                             [{:made-on "2026-09-28" :claim "The Fed cuts this week." :subject "economy"
                               :due "2026-10-02" :story "2026-09-28/1"}
                              {:made-on "2026-09-28" :claim "Not due yet." :subject "economy" :due "2026-11-30"}])
    (store/save-projections! st "day" "2026-09-29"
                             [{:made-on "2026-09-29" :claim "Wire expects a cut." :subject "economy"
                               :due "2026-10-01" :source "Wire" :outlet "old.example.com"}])
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (let [judge (some #(when (str/starts-with? % "You check") %) @prompts)
          lessons (some #(when (str/starts-with? % "You keep the track record") %) @prompts)]
      (testing "the judge gets what fell due, with what happened since and the digest"
        (is (str/includes? judge "The Fed cuts this week."))
        (is (str/includes? judge "Wire expects a cut."))
        (is (not (str/includes? judge "Not due yet.")))
        (is (str/includes? judge "- 29 September 2026: The Fed held again."))
        (is (str/includes? judge "Rates held.")))
      (testing "the verdicts are kept, and the lessons drawn from them"
        (is (= #{"failed"} (set (map :status (store/projections-checked st :week "2026-W40")))))
        (is (= 2 (count (store/judged-projections st))))
        (is (str/includes? lessons "The Fed held all week."))
        (is (= {:summary "The cut didn't come."
                :lessons [{:subject "economy" :lesson "The Fed moves later than markets price."}]}
               (select-keys (store/retrospective st :week "2026-W40") [:summary :lessons]))))
      (testing "the digest's own projections are recorded from its period's end, tied to the storylines it cites"
        (is (= [["The Fed cuts by December." "2026-09-28/1"]]
               (map (juxt :claim :story)
                    (filter #(= "week" (:origin %)) (store/projections-due st "2027-06-01" :month "2027-05")))))
        (is (= "2026-10-04" (:made-on (first (filter #(= "week" (:origin %))
                                                     (store/projections-due st "2027-06-01" :month "2027-05"))))))))
    (testing "the next briefing hears how the projections went"
      (reset! prompts [])
      (let [c (assoc c :config (merge (:config (ctx [{:type ::fixture :name "A" :ns [1]}] chat))
                                      {:retrospective true}))]
        (m/? (pipeline/run-task c "2026-10-05"))
        (let [brief (first @prompts)]
          (is (str/includes? brief "## The track record"))
          (is (str/includes? brief "- (economy) The Fed moves later than markets price."))
          (is (str/includes? brief "- economy: 1 judged, 0 held, 0 partly, 1 failed, closeness 0.2")))))))

(deftest a-long-backlog-is-judged-in-batches
  (let [prompts (atom [])
        c (-> (digest-ctx (fn [_ req]
                            (let [p (-> req :messages first :content)]
                              (swap! prompts conj p)
                              {:content (or (retro-answer p) "# W\n\n## O\n\nx [1]") :model "fake"})))
              (assoc-in [:config :retrospective] true))
        st (:store c)]
    (store-week! st)
    (store/save-projections! st "day" "2026-09-28"
                             (for [i (range 40)]
                               {:made-on "2026-09-28" :claim (str "Claim " i) :subject "economy" :due "2026-10-01"}))
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (is (= 3 (count (filter #(str/starts-with? % "You check") @prompts))) "fifteen a call")
    (is (= 40 (count (store/projections-checked st :week "2026-W40"))) "and every one is judged")))

(deftest a-retrospective-that-fails-leaves-the-digest-filed
  (let [c (-> (digest-ctx (fn [_ req]
                            (let [p (-> req :messages first :content)]
                              (if (str/starts-with? p "You check")
                                (throw (ex-info "judge down" {}))
                                {:content (or (retro-answer p) "# W\n\n## O\n\nx [1]") :model "fake"}))))
              (assoc-in [:config :retrospective] true))
        st (:store c)]
    (store-week! st)
    (store/save-projections! st "day" "2026-09-28" [{:made-on "2026-09-28" :claim "Due." :subject "economy"
                                                     :due "2026-10-01"}])
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (is (some? (store/digest st :week "2026-W40")))
    (is (= ["open"] (map :status (store/projections-due st "2026-10-04" :week "2026-W40"))) "still to be judged")
    (is (nil? (store/retrospective st :week "2026-W40")))
    (is (some #(str/includes? (:text %) "judge down") (:events @pipeline/status)))))

;; --- several readers --------------------------------------------------------------

(def ^:private fetches (atom []))

(defmethod sources/fetch-items ::counted [{:keys [name ns wait]} {:keys [day] :as ctx}]
  (swap! fetches conj name)
  (when wait (Thread/sleep wait))
  (sources/emit! ctx (str "Reading counted " name))
  (mapv #(assoc (item % day) :source name) ns))

(defn- reader-ctx
  "The ctx of a reader of `st`, newsroom running for several, with
  `sources`."
  [st uid sources]
  (-> (ctx sources (fn [_ _] {:content "# Today\n\nOne [1]." :model "fake"}))
      (assoc :store (store/for-user st uid))
      ;; the fixtures' stories are the same every day, which would be told already
      (update :config assoc :single-user false :seen-days 0)))

(defn- wait-idle [uid]
  (loop [i 0] (when (and (pipeline/running? uid) (< i 200)) (Thread/sleep 25) (recur (inc i)))))

(deftest each-reader-runs-on-their-own
  (reset! fetches [])
  (let [st (store/open "sqlite::memory:")
        a (store/ensure-user! st {:issuer "i" :subject "a"})
        b (store/ensure-user! st {:issuer "i" :subject "b"})
        ca (reader-ctx st a [{:type ::counted :name "A's wire" :ns [1 2] :wait 300}])
        cb (reader-ctx st b [{:type ::counted :name "B's feed" :ns [5] :wait 300}])]
    (is (pipeline/start-run! ca "2026-09-30"))
    (is (pipeline/start-run! cb "2026-09-30") "another reader's run isn't held up by the first")
    (is (not (pipeline/start-run! ca "2026-09-30")) "but a reader still runs one at a time")
    (wait-idle a)
    (wait-idle b)
    (is (= :done (:state @(:status (pipeline/lane a)))))
    (is (= :done (:state @(:status (pipeline/lane b)))))
    (is (= {"A's wire" {:state :ok :count 2}} (:sources @(:status (pipeline/lane a)))) "each status tells its own run")
    (is (= ["https://e.com/1" "https://e.com/2"] (map :url (:sources (store/day (store/for-user st a) "2026-09-30")))))
    (is (= ["https://e.com/5"] (map :url (:sources (store/day (store/for-user st b) "2026-09-30")))))
    (is (nil? (store/day st "2026-09-30")) "and the local reader has neither")
    (is (pos? @(:stored (pipeline/lane a))) "the reader's pages are told the day is stored")))

(deftest a-source-two-readers-follow-is-read-once
  (reset! fetches [])
  (let [st (store/open "sqlite::memory:")
        a (store/ensure-user! st {:issuer "i" :subject "a"})
        b (store/ensure-user! st {:issuer "i" :subject "b"})
        source {:type ::counted :ns [1 2] :wait 300}
        ca (reader-ctx st a [(assoc source :name "Wire")])
        cb (reader-ctx st b [(assoc source :name "The wire" :timeout-ms 9000)])]
    (testing "at once, the second waits for the first's read"
      (is (pipeline/start-run! ca "2026-09-30"))
      (Thread/sleep 50)
      (is (pipeline/start-run! cb "2026-09-30"))
      (wait-idle a)
      (wait-idle b)
      (is (= 1 (count @fetches)) (pr-str @fetches)))
    (testing "and each reader's items are credited to their own name for it"
      (is (= ["Wire" "Wire"] (map :source (:sources (store/day (store/for-user st a) "2026-09-30")))))
      (is (= ["The wire" "The wire"] (map :source (:sources (store/day (store/for-user st b) "2026-09-30"))))))
    (testing "later, a run reads what was kept"
      (m/? (pipeline/run-task cb "2026-09-30"))
      (is (= 1 (count @fetches)))
      (is (some #(str/includes? (:text %) "as read by a run") (:events @(:status (pipeline/lane b))))))
    (testing "another day, or a source that asks for something else, is read again"
      (m/? (pipeline/run-task cb "2026-10-01"))
      (m/? (pipeline/run-task (reader-ctx st b [(assoc source :name "Wire" :ns [1 2 3])]) "2026-09-30"))
      (is (= 3 (count @fetches))))))

(deftest a-reader-on-their-own-reads-everything-fresh
  (reset! fetches [])
  (let [c (-> (ctx [{:type ::counted :name "Wire" :ns [1]}] (fn [_ _] {:content "x [1]" :model "fake"}))
              (assoc-in [:config :seen-days] 0))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (m/? (pipeline/run-task c "2026-09-30"))
    (is (= 2 (count @fetches)) "nothing is shared when there is no one to share with")
    (testing "unless config.edn says to keep it"
      (let [c (assoc-in c [:config :shared-fetch-minutes] 30)]
        (m/? (pipeline/run-task c "2026-10-01"))
        (m/? (pipeline/run-task c "2026-10-01"))
        (is (= 3 (count @fetches)))))))

(defmethod sources/fetch-items ::private [{:keys [name]} {:keys [day]}]
  (swap! fetches conj name)
  [(item (count (:token (plugin/config "zeta"))) day)])

(deftest a-plugins-source-is-shared-only-by-readers-with-its-settings
  (reset! fetches [])
  (binding [plugin/*plugin* {:name "zeta"}] (plugin/add-source-type! ::private))
  (let [st (store/open "sqlite::memory:")
        a (store/ensure-user! st {:issuer "i" :subject "a"})
        b (store/ensure-user! st {:issuer "i" :subject "b"})
        run! (fn [uid token]
               (m/? (pipeline/run-task (-> (reader-ctx st uid [{:type ::private :name "Channel"}])
                                           (assoc-in [:config :plugins :zeta :token] token))
                                       "2026-09-30")))]
    (run! a "one")
    (run! b "three")
    (is (= 2 (count @fetches)) "the settings may hold credentials, so they are part of what is asked for")
    (is (= ["https://e.com/5"] (map :url (:sources (store/day (store/for-user st b) "2026-09-30")))))
    (run! b "three")
    (is (= 2 (count @fetches)))))

;; --- the old markdown files --------------------------------------------------------

(deftest the-markdown-files-are-moved-into-the-database
  (let [st (store/open "sqlite::memory:")
        dir (io/file (str (System/getProperty "java.io.tmpdir") "/newsroom-md-" (System/currentTimeMillis)))
        bak (io/file (str (.getPath dir) ".bak"))]
    (try
      (.mkdirs dir)
      (store/save-day! st {:day "2026-09-30" :sources [] :cited [] :markdown "# Stored" :model "m" :provider "p"})
      (spit (io/file dir "2026-09-30.md") "# The file's copy")
      (spit (io/file dir "2026-09-01.md") "# An old day\n\n> Walruses sighted.\n\n## Nature\n\nWalruses.")
      (spit (io/file dir "2026-W36.md") "# The week\n\nA week of walruses.")
      (spit (io/file dir "2026-08.md") "# The month\n\nA month.")
      (spit (io/file dir "notes.md") "not a briefing")
      (is (= ["2026-08" "2026-09-01" "2026-W36"] (sort (pipeline/import-markdown! st (.getPath dir)))))
      (is (= "# Stored" (:markdown (store/day st "2026-09-30"))) "the database's copy wins")
      (let [d (store/day st "2026-09-01")]
        (is (= "# An old day\n\n> Walruses sighted.\n\n## Nature\n\nWalruses." (:markdown d)))
        (is (= "Walruses sighted." (:tldr d))))
      (is (= "# The week\n\nA week of walruses." (:markdown (store/digest st :week "2026-W36"))))
      (is (= "# The month\n\nA month." (:markdown (store/digest st :month "2026-08"))))
      (is (not (.exists dir)) "the folder is moved aside")
      (is (.exists (io/file bak "notes.md")) "with everything in it")
      (testing "once moved, there is nothing more to do"
        (is (= [] (pipeline/import-markdown! st (.getPath dir)))))
      (finally
        (store/close st)
        (doseq [d [dir bak] :when (.exists d)]
          (doseq [f (.listFiles d)] (.delete f))
          (.delete d))))))

(defn- coverage-run
  "Run the busy day with the Kospi crash a must; the analyst's first
  briefing leaves it out, and `revise` is its answer when asked to cover
  it. The stored markdown and the prompts."
  [revise]
  (let [prompts (atom [])
        c (-> (ctx [{:type ::busy :name "Economic Times"}]
                   (fn [_ req]
                     (let [msgs (:messages req)
                           p (-> msgs first :content)]
                       (swap! prompts conj (-> msgs last :content))
                       {:content (cond
                                   (str/includes? p "You sort the reports")
                                   (sorting-answer p #(if (str/includes? % "Kospi") 9 2))
                                   (< 1 (count msgs)) revise
                                   :else "# Today\n\n## Markets\n\nRoutine [2].")
                        :model "fake"})))
              (update :config merge {:group-stories true :max-items 10 :must-cover-importance 8}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    [(:markdown (store/day (:store c) "2026-09-30")) @prompts]))

(deftest a-briefing-that-leaves-out-a-must-is-asked-to-cover-it
  (let [[md prompts] (coverage-run "# Today\n\n## Markets\n\nKospi fell [1]. Routine [2].")]
    (is (some #(str/includes? % "S Korea's Kospi plunges over 7% as chip stocks tumble [1]") prompts)
        "the analyst is told which story it left out, by its sources")
    (is (str/includes? md "Kospi fell [[1]]"))
    (is (not (str/includes? md "Also today")))))

(deftest a-must-still-left-out-is-listed-under-the-briefing
  (let [[md _] (coverage-run "Sorry, I can't.")]
    (is (str/includes? md "Routine [[2]]") "the draft stands")
    (is (str/includes? md "## Also today\n\n- S Korea's Kospi plunges over 7% as chip stocks tumble [[1]]"))))

(defn- entity-run
  "Run `day` from fixture reports `ns`, sorted as `stories` say: [title
  [report] importance [entity]] each. The analyst's prompt."
  [c day ns stories]
  (let [prompts (atom [])
        answer (str "{\"stories\": ["
                    (str/join ", " (for [[title reports imp ents] stories]
                                     (str "{\"title\": \"" title "\", \"reports\": " (pr-str reports)
                                          ", \"importance\": " imp ", \"entities\": ["
                                          (str/join ", " (map #(str "{\"name\": \"" % "\", \"kind\": \"organisation\"}") ents))
                                          "]}")))
                    "]}")
        c (-> c
              (assoc-in [:config :sources] [{:type ::fixture :name "A" :ns ns}])
              (assoc :chat (fn [_ req]
                             (let [p (-> req :messages first :content)]
                               (swap! prompts conj p)
                               {:content (if (str/includes? p "You sort the reports") answer "# Today\n\nOne [1].")
                                :model "fake"}))))]
    (m/? (pipeline/run-task c day))
    (last @prompts)))

(deftest the-analyst-reads-the-days-web-and-how-it-changed
  (let [c (-> (ctx [] nil) (update :config merge {:group-stories true}))
        first-day (entity-run c "2026-09-30" [1 2 3] [["Kospi plunges" [1] 9 ["Samsung" "Kospi"]]
                                                       ["Chip shares sell off" [2] 8 ["Samsung" "SK Hynix"]]
                                                       ["Fed holds" [3] 5 ["Federal Reserve"]]])]
    (is (str/includes? first-day "- **Samsung** (organisation): Kospi plunges [1]; Chip shares sell off [2]"))
    (is (= #{"samsung" "kospi" "sk hynix" "federal reserve"}
           (set (map :entity (store/mentions-between (:store c) "2026-09-30" "2026-09-30")))))
    (is (= #{1} (set (keep #(when (:cited %) (count [%])) (store/mentions-between (:store c) "2026-09-30" "2026-09-30"))))
        "what the briefing cited is marked")
    (let [next-day (entity-run c "2026-10-01" [4 5] [["Fed cuts" [1] 9 ["Federal Reserve"]]
                                                      ["Rates fall" [2] 7 ["Federal Reserve" "Treasury"]]])]
      (is (str/includes? next-day "Since 30 September 2026"))
      (is (str/includes? next-day "Gone quiet: Samsung"))
      (is (str/includes? next-day "- **Federal Reserve** (organisation): Fed cuts [1]; Rates fall [2]")))))

(deftest a-digest-reads-the-period-through-its-entities
  (let [prompts (atom [])
        c (digest-ctx (fn [_ req] (swap! prompts conj (-> req :messages first :content))
                        {:content "# The week\n\n> Rates held [1].\n\n## Overview\n\nSteady [1]." :model "fake"}))
        st (:store c)]
    (store-week! st)
    (store/save-mentions! st "2026-09-29" [{:day "2026-09-29" :entity "kospi" :name "Kospi" :kind "market"
                                            :story "s1" :title "Kospi plunges" :importance 9 :cited true}])
    (m/? (pipeline/digest-task c :week "2026-W40"))
    (is (str/includes? (first @prompts) "- **Kospi** (market): 1 day, new; Kospi plunges"))))

(defn- notes-run
  "Run a day whose notes call is cut off unless asked with less thinking,
  on `provider`; the store and the requests the notes call got."
  [provider]
  (let [asked (atom [])
        c (-> (ctx [{:type ::fixture :name "A" :ns [1]}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (if (str/includes? p "You keep the running notes")
                         (do (swap! asked conj req)
                             (if (= "low" (:reasoning-effort req))
                               {:content (str "{\"storylines\": [{\"id\": \"2026-09-30/1\", \"title\": \"Story one\","
                                              " \"summary\": \"S.\", \"status\": \"developing\","
                                              " \"facts\": [{\"day\": \"2026-09-30\", \"fact\": \"It began.\", \"cite\": 1}]}]}")
                                :finish-reason "stop"}
                               {:content "" :reasoning "a lot" :finish-reason "length"}))
                         {:content "# Today\n\nOne [1]." :model "fake"}))))
              (update :config merge {:story-notes 12 :providers provider :roles {:analyst :thinker}}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    [(:store c) @asked]))

(deftest an-answer-cut-off-by-its-thinking-is-asked-again-with-less
  (let [[st asked] (notes-run {:thinker {:type :local :features #{:reasoning-effort}}})]
    (is (= [nil "low"] (map :reasoning-effort asked)))
    (is (= "Story one" (:title (get (store/notes st ["2026-09-30/1"]) "2026-09-30/1"))))
    (is (some #(str/includes? (:text %) "came back cut off, so it was asked again with less thinking")
              (:events @pipeline/status)))))

(deftest a-cut-off-answer-is-said-to-be-cut-off
  (let [[_ asked] (notes-run {:thinker {:type :local}})]
    (is (= 1 (count asked)) "a provider whose thinking can't be turned down isn't asked again")
    (is (some #(str/includes? (:text %) "The notes weren't updated: the answer was cut off")
              (:events @pipeline/status)))))

(deftest an-editor-that-runs-out-looks-over-fewer-stories
  (with-redefs [analysis/sorting-batch 15]
    (let [edits (atom [])
          c (-> (ctx [{:type ::busy :name "Economic Times"}]
                     (fn [_ req]
                       (let [p (-> req :messages first :content)]
                         {:content (cond
                                     (str/includes? p "You sort the reports") (sorting-answer p (constantly 3))
                                     (str/includes? p "You edit the day's")
                                     (do (swap! edits conj (count (re-seq #"(?m)^G\d+ \(" p)))
                                         (if (= 1 (count @edits))
                                           "{\"same\": [[\"G1\", "
                                           (let [k (second (re-find #"(?m)^(G\d+) \(" p))]
                                             (str "{\"same\": [], \"importance\": {\"" k "\": 9}}"))))
                                     :else "# Today\n\nMarkets [1].")
                          :model "fake"})))
                (update :config merge {:group-stories true :max-items 10}))]
      (m/? (pipeline/run-task c "2026-09-30"))
      (is (= [40 20] @edits) "the heaviest half of the stories, asked again")
      (is (some #(str/includes? (:text %) "The editor re-rated 1 story") (:events @pipeline/status))))))

(defmethod sources/fetch-items ::talk [_ {:keys [day]}]
  [{:title "Why the ceasefire won't hold" :url "https://www.youtube.com/watch?v=t1" :source "Daniel Davis"
    :origin "Daniel Davis" :summary "A commentator argues the ceasefire will fail."
    :text "Transcript of the video on Daniel Davis:\nThe ceasefire won't hold past winter."
    :published (str day "T09:00:00Z")}
   {:title "Gardening tips" :url "https://www.youtube.com/watch?v=t2" :source "Garden Guy"
    :origin "Garden Guy" :summary "Roses." :published (str day "T09:00:00Z")}])

(deftest analysis-frames-the-stories-it-argues-about
  (let [prompts (atom [])
        c (-> (ctx [{:type ::fixture :name "A" :ns [1 2]} {:type ::talk :name "Talk" :kind :analysis}]
                   (fn [_ req]
                     (let [p (-> req :messages first :content)]
                       (swap! prompts conj p)
                       {:content (cond
                                   (str/includes? p "You sort the reports")
                                   (str "{\"stories\": [{\"title\": \"Ceasefire holds\", \"reports\": [1], \"importance\": 7},"
                                        " {\"title\": \"Other news\", \"reports\": [2], \"importance\": 5}]}")
                                   (str/includes? p "pieces of analysis")
                                   "{\"pieces\": [{\"piece\": 1, \"stories\": [\"G1\"]}, {\"piece\": 2, \"stories\": []}]}"
                                   (str/includes? p "prepares the dossiers")
                                   (str "{\"dossiers\": [{\"story\": \"G1\", \"summary\": \"It holds.\","
                                        " \"facts\": [{\"fact\": \"Strikes paused.\", \"cites\": [1]}],"
                                        " \"views\": [{\"by\": \"Daniel Davis\", \"view\": \"It won't hold.\", \"cites\": [2]}]}]}")
                                   :else "# Today\n\nCeasefire [1], argued over [2].")
                        :model "fake"})))
              (update :config merge {:group-stories true :dossier-stories 5 :read-articles 0 :max-analysis 1}))]
    (m/? (pipeline/run-task c "2026-09-30"))
    (let [sorting (first (filter #(str/includes? % "You sort the reports") @prompts))
          dossier (first (filter #(str/includes? % "prepares the dossiers") @prompts))
          brief (last @prompts)
          day (store/day (:store c) "2026-09-30")]
      (is (not (str/includes? sorting "ceasefire won't hold")) "analysis is no report to sort")
      (is (str/includes? dossier "Analysis of this story, commentary to weigh, not facts:\n\n[2] Why the ceasefire won't hold (Daniel Davis)"))
      (is (str/includes? dossier "The ceasefire won't hold past winter.") "with its transcript")
      (is (str/includes? brief "Views, from the analysis (arguments, not facts):\n- Daniel Davis: It won't hold. [2]"))
      (is (str/includes? brief "Sources marked analysis are commentary"))
      (is (str/includes? brief "[2] Why the ceasefire won't hold (Daniel Davis, analysis)"))
      (is (not (str/includes? brief "Gardening tips")) ":max-analysis leaves the one about nothing out")
      (is (= [nil :analysis nil] (map :kind (:sources day))) "and it's stored as analysis")
      (is (= ["Story 1" "Why the ceasefire won't hold" "Story 2"] (map :title (:sources day)))
          "under the story it argues about")
      (is (some #(str/includes? (:text %) "Set aside 2 pieces of analysis") (:events @pipeline/status))))))
