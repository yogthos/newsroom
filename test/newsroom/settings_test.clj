(ns newsroom.settings-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jolt.fs :as fs]
            [newsroom.config :as config]
            [jolt.datastar.html :as h]
            [newsroom.config-page :as config-page]
            [newsroom.core :as core]
            [newsroom.news :as news]
            [newsroom.plugin :as plugin]
            [newsroom.settings :as settings]
            [newsroom.sources :as sources]
            [newsroom.store :as store]
            [newsroom.template :as template]
            [newsroom.tts :as tts]
            [newsroom.ui :as ui]))

(def ^:private flat settings/form-params)

(defn- defaults [] (select-keys (config/defaults) settings/setting-keys))

(deftest the-defaults-survive-the-form
  (plugin/load-all! "plugins" {})
  (let [d (defaults)
        {:keys [settings errors]} (settings/from-form (flat (settings/to-form d)))]
    (is (= {} errors))
    (is (= (dissoc d :plugins) (dissoc settings :plugins)) "a lone query stays a string")
    (is (= {} (:plugins settings)))))

(deftest the-form-is-read-by-the-fields-types
  (let [{:keys [settings errors]}
        (settings/from-form {"max-items" " 90 " "dupe-threshold" "0.7" "run-at" ""
                             "digests.__" "1" "digests.month" "true"
                             "sources.7.type" "rss" "sources.7.name" "Feed" "sources.7.url" "https://e.com/rss"
                             "sources.2.type" "scrape" "sources.2.name" "Page" "sources.2.url" "https://e.com"
                             "sources.2.link-pattern" "/a/" "sources.2.limit" "5" "sources.2.summaries" "true"
                             "sources.2._extra" "{:custom 1}"
                             "sources.9.type" "web-search" "sources.9.queries.4.query" "b"
                             "sources.9.queries.1.query" "a" "sources.9.queries.1.name" "Outlet"
                             "sources.9.queries.3.query" ""
                             "providers.0._alias" "llama" "providers.0.type" "local" "providers.0.thinking?" "true"
                             "roles.analyst" "llama"})]
    (is (= {} errors))
    (is (= 90 (:max-items settings)))
    (is (= 0.7 (:dupe-threshold settings)))
    (is (contains? settings :run-at) "a blank nullable setting is turned off")
    (is (nil? (:run-at settings)))
    (is (not (contains? settings :keep-days)) "a blank one takes its default")
    (is (= [:month] (:digests settings)))
    (testing "a list is in the order of its indices, blank entries dropped"
      (is (= [{:type :scrape :name "Page" :url "https://e.com" :link-pattern "/a/" :limit 5 :summaries true
               :custom 1}
              {:type :rss :name "Feed" :url "https://e.com/rss"}
              {:type :web-search :queries [{:query "a" :name "Outlet"} "b"]}]
             (:sources settings))))
    (is (= {:llama {:type :local :thinking? true}} (:providers settings)))
    (is (= {:analyst :llama} (:roles settings)))))

(deftest what-is-wrong-is-said-by-field
  (let [{:keys [errors]}
        (settings/from-form {"max-items" "lots" "run-at" "7am" "dupe-threshold" "2"
                             "sources.0.type" "rss" "sources.0.name" "Same"
                             "sources.1.type" "rss" "sources.1.name" "Same" "sources.1.url" "https://e.com"
                             "sources.2.type" "scrape" "sources.2.url" "https://e.com" "sources.2.link-pattern" "("
                             "sources.3.type" "rss" "sources.3.url" "https://f.com" "sources.3._extra" "[1]"
                             "providers.0._alias" "" "providers.0.model" "m"
                             "providers.1._alias" "mystery"
                             "roles.analyst" "nobody"})]
    (is (= "has to be a whole number" (errors "max-items")))
    (is (= "isn't in the right form" (errors "run-at")))
    (is (= "has to be at most 1" (errors "dupe-threshold")))
    (is (= "is needed" (errors "sources.0.url")))
    (is (str/includes? (errors "sources.1.name") "another source") "names are one source's")
    (is (str/starts-with? (errors "sources.2.link-pattern") "isn't a regex"))
    (is (= "has to be a map, {:key value ...}" (errors "sources.3._extra")))
    (is (= "is needed" (errors "providers.0._alias")))
    (is (str/includes? (errors "providers.1.type") "needs a :type"))
    (is (= "names nobody, which no provider is" (errors "roles.analyst")))))

(deftest a-role-names-a-provider-as-it-was-called
  (let [{:keys [errors]}
        (settings/from-form {"providers.0._alias" "GLM-5.3-Thinking" "providers.0.type" "glm"
                             "providers.1._alias" "GLM" "providers.1.type" "glm"
                             "roles.analyst" "glm-5.3-thinking" "roles.notes" "GLM"})]
    (is (nil? (errors "roles.analyst")))
    (is (nil? (errors "roles.notes"))))
  (testing "aliases that differ only in case are one provider"
    (let [{:keys [errors]}
          (settings/from-form {"providers.0._alias" "Mine" "providers.0.type" "glm"
                               "providers.1._alias" "mine" "providers.1.type" "glm"})]
      (is (= "is given twice" (errors "providers.1._alias"))))))

(deftest a-plugin-declares-its-shapes
  (plugin/load-all! "plugins" {})
  (is (= [:subreddit :url :limit :page-timeout-ms] (map :key (:fields (sources/shape :reddit)))))
  (is (= :strings (:type (first (:fields (sources/shape :reddit))))))
  (is (= [:user-agent] (map :key (:fields (plugin/settings-shape "reddit")))))
  (is (= [:token :workspace] (map :key (:fields (plugin/settings-shape :slack)))))
  (testing "a source of a plugin's type, and the plugin's settings, are read by their shapes"
    (let [{:keys [settings errors]}
          (settings/from-form {"sources.0.type" "reddit" "sources.0.subreddit.0" "technology"
                               "sources.0.subreddit.1" "worldnews" "sources.0.limit" "5"
                               "plugins.reddit.user-agent" "me"
                               "plugins.slack.workspace" "acme"})]
      (is (= [{:type :reddit :subreddit ["technology" "worldnews"] :limit 5}] (:sources settings)))
      (is (= {:user-agent "me"} (get-in settings [:plugins :reddit])))
      (is (= "is needed" (errors "plugins.slack.token")))))
  (testing "a shape is optional, and a plugin without one still loads"
    (let [dir (str (fs/create-temp-dir))]
      (io/make-parents (io/file dir "plain/core.clj"))
      (spit (io/file dir "plain/core.clj")
            (str "(ns plain.core (:require [newsroom.plugin :as plugin]))\n"
                 "(plugin/defsource :plain-test [source ctx] [])\n"))
      (plugin/load-all! dir {})
      (is (nil? (sources/shape :plain-test)))
      (is (= [] (sources/fetch-items {:type :plain-test} {:day "2026-09-30" :config {}}))))))

(deftest a-source-says-whether-it-reports-or-argues
  (plugin/load-all! "plugins" {})
  (let [kind-of (fn [type] (first (filter #(= :kind (:key %)) (settings/source-fields type))))]
    (is (= [:news :analysis] (:options (kind-of :rss))))
    (is (= "news for this type" (:default (kind-of :rss))))
    (is (= "analysis for this type" (:default (kind-of :youtube)))))
  (is (= [{:type :rss :url "u" :kind :analysis}]
         (:sources (:settings (settings/from-form {"sources.0.type" "rss" "sources.0.url" "u"
                                                   "sources.0.kind" "analysis"}))))))

(deftest the-page-lists-every-plugin-found
  (let [dir (str (fs/create-temp-dir))
        put! (fn [rel text] (io/make-parents (io/file dir rel)) (spit (io/file dir rel) text))
        _ (put! "quiet/core.clj" (str "(ns quiet.core (:require [newsroom.plugin :as plugin]))\n"
                                      "(plugin/defsource :quiet-test [source ctx] [])\n"))
        _ (put! "keyed/core.clj" (str "(ns keyed.core (:require [newsroom.plugin :as plugin]))\n"
                                      "(plugin/defsettings {:doc \"Keys for it.\" :fields [{:key :api-key :type :string\n"
                                      "  :doc \"The service's key.\"}]})\n"))
        _ (put! "bust/core.clj" "(ns bust.core)\n(throw (ex-info \"no good\" {}))\n")
        _ (plugin/load-all! dir {})
        st (store/open "sqlite::memory:")]
    (try
      (let [page (ui/page st {:config {:tree (settings/to-form (assoc (defaults) :plugins {:quiet {:x 1}}))}})
            fieldset (fn [p] (re-find (re-pattern (str "(?s)<legend>" p "</legend>.*?</fieldset>")) page))]
        (is (str/includes? page dir) "where they were found")
        (testing "one that adds a source type and declares no settings"
          (is (str/includes? (fieldset "quiet") "Adds the source type <code>quiet-test</code>"))
          (is (str/includes? (fieldset "quiet") "{:x 1}</textarea>") "what it reads is kept as EDN"))
        (testing "one that declares its settings has a field for each"
          (is (str/includes? (fieldset "keyed") "Keys for it."))
          (is (str/includes? (fieldset "keyed") "name=\"plugins.keyed.api-key\"")))
        (testing "one that failed says why"
          (is (str/includes? (fieldset "bust") "Failed to load: no good"))))
      (finally (store/close st)))))

(deftest the-page-shows-every-setting-with-what-it-does
  (plugin/load-all! "plugins" {})
  (let [st (store/open "sqlite::memory:")]
    (try
      (let [page (ui/page st {:config {:tree (settings/to-form (assoc (defaults) :sources
                                                                      [{:type :reddit :subreddit ["technology" "economy"]}
                                                                       {:type :gone :name "Old" :x 1}]))}})]
        (is (str/includes? page "action=\"/config\""))
        (is (re-find #"src=\"/js/config.js\?v=[0-9a-f]+\"" page))
        (is (str/includes? page "How many days of briefings to keep") "a setting's description")
        (testing "a plugin's source has its declared fields"
          (is (str/includes? page "type=\"text\" name=\"sources.0.subreddit.1\" value=\"economy\""))
          (is (str/includes? page "r/technology+economy"))
          (is (str/includes? page "name=\"sources.__0__.subreddit.__1__\"") "a template for a new subreddit"))
        (testing "a new source picks its type in its own form, every type's fields put away until then"
          (is (str/includes? page "id=\"sources.__0__.type\" name=\"sources.__0__.type\" data-cfg-type-select=\"\""))
          (is (not (str/includes? page "aria-label=\"Type of source\"")) "no picker beside the button")
          (doseq [t ["rss" "scrape" "web-search" "reddit" "slack"]]
            (is (str/includes? page (str "<fieldset class=\"type-fields\" data-cfg-type=\"" t "\" disabled"))))
          (is (not (re-find #"<template[^>]*data-cfg-type" page)) "one template, not one a type")
          (is (str/includes? page "<span class=\"title\" data-cfg-default=\"New source\">New source</span>")
              "a title the name typed takes the place of"))
        (testing "a type no adapter reads keeps its keys as EDN"
          (is (str/includes? page "No adapter reads sources of type gone"))
          (is (str/includes? page "{:x 1}</textarea>")))
        (is (str/includes? page "name=\"plugins.slack.token\""))
        (is (str/includes? page "<main id=\"article\"><article") "only the sidebar is live")
        (testing "a form sent back is drawn as it was sent, errors and all"
          (let [page (ui/page st {:config {:tree (settings/form-tree {"max-items" "lots"})
                                           :errors {"max-items" "has to be a whole number"}}})]
            (is (str/includes? page "value=\"lots\""))
            (is (str/includes? page "Max items has to be a whole number"))
            (is (str/includes? page "1 field needs fixing")))))
      (finally (store/close st)))))

(deftest settings-in-files-are-moved-into-the-database
  (let [home (str (fs/create-temp-dir))
        st (store/open "sqlite::memory:")]
    (try
      (with-redefs [config/home (constantly home)]
        (spit (io/file home "config.edn") (pr-str {:port 4000 :max-items 50 :sources [{:type :rss :url "u"}]}))
        (spit (io/file home "prompt.md") "Mine: {{sources}}")
        (spit (io/file home "digest.md") (config/default-text "digest.md"))
        (let [file (config/read-file)
              imported (settings/import! st file)]
          (is (= #{:max-items :sources :prompt} (set imported)))
          (is (= {:max-items 50 :sources [{:type :rss :url "u"}] :prompt "Mine: {{sources}}"} (settings/stored st)))
          (testing "config.edn keeps the static keys, the old files kept aside"
            (is (= {:port 4000} (edn/read-string (slurp (io/file home "config.edn")))))
            (is (= 50 (:max-items (edn/read-string (slurp (io/file home "config.edn.bak"))))))
            (is (not (.exists (io/file home "prompt.md"))))
            (is (.exists (io/file home "prompt.md.bak")))
            (is (not (.exists (io/file home "digest.md")))))
          (testing "the config run with is the settings over the defaults, the static keys over both"
            (let [cfg (config/effective (config/read-file) (settings/stored st))]
              (is (= 4000 (:port cfg)))
              (is (= 50 (:max-items cfg)))
              (is (= 3 (:seen-days cfg)))
              (is (= "Mine: {{sources}}" (config/prompt-template cfg)))
              (is (= (config/default-text "digest.md") (config/digest-template cfg)))))
          (testing "a second start has nothing to move"
            (is (= [] (settings/import! st (config/read-file)))))))
      (finally (store/close st)))))

(deftest the-default-prompts-are-stored-to-edit
  (let [st (store/open "sqlite::memory:")]
    (try
      (store/save-settings! st {:max-items 50 :prompt "Mine: {{sources}}"})
      (is (= #{:digest-prompt :precedent-prompt :critic-prompt :podcast-outline-prompt :podcast-transcript-prompt}
             (set (settings/seed-prompts! st))))
      (let [stored (settings/stored st)]
        (is (= "Mine: {{sources}}" (:prompt stored)) "a prompt of the user's own is left alone")
        (is (= (config/default-text "digest.md") (:digest-prompt stored)))
        (is (= (config/default-text "precedents.md") (:precedent-prompt stored)))
        (is (= 50 (:max-items stored))))
      (testing "a second start has nothing to store"
        (is (= [] (settings/seed-prompts! st))))
      (finally (store/close st)))))

(deftest a-prompt-left-as-an-earlier-default-is-brought-up-to-date
  (let [st (store/open "sqlite::memory:")]
    (try
      (with-redefs [config/shipped-prompts (fn [] {:prompt #{(config/sha-256 "Old default: {{sources}}")}})]
        (store/save-settings! st {:prompt "Old default: {{sources}}" :critic-prompt "Old default: {{sources}}"
                                  :digest-prompt "Mine"})
        (is (= #{:prompt :precedent-prompt :podcast-outline-prompt :podcast-transcript-prompt}
               (set (settings/seed-prompts! st))))
        (let [stored (settings/stored st)]
          (is (= (config/default-text "prompt.md") (:prompt stored)))
          (is (= "Old default: {{sources}}" (:critic-prompt stored)) "only another prompt's old default")
          (is (= "Mine" (:digest-prompt stored)))))
      (finally (store/close st)))))

(deftest every-default-prompt-is-listed-as-shipped
  (doseq [[k f] config/prompts]
    (is (contains? (get (config/shipped-prompts) k) (config/sha-256 (config/default-text f)))
        (str f " changed: add its sha-256 to resources/defaults/shipped-prompts.edn"))))

(deftest saving-the-form-runs-with-it-from-then-on
  (plugin/load-all! "plugins" {})
  (let [st (store/open "sqlite::memory:")
        cfg (config/effective {} {})
        post (fn [params]
               (core/app {:uri "/config" :request-method :post
                          :headers {"content-type" "application/x-www-form-urlencoded"}
                          :body (java.io.ByteArrayInputStream.
                                 (.getBytes (str/join "&" (for [[k v] params]
                                                            (str (java.net.URLEncoder/encode k "UTF-8") "="
                                                                 (java.net.URLEncoder/encode v "UTF-8"))))
                                            "UTF-8"))}))]
    (reset! core/system {:config cfg :store st :file {}})
    (try
      (let [form (assoc (flat (settings/to-form cfg))
                        "max-items" "42" "run-at" ""
                        "sources.99.type" "reddit" "sources.99.subreddit.0" "technology"
                        "plugins.reddit.user-agent" "agent")]
        (testing "a form with an error saves nothing"
          (let [resp (post (assoc form "max-items" "x"))]
            (is (= 422 (:status resp)))
            (is (str/includes? (:body resp) "Nothing was saved"))
            (is (= {} (settings/stored st)))))
        (let [resp (post form)]
          (is (= 303 (:status resp)))
          (is (= "/config?saved=1" (get-in resp [:headers "Location"])))
          (is (= 42 (:max-items (settings/stored st))))
          (is (= 42 (:max-items (:config @core/system))) "the config in memory is the saved one")
          (is (nil? (:run-at (:config @core/system))))
          (is (= {:type :reddit :subreddit ["technology"]} (last (:sources (:config @core/system)))))
          (is (= "agent" (:user-agent (plugin/config :reddit))) "and so are the plugins' settings")
          (is (str/includes? (:body (core/app {:uri "/config" :request-method :get :query-string "saved=1"}))
                             "Saved."))))
      (finally
        (reset! core/system nil)
        (store/close st)))))

(deftest settings-go-out-and-come-back-as-edn
  (plugin/load-all! "plugins" {})
  (testing "an export is config.edn's form, and imports as it was"
    (let [d (defaults)
          text (settings/export-edn d)
          {:keys [settings errors]} (settings/from-edn text)]
      (is (str/starts-with? text ";;"))
      (is (= {} errors))
      (is (= (dissoc d :plugins) (dissoc settings :plugins)) "lone queries stay strings")))
  (testing "an import names only what it changes, and a whole config.edn will do"
    (let [{:keys [settings errors]}
          (settings/from-edn (slurp (io/file "examples/config.edn")))]
      (is (= {} errors))
      (is (not (contains? settings :host)))
      (is (= :deepseek (get-in settings [:roles :analyst])))
      (is (some #(= {:type :web-search :name "Web search" :results 6
                     :queries ["top world news {{date}}" "global economy markets news {{date}}"
                               {:name "CCTV" :query "site:english.cctv.com news {{date}}"}]}
                    %)
                (:sources settings))))
    (is (= {:max-items 5} (:settings (settings/from-edn "{:max-items 5}"))))
    (is (= {:settings {:max-items 5} :errors {}} (settings/from-edn "{:max-items 5 :max-items-per-source 12}"))
        "a setting newsroom no longer has is passed over"))
  (testing "what is wrong is said, by where it is"
    (is (= {":bogus" "disallowed key" ":max-items" "should be an int"}
           (:errors (settings/from-edn "{:bogus 1 :max-items \"lots\"}"))))
    (is (= "has to be a map of settings, {:key value ...}" (get (:errors (settings/from-edn "[1]")) "EDN")))
    (is (str/starts-with? (get (:errors (settings/from-edn "{:a")) "EDN") "can't be read"))))

(deftest importing-on-the-page-saves-and-runs-with-it
  (plugin/load-all! "plugins" {})
  (let [st (store/open "sqlite::memory:")
        boundary "XyZ"
        upload (fn [text]
                 (core/app {:uri "/config/import" :request-method :post
                            :headers {"content-type" (str "multipart/form-data; boundary=" boundary)}
                            :body (java.io.ByteArrayInputStream.
                                   (.getBytes (str "--" boundary "\r\n"
                                                   "Content-Disposition: form-data; name=\"file\"; filename=\"s.edn\"\r\n"
                                                   "Content-Type: application/edn\r\n\r\n"
                                                   text "\r\n"
                                                   "--" boundary "\r\n"
                                                   "Content-Disposition: form-data; name=\"edn\"\r\n\r\n"
                                                   "\r\n--" boundary "--\r\n")
                                              "UTF-8"))}))]
    (reset! core/system {:config (config/effective {} {}) :store st :file {}})
    (try
      (let [resp (upload "{:max-items \"x\"}")]
        (is (= 422 (:status resp)))
        (is (str/includes? (:body resp) "Nothing was imported"))
        (is (= {} (settings/stored st))))
      (let [resp (upload "{:max-items 33 :port 1}")]
        (is (= 303 (:status resp)))
        (is (= 33 (:max-items (settings/stored st))))
        (is (= 33 (:max-items (:config @core/system))))
        (is (= 3 (:seen-days (settings/stored st))) "the rest are kept")
        (is (nil? (:port (settings/stored st)))))
      (let [resp (core/app {:uri "/config/export" :request-method :get})]
        (is (str/includes? (get-in resp [:headers "Content-Disposition"]) "attachment"))
        (is (= 33 (:max-items (edn/read-string (:body resp))))))
      (finally
        (reset! core/system nil)
        (store/close st)))))

(deftest an-import-is-checked-against-the-schema
  (plugin/load-all! "plugins" {})
  (let [errors #(:errors (settings/from-edn %))]
    (testing "each source by its type's shape"
      (is (= {":sources 0 :url" "missing required key"} (errors "{:sources [{:type :rss}]}")))
      (is (= {":sources 0 :link-pattern" "should be a regex"}
             (errors "{:sources [{:type :scrape :url \"u\" :link-pattern \"(\"}]}")))
      (is (contains? (errors "{:sources [{:type :reddit :subreddit 5}]}") ":sources 0 :subreddit"))
      (is (= {} (errors "{:sources [{:type :reddit :subreddit \"technology\"} {:type :unknown-type :x 1}]}"))
          "one subreddit or several, and a type no plugin declares is let through")
      (is (= {":sources 0 :type" "missing required key"} (errors "{:sources [{:url \"u\"}]}"))))
    (testing "the settings by their fields"
      (is (= {":max-items" "should be at least 1"} (errors "{:max-items 0}")))
      (is (= {":run-at" "isn't in the right form"} (errors "{:run-at \"7am\"}")))
      (is (= {} (errors "{:run-at nil :dupe-threshold nil}")) "a setting that may be off may be nil")
      (is (= {":digests 0" "should be either :week, :month or :year"} (errors "{:digests [:day]}")))
      (is (contains? (errors "{:providers {:x {:type :nope}}}") ":providers :x :type"))
      (is (= {":plugins :slack :token" "missing required key"} (errors "{:plugins {:slack {:workspace \"a\"}}}"))))
    (testing "what the schema can't see, the form still does"
      (is (str/includes? (get (errors "{:sources [{:type :rss :name \"A\" :url \"u\"} {:type :rss :name \"A\" :url \"v\"}]}")
                              "sources.1.name")
                         "another source")))))

(deftest a-prompt-is-a-selmer-template
  (is (= {":prompt" "should be a Selmer template"} (:errors (settings/from-edn "{:prompt \"{% if x %}\"}"))))
  (is (str/starts-with? (get (:errors (settings/from-form {"prompt" "{% bogus %}"})) "prompt")
                        "isn't a template Selmer can read"))
  (testing "the default prompts are templates"
    (is (nil? (template/error (config/default-text "prompt.md"))))
    (is (nil? (template/error (config/default-text "digest.md")))))
  (testing "{% if %} shows a part only when there is something for it"
    (let [t "Today {{date}}.{% if previous %} Before: {{previous}}{% endif %}\n{{sources}}"]
      (is (= "Today d.\n" (news/render-prompt t "d" [] nil)))
      (is (= "Today d. Before: p\n" (news/render-prompt t "d" [] "p"))))))

(plugin/defsource :settings-test-ok
  {:fields [{:key :n :type :int :required? true}]}
  [source ctx]
  (plugin/emit! ctx "no luck with one page" {:level :error})
  (for [i (range (:n source))]
    (plugin/item source {:title (str "Story " i) :url (str "https://e.com/" i)})))

(plugin/defsource :settings-test-broken [_ _]
  (throw (ex-info "HTTP 404 from https://e.com/feed" {})))

(plugin/defsource :settings-test-slow [_ _]
  (Thread/sleep 5000)
  [])

(deftest a-source-can-be-tried-before-it-is-saved
  (let [try-it (fn [params] (core/test-source {:source-timeout-ms 300} params "sources.12"))]
    (testing "its fields are checked first"
      (is (= {:errors {"sources.12.n" "is needed"}} (try-it {"sources.12.type" "settings-test-ok"})))
      (is (= {:errors {"sources.12.type" "is needed"}} (try-it {}))))
    (testing "then it is read as a run would"
      (let [{:keys [items events name]} (try-it {"sources.12.type" "settings-test-ok" "sources.12.n" "3"
                                                  "sources.12.name" "Mine" "sources.4.n" "x"})]
        (is (= ["Story 0" "Story 1" "Story 2"] (map :title items)))
        (is (= "Mine" name))
        (is (= ["no luck with one page"] (map :text events)))
        (let [html (str (h/html (config-page/test-result {:items items :events events :name name} "2026-10-03")))]
          (is (str/includes? html "Read 3 items for 2026-10-03, credited to Mine."))
          (is (str/includes? html "no luck with one page")))))
    (testing "and what stops it is said"
      (is (= "HTTP 404 from https://e.com/feed" (:error (try-it {"sources.12.type" "settings-test-broken"}))))
      (is (str/includes? (:error (try-it {"sources.12.type" "settings-test-slow"})) "longer than")))
    (testing "the page has a test button on every source"
      (let [st (store/open "sqlite::memory:")
            page (try (ui/page st {:config {:tree (settings/to-form {:sources [{:type :rss :url "u"}]})}})
                      (finally (store/close st)))]
        (is (str/includes? page "data-cfg-test=\"sources.0\""))
        (is (str/includes? page "data-cfg-test=\"sources.__0__\""))))))

(deftest the-podcast-has-its-settings
  (let [d (defaults)]
    (is (true? (:podcast d)))
    (is (true? (:podcast-auto d)))
    (is (= :auto (:podcast-device d)))
    (is (= :kitten-2 (:podcast-engine d)))
    (is (= 5 (:podcast-segments d)))
    (testing "two hosts, each in a voice the speech engine has"
      (is (= 2 (count (:podcast-hosts d))))
      (is (every? (set (tts/voices)) (map :voice (:podcast-hosts d))))
      (is (every? #(every? (comp not str/blank?) ((juxt :name :backstory :personality) %)) (:podcast-hosts d)))))
  (testing "the hosts are read from the form as a list of records"
    (let [{:keys [settings errors]}
          (settings/from-form {"podcast-hosts.3.name" "Bo" "podcast-hosts.3.voice" "Leo"
                               "podcast-hosts.1.name" "Ann" "podcast-hosts.1.voice" "Bella"
                               "podcast-hosts.1.backstory" "A reporter.\r\nOf note."
                               "podcast-hosts.2.name" "" "podcast-hosts.2.voice" ""
                               "podcast-hosts.5.name" "Cy"
                               "podcast-segments" "13" "roles.podcast" "deepseek"
                               "providers.0._alias" "deepseek"})]
      (is (= [{:name "Ann" :voice "Bella" :backstory "A reporter.\nOf note."} {:name "Bo" :voice "Leo"}
              {:name "Cy"}]
             (:podcast-hosts settings)))
      (is (= {"podcast-hosts.5.voice" "is needed" "podcast-segments" "has to be at most 12"} errors))
      (is (= :deepseek (get-in settings [:roles :podcast])))))
  (testing "and checked by the schema on import"
    (let [errors #(:errors (settings/from-edn %))]
      (is (= {} (errors "{:podcast false :podcast-hosts [{:name \"A\" :voice \"Hugo\"}] :roles {:podcast :deepseek}}")))
      (is (= {":podcast-hosts 0 :voice" "missing required key"} (errors "{:podcast-hosts [{:name \"A\"}]}")))
      (is (= {":podcast-segments" "should be at most 12"} (errors "{:podcast-segments 20}")))))
  (testing "the page shows them, with the prompts and the role"
    (let [page (str (h/html (config-page/article {:tree (settings/to-form (defaults))})))]
      (is (str/includes? page "<h2>Podcast</h2>"))
      (is (str/includes? page "type=\"text\" name=\"podcast-hosts.1.voice\" value=\"Martha\""))
      (is (str/includes? page "name=\"podcast-hosts.__0__.backstory\"") "a template for a new host")
      (is (str/includes? page "data-cfg-reset=\"podcast-outline-prompt\""))
      (is (str/includes? page "data-cfg-reset=\"podcast-transcript-prompt\""))
      (is (str/includes? page "name=\"roles.podcast\"")))))

(deftest a-prompt-can-be-reset-to-the-default
  (let [page (fn [tree] (str (h/html (config-page/article {:tree tree}))))
        default (config/default-text "prompt.md")
        mine (page {"prompt" "Mine: {{sources}}" "digest-prompt" (config/default-text "digest.md")})]
    (testing "each prompt has a button that fills in the default packaged with newsroom"
      (is (str/includes? mine "data-cfg-reset=\"prompt\""))
      (is (str/includes? mine "data-cfg-reset=\"digest-prompt\""))
      (is (str/includes? mine "data-cfg-reset=\"precedent-prompt\""))
      (is (str/includes? mine "data-cfg-reset=\"critic-prompt\""))
      (is (str/includes? mine "name=\"critique-briefing\""))
      (is (str/includes? mine "name=\"roles.critic\""))
      (is (str/includes? mine (str (h/html [:textarea {:hidden true :disabled true "data-cfg-default-for" "prompt"}
                                             default])))
          "the default rides along with no name, so the form doesn't send it"))
    (testing "the page says whether a prompt is the default"
      (is (str/includes? mine "This differs from the default"))
      (is (str/includes? mine "This is the default."))
      (is (str/includes? mine "Blank, so the default is used.")))
    (is (not (str/includes? (page {}) "data-cfg-reset=\"max-items\"")) "only prompts reset")))

(deftest each-role-picks-from-the-registered-providers
  (let [tree (settings/to-form (assoc (defaults) :providers {:fast {:type :openrouter :model "z-ai/glm-5.3"}}
                                      :roles {:analyst :fast :desk :retired}))
        page (str (h/html (config-page/article {:tree tree})))
        role (fn [r] (re-find (re-pattern (str "(?s)<select[^>]*name=\"roles\\." r "\"[^>]*>.*?</select>")) page))]
    (testing "a role is a choice of the providers there are, the ones declared on the page among them"
      (is (re-find #"data-cfg-role" (role "analyst")))
      (is (str/includes? (role "analyst") "<option value=\"fast\" selected>fast — z-ai/glm-5.3</option>")
          "an alias declared on the page, with the model it asks for")
      (is (str/includes? (role "analyst") "value=\"openrouter\""))
      (is (str/includes? (role "analyst") "value=\"zai\"")))
    (testing "the reader's own come first, then the built-ins, each with its model and whether it has a key"
      (is (re-find #"(?s)<optgroup label=\"Your providers\">.*fast.*</optgroup>.*<optgroup label=\"Built-in\">"
                   (role "analyst")))
      (with-redefs [config/secret (constantly nil)]
        (let [page (str (h/html (config-page/article {:tree tree :config {}})))]
          (is (str/includes? page ">openai — gpt-4o (no key)</option>"))
          (is (str/includes? page ">local — local-model</option>") "one that needs no key isn't marked"))))
    (testing "a built-in the reader changed is theirs, under the model they gave it"
      (let [tree (settings/to-form (assoc (defaults) :providers {:deepseek {:model "deepseek-v4-pro"}}))
            page (str (h/html (config-page/article {:tree tree})))
            built-in (re-find #"(?s)<optgroup label=\"Built-in\">.*?</optgroup>" page)]
        (is (str/includes? page ">deepseek — deepseek-v4-pro</option>"))
        (is (str/includes? page "(yours changes it, below)") "and the table says it's changed")
        (is (not (str/includes? built-in "value=\"deepseek\"")))))
    (testing "a role naming a provider that's gone keeps it, to be seen and changed"
      (is (str/includes? (role "desk") "value=\"retired\"")))
    (testing "the registered providers are listed with what each needs"
      (is (str/includes? page "OPENROUTER_API_KEY"))
      (is (str/includes? page "deepseek/deepseek-v4-flash")))
    (testing "and whether the reader has its key: with several readers, only one the server shares"
      (with-redefs [config/secret (fn [k] (when (= k "DEEPSEEK_API_KEY") "sk"))]
        (let [shown (fn [cfg] (str (h/html (config-page/article {:tree tree :config cfg}))))]
          (is (str/includes? (shown {}) "<code>DEEPSEEK_API_KEY</code> (set)"))
          (is (str/includes? (shown {:single-user false}) "<code>DEEPSEEK_API_KEY</code> (not set)"))
          (is (str/includes? (shown {:single-user false :shared-secrets ["DEEPSEEK_API_KEY"]})
                             "<code>DEEPSEEK_API_KEY</code> (set)")))))))

(deftest a-provider-entry-says-what-it-needs-and-what-its-type-fills-in
  (let [tree (settings/to-form (assoc (defaults) :providers {:fast {:type :openrouter}}))
        page (str (h/html (config-page/article {:tree tree})))
        entry (re-find #"(?s)<details class=\"entry provider\".*?</details>" page)]
    (is (str/includes? entry "Only the alias is needed"))
    (is (str/includes? entry "placeholder=\"deepseek/deepseek-v4-flash\"") "the model its type asks for")
    (is (str/includes? entry "placeholder=\"https://openrouter.ai/api/v1\"") "its type's endpoint")
    (is (str/includes? entry "placeholder=\"OPENROUTER_API_KEY\"") "where its type reads the key")
    (is (str/includes? page "data-cfg-provider-types=") "the types' defaults, for a type picked on the page")
    (testing "and can be tried, as can each built-in"
      (is (str/includes? page "data-cfg-test-provider=\"providers.0\""))
      (is (str/includes? page "data-cfg-test-provider=\"providers.__0__\""))
      (is (str/includes? page "data-cfg-test-provider=\"openrouter\"")))))

(deftest a-provider-entry-is-read-from-the-form
  (is (= {:alias :fast :entry {:type :openrouter :model "x"} :errors {}}
         (settings/provider-at {"providers.3._alias" ":fast" "providers.3.type" "openrouter"
                                "providers.3.model" "x" "providers.4._alias" "other"}
                               "providers.3")))
  (is (= {"providers.3._alias" "is needed"} (:errors (settings/provider-at {"providers.3.model" "x"} "providers.3"))))
  (is (= {"providers.3.max-tokens" "has to be a whole number"}
         (:errors (settings/provider-at {"providers.3._alias" "a" "providers.3.max-tokens" "lots"} "providers.3"))))
  (testing "a name has to be one word, since it's kept as a keyword"
    (is (re-find #"one word" (get (:errors (settings/provider-at {"providers.3._alias" "GLM 5.3 Thinking" "providers.3.type" "glm"}
                                                                 "providers.3"))
                                  "providers.3._alias")))
    (let [{:keys [settings errors]} (settings/from-form {"providers.0._alias" "GLM 5.3 Thinking" "providers.0.type" "glm"
                                                         "providers.1._alias" "glm-thinking" "providers.1.type" "glm"})]
      (is (re-find #"one word" (get errors "providers.0._alias")))
      (is (= [:glm-thinking] (keys (:providers settings)))))))

(deftest a-provider-can-be-tried-before-it-is-saved
  (let [asked (atom nil)
        chat (fn [llm request] (reset! asked [llm request]) {:content "ready" :model "glm-5.3-0901"})
        try-it (fn [params prefix & [f]] (core/test-provider {} params prefix (or f chat)))]
    (testing "an entry on the page is asked a short question as a run would ask it"
      (let [result (try-it {"providers.2._alias" "mine" "providers.2.type" "openai"
                            "providers.2.base-url" "http://gpu:8000/v1" "providers.2.api-key" "sk-typed"
                            "providers.2.model" "qwen"} "providers.2")
            [llm request] @asked]
        (is (= "http://gpu:8000/v1" (:base-url llm)))
        (is (= "sk-typed" (:api-key llm)))
        (is (= "qwen" (:model llm)))
        (is (<= (:max-tokens request) 1024) "a short answer")
        (is (<= (:timeout-ms llm) 60000) "and not waited on for a run's ten minutes")
        (is (= {:alias :mine :model "glm-5.3-0901" :base-url "http://gpu:8000/v1" :reply "ready"}
               (dissoc result :ms)))
        (is (not (str/includes? (pr-str result) "sk-typed")) "the key doesn't come back")))
    (testing "a built-in is tried as it is"
      (with-redefs [config/secret (fn [k] (when (= k "ZAI_API_KEY") "sk-zai"))]
        (try-it {} "zai")
        (is (= "https://api.z.ai/api/paas/v4" (:base-url (first @asked))))
        (is (= "sk-zai" (:api-key (first @asked))))))
    (testing "what's wrong is said"
      (is (= {:errors {"providers.1._alias" "is needed"}} (try-it {"providers.1.model" "m"} "providers.1")))
      (is (str/includes? (:error (try-it {"providers.1._alias" "x"} "providers.1")) "needs a :type"))
      (is (= "HTTP 401: bad key" (:error (try-it {"providers.1._alias" "o" "providers.1.type" "openai"
                                                  "providers.1.api-key" "sk-x"}
                                                 "providers.1" (fn [_ _] (throw (ex-info "HTTP 401: bad key" {})))))))
      (with-redefs [config/secret (constantly nil)]
        (reset! asked nil)
        (is (= "it has no key: set OPENAI_API_KEY in the environment or secrets.edn, or type one in"
               (:error (try-it {} "openai"))))
        (is (= "it has no key: set MY_KEY in the environment or secrets.edn, or type one in"
               (:error (try-it {"providers.1._alias" "o" "providers.1.type" "openai" "providers.1.api-key-env" "MY_KEY"}
                               "providers.1"))))
        (is (nil? @asked) "and isn't asked without one")
        (is (:reply (try-it {} "local")) "one that needs no key is asked")))
    (testing "and drawn under the entry"
      (let [html (fn [r] (str (h/html (config-page/provider-test-result r))))]
        (is (str/includes? (html {:alias :mine :model "qwen" :base-url "http://gpu:8000/v1" :reply "ready" :ms 1200})
                           "qwen answered in 1.2s"))
        (is (str/includes? (html {:alias :mine :model "qwen" :base-url "u" :reply "" :ms 10}) "no text"))
        (is (str/includes? (html {:error "HTTP 401: bad key"}) "HTTP 401: bad key"))
        (is (str/includes? (html {:errors {"providers.1._alias" "is needed"}}) "Alias is needed"))))))
