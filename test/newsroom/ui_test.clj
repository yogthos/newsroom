(ns newsroom.ui-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.core.async :as async]
            [glimmer.ratom :as ratom]
            [jolt.datastar.cache :as cache]
            [jolt.datastar.core :as ds]
            [jolt.datastar.html :as d]
            [newsroom.narration :as narration]
            [newsroom.core :as core]
            [newsroom.pipeline :as pipeline]
            [newsroom.store :as store]
            [newsroom.ui :as ui]))

(defn- with-store [f]
  (let [st (store/open "sqlite::memory:")]
    (try
      (store/save-day! st {:day "2026-09-29" :sources [] :cited [] :markdown "old" :model "m" :provider "p"})
      (store/save-day! st {:day "2026-09-30"
                           :sources [{:n 1 :title "<script>alert(1)</script>" :url "https://e.com/1"
                                      :source "Wire" :summary "s" :published nil}
                                     {:n 2 :title "The 1973 oil shock" :url "https://e.com/1973"
                                      :source "Precedent search" :summary "" :published nil
                                      :precedent true :informs [1] :note "It took a decade to settle."}]
                           :cited [1]
                           :markdown "# Big day\n\nClaim [[1]](https://e.com/1).\n\n## Sources\n\n- [1] [x](https://e.com/1)"
                           :model "deepseek-v4-flash" :provider "deepseek"})
      (f st)
      (finally (store/close st)))))

(deftest topics-are-kept-per-reader
  (with-store
    (fn [st]
      (testing "for one reader the pane names no one, and the browser keeps the topics as before"
        (is (not (str/includes? (ui/page st "2026-09-30") "data-reader"))))
      (testing "with several, the pane carries the reader's id, which keys their topics in the browser"
        (binding [ui/*reader* {:name "Ann"}]
          (let [page (ui/page (store/for-user st 7) "2026-09-30")]
            (is (str/includes? page "data-reader=\"7\""))
            (is (str/includes? page "data-topics-key=\"newsroom.topics.v1.reader-7\""))
            (testing "and signing out forgets them"
              (is (re-find #"<form [^>]*action=\"/logout\"[^>]*data-topics-key=\"newsroom.topics.v1.reader-7\"[^>]*onsubmit=\"[^\"]*localStorage.removeItem\(this.dataset.topicsKey\)" page)))))))))

(deftest a-day-page
  (with-store
    (fn [st]
      (let [page (ui/page st "2026-09-30")]
        (is (str/includes? page "<h1>Big day</h1>"))
        (is (re-find #"href=\"https://e.com/1\">1</a>" page) "a citation, by its number")
        (testing "a gathered title is escaped"
          (is (str/includes? page "&lt;script&gt;alert(1)&lt;/script&gt;"))
          (is (not (str/includes? page "<script>alert(1)"))))
        (testing "the sidebar steps to the day before and lists the archive"
          (is (str/includes? page "href=\"/day/2026-09-29\">← Earlier"))
          (is (str/includes? page "29 September 2026")))
        (testing "a precedent shows the stories it bears on and what it teaches"
          (is (str/includes? page "precedent for <a href=\"#source-1\">[1]</a>"))
          (is (str/includes? page "What it teaches: </strong>It took a decade to settle.")))
        (is (str/includes? page "deepseek / deepseek-v4-flash"))
        (is (re-find #"src=\"/js/diagrams.js\?v=[0-9a-f]+\"" page) "the page can draw diagrams")
        (testing "and the day's map, whose modules the page maps to their versions ahead of the first of them"
          (is (re-find #"src=\"/js/walkthrough.js\?v=[0-9a-f]+\"" page))
          (is (re-find #"(?s)type=\"importmap\".*\"/js/two.module.js\":\"/js/two.module.js\?v=[0-9a-f]+\".*src=\"/js/datastar.js" page)))
        (testing "the reader can collect passages as topics and put them to the analyst"
          (is (re-find #"src=\"/js/topics.js\?v=[0-9a-f]+\"" page))
          (is (re-find #"<aside id=\"topics\" class=\"topics\" hidden[ >]" page))
          (is (str/includes? page "data-topics=\"report\""))
          (is (str/includes? page "data-topics=\"toggle\"")))
        (testing "an asset's address changes with its content, so a cached one isn't kept"
          (is (re-find #"href=\"/css/style.css\?v=[0-9a-f]+\"" page))
          (is (= 200 (:status (core/app {:uri "/css/style.css" :query-string "v=abc" :request-method :get}))))
          (let [cache (fn [q] (get-in (core/app {:uri "/js/two.module.js" :query-string q :request-method :get})
                                      [:headers "Cache-Control"]))]
            (is (re-find #"immutable" (cache "v=abc")))
            (is (= "no-cache" (cache nil)) "one with no version in its address is asked for again")))))))

(deftest the-archive-shows-each-days-standfirst-and-the-desk-shows-feed-health
  (let [st (store/open "sqlite::memory:")]
    (try
      (store/save-day! st {:day "2026-09-29" :sources [] :cited [] :markdown "old"
                           :tldr "A quiet day before the storm." :model "m" :provider "p"})
      (store/save-day! st {:day "2026-09-30"
                           :sources [{:n 1 :title "Wire story" :url "https://e.com/1"
                                      :source "Reuters" :summary "s" :published nil
                                      :also ["BBC" "Al Jazeera"]}]
                           :cited [1] :markdown "# Big day" :model "m" :provider "p"})
      (store/record-source-health! st [{:source "Reuters" :error nil}
                                       {:source "Broken feed" :error "feed is down"}])
      (let [page (ui/page st "2026-09-30")]
        (is (str/includes? page "A quiet day before the storm.") "archive tldr")
        (is (str/includes? page "also BBC, Al Jazeera") "corroboration on the item")
        (is (str/includes? page "Feed health (2)") "desk lists both sources")
        (is (str/includes? page "1 failed in a row") "and the failing one says so"))
      (finally (store/close st)))))

(deftest a-digest-page-and-the-digests-in-the-sidebar
  (with-store
    (fn [st]
      (store/save-digest! st {:kind :week :period "2026-W40"
                              :sources [{:n 1 :day "2026-09-30" :title "Wire story" :url "https://e.com/1" :source "Wire"}]
                              :cited [1] :markdown "# The week\n\nClaim [[1]](https://e.com/1)." :tldr "Rates held."
                              :model "m" :provider "p"})
      (store/save-digest! st {:kind :week :period "2026-W39" :sources [] :cited []
                              :markdown "# Earlier" :model "m" :provider "p"})
      (let [page (ui/page st {:kind :week :period "2026-W40"})]
        (is (str/includes? page "<title>The week of 28 September 2026 · The Newsroom</title>"))
        (is (str/includes? page "<h1>The week</h1>"))
        (is (str/includes? page "Rates held.") "the digest's standfirst in the sidebar")
        (is (str/includes? page "href=\"/week/2026-W39\">← Earlier") "stepping goes week to week")
        (is (str/includes? page "Wire, 30 September 2026") "its sources, by day"))
      (testing "the days' pages list the digests too, each kind under its own heading"
        (let [page (ui/page st "2026-09-30")]
          (is (str/includes? page "href=\"/week/2026-W40\""))
          (is (str/includes? page "<h2>Weekly</h2>"))
          (is (str/includes? page "Week of 28 September 2026"))
          (is (str/includes? page "<h2>Daily</h2>"))
          (is (not (str/includes? page "<h2>Monthly</h2>")) "no heading for a kind with no digests")
          (is (< (str/index-of page "<h2>Weekly</h2>") (str/index-of page "<h2>Daily</h2>"))
              "the longer views come first")))
      (testing "a digest not yet written"
        (is (str/includes? (ui/page st {:kind :month :period "2026-09"}) "Write this digest"))
        (is (str/includes? (ui/page st {:kind :month :period "2026-08"}) "There are no briefings for this month"))
        (is (str/includes? (ui/page st {:kind :month :period "2999-01"}) "isn’t over yet")))
      (reset! core/system {:store st :config {}})
      (is (= 200 (:status (core/app {:uri "/week/2026-W40" :request-method :get}))))
      (is (= "# The week\n\nClaim [[1]](https://e.com/1)."
             (:body (core/app {:uri "/week/2026-W40.md" :request-method :get}))))
      (is (= 404 (:status (core/app {:uri "/month/2026-09.md" :request-method :get}))))
      (is (= 404 (:status (core/app {:uri "/week/2025-W53" :request-method :get}))))
      (store/save-digest! st {:kind :year :period "2025" :sources [] :cited [] :markdown "# The year" :tldr "A year." :model "m" :provider "p"})
      (is (= 200 (:status (core/app {:uri "/year/2025" :request-method :get}))))
      (let [page (ui/page st "2026-09-30")]
        (is (str/includes? page "<h2>Yearly</h2>"))
        (is (str/includes? page "href=\"/year/2025\""))
        (is (< (str/index-of page "<h2>Yearly</h2>") (str/index-of page "<h2>Weekly</h2>")) "the longer views come first"))
      (is (= 400 (:status (core/app {:uri "/digest" :query-string "kind=decade&period=2020"
                                     :request-method :post})))))))

(defn- with-record!
  "Projections judged by the week's retrospective: Wire calls technology
  right and geopolitics wrong, and newsroom made one call of its own."
  [st]
  (store/save-projections! st "day" "2026-09-28"
                           (concat
                            (for [i (range 3)]
                              {:made-on "2026-09-28" :claim (str "Chips call " i) :subject "technology"
                               :due "2026-10-01" :source "Wire" :outlet "wire.org"})
                            [{:made-on "2026-09-28" :claim "Sanctions <bite> soon" :subject "geopolitics"
                              :due "2026-10-01" :source "Wire" :outlet "wire.org" :url "https://wire.org/s"}
                             {:made-on "2026-09-28" :claim "The Fed cuts" :subject "economy" :due "2026-10-01"
                              :story "2026-09-28/1"}]))
  (store/save-verdicts! st (for [p (store/projections-due st "2026-10-04" :week "2026-W40")
                                 :let [ok? (= "technology" (:subject p))]]
                             (assoc p :status (if ok? "held" "failed") :closeness (if ok? 1.0 0.0)
                                    :reason (if ok? "It came true." "The opposite happened.")
                                    :checked-kind "week" :checked-period "2026-W40")))
  (store/save-retrospective! st {:kind :week :period "2026-W40" :summary "Tech calls held; the rest missed."
                                 :lessons [{:subject "geopolitics" :lesson "Sanctions bite slower than announced."}]
                                 :model "m" :provider "p"}))

(deftest the-track-record-page
  (with-store
    (fn [st]
      (testing "before anything is judged"
        (is (str/includes? (ui/page st {:record true}) "Nothing has been judged yet")))
      (with-record! st)
      (let [page (ui/page st {:record true})]
        (is (str/includes? page "<title>Track record · The Newsroom</title>"))
        (is (str/includes? page "Sanctions bite slower than announced."))
        (testing "each subject ranks its sources on its own"
          (is (str/includes? page "<h3>technology</h3>"))
          (is (str/includes? page "<h3>geopolitics</h3>"))
          (is (< (str/index-of page "<h3>geopolitics</h3>") (str/index-of page "<h3>technology</h3>")))
          (let [tech (subs page (str/index-of page "<h3>technology</h3>"))]
            (is (re-find #"Wire</td><td>3</td><td>3</td><td>0</td><td>0</td><td>1.0</td>" tech))))
        (testing "newsroom's own record is among them"
          (is (re-find #"Newsroom</td><td>1</td><td>0</td><td>0</td><td>1</td><td>0.0</td>" page)))
        (testing "the judged projections, with why they held or missed"
          (is (str/includes? page "Sanctions &lt;bite&gt; soon"))
          (is (str/includes? page "The opposite happened."))
          (is (str/includes? page "href=\"/story/2026-09-28/1\"")))
        (is (str/includes? page "href=\"/record\"") "the sidebar links to it"))
      (testing "a digest's page shows its retrospective"
        (store/save-digest! st {:kind :week :period "2026-W40" :sources [] :cited []
                                :markdown "# The week" :model "m" :provider "p"})
        (let [page (ui/page st {:kind :week :period "2026-W40"})]
          (is (str/includes? page "How the projections held"))
          (is (str/includes? page "Tech calls held; the rest missed."))
          (is (str/includes? page "Chips call 0"))))
      (reset! core/system {:store st :config {}})
      (try
        (is (= 200 (:status (core/app {:uri "/record" :request-method :get}))))
        (finally (reset! core/system nil))))))

(deftest storyline-pages
  (let [st (store/open "sqlite::memory:")
        source (fn [n outlets] {:n n :title (str "Fed story " n) :url (str "https://e.com/" n) :source "Wire"
                                :summary "" :published nil :story "2026-09-29/1"
                                :also (vec (for [i (range (dec outlets))] {:source "Other" :url (str "https://o" i ".org/x")}))})]
    (try
      (store/save-day! st {:day "2026-09-29" :sources [(source 1 1)] :cited [1] :markdown "x" :model "m" :provider "p"})
      (store/save-day! st {:day "2026-09-30" :sources [(source 1 3)] :cited [] :markdown "y" :model "m" :provider "p"})
      (store/save-notes! st {"2026-09-29/1" {:title "The Fed's <pause>" :summary "Held twice."
                                             :first-day "2026-09-29" :last-day "2026-09-30"
                                             :facts [{:day "2026-09-29" :text "The Fed held." :url "https://e.com/1"
                                                      :source "Wire" :headline "Fed holds"}]}})
      (testing "a storyline's page"
        (let [page (ui/page st {:story "2026-09-29/1"})]
          (is (str/includes? page "<title>The Fed&#39;s &lt;pause&gt; · The Newsroom</title>")
              "named by its note, escaped")
          (is (str/includes? page "Held twice."))
          (is (str/includes? page "The Fed held."))
          (is (str/includes? page "href=\"https://e.com/1\""))
          (is (str/includes? page "29 September 2026 to 30 September 2026"))
          (is (str/includes? page "width:100%") "the widest day fills the bar")
          (is (str/includes? page "1 outlet · cited"))
          (is (str/includes? page "href=\"/day/2026-09-30\">30 September 2026"))))
      (testing "the list of them, and the sidebar"
        (let [page (ui/page st {:stories true})]
          (is (str/includes? page "The stories the briefings follow"))
          (is (str/includes? page "1 fact"))
          (is (str/includes? page "href=\"/story/2026-09-29/1\""))))
      (testing "a day's sources link to their storyline"
        (is (str/includes? (ui/page st "2026-09-30") "storyline: <a href=\"/story/2026-09-29/1\">")))
      (is (str/includes? (ui/page st {:story "2026-01-01/9"}) "No notes on this storyline"))
      (reset! core/system {:store st :config {}})
      (is (= 200 (:status (core/app {:uri "/stories" :request-method :get}))))
      (is (str/includes? (:body (core/app {:uri "/story/2026-09-29/1" :request-method :get})) "Held twice."))
      (is (= 404 (:status (core/app {:uri "/story/nope" :request-method :get}))))
      (finally (store/close st)))))

(deftest a-day-with-no-briefing
  (with-store
    (fn [st]
      (is (str/includes? (ui/page st "2026-01-01") "No briefing for this day")))))

(deftest routes
  (with-store
    (fn [st]
      (reset! core/system {:store st :config {}})
      (is (= "/day/2026-09-30" (get-in (core/app {:uri "/" :request-method :get}) [:headers "Location"])))
      (is (= 200 (:status (core/app {:uri "/day/2026-09-30" :request-method :get}))))
      (is (str/starts-with? (:body (core/app {:uri "/day/2026-09-30.md" :request-method :get})) "# Big day"))
      (is (= 404 (:status (core/app {:uri "/day/2026-02-31" :request-method :get}))))
      (is (= 404 (:status (core/app {:uri "/day/2026-01-01.md" :request-method :get}))))
      (is (= 404 (:status (core/app {:uri "/nope" :request-method :get}))))
      (testing "the page's scripts and stylesheet come from resources"
        (doseq [[uri type text] [["/js/datastar.js" "application/javascript" "Datastar"]
                                 ["/js/diagrams.js" "application/javascript" "mermaid"]
                                 ["/js/topics.js" "application/javascript" "/ask"]
                                 ["/css/style.css" "text/css; charset=utf-8" "--paper"]]]
          (let [resp (core/app {:uri uri :request-method :get})]
            (is (= 200 (:status resp)) uri)
            (is (= type (get-in resp [:headers "Content-Type"])) uri)
            (is (str/includes? (:body resp) text) uri)))
        (is (= 404 (:status (core/app {:uri "/js/nope.js" :request-method :get})))))
      (reset! core/system nil))))

(deftest a-run-in-progress-shows-what-it-is-doing
  (with-store
    (fn [st]
      (let [before @pipeline/status]
        (try
          (reset! pipeline/status
                  {:state :analysing :day "2026-09-30" :items 42 :provider "deepseek"
                   :model "deepseek-v4-flash" :sources {}
                   :events [{:at 1790766000000 :text "Reading BBC World"
                             :url "https://feeds.bbci.co.uk/news/world/rss.xml"}
                            {:at 1790766001000 :text "Broken failed: <bad>" :level :error}
                            {:at 1790766002000 :text "The model is writing the briefing"}]
                   :writing {:words 1234 :reasoning-words 300 :section "How it works"
                             :tail "…and so the <price> of grain rises"}})
          (let [page (ui/page st "2026-09-30")]
            (is (str/includes? page "1,234 words written · How it works"))
            (is (str/includes? page "How it works"))
            (is (str/includes? page "…and so the &lt;price&gt; of grain rises"))
            (is (str/includes? page "href=\"https://feeds.bbci.co.uk/news/world/rss.xml\""))
            (is (str/includes? page "Broken failed: &lt;bad&gt;"))
            (is (< (str/index-of page "The model is writing") (str/index-of page "Reading BBC World"))
                "newest first")
            (is (str/includes? page "class=\"spinner\"") "a spinner while the desk is at work"))
          (reset! pipeline/status {:state :checking :digest {:kind :week :period "2026-W40"} :items 7
                                   :provider "deepseek" :sources {}})
          (let [page (ui/page st "2026-09-30")]
            (is (str/includes? page "Checking how 7 projections turned out by the end of the week of 28 September 2026"))
            (is (str/includes? page "class=\"spinner\"")))
          (reset! pipeline/status {:state :done :day "2026-09-30" :items 42 :cited 30})
          (is (not (str/includes? (ui/page st "2026-09-30") "class=\"spinner\"")) "and none once it is done")
          (finally (reset! pipeline/status before)))))))

(defn- fires-on-status-change?
  "Whether rendering `selector` subscribes it to the run status: a stream
  that does re-renders on every event of a run."
  [st selector]
  (let [fired (atom false)
        before @pipeline/status]
    (try
      (binding [ratom/*current-watcher* (fn [_] (reset! fired true))]
        ;; rendered, as a stream does: the parts read their ratoms as they render
        (d/html (ui/fragment st "2026-09-30" selector)))
      (swap! pipeline/status assoc :probe (Object.))
      @fired
      (finally (reset! pipeline/status before)))))

(deftest a-filed-briefing-isnt-still-being-written
  (with-store
    (fn [st]
      (let [status (:status (pipeline/lane nil))
            before @status]
        (try
          (reset! status {:state :finishing :day "2026-09-30" :writing {:tail "old"}})
          (let [page (ui/page st "2026-09-30")]
            (is (str/includes? page "updating the notes and projections"))
            (is (not (str/includes? page "old</blockquote>"))))
          (finally (reset! status before)))))))

(deftest a-run-re-renders-the-sidebar-but-not-the-article
  (with-store
    (fn [st]
      (is (fires-on-status-change? st "#sidebar"))
      (is (not (fires-on-status-change? st "#article"))
          "the article, and its diagram, stay still while a run reports progress"))))

(deftest the-page-streams-the-sidebar-and-the-article-apart
  (with-store
    (fn [st]
      (let [page (ui/page st "2026-09-30")]
        (is (str/includes? page "datastar-selector=%23sidebar"))
        (is (str/includes? page "datastar-selector=%23article"))))))

(deftest the-page-starts-over-plain-http
  ;; crypto.randomUUID is missing outside a secure context, so a page read at
  ;; http://<lan address> threw from the sidebar's signals and the article's
  ;; stream never opened: a finished run's briefing didn't show until reload
  (with-store
    (fn [st]
      (let [page (ui/page st "2026-09-30")]
        (is (not (re-find #"(?<!\? )self\.crypto\.randomUUID\(\)" page))
            "randomUUID is only called where it exists")))))

(deftest the-server-binds-where-the-config-says
  (is (= {:host "127.0.0.1" :port 3000 :strategy :fibers} (core/server-opts {}))
      "loopback on 3000 unless told otherwise")
  (is (= {:host "0.0.0.0" :port 8080 :strategy :fibers}
         (core/server-opts {:host "0.0.0.0" :port 8080}))))

(deftest the-routes
  (with-store
    (fn [st]
      (reset! core/system {:store st :config {}})
      (try
        (let [get-it #(core/app {:uri % :request-method :get})]
          (is (= "/day/2026-09-30" (get-in (get-it "/") [:headers "Location"])) "the latest day")
          (is (str/includes? (:body (get-it "/day/2026-09-30")) "Big day"))
          (is (str/starts-with? (:body (get-it "/day/2026-09-30.md")) "# Big day"))
          (is (= 404 (:status (get-it "/day/2026-02-30"))) "not a day")
          (is (= 404 (:status (get-it "/day/2026-09-30/more"))))
          (is (= 404 (:status (get-it "/day/2026-01-01.md"))) "no briefing to give")
          (is (= 200 (:status (get-it "/day/2026-01-01"))) "a day without one still has a page")
          (is (= "application/javascript" (get-in (get-it "/js/config.js") [:headers "Content-Type"])))
          (is (not (str/includes? (:body (get-it "/config")) "topics.js")) "the config page has no topics")
          (is (= 404 (:status (get-it "/js/nope.js"))))
          (is (= 404 (:status (get-it "/nowhere"))))
          (is (= 404 (:status (get-it "/run"))) "a run is started by a POST")
          (is (= 400 (:status (core/app {:uri "/run" :request-method :post :query-string "day=soon"}))))
          (is (= 400 (:status (core/app {:uri "/ask" :request-method :post
                                         :body (java.io.ByteArrayInputStream. (.getBytes "not json" "UTF-8"))})))
              "the reader's topics come as a JSON object")
          (is (= "text/event-stream"
                 (get-in (core/app {:uri "/ask" :request-method :post
                                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"topics\": []}" "UTF-8"))})
                         [:headers "Content-Type"]))
              "the answer streams"))
        (finally (reset! core/system nil))))))

(deftest a-search-page
  (with-store
    (fn [st]
      (store/save-day! st {:day "2026-10-01"
                           :sources [{:n 1 :title "Tariffs <b>rise</b>" :url "https://e.com/t" :source "Wire"
                                      :summary "Duties on steel & aluminium doubled." :published nil}]
                           :cited [1] :markdown "# Steel day\n\nThe tariffs [[1]](https://e.com/t) bit."
                           :model "m" :provider "p"})
      (let [page (ui/page st {:search {:q "tarifs"}})]
        (testing "the sidebar has the search box, holding the query"
          (is (str/includes? page "action=\"/search\""))
          (is (str/includes? page "value=\"tarifs\"")))
        (testing "a misspelling says what it was taken for"
          (is (str/includes? page "tarifs</em> → tariffs")))
        (testing "each match links where it was found, its matches marked and its text escaped"
          (is (str/includes? page "href=\"/day/2026-10-01\">Steel day</a>"))
          (is (str/includes? page "href=\"/day/2026-10-01#source-1\">Tariffs &lt;b&gt;rise&lt;/b&gt;</a>"))
          (is (str/includes? page "<mark>tariffs</mark>"))
          (is (str/includes? page "1 October 2026")))
        (testing "the kinds of result are counted, and each can be picked"
          (is (str/includes? page "href=\"/search?q=tarifs&amp;kind=source\""))
          (is (str/includes? page "Sources <span class=\"count\">1</span>"))))
      (testing "a kind narrows the list"
        (let [page (ui/page st {:search {:q "steel" :kind :day}})]
          (is (str/includes? page "Steel day"))
          (is (not (str/includes? page "#source-1\"")))))
      (testing "nothing found says so"
        (is (str/includes? (ui/page st {:search {:q "zzyzx"}}) "Nothing matches")))
      (testing "no query asks for one"
        (is (str/includes? (ui/page st {:search {:q ""}}) "Search every briefing"))))))

(deftest the-search-route-reads-the-query
  (with-store
    (fn [st]
      (reset! core/system {:store st :config {}})
      (let [{:keys [status body]} (core/app {:request-method :get :uri "/search" :query-string "q=big&kind=day"})]
        (is (= 200 status))
        (is (str/includes? body "Big day"))))))

(defn- part-ids [html-parts] (set (map first (second html-parts))))

(deftest the-live-parts-have-ids
  ;; a stream sends only the parts with ids that changed, so a run reporting
  ;; progress sends the desk, not the whole sidebar
  (with-store
    (fn [st]
      (is (contains? (part-ids (d/html-parts (ui/fragment st "2026-09-30" "#sidebar"))) "desk"))
      (let [before @(:status (narration/lane nil))]
        (try
          (reset! (:status (narration/lane nil)) {:state :writing :day "2026-09-30"})
          (is (contains? (part-ids (d/html-parts (ui/fragment st "2026-09-30" "#sidebar"))) "narration"))
          (is (contains? (part-ids (d/html-parts (ui/fragment st "2026-09-30" "#article"))) "podcast")
              "the podcast's slot in the article, which changes as the podcast is made")
          (finally (reset! (:status (narration/lane nil)) before)))))))

(defn- cached
  "Render `f` the way a stream does, with a component cache, a few times
  over so the components are admitted and then served from it."
  [c f]
  (binding [d/*cache* c]
    (dotimes [_ 2] (d/html (f)))
    (d/html (f))))

(deftest cached-parts-follow-the-run
  (with-store
    (fn [st]
      (let [c (cache/new-cache)
            sidebar #(ui/fragment st "2026-09-30" "#sidebar")
            before @pipeline/status]
        (try
          (reset! pipeline/status {:state :gathering :day "2026-09-30" :sources {}})
          (is (str/includes? (cached c sidebar) "Gathering the news"))
          (reset! pipeline/status {:state :done :day "2026-09-30" :items 4 :cited 2})
          (is (str/includes? (cached c sidebar) "Filed"))
          (is (pos? (:hits (cache/stats c))))
          (finally (reset! pipeline/status before)))))))

(deftest cached-parts-keep-to-their-reader
  ;; the cache is shared by every reader's stream: what one reader's
  ;; settings leave out must not reach another's page through it
  (with-store
    (fn [st]
      (let [c (cache/new-cache)
            article #(ui/fragment st "2026-09-30" "#article")
            offer? #(str/includes? % "Record a podcast")]
        (with-redefs [newsroom.tts/available? (constantly true)]
          (binding [ui/*config* {:podcast false}]
            (is (not (offer? (cached c article)))))
          (binding [ui/*config* {:podcast true}]
            (is (offer? (cached c article)))))))))

(deftest a-run-streams-only-the-desk
  (with-store
    (fn [st]
      (let [before @pipeline/status
            sched (ds/scheduler {:tick-ms 5})
            handler (ds/wrap-datastar
                     (fn [_] {:status 200 :body (d/html (ui/fragment st "2026-09-30" "#sidebar"))})
                     {:scheduler sched})
            ch (:body (handler {:request-method :get :uri "/"
                                :query-string "datastar-sse=true&datastar-selector=%23sidebar"
                                :headers {}}))
            take! #(first (async/alts!! [ch (async/timeout 2000)]))]
        (try
          (reset! pipeline/status {:state :gathering :day "2026-09-30" :sources {}})
          (is (str/includes? (take!) "data: selector #sidebar") "the first frame is the whole sidebar")
          (reset! pipeline/status {:state :sorting :day "2026-09-30" :items 12 :sources {}})
          (let [f (take!)]
            (is (str/includes? f "Sorting 12 reports"))
            (is (str/includes? f "id=\"desk\""))
            (is (not (str/includes? f "data: selector")) "patched by id")
            (is (not (str/includes? f "Daily")) "the history isn't sent again"))
          (finally
            (async/close! ch)
            (ds/stop! sched)
            (reset! pipeline/status before)))))))

(defn- desk-of
  "The desk's HTML on `page`."
  [page]
  (let [i (str/index-of page "id=\"desk\"")]
    (subs page i (str/index-of page "</section>" i))))

(deftest a-reader-who-cant-run-the-newsroom-sees-no-run-buttons
  (with-store
    (fn [st]
      (let [today (pipeline/today)]
        (is (str/includes? (desk-of (ui/page st today)) "<button") "a reader who may run it gets its buttons")
        (binding [ui/*may-run?* false]
          (let [page (ui/page st today)]
            (is (str/includes? page "id=\"desk\"") "the desk still shows the runs")
            (is (not (str/includes? (desk-of page) "<button")))
            (is (not (str/includes? page "/run?day=")))
            (is (not (str/includes? page "Use the button in the sidebar")))))
        (is (str/includes? (desk-of (ui/page st today)) "<button") "and still does after")))))

(deftest the-world-outlook-lists-the-likeliest-escalations-at-every-level
  (let [st (store/open "sqlite::memory:")
        row {:node "SDN" :channel :violence :kind :country :level :country :bin 1 :horizon 13 :recent 10.0
             :last 10.0 :expected 15.0 :low 8.0 :high 24.0 :p-escalate 0.6 :p-cal 0.55 :p-clim 0.1}]
    (try
      (is (str/includes? (ui/page st {:world true}) "There is no outlook yet"))
      (store/save-world-forecast! st "2026-10-15" [row
                                                   (assoc row :node "FRA" :channel :protest :p-cal 0.2)
                                                   (assoc row :node "RUS|UKR" :kind :dyad :level :leaf)
                                                   (assoc row :node "UKR:OPP" :kind :actor :level :local)
                                                   (assoc row :node "s/eastern-africa" :kind :subregion
                                                          :level :subregion)])
      (let [page (ui/page st {:world true})]
        (is (str/includes? page "World outlook · The Newsroom"))
        (is (str/includes? page "<a href=\"/world?node=SDN\">Sudan</a>"))
        (is (str/includes? page "<a href=\"/world?node=RUS%7CUKR\">Russia – Ukraine</a>"))
        (doseq [h ["Between countries" "Within countries" "Countries" "Regions"]]
          (is (str/includes? page (str "<h2>" h "</h2>"))))
        (is (str/includes? page "55%"))
        (is (str/includes? page "0.8×–2.4×"))
        (is (< (str/index-of page "Sudan") (str/index-of page "France")) "the likeliest first"))
      (let [page (ui/page st {:world "SDN"})]
        (is (str/includes? page "Sudan · The Newsroom"))
        (is (str/includes? page "55%")))
      (is (str/includes? (ui/page st {:world "RUS|UKR"}) "Russia – Ukraine · The Newsroom"))
      (is (str/includes? (ui/page st {:world "NOR"}) "has nothing on Norway"))
      (testing "the sidebar links to it while the world model is on"
        (is (not (str/includes? (ui/page st {:world true}) "href=\"/world\"")))
        (binding [ui/*config* {:world-model true}]
          (is (str/includes? (ui/page st {:world true}) "href=\"/world\""))))
      (finally (store/close st)))))
