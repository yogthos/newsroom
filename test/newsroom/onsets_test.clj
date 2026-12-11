(ns newsroom.onsets-test
  "The onset world as the monthly and yearly digests read it: a governed
  bnm world store, read only, its country-year rows for the kinds it says
  are eligible, each against the same kind, scale and place in an earlier
  world, and refused whole when its files don't check out."
  (:require [bnm.world-store :as ws]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [newsroom.onsets :as onsets]))

(defn- fresh-root []
  (let [f (java.io.File/createTempFile "world" "")]
    (.delete f) (.mkdirs f) (str f)))

(defn- state [kind t] {:t t :st {:book (sorted-map t {:p 0.1}) :kind kind} :forecasts []})

(defn- commit-world!
  "A world at `t` whose kinds' forecasts are `rows` {kind [row]}."
  [root t rows]
  (ws/commit! root {:t t :code "abc" :toolchain "jolt"}
              (into {} (for [[k rs] rows]
                         [k (assoc (ws/put-kind! root k (state k t)) :forecast (ws/put-forecast! root k rs))]))))

(defn- row [scale place origin p] {:scale scale :place place :origin origin :p p :y nil})

(def ^:private dec-2025 (+ (* 12 2025) 11))
(def ^:private mar-2026 (+ (* 12 2026) 2))

(deftest a-month-index-reads-as-its-month
  (is (= "2025-12" (onsets/month-str dec-2025)))
  (is (= dec-2025 (onsets/month-index "2025-12-31"))))

(deftest country-year-rows-only
  (let [root (fresh-root)]
    (commit-world! root mar-2026
                   {"coup" [(row :year "KEN" dec-2025 0.04) (row :year "s/eastern-africa" dec-2025 0.02) (row :year "world" dec-2025 0.01)
                            (row :quarter-lead "KEN" dec-2025 0.01) (row :half-decade "KEN" dec-2025 0.1)]
                    "currency_crisis" [(row :year "KEN" dec-2025 0.3)]})
    (let [o (onsets/outlook root #{"coup"} nil)]
      (is (= mar-2026 (:t o)))
      (is (str/starts-with? (:manifest o) "manifests/"))
      (is (= ["coup"] (keys (:kinds o))) "only the eligible kinds")
      (is (= [{:place "KEN" :origin dec-2025 :p 0.04}] (get-in o [:kinds "coup"]))
          "the year scale's countries: no region, no quarter or half-decade"))))

(deftest no-world-no-outlook
  (is (nil? (onsets/outlook (fresh-root) #{"coup"} nil))))

(deftest a-change-is-against-the-world-the-previous-digest-read
  (let [root (fresh-root)
        first-m (commit-world! root (- dec-2025 3) {"coup" [(row :year "KEN" (- dec-2025 12) 0.02)
                                                         (row :quarter-lead "UGA" (- dec-2025 12) 0.5)]})
        _ (commit-world! root (dec dec-2025) {"coup" [(row :year "KEN" (- dec-2025 12) 0.03)]})
        _ (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04) (row :year "UGA" dec-2025 0.01)]})
        previous (first (filter #(clojure.string/starts-with? % (str "manifests/" (- dec-2025 3) "-")) (ws/manifests root)))
        [ken uga] (get-in (onsets/outlook root #{"coup"} previous) [:kinds "coup"])]
    (is (= {:place "KEN" :origin dec-2025 :p 0.04 :before {:origin (- dec-2025 12) :p 0.02}} ken)
        "the exact world the previous digest read, not the nearest earlier one")
    (is (= {:place "UGA" :origin dec-2025 :p 0.01} uga) "a quarter row is no year row to compare with")
    (testing "no previous digest, or a world no longer kept: no earlier forecast"
      (is (nil? (:before (first (get-in (onsets/outlook root #{"coup"} nil) [:kinds "coup"])))))
      (is (nil? (:before (first (get-in (onsets/outlook root #{"coup"} "manifests/1-00.edn") [:kinds "coup"]))))))
    (is (some? first-m))))

(deftest a-pruned-previous-world-is-found-in-the-forecast-history
  (let [root (fresh-root)
        m (commit-world! root (- dec-2025 3) {"coup" [(row :year "KEN" (- dec-2025 12) 0.02)]})
        previous (first (ws/manifests root))
        e (get-in m [:kinds "coup" :forecast])]
    (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]})
    (spit (io/file root "history.edn") (str (pr-str {:manifest previous :t (- dec-2025 3) :kind "coup" :file (:file e) :sha256 (:sha256 e)}) "\n"))
    (.delete (io/file root previous))
    (is (= {:origin (- dec-2025 12) :p 0.02} (:before (first (get-in (onsets/outlook root #{"coup"} previous) [:kinds "coup"])))))))

(deftest a-world-whose-files-dont-check-out-is-refused
  (let [root (fresh-root)
        m (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]})]
    (spit (io/file root (get-in m [:kinds "coup" :forecast :file])) "[]")
    (is (thrown? Exception (onsets/outlook root #{"coup"} nil)))))

(deftest staleness-is-against-the-period
  (is (not (onsets/stale? {:t mar-2026} "2026-03-31")))
  (is (onsets/stale? {:t mar-2026} "2026-04-30"))
  (is (not (onsets/stale? {:t mar-2026} "2026-02-28")) "a newer world than the period is no stale one"))

(deftest the-block-states-the-horizon-and-origin-and-leaves-the-rest-out
  (let [o {:t mar-2026 :manifest "manifests/x.edn"
           :kinds {"coup" [{:place "KEN" :origin dec-2025 :p 0.04 :before {:origin (- dec-2025 12) :p 0.03}}
                           {:place "UGA" :origin dec-2025 :p 0.01}]}}
        b (onsets/block o {:period-end "2026-03-31" :top 10})]
    (is (str/includes? b "within the 24 months after December 2025"))
    (is (str/includes? b "KEN 4.0% (3.0% in the previous digest's world, origin December 2024)"))
    (is (str/includes? b "UGA 1.0% (no earlier forecast)"))
    (is (< (str/index-of b "KEN") (str/index-of b "UGA")) "likeliest first")
    (is (str/includes? b "x.edn"))
    (is (not (str/includes? b "stale")))
    (testing "a world older than the period says so"
      (is (str/includes? (onsets/block o {:period-end "2026-06-30" :top 10}) "older than this period")))
    (testing "the top places only"
      (is (not (str/includes? (onsets/block o {:period-end "2026-03-31" :top 1}) "UGA"))))))


;; --- the world's status: what is eligible, how fresh, how it has scored ---------

(defn- write-status!
  "A status file for the manifest `m` committed under `root`, named by its
  content as the governed job writes it."
  [root status]
  (let [d (io/file root "status") tmp (io/file d "x")]
    (.mkdirs d)
    (spit tmp (pr-str status))
    (let [h (ws/sha256 tmp) f (io/file d (str (:t status) "-" h ".edn"))]
      (.renameTo tmp f)
      (str "status/" (.getName f)))))

(def ^:private eligible-coup {:kind "coup" :scale :year :level :country :status :development-eligible})

(deftest the-status-of-the-current-world-says-what-may-be-shown
  (let [root (fresh-root)
        _ (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]
                                        "war_onset" [(row :year "KEN" dec-2025 0.01)]
                                        "currency_crisis" [(row :year "KEN" dec-2025 0.3)]})
        current (ws/current-path root)]
    (write-status! root {:t mar-2026 :manifest current
                         :eligible [eligible-coup
                                    {:kind "war_onset" :scale :quarter-lead :level :country :status :development-eligible}
                                    {:kind "currency_crisis" :scale :year :level :country :status :research}]
                         :freshness [{:source "V-Dem" :edition "v11.1" :through "2020"}]
                         :forward {}})
    (let [s (onsets/status root current)]
      (is (= #{"coup"} (onsets/eligible s))
          "only a kind eligible at the country-year scale: another scale's or a research grade authorises nothing")
      (is (= [{:source "V-Dem" :edition "v11.1" :through "2020"}] (:freshness s))))))

(deftest a-status-for-another-world-or-one-that-doesnt-check-out-is-none
  (let [root (fresh-root)
        _ (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]})
        current (ws/current-path root)]
    (is (nil? (onsets/status root current)) "no status")
    (write-status! root {:t mar-2026 :manifest "manifests/other.edn" :eligible [eligible-coup]})
    (is (nil? (onsets/status root current)) "a status for another world")
    (let [p (write-status! root {:t mar-2026 :manifest current :eligible [eligible-coup]})]
      (is (some? (onsets/status root current)))
      (spit (io/file root p) (pr-str {:t mar-2026 :manifest current :eligible [eligible-coup] :x 1}))
      (is (nil? (onsets/status root current)) "a file whose content isn't its name's hash"))))

(deftest a-digest-section-or-why-there-is-none
  (let [root (fresh-root)]
    (is (= {:omitted "no onset world has been committed"} (onsets/section root nil "2026-03-31")))
    (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]})
    (is (= {:omitted "the onset world has no status, so nothing in it is cleared to show"}
           (onsets/section root nil "2026-03-31")))
    (write-status! root {:t mar-2026 :manifest (ws/current-path root) :eligible [eligible-coup]
                         :freshness [{:source "vdem" :edition "v11.1" :published "2021-04" :through "2020"}
                                     {:source "catalogue" :kind "coup" :through "2026-01"}] :forward {}})
    (let [{:keys [block manifest]} (onsets/section root nil "2026-03-31")]
      (is (= (ws/current-path root) manifest) "the manifest read, for the digest to record")
      (is (str/includes? block "KEN 4.0%"))
      (is (str/includes? block "V-Dem v11.1, through 2020") "input freshness")
      (is (str/includes? block "the coup catalogue, through January 2026") "a catalogue's coverage, by kind")
      (is (str/includes? block "not yet scored on outcomes after it was made") "forward-scoring status"))))

(deftest the-same-origin-is-no-change
  (let [root (fresh-root)
        _ (commit-world! root (- mar-2026 1) {"coup" [(row :year "KEN" dec-2025 0.03)]})
        previous (first (ws/manifests root))
        _ (commit-world! root mar-2026 {"coup" [(row :year "KEN" dec-2025 0.04)]})
        o (onsets/outlook root #{"coup"} previous)
        ken (first (get-in o [:kinds "coup"]))]
    (is (nil? (:before ken)) "a year row at the same origin is no earlier forecast to compare with")
    (is (:same-origin? ken))
    (let [b (onsets/block o {:period-end "2026-03-31" :top 10})]
      (is (str/includes? b "KEN 4.0% (same forecast origin as the previous digest's world)"))
      (is (not (str/includes? b "3.0%")) "no probability change is shown"))))
